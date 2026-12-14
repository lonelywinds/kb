package com.kb.pipeline.scheduler;

import com.kb.repo.KbAutoIngestRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AutoIngestWatcher 单测：sha256 内容去重 / 稳定性门槛 / 扩展名白名单。
 * 钉行为：新稳定 docx 上传+记账、同内容改名跳过、未静止跳过、非白名单跳过、失败不记账。
 */
class AutoIngestWatcherTest {

    private final HttpFileUploadClient uploadClient = mock(HttpFileUploadClient.class);
    private final KbAutoIngestRepository ledger = mock(KbAutoIngestRepository.class);

    @TempDir
    Path dir;

    private AutoIngestWatcher watcher() {
        return new AutoIngestWatcher(true, dir.toString(), 30_000, ".docx", uploadClient, ledger);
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
    @DisplayName("新稳定 docx：上传 + 账本记 sha256")
    void tick_newStableDocx_uploadedAndLedgered() throws IOException {
        oldFile("新文档.docx", "内容甲");
        when(ledger.existsById(anyString())).thenReturn(false);

        watcher().tick();

        verify(uploadClient).upload(any(Path.class));
        verify(ledger).save(any());
    }

    @Test
    @DisplayName("内容级去重：同 sha256（改名）不再上传")
    void tick_duplicateContent_skipped() throws IOException {
        oldFile("a.docx", "相同内容");
        when(ledger.existsById(anyString())).thenReturn(true);

        watcher().tick();

        verify(uploadClient, never()).upload(any());
        verify(ledger, never()).save(any());
    }

    @Test
    @DisplayName("稳定性门槛：刚写的文件（< stable-age）跳过")
    void tick_freshFile_skipped() throws IOException {
        Files.writeString(dir.resolve("复制中.docx"), "写一半"); // lastModified=now
        when(ledger.existsById(anyString())).thenReturn(false);

        watcher().tick();

        verify(uploadClient, never()).upload(any());
    }

    @Test
    @DisplayName("扩展名白名单：.exe 不认领")
    void tick_wrongExtension_skipped() throws IOException {
        oldFile("virus.exe", "payload");
        when(ledger.existsById(anyString())).thenReturn(false);

        watcher().tick();

        verify(uploadClient, never()).upload(any());
    }

    @Test
    @DisplayName("上传失败：不记账（下轮重试）")
    void tick_uploadFails_notLedgered() throws IOException {
        oldFile("会失败的.docx", "内容乙");
        when(ledger.existsById(anyString())).thenReturn(false);
        when(uploadClient.upload(any(Path.class))).thenThrow(new IllegalStateException("507"));

        watcher().tick();

        verify(ledger, never()).save(any());
    }

    @Test
    @DisplayName("sha256：同内容跨文件名一致、异内容不同")
    void sha256_contentAddressed() throws IOException {
        Path a = oldFile("甲.docx", "一样的内容");
        Path b = oldFile("乙.docx", "一样的内容");
        Path c = oldFile("丙.docx", "不一样的内容");

        assertThat(AutoIngestWatcher.sha256(a)).isEqualTo(AutoIngestWatcher.sha256(b));
        assertThat(AutoIngestWatcher.sha256(a)).isNotEqualTo(AutoIngestWatcher.sha256(c));
    }
}
