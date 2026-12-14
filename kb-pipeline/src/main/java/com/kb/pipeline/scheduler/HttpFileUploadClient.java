package com.kb.pipeline.scheduler;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.DefaultUriBuilderFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * HTTP 上传客户端（D1：目录自动上传与手工上传走同一链路）。
 * 不直接调 FileController 而绕回 POST /api/files——multipart 解析、MinIO 存对象、
 * kb_document 登记、Kafka 事件，全部与人工操作一致，管道侧零特判。
 */
@Slf4j
@Component
public class HttpFileUploadClient {

    private final RestClient restClient;

    public HttpFileUploadClient(@Value("${server.port:8080}") int port) {
        this.restClient = RestClient.builder()
                .uriBuilderFactory(new DefaultUriBuilderFactory("http://127.0.0.1:" + port))
                .build();
    }

    public String upload(Path file) {
        try {
            byte[] bytes = Files.readAllBytes(file);
            String name = file.getFileName().toString();
            MultipartBodyBuilder b = new MultipartBodyBuilder();
            b.part("files", new ByteArrayResource(bytes) {
                @Override
                public String getFilename() {
                    return name;   // ByteArrayResource 默认无文件名，multipart 必须显式给
                }
            });
            UploadResp resp = restClient.post()
                    .uri("/api/files")
                    .contentType(MediaType.MULTIPART_FORM_DATA)
                    .body(b.build())
                    .retrieve()
                    .body(UploadResp.class);
            if (resp == null || resp.uploaded() == null || resp.uploaded() < 1) {
                throw new IllegalStateException("上传响应异常: " + resp);
            }
            log.info("自动上传成功: {} ({}KB)", name, bytes.length / 1024);
            return name;
        } catch (IOException e) {
            throw new UncheckedIOException("读文件失败: " + file, e);
        }
    }

    /** POST /api/files 的响应 {"uploaded": n}。fileId 不回传（控制器设计如此），账本记 null 即可。 */
    record UploadResp(Integer uploaded) {
    }
}
