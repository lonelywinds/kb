package com.kb.web.controller;

import com.kb.web.service.MinioStorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

/**
 * 文件上传/列表 API（kb web 服务）。
 *
 * POST /api/files   多文件上传（multipart，单文件上限见 application.yml）
 * GET  /api/files   全量列表（含预签名下载 URL）
 *
 * 练手扩展点：DELETE /api/files/{object}（删除）、按前缀过滤、分页。
 */
@Slf4j
@RestController
@RequestMapping("/api/files")
public class FileController {

    private final MinioStorageService storage;

    public FileController(MinioStorageService storage) {
        this.storage = storage;
    }

    @PostMapping
    public ResponseEntity<?> upload(@RequestParam("files") MultipartFile[] files)
            throws java.io.IOException {
        if (files == null || files.length == 0) {
            return ResponseEntity.badRequest().body(Map.of("error", "未选择文件"));
        }
        try {
            int ok = 0;
            for (MultipartFile f : files) {
                if (f.isEmpty()) continue;
                storage.upload(f.getOriginalFilename(), f.getSize(), f.getInputStream());
                ok++;
            }
            return ResponseEntity.ok(Map.of("uploaded", ok));
        } catch (IllegalStateException e) {
            log.error("上传失败", e);
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping
    public List<MinioStorageService.FileItem> list() {
        return storage.list();
    }
}
