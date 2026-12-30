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
 * RagService 编排单测：组件全 mock（ChatClient deep stubs）+ 真实 RefusalGate/关闭态
 * QueryRewriter（纯逻辑）。钉行为：编排链调用序与参数 / topK clamp / ask 的 prompt 组装 /
 * sources=实际进 prompt 的块 / 空检索占位路径 / 拒答门·rr 主判（精排弱拒不喂 LLM、降级
 * 单门拒、vec 弱不单独拒）/ 两阶段检索（first-pass 弱改写重检、改写只救 recall、失败降级）。
 */
class RagServiceTest {

    private VectorRetriever retriever;
    private HybridRanker ranker;
    private ContextAssembler assembler;
    private AnswerCacheService cache;
    private ChatClient chatClient;
    private RagService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        retriever = mock(VectorRetriever.class);
        ranker = mock(HybridRanker.class);
        assembler = mock(ContextAssembler.class);
        cache = mock(AnswerCacheService.class);
        chatClient = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        service = new RagService(retriever, ranker, assembler,
                new RefusalGate(true, 0.46, 0.15), cache, disabledRewriter(),
                chatClientBuilder(), 5, 20, 20);
    }

    private ChatClient.Builder chatClientBuilder() {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.defaultOptions(any())).thenReturn(builder);
        when(builder.build()).thenReturn(chatClient);
        return builder;
    }

    /** 关闭态真实 rewriter：shouldRewrite 恒 false，两阶段退化为单阶段（现有行为基线）。 */
    private QueryRewriter disabledRewriter() {
        return new QueryRewriter(chatClientBuilder(), false, 0.15);
    }

    /** mock rewriter 的 service 变体：两阶段路径专用。 */
    private RagService serviceWith(QueryRewriter rewriter) {
        return new RagService(retriever, ranker, assembler,
                new RefusalGate(true, 0.46, 0.15), cache, rewriter,
                chatClientBuilder(), 5, 20, 20);
    }

    @Test
    @DisplayName("search 编排：recall(query, topK) → rerankScored(query, 候选, topK)")
    void search_orchestratesRecallAndRank() {
        List<SearchHit> recalled = List.of(SearchHit.of("c00001_ab", "f", "s", "t", 0.9));
        List<SearchHit> ranked = List.of(SearchHit.of("c00002_cd", "f", "s", "t2", 0.8));
        when(retriever.recall("怎么部署", 5)).thenReturn(recalled);
        when(ranker.rerankScored("怎么部署", recalled, 5))
                .thenReturn(new HybridRanker.Ranked(ranked, java.util.Optional.empty()));

        assertThat(service.search("怎么部署", null)).containsExactlyElementsOf(ranked);
        verify(retriever).recall("怎么部署", 5); // topK null → 默认 5
    }

    @Test
    @DisplayName("topK clamp：null→5、0/负→5、超上限→20、合法值透传")
    void search_clampsTopK() {
        when(retriever.recall(anyString(), anyInt())).thenReturn(List.of());
        when(ranker.rerankScored(anyString(), any(), anyInt()))
                .thenReturn(new HybridRanker.Ranked(List.of(), java.util.Optional.empty()));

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
        when(ranker.rerankScored(eq("q1"), any(), anyInt()))
                .thenReturn(new HybridRanker.Ranked(List.of(), java.util.Optional.of(0.99)));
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
        when(ranker.rerankScored(anyString(), any(), anyInt()))
                .thenReturn(new HybridRanker.Ranked(List.of(), java.util.Optional.empty()));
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
        when(ranker.rerankScored(anyString(), any(), anyInt()))
                .thenReturn(new HybridRanker.Ranked(List.of(), java.util.Optional.empty()));
        when(assembler.assemble(any())).thenReturn(new ContextAssembler.Assembled("", List.of(), 0));
        when(chatClient.prompt().system(anyString()).user(anyString()).call().content())
                .thenReturn("x");

        service.ask("q", null);

        ArgumentCaptor<String> sys = ArgumentCaptor.forClass(String.class);
        verify(chatClient.prompt(), org.mockito.Mockito.times(2)).system(sys.capture());
        assertThat(sys.getAllValues().get(1)).contains("仅依据").contains("不要编造");
    }

    @Test
    @DisplayName("拒答门 rr 弱：向量弱+精排弱 → 不喂 LLM，固定话术+refused=true+sources 空")
    void ask_bothWeak_refusedWithoutLlm() {
        when(retriever.recall(anyString(), anyInt())).thenReturn(List.of());
        when(ranker.rerankScored(anyString(), any(), anyInt())).thenReturn(
                new HybridRanker.Ranked(List.of(SearchHit.of("c1", "f", "s", "库外近邻块", 0.35)),
                        java.util.Optional.of(0.01)));

        RagService.Answer ans = service.ask("量子纠缠的基本原理是什么", null);

        assertThat(ans.refused()).isTrue();
        assertThat(ans.answer()).contains("知识库").contains("没有");
        assertThat(ans.sources()).isEmpty();
        verify(chatClient, never()).prompt(); // 双弱：LLM 一次都不调（省冷启动+生成）
    }

    @Test
    @DisplayName("拒答降级单门：精排不可用（sidecar 挂）+向量弱 → 仍拒")
    void ask_degradedVecWeak_refused() {
        when(retriever.recall(anyString(), anyInt())).thenReturn(List.of());
        when(ranker.rerankScored(anyString(), any(), anyInt())).thenReturn(
                new HybridRanker.Ranked(List.of(SearchHit.of("c1", "f", "s", "块", 0.40)),
                        java.util.Optional.empty()));

        RagService.Answer ans = service.ask("欧洲杯冠军是谁", null);

        assertThat(ans.refused()).isTrue();
        verify(chatClient, never()).prompt();
    }

    @Test
    @DisplayName("rr 主判一票否决：向量强（0.52）但精排极弱（0.0029）→ 拒（量子纠缠漏放实例）")
    void ask_vecStrongRrWeak_refused() {
        when(retriever.recall(anyString(), anyInt())).thenReturn(List.of());
        when(ranker.rerankScored(anyString(), any(), anyInt())).thenReturn(
                new HybridRanker.Ranked(List.of(SearchHit.of("c1", "f", "s", "库外近邻块", 0.52)),
                        java.util.Optional.of(0.0029)));

        RagService.Answer ans = service.ask("量子纠缠的基本原理是什么", null);

        assertThat(ans.refused()).isTrue();
        verify(chatClient, never()).prompt();
    }

    @Test
    @DisplayName("单弱放行：向量弱但精排强 → 照常走 LLM，refused=false")
    void ask_vecWeakRrStrong_passesGate() {
        SearchHit hit = SearchHit.of("c1", "f", "s", "弱向量但强相关的块", 0.35);
        when(retriever.recall(anyString(), anyInt())).thenReturn(List.of());
        when(ranker.rerankScored(anyString(), any(), anyInt()))
                .thenReturn(new HybridRanker.Ranked(List.of(hit), java.util.Optional.of(0.90)));
        when(assembler.assemble(any())).thenReturn(
                new ContextAssembler.Assembled("[来源1] 弱向量但强相关的块", List.of(hit), 0));
        when(chatClient.prompt().system(anyString()).user(anyString()).call().content())
                .thenReturn("正经回答");

        RagService.Answer ans = service.ask("q", null);

        assertThat(ans.refused()).isFalse();
        assertThat(ans.answer()).isEqualTo("正经回答");
        assertThat(ans.sources()).containsExactly(hit);
    }

    @Test
    @DisplayName("缓存命中：直接返回缓存答案，检索链一次都不碰（省 embed/检索/rerank/生成）")
    void ask_cacheHit_returnsWithoutRetrieval() {
        RagService.Answer cached = new RagService.Answer("q", "缓存的回答", List.of(), false);
        when(cache.get("q")).thenReturn(java.util.Optional.of(cached));

        RagService.Answer ans = service.ask("q", null);

        assertThat(ans).isSameAs(cached);
        verify(retriever, never()).recall(anyString(), anyInt());
        verify(chatClient, never()).prompt();
    }

    @Test
    @DisplayName("缓存 miss 走全链路后写缓存：put 的 Answer 与返回一致（拒答路径同理）")
    void ask_missThenAnswer_putCalledWithResult() {
        when(retriever.recall(anyString(), anyInt())).thenReturn(List.of());
        when(ranker.rerankScored(anyString(), any(), anyInt())).thenReturn(
                new HybridRanker.Ranked(List.of(SearchHit.of("c1", "f", "s", "库外近邻块", 0.35)),
                        java.util.Optional.of(0.01)));

        RagService.Answer ans = service.ask("量子纠缠", null);

        assertThat(ans.refused()).isTrue();
        org.mockito.ArgumentCaptor<RagService.Answer> captor =
                org.mockito.ArgumentCaptor.forClass(RagService.Answer.class);
        verify(cache).put(captor.capture());
        assertThat(captor.getValue().refused()).isTrue(); // 拒答也缓存
    }

    @Test
    @DisplayName("显式 topK 绕过缓存：评估/调试口径不查不写（不同 k 答案不同，防互相污染）")
    void ask_explicitTopK_bypassesCache() {
        when(retriever.recall(anyString(), anyInt())).thenReturn(List.of());
        when(ranker.rerankScored(anyString(), any(), anyInt())).thenReturn(
                new HybridRanker.Ranked(List.of(), java.util.Optional.empty()));
        when(assembler.assemble(any())).thenReturn(new ContextAssembler.Assembled("", List.of(), 0));
        when(chatClient.prompt().system(anyString()).user(anyString()).call().content())
                .thenReturn("答");

        service.ask("q", 5);

        verify(cache, never()).get(anyString());
        verify(cache, never()).put(any());
    }

    @Test
    @DisplayName("生成失败兜底（在线端点网络面）：异常 → 固定话术 + 不写缓存（故障不固化 24h）")
    void ask_generationFails_serviceMessageNotCached() {
        when(retriever.recall(anyString(), anyInt())).thenReturn(List.of());
        when(ranker.rerankScored(anyString(), any(), anyInt())).thenReturn(
                new HybridRanker.Ranked(List.of(SearchHit.of("c1", "f", "s", "强块", 0.5)),
                        java.util.Optional.of(0.90)));
        when(assembler.assemble(any())).thenReturn(
                new ContextAssembler.Assembled("[来源1] 强块", List.of(), 0));
        when(chatClient.prompt().system(anyString()).user(anyString()).call().content())
                .thenThrow(new RuntimeException("connect timeout"));

        RagService.Answer ans = service.ask("q", null);

        assertThat(ans.answer()).contains("暂时不可用");
        assertThat(ans.refused()).isFalse();   // 不是"知识库没有"，是服务故障
        assertThat(ans.sources()).isEmpty();
        verify(cache, never()).put(any());     // 故障态不缓存
    }

    // ==================== 两阶段检索（查询改写，2026-12-30） ====================

    @Test
    @DisplayName("两阶段救回：first-pass 精排弱拒 → 改写重召回 → 过门走 LLM（recall×2、精排×2）")
    void ask_firstPassWeak_rewrittenSecondPass_answers() {
        QueryRewriter rewriter = mock(QueryRewriter.class);
        SearchHit junk = SearchHit.of("c00001_ab", "f", "s", "库外近邻块", 0.35);
        SearchHit gold = SearchHit.of("c00002_xy", "f", "s", "文档概述块", 0.5);
        when(retriever.recall("这个文档讲的是什么", 5)).thenReturn(List.of(junk));
        when(retriever.recall("文档 主题 概述", 5)).thenReturn(List.of(gold));
        when(rewriter.shouldRewrite(any())).thenReturn(true);
        when(rewriter.rewrite(eq("这个文档讲的是什么"), any()))
                .thenReturn(java.util.Optional.of("文档 主题 概述"));
        when(ranker.rerankScored(eq("这个文档讲的是什么"), any(), eq(5)))
                .thenReturn(new HybridRanker.Ranked(List.of(junk), java.util.Optional.of(0.01)));
        when(ranker.rerankScoredMulti(eq("这个文档讲的是什么"), any(), eq(5)))
                .thenReturn(new HybridRanker.Ranked(List.of(gold), java.util.Optional.of(0.90)));
        when(assembler.assemble(any())).thenReturn(
                new ContextAssembler.Assembled("[来源1] 文档概述块", List.of(gold), 0));
        when(chatClient.prompt().system(anyString()).user(anyString()).call().content())
                .thenReturn("正经回答");

        RagService.Answer ans = serviceWith(rewriter).ask("这个文档讲的是什么", null);

        assertThat(ans.refused()).isFalse();
        assertThat(ans.answer()).isEqualTo("正经回答");
        assertThat(ans.sources()).containsExactly(gold);
        verify(retriever, org.mockito.Mockito.times(2)).recall(anyString(), anyInt());
        verify(ranker).rerankScored(eq("这个文档讲的是什么"), any(), eq(5)); // first-pass
        verify(ranker).rerankScoredMulti(eq("这个文档讲的是什么"), any(), eq(5)); // second-pass 主查询仍是原问题
    }

    @Test
    @DisplayName("两阶段仍拒：改写重检后精排依旧弱 → refused=true + 缓存拒答 + 不喂 LLM")
    void ask_secondPassStillWeak_refused() {
        QueryRewriter rewriter = mock(QueryRewriter.class);
        SearchHit junk = SearchHit.of("c00001_ab", "f", "s", "块", 0.35);
        when(retriever.recall(anyString(), anyInt())).thenReturn(List.of(junk));
        when(rewriter.shouldRewrite(any())).thenReturn(true);
        when(rewriter.rewrite(anyString(), any())).thenReturn(java.util.Optional.of("改写"));
        when(ranker.rerankScored(anyString(), any(), anyInt()))
                .thenReturn(new HybridRanker.Ranked(List.of(junk), java.util.Optional.of(0.01)));
        when(ranker.rerankScoredMulti(anyString(), any(), anyInt()))
                .thenReturn(new HybridRanker.Ranked(List.of(junk), java.util.Optional.of(0.02)));

        RagService.Answer ans = serviceWith(rewriter).ask("量子纠缠", null);

        assertThat(ans.refused()).isTrue();
        verify(chatClient, never()).prompt();
        verify(cache).put(any()); // 拒答照常缓存
    }

    @Test
    @DisplayName("改写失败/NONE 降级：LLM 挂/空输出 → 跳过 second-pass，first-pass 结果即终判")
    void ask_rewriteFails_firstPassVerdictStands() {
        QueryRewriter rewriter = mock(QueryRewriter.class);
        SearchHit junk = SearchHit.of("c00001_ab", "f", "s", "块", 0.35);
        when(retriever.recall(anyString(), anyInt())).thenReturn(List.of(junk));
        when(rewriter.shouldRewrite(any())).thenReturn(true);
        when(rewriter.rewrite(anyString(), any())).thenReturn(java.util.Optional.empty());
        when(ranker.rerankScored(anyString(), any(), anyInt()))
                .thenReturn(new HybridRanker.Ranked(List.of(junk), java.util.Optional.of(0.01)));

        RagService.Answer ans = serviceWith(rewriter).ask("量子纠缠", null);

        verify(retriever, org.mockito.Mockito.times(1)).recall(anyString(), anyInt()); // 只 first-pass
        verify(ranker, never()).rerankScoredMulti(anyString(), any(), anyInt());
        verify(chatClient, never()).prompt();
        assertThat(ans.refused()).isTrue();
    }

    @Test
    @DisplayName("first-pass 过门不改写：正常题零额外开销（rewrite 一次都不调）")
    void ask_firstPassStrong_noRewrite() {
        QueryRewriter rewriter = mock(QueryRewriter.class);
        SearchHit hit = SearchHit.of("c00001_ab", "f", "s", "强相关块", 0.6);
        when(rewriter.shouldRewrite(any())).thenReturn(false);
        when(retriever.recall(anyString(), anyInt())).thenReturn(List.of(hit));
        when(ranker.rerankScored(anyString(), any(), anyInt()))
                .thenReturn(new HybridRanker.Ranked(List.of(hit), java.util.Optional.of(0.95)));
        when(assembler.assemble(any())).thenReturn(
                new ContextAssembler.Assembled("[来源1] 强相关块", List.of(hit), 0));
        when(chatClient.prompt().system(anyString()).user(anyString()).call().content())
                .thenReturn("答");

        assertThat(serviceWith(rewriter).ask("怎么部署", null).refused()).isFalse();

        verify(rewriter, never()).rewrite(anyString(), any());
        verify(retriever, org.mockito.Mockito.times(1)).recall(anyString(), anyInt());
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("second-pass 候选分组：主组=原查询 first-pass 候选，改写组=改写查询召回")
    void search_secondPass_passesGroupedCandidates() {
        QueryRewriter rewriter = mock(QueryRewriter.class);
        SearchHit a = SearchHit.of("c00001_ab", "f", "s", "first 路块", 0.5);
        SearchHit b = SearchHit.of("c00002_cd", "f", "s", "改写路块", 0.6);
        when(retriever.recall("白话问题", 5)).thenReturn(List.of(a));
        when(retriever.recall("术语查询", 20)).thenReturn(List.of(b)); // 改写路捞底深度（topK 独立）
        when(rewriter.shouldRewrite(any())).thenReturn(true);
        when(rewriter.rewrite(eq("白话问题"), any())).thenReturn(java.util.Optional.of("术语查询"));
        when(ranker.rerankScored(anyString(), any(), anyInt()))
                .thenReturn(new HybridRanker.Ranked(List.of(), java.util.Optional.empty()));
        when(ranker.rerankScoredMulti(anyString(), any(), anyInt()))
                .thenReturn(new HybridRanker.Ranked(List.of(), java.util.Optional.empty()));

        serviceWith(rewriter).search("白话问题", null);

        ArgumentCaptor<java.util.Map<String, List<SearchHit>>> groups =
                ArgumentCaptor.forClass(java.util.Map.class);
        verify(ranker).rerankScoredMulti(eq("白话问题"), groups.capture(), eq(5));
        java.util.Map<String, List<SearchHit>> g = groups.getValue();
        assertThat(g.keySet()).containsExactly("白话问题", "术语查询"); // 组序：原查询组优先
        assertThat(g.get("白话问题")).containsExactly(a);
        assertThat(g.get("术语查询")).containsExactly(b);
    }
}
