package com.kb.web.controller;

import com.kb.config.kafka.DocIngestTask;
import com.kb.config.kafka.KbKafkaProducer;
import com.kb.repo.DocStatus;
import com.kb.repo.KbDocument;
import com.kb.repo.KbDocumentRepository;
import com.kb.web.service.MinioStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 文件上传/列表 API（kb web 服务）。
 *
 * POST /api/files   多文件上传（multipart，单文件上限见 application.yml）——
 *                   只做三件事：MinIO 存文件、INSERT kb_document(pending)、发 kb-doc-image
 *                   拆分事件。图级 VL 推进由 PipelineScheduler 按 DB 状态机驱动
 *                   （设计见 docs/图级摄取管道设计.md 第三章），本接口不碰文档内容。
 * GET  /api/files   全量列表（含预签名下载 URL，过滤管道内部对象）
 *
 * 练手扩展点：DELETE /api/files/{object}（删除）、按前缀过滤、分页。
 */
@Slf4j
@RequiredArgsConstructor
@RestController
@RequestMapping("/api/files")
public class FileController {
    private final MinioStorageService storage;
    private final KbKafkaProducer kbKafkaProducer;
    private final KbDocumentRepository docRepo;


    @PostMapping
    public ResponseEntity<?> upload(@RequestParam("files") MultipartFile[] files) throws java.io.IOException {
        if (files == null || files.length == 0) {
            return ResponseEntity.badRequest().body(Map.of("error", "未选择文件"));
        }
        try {
            List<DocIngestTask> tasks = new ArrayList<>();
            LocalDateTime now = LocalDateTime.now();
            for (MultipartFile f : files) {
                if (f.isEmpty()) continue;
                String fileId = storage.upload(f.getOriginalFilename(), f.getSize(), f.getInputStream());
                docRepo.save(KbDocument.pending(fileId, f.getOriginalFilename(), now));
                tasks.add(new DocIngestTask(fileId, f.getOriginalFilename()));
            }
            if (!tasks.isEmpty()) {
                kbKafkaProducer.sendDocImage(tasks);
            }
            return ResponseEntity.ok(Map.of("uploaded", tasks.size()));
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
}
