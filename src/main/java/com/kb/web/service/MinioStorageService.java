package com.kb.web.service;

import com.kb.config.minio.MinioProperties;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.PutObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.Result;
import io.minio.http.Method;
import io.minio.messages.Item;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;

import java.io.InputStream;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * minio 对象存取：上传（日期/uuid 防重名）+ 递归列表 + 预签名下载 URL + 按 fileId 取文件流。
 * 桶在服务首次使用时自动创建（lazy-initialization 下即首次请求时）。
 */
@Slf4j
@Service
public class MinioStorageService {

    private static final long PRESIGN_EXPIRY_MS = 7 * 24 * 3600_000L; // 预签名有效期 7 天

    private final io.minio.MinioClient client;
    private final MinioProperties props;

    public MinioStorageService(io.minio.MinioClient client, MinioProperties props) {
        this.client = client;
        this.props = props;
        ensureBucket();
    }

    private void ensureBucket() {
        try {
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(props.bucket()).build())) {
                client.makeBucket(MakeBucketArgs.builder().bucket(props.bucket()).build());
                log.info("minio 桶已创建: {}", props.bucket());
            }
        } catch (Exception e) {
            throw new IllegalStateException(
                    "minio 不可达或认证失败（kb-minio 容器起没起？）: " + e.getMessage(), e);
        }
    }

    /** 上传：对象名 = 日期/短uuid/原始文件名（防重名且人可读）。 */
    public String upload(String filename, long size, InputStream in) {
        String object = LocalDate.now() + "/" + UUID.randomUUID().toString().substring(0, 8)
                + "/" + HtmlUtils.htmlEscape(filename).replace('\\', '_');
        try {
            client.putObject(PutObjectArgs.builder()
                    .bucket(props.bucket()).object(object)
                    .stream(in, size, -1)
                    .build());
            log.info("已上传: {} ({} bytes)", object, size);
            return object;
        } catch (Exception e) {
            throw new IllegalStateException("上传失败: " + e.getMessage(), e);
        }
    }

    /** 全桶递归列表。 */
    public List<FileItem> list() {
        List<FileItem> out = new ArrayList<>();
        try {
            Iterable<Result<Item>> results = client.listObjects(ListObjectsArgs.builder()
                    .bucket(props.bucket()).recursive(true).build());
            for (Result<Item> r : results) {
                Item item = r.get();
                String name = item.objectName();
                int slash = name.lastIndexOf('/');
                out.add(new FileItem(
                        name,
                        slash >= 0 ? name.substring(slash + 1) : name,
                        item.size(),
                        item.lastModified().withZoneSameInstant(ZoneId.systemDefault())
                                .toLocalDateTime().toString(),
                        presignGet(name)));
            }
        } catch (Exception e) {
            throw new IllegalStateException("列表失败: " + e.getMessage(), e);
        }
        return out;
    }

    /** 预签名 GET：浏览器可直接下载/预览（有效期 7 天）。 */
    public String presignGet(String object) {
        try {
            return client.getPresignedObjectUrl(
                    io.minio.GetPresignedObjectUrlArgs.builder()
                            .method(Method.GET)
                            .bucket(props.bucket())
                            .object(object)
                            .expiry((int) (PRESIGN_EXPIRY_MS / 1000))
                            .build());
        } catch (Exception e) {
            throw new IllegalStateException("预签名失败: " + e.getMessage(), e);
        }
    }

    /** 指定对象名上传（旁挂文件用：与主文档同 uuid 目录，主文档名由 upload() 生成）。 */
    public void uploadAs(String object, long size, InputStream in) {
        try {
            client.putObject(PutObjectArgs.builder()
                    .bucket(props.bucket()).object(object)
                    .stream(in, size, -1)
                    .build());
            log.info("已上传: {} ({} bytes)", object, size);
        } catch (Exception e) {
            throw new IllegalStateException("上传失败: " + object + ": " + e.getMessage(), e);
        }
    }

    /** 取对象流，不存在返回 empty（旁挂文件缺失是常态）；对象存在但读失败仍显式抛出。 */
    public java.util.Optional<InputStream> getOptional(String object) {
        try {
            return java.util.Optional.of(client.getObject(GetObjectArgs.builder()
                    .bucket(props.bucket()).object(object).build()));
        } catch (io.minio.errors.ErrorResponseException e) {
            if ("NoSuchKey".equals(e.errorResponse().code())) {
                return java.util.Optional.empty();
            }
            throw new IllegalStateException("获取对象失败: " + object + ": " + e.getMessage(), e);
        } catch (Exception e) {
            throw new IllegalStateException("获取对象失败: " + object + ": " + e.getMessage(), e);
        }
    }

    /** 按 fileId（=上传返回的对象名）取文件：元数据 + 内容流；载荷实现 AutoCloseable，可整体 try-with-resources。 */
    public DownloadedFile get(String fileId) {
        int slash = fileId.lastIndexOf('/');
        String filename = slash >= 0 ? fileId.substring(slash + 1) : fileId;
        try {
            StatObjectResponse stat = client.statObject(StatObjectArgs.builder()
                    .bucket(props.bucket()).object(fileId).build());
            InputStream in = client.getObject(GetObjectArgs.builder()
                    .bucket(props.bucket()).object(fileId).build());
            return new DownloadedFile(fileId, filename, stat.size(), stat.contentType(), in);
        } catch (Exception e) {
            throw new IllegalStateException("获取文件失败: " + fileId
                    + "（fileId 应为上传返回的对象名，不存在或 minio 异常）: " + e.getMessage(), e);
        }
    }

    /** 取回的文件载荷：元数据 + 内容流（close 连带关闭内容流）。 */
    public record DownloadedFile(String fileId, String filename, long size, String contentType,
                                 InputStream stream) implements AutoCloseable {
        @Override
        public void close() throws java.io.IOException {
            stream.close();
        }
    }

    /** 列表项（文件名/大小/时间/预签名URL）。 */
    public record FileItem(String object, String name, long size, String lastModified, String url) {
    }
}
