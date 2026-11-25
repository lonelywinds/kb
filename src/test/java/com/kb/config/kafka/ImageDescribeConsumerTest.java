package com.kb.config.kafka;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kb.pipeline.DocNode;
import com.kb.pipeline.ImageTextLoader;
import com.kb.pipeline.ParseService;
import com.kb.pipeline.VlService;
import com.kb.web.service.MinioStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ImageDescribeConsumer（阶段A）单测：全依赖 mock，loader 真实。
 * 钉行为：直通开关、断点续算、旁挂批写、失败不连坐、失败率熔断、完成转投阶段B。
 */
class ImageDescribeConsumerTest {

    private static final String OBJECT = "2026-11-25/ab12cd34/x.docx";
    private static final String DIR = "2026-11-25/ab12cd34/";

    private ParseService parseService;
    private MinioStorageService storage;
    private VlService vlService;
    private KbKafkaProducer producer;
    private ImageDescribeConsumer consumer;

    @BeforeEach
    void setUp() {
        parseService = mock(ParseService.class);
        storage = mock(MinioStorageService.class);
        vlService = mock(VlService.class);
        producer = mock(KbKafkaProducer.class);
        // Mockito 默认 Optional 返回 empty：无旁挂场景零 stub 覆盖
        consumer = new ImageDescribeConsumer(new ObjectMapper(), parseService, storage,
                vlService, new ImageTextLoader(new ObjectMapper()), producer);
        consumer.enabled = true;
        consumer.vlBatch = 2;
        consumer.failRatio = 0.3;
    }

    private DocIngestTask task() {
        return new DocIngestTask(OBJECT, "x.docx");
    }

    private void stubParse(Map<String, byte[]> images) throws Exception {
        when(parseService.parse(any(), any())).thenReturn(
                new ParseService.ParseResult(List.of(new DocNode(0, "text", null, "t", null)), images));
        when(storage.get(OBJECT)).thenReturn(new MinioStorageService.DownloadedFile(
                OBJECT, "x.docx", 1L, "application/octet-stream",
                new ByteArrayInputStream(new byte[0])));
    }

    private String sidecarContent() {
        ArgumentCaptor<InputStream> cap = ArgumentCaptor.forClass(InputStream.class);
        verify(storage, atLeastOnce()).uploadAs(eq(DIR + "vl_results.jsonl"), anyLong(), cap.capture());
        try {
            return new String(cap.getValue().readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("enabled=false：直通转发阶段B，不 parse 不调 VL")
    void disabled_passthrough() throws Exception {
        consumer.enabled = false;

        consumer.onDocIngest(json(task()));

        verify(producer).sendDocChunk(task());
        verify(parseService, never()).parse(any(), any());
        verify(storage, never()).get(anyString());
    }

    @Test
    @DisplayName("坏消息（非 JSON）跳过：不转发不抛")
    void badMessage_skipped() {
        assertThatCode(() -> consumer.onDocIngest("not-json{{{"))
                .doesNotThrowAnyException();

        verify(producer, never()).sendDocChunk(any());
    }

    @Test
    @DisplayName("无图文档：直接转发，不写旁挂不调 VL")
    void noImages_passthrough() throws Exception {
        stubParse(Map.of());

        consumer.onDocIngest(json(task()));

        verify(producer).sendDocChunk(task());
        verify(vlService, never()).describe(any(), anyString());
        verify(storage, never()).uploadAs(anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("正常链路：图片转存 MinIO + VL 描述写旁挂（去前缀 jsonl）+ 转发阶段B")
    void happyPath_storesImagesWritesSidecarForwards() throws Exception {
        stubParse(Map.of("images/img_00000_a.png", "IMG".getBytes()));
        when(vlService.describe(any(), eq("image/png"))).thenReturn("流程图描述");

        consumer.onDocIngest(json(task()));

        verify(storage).uploadAs(eq(DIR + "images/img_00000_a.png"), anyLong(), any());
        String jsonl = sidecarContent();
        // Map.of 字段序不保证，按内容断言（下游 loader 按 key 取值，与字段序无关）
        assertThat(jsonl).contains("\"image\":\"img_00000_a.png\"").contains("\"desc\":\"流程图描述\"").endsWith("\n");
        verify(producer).sendDocChunk(task());
    }

    @Test
    @DisplayName("断点续算：旁挂已有描述的图跳过，只算缺失的，写回含合并结果")
    void resume_skipsDescribedImages() throws Exception {
        stubParse(Map.of(
                "images/img_00000_a.png", "A".getBytes(),
                "images/img_00001_b.png", "B".getBytes()));
        String existing = "{\"image\":\"img_00000_a.png\",\"desc\":\"已有描述\"}\n";
        when(storage.getOptional(DIR + "vl_results.jsonl"))
                .thenReturn(Optional.of(new ByteArrayInputStream(existing.getBytes(StandardCharsets.UTF_8))));
        when(vlService.describe(any(), anyString())).thenReturn("新算描述");

        consumer.onDocIngest(json(task()));

        verify(vlService, times(1)).describe(any(), anyString()); // 只有 b 图调 VL
        String jsonl = sidecarContent();
        assertThat(jsonl).contains("已有描述").contains("新算描述");
        verify(producer).sendDocChunk(task());
    }

    @Test
    @DisplayName("单图失败（VL 异常重试仍败）：跳过不连坐，其余照常，仍转发")
    void singleFailure_skippedNotBlocking() throws Exception {
        consumer.failRatio = 0.5; // 本测只钉"跳过不连坐"，把 1/2 失败率调到阈值之上避开熔断分支
        stubParse(Map.of(
                "images/img_00000_a.png", "A".getBytes(),
                "images/img_00001_b.png", "B".getBytes()));
        // 按图片内容区分 stub（Map.of 遍历序不定，不能按调用次序 stub）
        when(vlService.describe(org.mockito.ArgumentMatchers.argThat(
                        b -> b != null && b.length == 1 && b[0] == 'A'), anyString()))
                .thenThrow(new RuntimeException("boom"));
        when(vlService.describe(org.mockito.ArgumentMatchers.argThat(
                        b -> b != null && b.length == 1 && b[0] == 'B'), anyString()))
                .thenReturn("b的描述");

        consumer.onDocIngest(json(task()));

        String jsonl = sidecarContent();
        assertThat(jsonl).contains("b的描述").doesNotContain("img_00000_a.png");
        verify(producer).sendDocChunk(task());
    }

    @Test
    @DisplayName("失败率超阈值：熔断抛异常走重试链，不转发阶段B")
    void highFailRatio_circuitBreaks() throws Exception {
        stubParse(Map.of(
                "images/img_00000_a.png", "A".getBytes(),
                "images/img_00001_b.png", "B".getBytes()));
        when(vlService.describe(any(), anyString())).thenThrow(new RuntimeException("ollama 挂了"));

        assertThatThrownBy(() -> consumer.onDocIngest(json(task())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("失败率超阈值");

        verify(producer, never()).sendDocChunk(any());
    }

    private String json(DocIngestTask t) throws Exception {
        return new ObjectMapper().writeValueAsString(t);
    }
}
