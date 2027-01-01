package com.kb.web.controller;

import com.kb.auth.Actor;
import com.kb.auth.AuditLogger;
import com.kb.pipeline.DocDeletionService;
import com.kb.pipeline.DocVersionService;
import com.kb.repo.KbDocument;
import com.kb.repo.KbDocumentRepository;
import com.kb.storage.MinioStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * 文件上传/列表 API（kb web 服务）。
 *
 * POST /api/files   多文件上传（multipart，单文件上限见 application.yml）——
 *                   版本台账判定（V1：同 sha 幂等跳过 / 变更推进版本）后：
 *                   MinIO 存文件、INSERT kb_document(pending)、发 kb-doc-image
 *                   拆分事件。图级 VL 推进由 PipelineScheduler 按 DB 状态机驱动
 *                   （设计见 docs/图级摄取管道设计.md 第三章），本接口不碰文档内容。
 * GET  /api/files   全量列表（含预签名下载 URL，过滤管道内部对象）
 * DELETE /api/files/{*fileId} 手工删除：清块/图行/置 deleted/连带版本台账行；
 *                   MinIO 原件保留防误删（V2；{*fileId} 通配捕获多段对象名）
 *
 * 练手扩展点：按前缀过滤、分页。
 */
@Slf4j
@RequiredArgsConstructor
@RestController
@RequestMapping("/api/files")
public class FileController {
    private final MinioStorageService storage;
    private final KbDocumentRepository docRepo;
    private final DocVersionService versionService;
    private final DocDeletionService deletionService;
    private final AuditLogger audit;

    @PostMapping
    public ResponseEntity<?> upload(@RequestParam("files") MultipartFile[] files, HttpServletRequest http)
            throws IOException {
        if (files == null || files.length == 0) {
            return ResponseEntity.badRequest().body(Map.of("error", "未选择文件"));
        }
        try {
            int uploaded = 0;
            LocalDateTime now = LocalDateTime.now();
            for (MultipartFile f : files) {
                if (f.isEmpty()) continue;
                String filename = f.getOriginalFilename();
                String sha = sha256(f);
                // 内容未变快查：省 MinIO 白传 + 整条管道重跑（并发窄窗由 advanceOrInit 兜底）
                var current = versionService.current(filename)
                        .filter(v -> sha != null && sha.equals(v.getSha256()));
                if (current.isPresent()) {
                    log.info("内容未变跳过上传: {} v{}", filename, current.get().getVersion());
                    continue;
                }
                String fileId = storage.upload(filename, f.getSize(), f.getInputStream());
                var decision = versionService.advanceOrInit(filename, fileId, sha);
                if (decision.type() == DocVersionService.Decision.Type.SKIP) {
                    log.warn("并发窄窗跳过（对象已传 MinIO 成孤儿，可忽略）: {} file={}", filename, fileId);
                    continue;
                }
                // pending 行即事件：IngestCoordinator 下一轮（默认 10s）认领拆分
                docRepo.save(KbDocument.pending(fileId, filename, now));
                uploaded++;
            }
            audit.log(actorOf(http), AuditLogger.A_UPLOAD, "DOCUMENT", null,
                    AuditLogger.R_SUCCESS, "{\"count\":" + uploaded + "}", http);
            return ResponseEntity.ok(Map.of("uploaded", uploaded));
        } catch (IllegalStateException e) {
            log.error("上传失败", e);
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping
    public List<MinioStorageService.FileItem> list() {
        // 过滤管道内部对象：图片转存（{目录}/images/）
        return storage.list().stream()
                .filter(f -> !f.object().contains("/images/"))
                .toList();
    }

    /**
     * 手工删除：按上传对象名（fileId）下架。404 = 未上传过；MinIO 原件保留。
     * 对象名自带多段斜杠（日期/uuid/文件名），用 {*fileId} 通配捕获剩余路径
     * （捕获值带前导 /，剥掉）；URL 编码斜杠在 Tomcat 默认被拒，走不通。
     */
    @DeleteMapping("/{*fileId}")
    public ResponseEntity<?> delete(@PathVariable("fileId") String fileId, HttpServletRequest http) {
        String id = fileId.startsWith("/") ? fileId.substring(1) : fileId;
        boolean deleted = deletionService.deleteByFileId(id);
        if (!deleted) {
            return ResponseEntity.notFound().build();
        }
        audit.log(actorOf(http), AuditLogger.A_DELETE, "DOCUMENT", id,
                AuditLogger.R_SUCCESS, null, http);
        return ResponseEntity.noContent().build();
    }

    /** 拦截器认证结论；本地门禁关闭态可能为 null（记 ANONYMOUS）。 */
    private static Actor actorOf(HttpServletRequest http) {
        Object a = http.getAttribute(Actor.ATTR);
        return a instanceof Actor actor ? actor : Actor.anonymous();
    }

    /** 流式 SHA-256（285MB 文档不落内存）；算不出（IO 异常）返回 null——null 视为永远不同，必然走管道。 */
    private String sha256(MultipartFile f) {
        try (InputStream in = f.getInputStream()) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) {
                md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (IOException | NoSuchAlgorithmException e) {
            log.warn("上传件 sha256 计算失败（按无指纹处理）: {} cause={}", f.getOriginalFilename(), e.getMessage());
            return null;
        }
    }
}
