package com.kb.web.controller;

import com.kb.config.kafka.DocIngestTask;
import com.kb.config.kafka.KbKafkaProducer;
import com.kb.web.service.DocIngestService;
import com.kb.web.service.MinioStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 文件上传/列表 API（kb web 服务）。
 *
 * POST /api/files   多文件上传（multipart，单文件上限见 application.yml）——
 *                   上传即发 kb-doc-ingest 任务；旁挂（vl_results.jsonl 等）由
 *                   阶段A消费者现算生成，本接口不接收旁挂（手动灌旧旁挂会被
 *                   断点续算误认为已算结果，属于数据污染）。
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


    @PostMapping
    public ResponseEntity<?> upload(@RequestParam("files") MultipartFile[] files) throws java.io.IOException {
        if (files == null || files.length == 0) {
            return ResponseEntity.badRequest().body(Map.of("error", "未选择文件"));
        }
        try {
            List<DocIngestTask> tasks = new ArrayList<>();
            for (MultipartFile f : files) {
                if (f.isEmpty()) continue;
                String fileId = storage.upload(f.getOriginalFilename(), f.getSize(), f.getInputStream());
                tasks.add(new DocIngestTask(fileId, f.getOriginalFilename()));
            }
            if (!tasks.isEmpty()) {
                kbKafkaProducer.sendDocIngest(tasks);
            }
            return ResponseEntity.ok(Map.of("uploaded", tasks.size()));
        } catch (IllegalStateException e) {
            log.error("上传失败", e);
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping
    public List<MinioStorageService.FileItem> list() {
        // 过滤管道内部对象：图片转存（{目录}/images/）与旁挂描述（固定名 jsonl）
        return storage.list().stream()
                .filter(f -> !f.object().contains("/images/"))
                .filter(f -> !f.name().equals(DocIngestService.OCR_SIDECAR)
                        && !f.name().equals(DocIngestService.VL_SIDECAR))
                .toList();
    }
}
