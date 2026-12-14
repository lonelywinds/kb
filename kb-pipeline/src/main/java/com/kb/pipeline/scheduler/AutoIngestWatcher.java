package com.kb.pipeline.scheduler;

import com.kb.repo.KbAutoIngest;
import com.kb.repo.KbAutoIngestRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.stream.Stream;

/**
 * 目录自动上传（D1）：定时扫描目录，新文档走 POST /api/files 与手工上传同链路。
 *
 * 去重：sha256 内容级（kb_auto_ingest 账本表）——同内容文件改名/重拷只入一次。
 * 只记成功上传；失败不记账，下一轮自动重试。
 * 稳定性门槛：文件最后修改距今 > stable-age 才认领（防复制中读半截）。
 * 锁屏不影响 @Scheduled；窗口门控（IngestWindowScheduler）在消费侧滞留，两者解耦。
 */
@Slf4j
@Component
public class AutoIngestWatcher {

    private final boolean enabled;
    private final Path dir;
    private final Duration stableAge;
    private final String extensions;
    private final HttpFileUploadClient uploadClient;
    private final KbAutoIngestRepository ledger;

    public AutoIngestWatcher(@Value("${kb.pipeline.auto-ingest.enabled:false}") boolean enabled,
                             @Value("${kb.pipeline.auto-ingest.dir:}") String dir,
                             @Value("${kb.pipeline.auto-ingest.stable-age-ms:30000}") long stableAgeMs,
                             @Value("${kb.pipeline.auto-ingest.extensions:.docx}") String extensions,
                             HttpFileUploadClient uploadClient,
                             KbAutoIngestRepository ledger) {
        this.enabled = enabled;
        this.dir = dir == null || dir.isBlank() ? null : Path.of(dir);
        this.stableAge = Duration.ofMillis(stableAgeMs);
        this.extensions = extensions.toLowerCase();
        this.uploadClient = uploadClient;
        this.ledger = ledger;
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
            String sha = sha256(file);
            if (ledger.existsById(sha)) {
                return; // 内容已入过库（可能换了文件名）
            }
            uploadClient.upload(file);
            ledger.save(KbAutoIngest.of(sha, file.getFileName().toString(), null, LocalDateTime.now()));
            log.info("自动上传入账: {} sha256={}", file.getFileName(), sha.substring(0, 12));
        } catch (Exception e) {
            log.warn("自动上传失败（下轮重试）: {} cause={}", file, e.getMessage());
        }
    }

    static String sha256(Path file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(Files.readAllBytes(file));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺 SHA-256", e); // 不可能：JCA 规范内置
        }
    }
}
