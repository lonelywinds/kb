package com.kb.pipeline.scheduler;

import com.kb.pipeline.DocDeletionService;
import com.kb.pipeline.DocVersionService;
import com.kb.repo.KbAutoIngest;
import com.kb.repo.KbAutoIngestRepository;
import com.kb.repo.KbDocVersion;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AutoIngestWatcher 单测：台账口径去重 / 稳定性门槛 / 扩展名白名单 / 删除同步防闪断。
 * 钉行为：新稳定 docx 上传+记账、内容与台账当前版相同跳过（V2 口径）、未静止跳过、
 * 非白名单跳过、失败不记账、目录消失连续 miss-rounds 轮才级联删除、重现清零。
 */
class AutoIngestWatcherTest {

    private final HttpFileUploadClient uploadClient = mock(HttpFileUploadClient.class);
    private final KbAutoIngestRepository ledger = mock(KbAutoIngestRepository.class);
    private final DocVersionService versionService = mock(DocVersionService.class);
    private final DocDeletionService deletionService = mock(DocDeletionService.class);

    @TempDir
    Path dir;

    private AutoIngestWatcher watcher() {
        return new AutoIngestWatcher(true, dir.toString(), 30_000, ".docx", false, 3,
                uploadClient, ledger, versionService, deletionService);
    }

    private AutoIngestWatcher deleteWatcher(int missRounds) {
        return new AutoIngestWatcher(true, dir.toString(), 0, ".docx", true, missRounds,
                uploadClient, ledger, versionService, deletionService);
    }

    private Path oldFile(String name, String content) throws IOException {
        Path p = dir.resolve(name);
        Files.writeString(p, content);
        // lastModified 拨回 1 分钟前（越过 30s 稳定期）
        Files.setLastModifiedTime(p,
                java.nio.file.attribute.FileTime.from(Instant.now().minus(1, ChronoUnit.MINUTES)));
        return p;
    }

    @Test
    @DisplayName("新稳定 docx：上传 + 账本记 sha256（V2 账本降级审计）")
    void tick_newStableDocx_uploadedAndLedgered() throws IOException {
        oldFile("新文档.docx", "内容甲");
        when(versionService.current(anyString())).thenReturn(Optional.empty());

        watcher().tick();

        verify(uploadClient).upload(any(Path.class));
        verify(ledger).save(any());
    }

    @Test
    @DisplayName("内容未变跳过（V2 口径）：sha 与版本台账当前版一致 → 不上传")
    void tick_contentUnchangedByLedger_skipped() throws IOException {
        Path p = oldFile("a.docx", "相同内容");
        when(versionService.current("a.docx")).thenReturn(Optional.of(
                KbDocVersion.of("a.docx", 2, "old/a.docx", AutoIngestWatcher.sha256(p), LocalDateTime.now())));

        watcher().tick();

        verify(uploadClient, never()).upload(any());
        verify(ledger, never()).save(any());
    }

    @Test
    @DisplayName("内容回退不再误跳（切换口径的动因）：sha 与台账不同（曾是历史 sha）→ 正常上传")
    void tick_contentRevertedToHistoricalSha_uploaded() throws IOException {
        oldFile("a.docx", "新内容");
        when(versionService.current("a.docx")).thenReturn(Optional.of(
                KbDocVersion.of("a.docx", 2, "old/a.docx", "历史sha".repeat(8), LocalDateTime.now())));

        watcher().tick();

        verify(uploadClient).upload(any(Path.class));
    }

    @Test
    @DisplayName("稳定性门槛：刚写的文件（< stable-age）跳过")
    void tick_freshFile_skipped() throws IOException {
        Files.writeString(dir.resolve("复制中.docx"), "写一半"); // lastModified=now
        when(versionService.current(anyString())).thenReturn(Optional.empty());

        watcher().tick();

        verify(uploadClient, never()).upload(any());
    }

    @Test
    @DisplayName("扩展名白名单：.exe 不认领")
    void tick_wrongExtension_skipped() throws IOException {
        oldFile("virus.exe", "payload");
        when(versionService.current(anyString())).thenReturn(Optional.empty());

        watcher().tick();

        verify(uploadClient, never()).upload(any());
    }

    @Test
    @DisplayName("上传失败：不记账（下轮重试）")
    void tick_uploadFails_notLedgered() throws IOException {
        oldFile("会失败的.docx", "内容乙");
        when(versionService.current(anyString())).thenReturn(Optional.empty());
        when(uploadClient.upload(any(Path.class))).thenThrow(new IllegalStateException("507"));

        watcher().tick();

        verify(ledger, never()).save(any());
    }

    @Test
    @DisplayName("sha256：同内容跨文件名一致、异内容不同（流式实现不变语义）")
    void sha256_contentAddressed() throws IOException {
        Path a = oldFile("甲.docx", "一样的内容");
        Path b = oldFile("乙.docx", "一样的内容");
        Path c = oldFile("丙.docx", "不一样的内容");

        assertThat(AutoIngestWatcher.sha256(a)).isEqualTo(AutoIngestWatcher.sha256(b));
        assertThat(AutoIngestWatcher.sha256(a)).isNotEqualTo(AutoIngestWatcher.sha256(c));
    }

    private void ledgerHas(String fileName) {
        when(ledger.findAll()).thenReturn(List.of(KbAutoIngest.of("f".repeat(64), fileName, null, LocalDateTime.now())));
    }

    @Test
    @DisplayName("删除同步：账本文件消失连续 3 轮 → 第 3 轮级联删除，前 2 轮不动")
    void tick_ledgeredFileDisappears_deletesAfterMissRounds() throws IOException {
        ledgerHas("旧文档.docx");
        // stable-age=0：目录空，只有非白名单文件也不影响 miss 判定
        AutoIngestWatcher w = deleteWatcher(3);

        w.tick();
        w.tick();
        verify(deletionService, never()).deleteByDocKey(anyString());

        w.tick(); // 第 3 轮触发
        verify(deletionService).deleteByDocKey("旧文档.docx");
    }

    @Test
    @DisplayName("删除同步防闪断：文件重现一轮 → miss 计数清零，重新累计")
    void tick_fileReappears_missStreakResets() throws IOException {
        ledgerHas("闪断.docx");
        AutoIngestWatcher w = deleteWatcher(3);

        w.tick(); // miss 1
        w.tick(); // miss 2
        // 文件回来了：内容与台账一致（不上传），present 命中清零 miss
        Path p = oldFile("闪断.docx", "内容");
        when(versionService.current("闪断.docx")).thenReturn(Optional.of(
                KbDocVersion.of("闪断.docx", 1, "f/x", AutoIngestWatcher.sha256(p), LocalDateTime.now())));
        w.tick(); // present：miss 清零

        // 再消失：从头累计，2 轮不删
        Files.delete(p);
        w.tick();
        w.tick();
        verify(deletionService, never()).deleteByDocKey(anyString());
        w.tick(); // 第 3 轮才删
        verify(deletionService).deleteByDocKey("闪断.docx");
        verify(deletionService, times(1)).deleteByDocKey(anyString());
    }
}
