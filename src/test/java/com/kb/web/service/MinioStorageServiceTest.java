package com.kb.web.service;

import com.kb.config.minio.MinioProperties;
import io.minio.BucketExistsArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.Result;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.ErrorResponse;
import io.minio.messages.Item;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * MinioStorageService 单测：MinioClient 全 mock，不依赖真实 minio 容器。
 * 钉行为：桶自动创建时机、对象名规则（日期/短uuid/文件名）、异常包装、列表映射与预签名。
 */
class MinioStorageServiceTest {

    private static final MinioProperties PROPS =
            new MinioProperties("http://127.0.0.1:9000", "minioadmin", "minioadmin", "kb-uploads");

    private MinioClient client;
    private MinioStorageService service;

    @BeforeEach
    void setUp() throws Exception {
        client = mock(MinioClient.class);
        // 默认桶已存在：构造期 ensureBucket 走 no-op 分支
        when(client.bucketExists(any(BucketExistsArgs.class))).thenReturn(true);
        service = new MinioStorageService(client, PROPS);
    }

    @Nested
    @DisplayName("构造期 ensureBucket")
    class EnsureBucket {

        @Test
        @DisplayName("桶已存在时不重复建桶")
        void bucketExists_skipsMakeBucket() throws Exception {
            verify(client, never()).makeBucket(any(MakeBucketArgs.class));
        }

        @Test
        @DisplayName("桶缺失时首次构造即自动建桶")
        void bucketMissing_createsBucket() throws Exception {
            MinioClient fresh = mock(MinioClient.class);
            when(fresh.bucketExists(any(BucketExistsArgs.class))).thenReturn(false);

            new MinioStorageService(fresh, PROPS);

            verify(fresh).makeBucket(any(MakeBucketArgs.class));
        }

        @Test
        @DisplayName("minio 不可达 → IllegalStateException 且带定位提示")
        void unreachable_throwsIllegalState() throws Exception {
            MinioClient dead = mock(MinioClient.class);
            when(dead.bucketExists(any(BucketExistsArgs.class)))
                    .thenThrow(new RuntimeException("connection refused"));

            assertThatThrownBy(() -> new MinioStorageService(dead, PROPS))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("minio 不可达")
                    .hasMessageContaining("connection refused");
        }
    }

    @Nested
    @DisplayName("upload")
    class Upload {

        @Test
        @DisplayName("对象名 = 日期/短uuid/原始文件名；putObject 使用配置的桶")
        void uploads_withDatedObjectKey() throws Exception {
            String object = service.upload("方案 文档.docx", 100L,
                    new ByteArrayInputStream("data".getBytes(StandardCharsets.UTF_8)));

            String[] parts = object.split("/");
            assertThat(parts).hasSize(3);
            assertThat(parts[0]).isEqualTo(LocalDate.now().toString());
            assertThat(parts[1]).hasSize(8).matches("[0-9a-f-]{8}");
            assertThat(parts[2]).isEqualTo("方案 文档.docx");

            ArgumentCaptor<PutObjectArgs> captor = ArgumentCaptor.forClass(PutObjectArgs.class);
            verify(client).putObject(captor.capture());
            assertThat(captor.getValue().bucket()).isEqualTo("kb-uploads");
        }

        @Test
        @DisplayName("putObject 失败 → 包装为 IllegalStateException(上传失败)")
        void putFails_wrapsAsIllegalState() throws Exception {
            when(client.putObject(any(PutObjectArgs.class))).thenThrow(new RuntimeException("io error"));

            assertThatThrownBy(() -> service.upload("a.txt", 1L, new ByteArrayInputStream(new byte[0])))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("上传失败")
                    .hasMessageContaining("io error");
        }
    }

    @Nested
    @DisplayName("list 与 presignGet")
    class ListAndPresign {

        @Test
        @DisplayName("列表项映射：name 取对象名尾段、size/时间透传、预签名 url 挂上")
        @SuppressWarnings("unchecked")
        void list_mapsItemFields() throws Exception {
            Item item = mock(Item.class);
            when(item.objectName()).thenReturn("2026-11-24/abcd1234/手册.pdf");
            when(item.size()).thenReturn(2048L);
            when(item.lastModified()).thenReturn(ZonedDateTime.now(ZoneOffset.UTC));

            Result<Item> result = mock(Result.class);
            when(result.get()).thenReturn(item);
            when(client.listObjects(any(ListObjectsArgs.class))).thenReturn(List.of(result));
            when(client.getPresignedObjectUrl(any(GetPresignedObjectUrlArgs.class)))
                    .thenReturn("http://127.0.0.1:9000/signed");

            List<MinioStorageService.FileItem> items = service.list();

            assertThat(items).hasSize(1);
            MinioStorageService.FileItem fi = items.get(0);
            assertThat(fi.object()).isEqualTo("2026-11-24/abcd1234/手册.pdf");
            assertThat(fi.name()).isEqualTo("手册.pdf");
            assertThat(fi.size()).isEqualTo(2048L);
            assertThat(fi.url()).isEqualTo("http://127.0.0.1:9000/signed");
        }

        @Test
        @DisplayName("无目录前缀的对象名：name = object 本身")
        @SuppressWarnings("unchecked")
        void list_objectWithoutPrefix_usesFullName() throws Exception {
            Item item = mock(Item.class);
            when(item.objectName()).thenReturn("root.txt");
            when(item.size()).thenReturn(1L);
            when(item.lastModified()).thenReturn(ZonedDateTime.now(ZoneOffset.UTC));

            Result<Item> result = mock(Result.class);
            when(result.get()).thenReturn(item);
            when(client.listObjects(any(ListObjectsArgs.class))).thenReturn(List.of(result));
            when(client.getPresignedObjectUrl(any(GetPresignedObjectUrlArgs.class)))
                    .thenReturn("http://127.0.0.1:9000/signed");

            assertThat(service.list().get(0).name()).isEqualTo("root.txt");
        }

        @Test
        @DisplayName("listObjects 取结果抛错 → 包装为 IllegalStateException(列表失败)")
        @SuppressWarnings("unchecked")
        void listFails_wrapsAsIllegalState() throws Exception {
            Result<Item> broken = mock(Result.class);
            when(broken.get()).thenThrow(new RuntimeException("minio down"));
            when(client.listObjects(any(ListObjectsArgs.class))).thenReturn(List.of(broken));

            assertThatThrownBy(() -> service.list())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("列表失败");
        }

        @Test
        @DisplayName("presignGet 失败 → 包装为 IllegalStateException(预签名失败)")
        void presignFails_wrapsAsIllegalState() throws Exception {
            when(client.getPresignedObjectUrl(any(GetPresignedObjectUrlArgs.class)))
                    .thenThrow(new RuntimeException("sign error"));

            assertThatThrownBy(() -> service.presignGet("any/object"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("预签名失败");
        }
    }

    @Nested
    @DisplayName("get（按 fileId 取文件）")
    class Get {

        @Test
        @DisplayName("带前缀对象名：返回元数据（size/类型/尾段文件名）与内容流，走配置的桶")
        void get_withPrefix_returnsMetadataAndStream() throws Exception {
            StatObjectResponse stat = mock(StatObjectResponse.class);
            when(stat.size()).thenReturn(2048L);
            when(stat.contentType()).thenReturn("application/pdf");
            when(client.statObject(any(StatObjectArgs.class))).thenReturn(stat);
            GetObjectResponse stream = mock(GetObjectResponse.class);
            when(client.getObject(any(GetObjectArgs.class))).thenReturn(stream);

            MinioStorageService.DownloadedFile file =
                    service.get("2026-11-24/abcd1234/手册.pdf");

            assertThat(file.fileId()).isEqualTo("2026-11-24/abcd1234/手册.pdf");
            assertThat(file.filename()).isEqualTo("手册.pdf");
            assertThat(file.size()).isEqualTo(2048L);
            assertThat(file.contentType()).isEqualTo("application/pdf");
            assertThat(file.stream()).isSameAs(stream);

            ArgumentCaptor<GetObjectArgs> captor = ArgumentCaptor.forClass(GetObjectArgs.class);
            verify(client).getObject(captor.capture());
            assertThat(captor.getValue().bucket()).isEqualTo("kb-uploads");
        }

        @Test
        @DisplayName("无目录前缀的对象名：filename = fileId 本身")
        void get_objectWithoutPrefix_usesFullName() throws Exception {
            when(client.statObject(any(StatObjectArgs.class))).thenReturn(mock(StatObjectResponse.class));
            when(client.getObject(any(GetObjectArgs.class))).thenReturn(mock(GetObjectResponse.class));

            assertThat(service.get("root.txt").filename()).isEqualTo("root.txt");
        }

        @Test
        @DisplayName("对象不存在/minio 异常 → 包装为 IllegalStateException(获取文件失败) 且带 fileId")
        void getFails_wrapsAsIllegalStateWithFileId() throws Exception {
            when(client.statObject(any(StatObjectArgs.class)))
                    .thenThrow(new RuntimeException("Object does not exist"));

            assertThatThrownBy(() -> service.get("2026-11-24/abcd1234/没了.pdf"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("获取文件失败")
                    .hasMessageContaining("2026-11-24/abcd1234/没了.pdf")
                    .hasMessageContaining("Object does not exist");
        }
    }

    @Nested
    @DisplayName("旁挂支持：uploadAs 与 getOptional")
    class SidecarSupport {

        @Test
        @DisplayName("uploadAs：指定对象名直传（旁挂固定名），桶正确")
        void uploadAs_usesGivenObjectName() throws Exception {
            when(client.putObject(any(PutObjectArgs.class))).thenReturn(null);

            service.uploadAs("2026-11-24/abcd1234/ocr_results.jsonl", 10L,
                    new ByteArrayInputStream("{\"a\":1}".getBytes(StandardCharsets.UTF_8)));

            ArgumentCaptor<PutObjectArgs> captor = ArgumentCaptor.forClass(PutObjectArgs.class);
            verify(client).putObject(captor.capture());
            assertThat(captor.getValue().object()).isEqualTo("2026-11-24/abcd1234/ocr_results.jsonl");
            assertThat(captor.getValue().bucket()).isEqualTo("kb-uploads");
        }

        @Test
        @DisplayName("getOptional：NoSuchKey → empty（旁挂缺失是常态，不炸）")
        void getOptional_noSuchKey_returnsEmpty() throws Exception {
            ErrorResponse err = mock(ErrorResponse.class);
            when(err.code()).thenReturn("NoSuchKey");
            ErrorResponseException ex = mock(ErrorResponseException.class);
            when(ex.errorResponse()).thenReturn(err);
            when(client.getObject(any(GetObjectArgs.class))).thenThrow(ex);

            assertThat(service.getOptional("d/ocr_results.jsonl")).isEmpty();
        }

        @Test
        @DisplayName("getOptional：对象存在 → Optional.of(流)")
        void getOptional_present_returnsStream() throws Exception {
            GetObjectResponse stream = mock(GetObjectResponse.class);
            when(client.getObject(any(GetObjectArgs.class))).thenReturn(stream);

            assertThat(service.getOptional("d/vl_results.jsonl")).contains(stream);
        }

        @Test
        @DisplayName("getOptional：其他异常仍包装为 IllegalStateException")
        void getOptional_otherError_wrapsAsIllegalState() throws Exception {
            when(client.getObject(any(GetObjectArgs.class))).thenThrow(new RuntimeException("io error"));

            assertThatThrownBy(() -> service.getOptional("d/ocr_results.jsonl"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("获取对象失败")
                    .hasMessageContaining("io error");
        }
    }
}
