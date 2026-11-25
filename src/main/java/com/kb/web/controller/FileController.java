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
 * POST /api/files   多文件上传（multipart，单文件上限见 application.yml）
 *                   可选旁挂 part：ocrResults/vlResults（OCR/VL 图片描述 jsonl）——
 *                   存入第一个主文档同 uuid 目录（{目录}/ocr_results.jsonl、vl_results.jsonl），
 *                   供消费端入库时取用；旁挂本身不发入库任务。
 * GET  /api/files   全量列表（含预签名下载 URL）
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
    public ResponseEntity<?> upload(@RequestParam("files") MultipartFile[] files,
                                    @RequestParam(value = "ocrResults", required = false) MultipartFile ocrResults,
                                    @RequestParam(value = "vlResults", required = false) MultipartFile vlResults)
            throws java.io.IOException {
        if (files == null || files.length == 0) {
            return ResponseEntity.badRequest().body(Map.of("error", "未选择文件"));
        }
        try {
            int ok = 0;
            List<DocIngestTask> tasks = new ArrayList<>();
            List<String> fileIds = new ArrayList<>();
            for (MultipartFile f : files) {
                if (f.isEmpty()) continue;
                String fileId = storage.upload(f.getOriginalFilename(), f.getSize(), f.getInputStream());
                ok++;
                fileIds.add(fileId);
                DocIngestTask docIngestTask = new DocIngestTask(fileId,f.getOriginalFilename());
                tasks.add(docIngestTask);
            }
            if (!fileIds.isEmpty()) {
                uploadSidecar(fileIds.get(0), ocrResults, DocIngestService.OCR_SIDECAR);
                uploadSidecar(fileIds.get(0), vlResults, DocIngestService.VL_SIDECAR);
            }
            if (!tasks.isEmpty()) {
                kbKafkaProducer.sendDocIngest(tasks);
            }
            return ResponseEntity.ok(Map.of("uploaded", ok));
        } catch (IllegalStateException e) {
            log.error("上传失败", e);
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    /** 旁挂文件存到主文档同 uuid 目录（固定名）；缺失/空 part 跳过；不发入库任务。 */
    private void uploadSidecar(String firstFileId, MultipartFile part, String sidecarName)
            throws java.io.IOException {
        if (part == null || part.isEmpty()) return;
        int slash = firstFileId.lastIndexOf('/');
        String dir = slash >= 0 ? firstFileId.substring(0, slash + 1) : "";
        storage.uploadAs(dir + sidecarName, part.getSize(), part.getInputStream());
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
