package com.kb.web.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * QueryRewriter 单测：改写调用与清洗 / 失败降级（空输出、异常都不抛）/
 * 两阶段触发判据（enabled 短路、空检索触发、rr 弱触发、rr 强不触发、降级不触发）。
 */
class QueryRewriterTest {

    private ChatClient chatClient;
    private QueryRewriter rewriter;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        chatClient = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.defaultOptions(any())).thenReturn(builder);
        when(builder.build()).thenReturn(chatClient);
        rewriter = new QueryRewriter(builder, true, 0.15);
    }

    private QueryRewriter disabledRewriter() {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.defaultOptions(any())).thenReturn(builder);
        when(builder.build()).thenReturn(chatClient);
        return new QueryRewriter(builder, false, 0.15);
    }

    private void stubLlm(String output) {
        when(chatClient.prompt().system(anyString()).user(anyString()).call().content())
                .thenReturn(output);
    }

    @Test
    @DisplayName("改写成功：LLM 输出原样透传")
    void rewrite_plainOutput_returned() {
        stubLlm("文档 主题 概述 主要内容");
        assertThat(rewriter.rewrite("这个文档讲的是什么", List.of())).contains("文档 主题 概述 主要内容");
    }

    @Test
    @DisplayName("主题反馈：first-pass 候选的章节路径进改写 prompt（库内术语词汇表）")
    void rewrite_topicsFedIntoPrompt() {
        stubLlm("图片抽取 MinIO 转存 处理流程");
        List<SearchHit> candidates = List.of(
                SearchHit.of("c00001_ab", "f", "RAG 专题 > 版面分析", "块", 0.4),
                SearchHit.of("c00002_cd", "f", "RAG 专题 > 版面分析", "块2", 0.3), // 同路径去重
                SearchHit.of("c00003_ef", "f", "MinIO", "块3", 0.2));
        assertThat(rewriter.rewrite("图片抽取后要经过哪些处理", candidates))
                .contains("图片抽取 MinIO 转存 处理流程");
        org.mockito.ArgumentCaptor<String> sys = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(chatClient.prompt(), org.mockito.Mockito.times(2)).system(sys.capture());
        String prompt = sys.getAllValues().get(1); // deep stubs：stubbing 链计入首次
        assertThat(prompt).contains("RAG 专题 > 版面分析").contains("MinIO");
    }

    @Test
    @DisplayName("NONE 短路：LLM 判库内无关 → empty（absent 免 second-pass，秒拒）")
    void rewrite_noneMark_empty() {
        stubLlm("NONE");
        assertThat(rewriter.rewrite("量子纠缠的基本原理", List.of())).isEmpty();
    }

    @Test
    @DisplayName("清洗：去包裹引号/前缀，多行只取首行")
    void rewrite_quotedAndPrefixed_cleaned() {
        stubLlm("“改写后：文档 概述\n这是解释行”");
        assertThat(rewriter.rewrite("q", List.of())).contains("文档 概述");
    }

    @Test
    @DisplayName("清洗：超长输出截断到上限")
    void rewrite_overlong_truncated() {
        stubLlm("词".repeat(500));
        assertThat(rewriter.rewrite("q", List.of()))
                .hasValueSatisfying(s -> assertThat(s).hasSize(200));
    }

    @Test
    @DisplayName("空输出（null/blank）→ empty，不抛")
    void rewrite_blankOutput_empty() {
        stubLlm("   ");
        assertThat(rewriter.rewrite("q", List.of())).isEmpty();
        when(chatClient.prompt().system(anyString()).user(anyString()).call().content())
                .thenReturn(null);
        assertThat(rewriter.rewrite("q", List.of())).isEmpty();
    }

    @Test
    @DisplayName("LLM 异常 → empty 不抛（增益环故障不阻断主链）")
    void rewrite_llmFailure_empty() {
        when(chatClient.prompt().system(anyString()).user(anyString()).call().content())
                .thenThrow(new RuntimeException("ollama down"));
        assertThat(rewriter.rewrite("q", List.of())).isEmpty();
    }

    @Test
    @DisplayName("触发判据：enabled=false 恒不触发")
    void shouldRewrite_disabled_false() {
        assertThat(disabledRewriter().shouldRewrite(
                new HybridRanker.Ranked(List.of(), Optional.empty()))).isFalse();
    }

    @Test
    @DisplayName("触发判据：空检索触发（白话题可能被阈值整个滤光，改写是唯一救法）")
    void shouldRewrite_emptyHits_true() {
        assertThat(rewriter.shouldRewrite(
                new HybridRanker.Ranked(List.of(), Optional.empty()))).isTrue();
    }

    @Test
    @DisplayName("触发判据：top1 精排分弱（<0.15）触发；边界值 0.15 不触发")
    void shouldRewrite_weakRr_true() {
        SearchHit hit = SearchHit.of("c00001_ab", "f", "s", "t", 0.4);
        assertThat(rewriter.shouldRewrite(
                new HybridRanker.Ranked(List.of(hit), Optional.of(0.14)))).isTrue();
        assertThat(rewriter.shouldRewrite(
                new HybridRanker.Ranked(List.of(hit), Optional.of(0.15)))).isFalse();
    }

    @Test
    @DisplayName("触发判据：top1 精排分强不触发；精排降级（rr 未知、hits 非空）不触发")
    void shouldRewrite_strongOrDegraded_false() {
        SearchHit hit = SearchHit.of("c00001_ab", "f", "s", "t", 0.4);
        assertThat(rewriter.shouldRewrite(
                new HybridRanker.Ranked(List.of(hit), Optional.of(0.90)))).isFalse();
        assertThat(rewriter.shouldRewrite(
                new HybridRanker.Ranked(List.of(hit), Optional.empty()))).isFalse();
    }
}
