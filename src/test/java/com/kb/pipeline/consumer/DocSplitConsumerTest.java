package com.kb.pipeline.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kb.pipeline.DocNode;
import com.kb.pipeline.ParseService;
import com.kb.repo.DocStatus;
import com.kb.repo.ImageStatus;
import com.kb.repo.KbDocument;
import com.kb.repo.KbDocumentRepository;
import com.kb.repo.KbImage;
import com.kb.repo.KbImageRepository;
import com.kb.storage.MinioStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DocSplitConsumer 单测：parse/storage/两个 repo 全 mock，事务模板跑真实 callback（repo 断言生效）。
 * 钉行为：正常拆分落表 / 坏图 B 类即刻终态 / 幂等重拆先删 / vl disabled 直通 / 文档缺行 fail-fast。
 */
class DocSplitConsumerTest {

    private static final String FILE_ID = "2026-11-25/ab12cd34/x.docx";
    private static final String DIR = "2026-11-25/ab12cd34/";
    /** 合法 PNG 头（magic 前 8 字节 + 填充）。 */
    private static final byte[] PNG = new byte[]{
            (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4};
    private static final byte[] GARBAGE = "not an image at all!".getBytes();

    private ParseService parseService;
    private MinioStorageService storage;
    private KbDocumentRepository docRepo;
    private KbImageRepository imageRepo;
    private DocSplitConsumer consumer;
    private KbDocument doc;

    @BeforeEach
    void setUp() {
        parseService = mock(ParseService.class);
        storage = mock(MinioStorageService.class);
        docRepo = mock(KbDocumentRepository.class);
        imageRepo = mock(KbImageRepository.class);

        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        TransactionTemplate txTemplate = new TransactionTemplate(tm);

        consumer = new DocSplitConsumer(new ObjectMapper(), parseService, storage,
                docRepo, imageRepo, tm);
        // 用真实 TransactionTemplate 的语义跑 callback——直接复用同一 tm，保证行为一致
        doc = KbDocument.pending(FILE_ID, "x.docx", LocalDateTime.now());
        when(docRepo.findById(FILE_ID)).thenReturn(Optional.of(doc));
        when(storage.get(FILE_ID)).thenReturn(new MinioStorageService.DownloadedFile(
                FILE_ID, "x.docx", 1L, "application/octet-stream",
                new ByteArrayInputStream(new byte[0])));
    }

    private void onMessage() {
        String msg = "{\"object\":\"" + FILE_ID + "\",\"filename\":\"x.docx\"}";
        consumer.onDocImage(msg);
    }

    @Test
    @DisplayName("正常拆分：两好图转存 MinIO + pending 落表，文档置 ingesting 且计数正确")
    void split_twoGoodImages_pendingRowsAndIngesting() throws Exception {
        when(parseService.parse(any(), any())).thenReturn(new ParseService.ParseResult(
                List.of(new DocNode(0, "image", null, "", "images/img_00000_a.png"),
                        new DocNode(1, "image", null, "", "images/img_00001_b.png")),
                Map.of("images/img_00000_a.png", PNG, "images/img_00001_b.png", PNG)));

        onMessage();

        // 转存 MinIO：{目录} + image_key（uploadAs 第二参是 long，matcher 用 anyLong 防 Integer/Long 不匹配）
        verify(storage).uploadAs(eq(DIR + "images/img_00000_a.png"), anyLong(), any());
        verify(storage).uploadAs(eq(DIR + "images/img_00001_b.png"), anyLong(), any());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KbImage>> captor = ArgumentCaptor.forClass(List.class);
        verify(imageRepo).saveAll(captor.capture());
        assertThat(captor.getValue())
                .allSatisfy(i -> {
                    assertThat(i.getFileId()).isEqualTo(FILE_ID);
                    assertThat(i.getStatus()).isEqualTo(ImageStatus.PENDING);
                });
        assertThat(captor.getValue()).hasSize(2);
        assertThat(doc.getStatus()).isEqualTo(DocStatus.INGESTING);
        assertThat(doc.getTotalImages()).isEqualTo(2);
    }

    @Test
    @DisplayName("坏图 B 类即刻终态：magic 校验不过 → failed_final + error，0 次 VL 队列进入")
    void split_badImage_failedFinalImmediately() throws Exception {
        when(parseService.parse(any(), any())).thenReturn(new ParseService.ParseResult(
                List.of(new DocNode(0, "image", null, "", "images/img_00000_ok.png"),
                        new DocNode(1, "image", null, "", "images/img_00001_bad.png")),
                Map.of("images/img_00000_ok.png", PNG, "images/img_00001_bad.png", GARBAGE)));

        onMessage();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KbImage>> captor = ArgumentCaptor.forClass(List.class);
        verify(imageRepo).saveAll(captor.capture());
        Map<String, KbImage> byKey = new java.util.HashMap<>();
        captor.getValue().forEach(i -> byKey.put(i.getImageKey(), i));
        assertThat(byKey.get("images/img_00000_ok.png").getStatus()).isEqualTo(ImageStatus.PENDING);
        assertThat(byKey.get("images/img_00001_bad.png").getStatus()).isEqualTo(ImageStatus.FAILED_FINAL);
        assertThat(byKey.get("images/img_00001_bad.png").getError()).contains("invalid image bytes");
    }

    @Test
    @DisplayName("幂等重拆：Kafka 重投先 DELETE 旧图行，再全量重插，无重复残留")
    void split_redelivery_deletesOldRowsFirst() throws Exception {
        when(parseService.parse(any(), any())).thenReturn(new ParseService.ParseResult(
                List.of(new DocNode(0, "image", null, "", "images/img_00000_a.png")),
                Map.of("images/img_00000_a.png", PNG)));

        onMessage();
        onMessage(); // 重投

        verify(imageRepo, org.mockito.Mockito.times(2)).deleteByFileId(FILE_ID);
        verify(imageRepo, org.mockito.Mockito.times(2)).saveAll(anyList());
    }

    @Test
    @DisplayName("纯文本文档：无图行、total_images=0，文档仍推进 ingesting（判定下轮直通）")
    void split_textOnly_zeroRows_stillIngesting() throws Exception {
        when(parseService.parse(any(), any())).thenReturn(new ParseService.ParseResult(
                List.of(new DocNode(0, "text", null, "纯文本", null)), Map.of()));

        onMessage();

        verify(imageRepo, never()).saveAll(argThat(l -> l != null && l.iterator().hasNext()));
        verify(storage, never()).uploadAs(anyString(), org.mockito.ArgumentMatchers.anyLong(), any());
        assertThat(doc.getStatus()).isEqualTo(DocStatus.INGESTING);
        assertThat(doc.getTotalImages()).isZero();
    }

    @Test
    @DisplayName("vl disabled：不插图行不转存（直通语义），文档 ingesting 由判定推进")
    void split_vlDisabled_directPass() throws Exception {
        consumer.vlEnabled = false;
        when(parseService.parse(any(), any())).thenReturn(new ParseService.ParseResult(
                List.of(new DocNode(0, "image", null, "", "images/img_00000_a.png")),
                Map.of("images/img_00000_a.png", PNG)));

        onMessage();

        verify(imageRepo, never()).saveAll(argThat(l -> l != null && l.iterator().hasNext()));
        verify(storage, never()).uploadAs(anyString(), org.mockito.ArgumentMatchers.anyLong(), any());
        assertThat(doc.getStatus()).isEqualTo(DocStatus.INGESTING);
        assertThat(doc.getTotalImages()).isZero();
    }

    @Test
    @DisplayName("kb_document 缺行（消息先于登记）→ 抛出走重试链，不静默吞")
    void split_missingDocRow_throwsForRetry() throws Exception {
        when(docRepo.findById(FILE_ID)).thenReturn(Optional.empty());
        when(parseService.parse(any(), any())).thenReturn(new ParseService.ParseResult(
                List.of(), Map.of()));

        assertThatThrownBy(this::onMessage)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kb_document 缺行");
    }

    @Test
    @DisplayName("文档流 close 失败（IOException）→ 转 IllegalStateException 走重试链，不静默吞")
    void split_streamCloseFails_throwsForRetry() throws Exception {
        when(storage.get(FILE_ID)).thenReturn(new MinioStorageService.DownloadedFile(
                FILE_ID, "x.docx", 1L, "application/octet-stream",
                new java.io.InputStream() {
                    @Override public int read() {
                        return -1;
                    }
                    @Override public void close() throws java.io.IOException {
                        throw new java.io.IOException("conn reset on close");
                    }
                }));
        when(parseService.parse(any(), any())).thenReturn(new ParseService.ParseResult(
                List.of(), Map.of()));

        assertThatThrownBy(this::onMessage)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("文档流关闭失败");
    }

    @Test
    @DisplayName("坏消息（非 JSON）：解析失败记日志跳过，不触碰 storage/repo，不抛")
    void onDocImage_badMessage_skipped() {
        consumer.onDocImage("{not valid json"); // 不抛即过（跳过语义）

        verify(storage, never()).get(any());
        verify(imageRepo, never()).saveAll(anyList());
    }

    @Test
    @DisplayName("object 无斜杠（裸文件名）：dirOf 空目录，转存 key 不加前缀")
    void split_bareObject_noDirPrefix() throws Exception {
        String bare = "x.docx";
        KbDocument bareDoc = KbDocument.pending(bare, "x.docx", LocalDateTime.now());
        when(docRepo.findById(bare)).thenReturn(Optional.of(bareDoc));
        when(storage.get(bare)).thenReturn(new MinioStorageService.DownloadedFile(
                bare, "x.docx", 1L, "application/octet-stream",
                new ByteArrayInputStream(new byte[0])));
        when(parseService.parse(any(), any())).thenReturn(new ParseService.ParseResult(
                List.of(new DocNode(0, "image", null, "", "images/img_00000_a.png")),
                Map.of("images/img_00000_a.png", PNG)));

        consumer.onDocImage("{\"object\":\"" + bare + "\",\"filename\":\"x.docx\"}");

        // key = "" + image_key，无目录段
        verify(storage).uploadAs(eq("images/img_00000_a.png"), anyLong(), any());
        assertThat(bareDoc.getStatus()).isEqualTo(DocStatus.INGESTING);
    }
}
