package com.kb.pipeline.scheduler;

import com.kb.pipeline.DocDeletionService;
import com.kb.pipeline.DocVersionService;
import com.kb.repo.KbAutoIngest;
import com.kb.repo.KbAutoIngestRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 目录自动上传（D1）+ 删除同步（V2）：定时扫描目录，新文档走 POST /api/files 与手工上传同链路。
 *
 * 去重（V2 起口径切换）：与版本台账当前版 sha 一致才跳过——kb_auto_ingest 账本的
 * 「sha 曾经入过库」语义会误杀「改回旧内容」（旧 sha 命中账本被跳过，但库里是新版）；
 * 台账只记当前版指纹，天然正确。账本降级为上传审计。
 * 稳定性门槛：文件最后修改距今 > stable-age 才认领（防复制中读半截）。
 * 锁屏不影响 @Scheduled；窗口门控（IngestWindowScheduler）在消费侧滞留，两者解耦。
 *
 * 删除同步：账本行（= auto 路径入的库）对应的文件名连续 missRounds 轮不在目录 →
 * 级联删除（Milvus 块 / kb_image / kb_document 置 deleted / 台账行），MinIO 原件保留
 * 防误删。改名文件的净效果 = 旧名删除同步 + 新名新文档入库，语义自洽。
 * missStreak 是内存态：应用重启计数清零重累计（保守方向，只会晚删不会误删）。
 */
@Slf4j
@Component
public class AutoIngestWatcher {

    private final boolean enabled;
    private final Path dir;
    private final Duration stableAge;
    private final String extensions;
    private final boolean deleteEnabled;
    private final int deleteMissRounds;
    private final HttpFileUploadClient uploadClient;
    private final KbAutoIngestRepository ledger;
    private final DocVersionService versionService;
    private final DocDeletionService deletionService;
    /** docKey → 连续缺失轮次（删除同步防闪断计数，内存态）。 */
    private final Map<String, Integer> missStreak = new HashMap<>();

    public AutoIngestWatcher(@Value("${kb.pipeline.auto-ingest.enabled:false}") boolean enabled,
                             @Value("${kb.pipeline.auto-ingest.dir:}") String dir,
                             @Value("${kb.pipeline.auto-ingest.stable-age-ms:30000}") long stableAgeMs,
                             @Value("${kb.pipeline.auto-ingest.extensions:.docx}") String extensions,
                             @Value("${kb.pipeline.auto-ingest.delete-enabled:true}") boolean deleteEnabled,
                             @Value("${kb.pipeline.auto-ingest.delete-miss-rounds:3}") int deleteMissRounds,
                             HttpFileUploadClient uploadClient,
                             KbAutoIngestRepository ledger,
                             DocVersionService versionService,
                             DocDeletionService deletionService) {
        this.enabled = enabled;
        this.dir = dir == null || dir.isBlank() ? null : Path.of(dir);
        this.stableAge = Duration.ofMillis(stableAgeMs);
        this.extensions = extensions.toLowerCase();
        this.deleteEnabled = deleteEnabled;
        this.deleteMissRounds = deleteMissRounds;
        this.uploadClient = uploadClient;
        this.ledger = ledger;
        this.versionService = versionService;
        this.deletionService = deletionService;
    }

    @Scheduled(fixedDelayString = "${kb.pipeline.auto-ingest.poll-ms:60000}")
    public void tick() {
        if (!enabled || dir == null) {
            return;
        }
        if (!Files.isDirectory(dir)) {
            log.debug("自动上传目录不存在，跳过: {}", dir);
            return;
        }
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(Files::isRegularFile)
                    .filter(this::extensionOk)
                    .filter(this::isStable)
                    .forEach(this::ingestIfNew);
        } catch (IOException | UncheckedIOException e) {
            log.warn("自动上传扫描失败: {}", e.getMessage());
        }
        if (deleteEnabled) {
            detectDisappearances();
        }
    }

    private boolean extensionOk(Path p) {
        String name = p.getFileName().toString().toLowerCase();
        return Stream.of(extensions.split(",")).map(String::trim)
                .anyMatch(name::endsWith);
    }

    private boolean isStable(Path p) {
        try {
            var age = Duration.between(Files.getLastModifiedTime(p).toInstant(), java.time.Instant.now());
            return age.compareTo(stableAge) >= 0;
        } catch (IOException e) {
            return false;
        }
    }

    private void ingestIfNew(Path file) {
        try {
            String name = file.getFileName().toString();
            String sha = sha256(file);
            // 内容未变才跳过（口径=版本台账当前版指纹，非账本历史存在性）
            boolean unchanged = versionService.current(name)
                    .filter(v -> sha != null && sha.equals(v.getSha256()))
                    .isPresent();
            if (unchanged) {
                return;
            }
            uploadClient.upload(file);
            ledger.save(KbAutoIngest.of(sha, name, null, LocalDateTime.now()));
            log.info("自动上传入账: {} sha256={}", name, sha == null ? "-" : sha.substring(0, 12));
        } catch (Exception e) {
            log.warn("自动上传失败（下轮重试）: {} cause={}", file, e.getMessage());
        }
    }

    /** 删除同步：账本行对应文件名连续 missRounds 轮不在目录 → 级联删除该逻辑文档。 */
    private void detectDisappearances() {
        Set<String> present;
        try (Stream<Path> files = Files.list(dir)) {
            present = files.filter(Files::isRegularFile)
                    .filter(this::extensionOk)
                    .map(p -> DocVersionService.normalize(p.getFileName().toString()))
                    .collect(java.util.stream.Collectors.toSet());
        } catch (IOException e) {
            log.warn("删除同步扫描失败: {}", e.getMessage());
            return;
        }
        for (KbAutoIngest row : ledger.findAll()) {
            String key = DocVersionService.normalize(row.getFileName());
            if (present.contains(key)) {
                missStreak.remove(key);
                continue;
            }
            int streak = missStreak.merge(key, 1, Integer::sum);
            if (streak >= deleteMissRounds) {
                log.info("目录消失 {} 轮，删除同步: {}（MinIO 原件保留）", streak, key);
                deletionService.deleteByDocKey(key);
                missStreak.remove(key);
            }
        }
    }

    /** 流式 SHA-256：285MB 文档不落内存（readAllBytes 旧写法的隐患修复）。 */
    static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) {
                md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺 SHA-256", e); // 不可能：JCA 规范内置
        }
    }
}
