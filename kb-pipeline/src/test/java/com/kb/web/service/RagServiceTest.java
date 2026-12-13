package com.kb.web.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RagService 编排单测：四组件全 mock（ChatClient deep stubs）。
 * 钉行为：编排链调用序与参数 / topK clamp / ask 的 prompt 组装 / sources=实际进 prompt 的块 /
 * 空检索占位路径。
 */
class RagServiceTest {

    private VectorRetriever retriever;
    private HybridRanker ranker;
    private ContextAssembler assembler;
    private ChatClient chatClient;
    private RagService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        retriever = mock(VectorRetriever.class);
        ranker = mock(HybridRanker.class);
        assembler = mock(ContextAssembler.class);
        chatClient = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.defaultOptions(any())).thenReturn(builder);
        when(builder.build()).thenReturn(chatClient);
        service = new RagService(retriever, ranker, assembler, builder, 5, 20);
    }

    @Test
    @DisplayName("search 编排：recall(query, topK) → rerank(query, 候选, topK)")
    void search_orchestratesRecallAndRank() {
        List<SearchHit> recalled = List.of(SearchHit.of("c00001_ab", "f", "s", "t", 0.9));
        List<SearchHit> ranked = List.of(SearchHit.of("c00002_cd", "f", "s", "t2", 0.8));
        when(retriever.recall("怎么部署", 5)).thenReturn(recalled);
        when(ranker.rerank("怎么部署", recalled, 5)).thenReturn(ranked);

        assertThat(service.search("怎么部署", null)).isSameAs(ranked);
        verify(retriever).recall("怎么部署", 5); // topK null → 默认 5
    }

    @Test
    @DisplayName("topK clamp：null→5、0/负→5、超上限→20、合法值透传")
    void search_clampsTopK() {
        when(retriever.recall(anyString(), anyInt())).thenReturn(List.of());
        when(ranker.rerank(anyString(), any(), anyInt())).thenReturn(List.of());

        service.search("q", null);
        service.search("q", 0);
        service.search("q", -1);
        service.search("q", 999);
        service.search("q", 3);

        verify(retriever, org.mockito.Mockito.times(3)).recall("q", 5); // null/0/负 三个归默认
        verify(retriever).recall("q", 20);
        verify(retriever).recall("q", 3);
    }

    @Test
    @DisplayName("ask 编排：检索→组装→生成，sources=组装器实际带入的块")
    void ask_usesAssembledContextAndReturnsSources() {
        when(retriever.recall(eq("q1"), anyInt())).thenReturn(List.of());
        when(ranker.rerank(eq("q1"), any(), anyInt())).thenReturn(List.of());
        SearchHit used = SearchHit.of("c00001_ab", "f", "s", "进prompt的块", 0.9);
        when(assembler.assemble(any())).thenReturn(
                new ContextAssembler.Assembled("[来源1] ... 进prompt的块", List.of(used), 0));
        when(chatClient.prompt().system(anyString()).user(anyString()).call().content())
                .thenReturn("生成的回答");

        RagService.Answer ans = service.ask("q1", null);

        assertThat(ans.question()).isEqualTo("q1");
        assertThat(ans.answer()).isEqualTo("生成的回答");
        assertThat(ans.sources()).containsExactly(used); // sources=used，与 prompt 一致

        ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
        // deep stubs：stubbing 链本身计入一次调用，真实调用是第 2 次
        verify(chatClient.prompt().system(anyString()),
                org.mockito.Mockito.times(2)).user(user.capture());
        String actual = user.getAllValues().get(1);
        assertThat(actual).contains("[来源1] ... 进prompt的块");
        assertThat(actual).contains("问题：q1");
    }

    @Test
    @DisplayName("空检索：prompt 用占位说明，LLM 据此如实答无")
    void ask_emptySearch_placeholderPrompt() {
        when(retriever.recall(anyString(), anyInt())).thenReturn(List.of());
        when(ranker.rerank(anyString(), any(), anyInt())).thenReturn(List.of());
        when(assembler.assemble(any())).thenReturn(new ContextAssembler.Assembled("", List.of(), 0));
        when(chatClient.prompt().system(anyString()).user(anyString()).call().content())
                .thenReturn("知识库中没有相关内容");

        RagService.Answer ans = service.ask("存在吗", null);

        assertThat(ans.sources()).isEmpty();
        ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
        verify(chatClient.prompt().system(anyString()),
                org.mockito.Mockito.times(2)).user(user.capture());
        assertThat(user.getAllValues().get(1)).contains("没有检索到任何相关内容");
        assertThat(ans.answer()).isEqualTo("知识库中没有相关内容");
    }

    @Test
    @DisplayName("system 指令钉死：仅依据资料+注明来源+不足答无（防编造）")
    void ask_systemPromptGrounding() {
        when(retriever.recall(anyString(), anyInt())).thenReturn(List.of());
        when(ranker.rerank(anyString(), any(), anyInt())).thenReturn(List.of());
        when(assembler.assemble(any())).thenReturn(new ContextAssembler.Assembled("", List.of(), 0));
        when(chatClient.prompt().system(anyString()).user(anyString()).call().content())
                .thenReturn("x");

        service.ask("q", null);

        ArgumentCaptor<String> sys = ArgumentCaptor.forClass(String.class);
        verify(chatClient.prompt(), org.mockito.Mockito.times(2)).system(sys.capture());
        assertThat(sys.getAllValues().get(1)).contains("仅依据").contains("不要编造");
    }
}
