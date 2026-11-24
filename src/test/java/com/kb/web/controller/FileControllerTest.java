package com.kb.web.controller;

import com.kb.web.service.MinioStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * FileController 单测：MockMvc standalone 模式，service 全 mock，不起 Spring 容器。
 * 钉行为：上传计数、缺参 400、空文件跳过、storage 异常转 500、列表序列化。
 */
class FileControllerTest {

    private MinioStorageService storage;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        storage = mock(MinioStorageService.class);
        mvc = MockMvcBuilders.standaloneSetup(new FileController(storage)).build();
    }

    private MockMultipartFile part(String filename, byte[] content) {
        return new MockMultipartFile("files", filename, MediaType.APPLICATION_OCTET_STREAM_VALUE, content);
    }

    @Test
    @DisplayName("POST 多文件上传：200 + uploaded 计数，逐个交给 storage")
    void upload_multipleFiles_returnsCount() throws Exception {
        when(storage.upload(anyString(), anyLong(), any())).thenReturn("2026-11-24/abcd1234/a.docx");

        mvc.perform(multipart("/api/files")
                        .file(part("a.docx", "AAA".getBytes()))
                        .file(part("b.pdf", "BBB".getBytes())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uploaded").value(2));

        verify(storage, times(2)).upload(anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("POST 缺 files 参数：400，不触碰 storage")
    void upload_missingParam_returns400() throws Exception {
        mvc.perform(multipart("/api/files"))
                .andExpect(status().isBadRequest());

        verify(storage, never()).upload(anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("POST 含空文件：空文件跳过，uploaded=0")
    void upload_emptyFile_skipped() throws Exception {
        mvc.perform(multipart("/api/files")
                        .file(part("empty.txt", new byte[0])))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uploaded").value(0));

        verify(storage, never()).upload(anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("storage 抛 IllegalStateException：500 + error 信息")
    void upload_storageFails_returns500() throws Exception {
        when(storage.upload(anyString(), anyLong(), any()))
                .thenThrow(new IllegalStateException("上传失败: boom"));

        mvc.perform(multipart("/api/files")
                        .file(part("a.docx", "AAA".getBytes())))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("上传失败: boom"));
    }

    @Test
    @DisplayName("GET /api/files：FileItem 数组按 record 字段序列化")
    void list_returnsFileItems() throws Exception {
        when(storage.list()).thenReturn(List.of(
                new MinioStorageService.FileItem("2026-11-24/abcd1234/a.docx", "a.docx",
                        10L, "2026-11-24T10:00", "http://signed/a")));

        mvc.perform(get("/api/files"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].object").value("2026-11-24/abcd1234/a.docx"))
                .andExpect(jsonPath("$[0].name").value("a.docx"))
                .andExpect(jsonPath("$[0].size").value(10))
                .andExpect(jsonPath("$[0].lastModified").value("2026-11-24T10:00"))
                .andExpect(jsonPath("$[0].url").value("http://signed/a"));
    }
}
