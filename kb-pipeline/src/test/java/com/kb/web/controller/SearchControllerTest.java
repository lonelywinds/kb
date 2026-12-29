package com.kb.web.controller;

import com.kb.web.service.RagService;
import com.kb.web.service.SearchHit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SearchController 单测：MockMvc standalone，RagService 全 mock，不起 Spring 容器。
 * 钉行为：q 缺失/空白 400、search/ask 正常序列化、topK 透传。
 */
class SearchControllerTest {

    private RagService ragService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        ragService = mock(RagService.class);
        mvc = MockMvcBuilders.standaloneSetup(new SearchController(ragService)).build();
    }

    @Test
    @DisplayName("GET /api/search：命中块按字段序列化")
    void search_returnsHits() throws Exception {
        when(ragService.search("怎么部署", null)).thenReturn(List.of(
                SearchHit.of("c00001_ab", "2026-11-25/ab/f.docx", "第一节",
                        "部署拓扑说明", 0.87)));

        mvc.perform(get("/api/search").param("q", "怎么部署"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].chunkId").value("c00001_ab"))
                .andExpect(jsonPath("$[0].fileId").value("2026-11-25/ab/f.docx"))
                .andExpect(jsonPath("$[0].sectionPath").value("第一节"))
                .andExpect(jsonPath("$[0].content").value("部署拓扑说明"))
                .andExpect(jsonPath("$[0].score").value(0.87));

        verify(ragService).search(eq("怎么部署"), isNull()); // topK 缺省透传 null
    }

    @Test
    @DisplayName("GET /api/search 缺 q：400 不触碰 service")
    void search_missingQ_returns400() throws Exception {
        mvc.perform(get("/api/search").param("q", "  "))
                .andExpect(status().isBadRequest());
        org.mockito.Mockito.verifyNoInteractions(ragService);
    }

    @Test
    @DisplayName("GET /api/ask：question/answer/sources 序列化，topK 透传")
    void ask_returnsAnswerWithSources() throws Exception {
        SearchHit src = SearchHit.of("c00002_cd", "f/1.docx", "第二节", "表格内容", 0.9);
        when(ragService.ask("表格里有什么", 3))
                .thenReturn(new RagService.Answer("表格里有什么", "表格里有测试数据", List.of(src), false));

        mvc.perform(get("/api/ask").param("q", "表格里有什么").param("topK", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.question").value("表格里有什么"))
                .andExpect(jsonPath("$.answer").value("表格里有测试数据"))
                .andExpect(jsonPath("$.sources[0].chunkId").value("c00002_cd"));

        verify(ragService).ask("表格里有什么", 3);
    }

    @Test
    @DisplayName("GET /api/ask 缺 q：400")
    void ask_missingQ_returns400() throws Exception {
        mvc.perform(get("/api/ask"))
                .andExpect(status().isBadRequest());
        org.mockito.Mockito.verifyNoInteractions(ragService);
    }
}
