package com.kb.web.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 检索/RAG 编排（下游"查"域入口，摄取管道的知识库价值出口）。
 *
 * search：向量召回 topK×倍数 → RRF 混合重排 → topK 命中（不调 LLM 生成，快）；
 * ask：search → 拒答门（rr 主判：top1 精排分弱即拒，不喂 LLM，见 RefusalGate）→ context 组装
 *      （相邻合并+保险丝+来源标注）→ qwen3.5 生成，sources = 实际进 prompt 的块
 *      （与回答引用严格一致，可独立核对）。
 *
 * 两阶段检索（2026-12-30，见 QueryRewriter）：first-pass 弱（top1 精排分低于
 * rewrite.trigger-score，与拒答门同源判据）→ LLM 改写 → second-pass 召回 → 候选去重
 * 合并 → 精排仍用原问题打分。正常题 first-pass 过门零额外开销；白话 meta 题靠改写路
 * 进候选；库外题付一次改写后仍拒（门语义不变，误报率不涨）。search/ask 共用——
 * 评估口径即产品口径。
 *
 * 生成模型走 spring.ai.openai（硅基流动 GLM-4-9B 在线免费档，2026-12-30 起；改写同源，
 * 见 LlmRoutingConfig）；context 保险丝同入库侧 embed-hard-limit 思路：物理上限防炸，
 * 不做窗口适配。在线端点引入网络故障面：生成失败给固定话术且不缓存（故障不固化 24h）。
 */
@Slf4j
@Service
public class RagService {

    private static final String SYSTEM_PROMPT =
            "你是知识库问答助手。仅依据参考资料回答问题，并注明引用了哪些来源编号；"
                    + "参考资料不足以回答时，如实回答\"知识库中没有相关内容\"，不要编造。";

    /** 拒答固定话术（rr 主判门命中）：不喂 LLM，直接返回（省冷启动+生成，话术与 system 指令同词汇）。 */
    private static final String REFUSAL_ANSWER = "知识库中没有与该问题相关的内容。";

    /** 生成失败固定话术（在线端点网络故障）：不缓存——故障态固化 24h 比短暂不可用更伤。 */
    private static final String GENERATION_ERROR_ANSWER = "回答生成服务暂时不可用，请稍后重试。";

    private final VectorRetriever retriever;
    private final HybridRanker ranker;
    private final ContextAssembler assembler;
    private final RefusalGate refusalGate;
    private final AnswerCacheService cache;
    private final QueryRewriter rewriter;
    private final ChatClient chatClient;
    private final int defaultTopK;
    private final int maxTopK;
    private final int rewriteRecallTopK;

    public RagService(VectorRetriever retriever, HybridRanker ranker, ContextAssembler assembler,
                      RefusalGate refusalGate, AnswerCacheService cache, QueryRewriter rewriter,
                      ChatClient.Builder chatClientBuilder,
                      @Value("${kb.search.top-k:5}") int defaultTopK,
                      @Value("${kb.search.max-top-k:20}") int maxTopK,
                      @Value("${kb.search.rewrite.recall-top-k:20}") int rewriteRecallTopK) {
        this.retriever = retriever;
        this.ranker = ranker;
        this.assembler = assembler;
        this.refusalGate = refusalGate;
        this.cache = cache;
        this.rewriter = rewriter;
        // 在线 GLM-4-9B（OpenAI 兼容端点）非 thinking 模型，无需关闭思考；温度/模型名走 yml。
        this.chatClient = chatClientBuilder.build();
        this.defaultTopK = defaultTopK;
        this.maxTopK = maxTopK;
        this.rewriteRecallTopK = rewriteRecallTopK;
    }

    /** RAG 问答结果：answer 为 LLM 生成（拒答时为固定话术），sources 为实际引用的块（可独立核对）。 */
    public record Answer(String question, String answer, List<SearchHit> sources, boolean refused) {
    }

    /** 纯检索：混合重排后的 topK 命中（按向量相似度降序）。不过拒答门（弱信号照常返回供评估）。 */
    public List<SearchHit> search(String query, Integer topK) {
        int k = clampTopK(topK);
        List<SearchHit> candidates = retriever.recall(query, k);
        HybridRanker.Ranked ranked = rewritePass(query, k, candidates,
                ranker.rerankScored(query, candidates, k));
        List<SearchHit> hits = ranked.hits();
        log.info("检索完成: q={} 候选={} 返回={}", query, hits.size() >= k ? ">=" + k : hits.size(), hits.size());
        return hits;
    }

    /**
     * second-pass（两阶段检索后半段）：first-pass 弱 → LLM 改写（带 first-pass 候选的
     * 章节主题作库内术语反馈；库外问题返回 NONE 即跳过）→ 第二路召回 → 组间排名 RRF
     * 融合（两路 vec 分不可比，不混排）→ 精排仍用原问题打分（改写只救 recall，门判与
     * 生成口径不变）。不触发/改写失败都返回 first-pass 结果（增益环故障不阻断主链）。
     */
    private HybridRanker.Ranked rewritePass(String query, int k,
                                            List<SearchHit> firstCandidates,
                                            HybridRanker.Ranked firstRanked) {
        if (!rewriter.shouldRewrite(firstRanked)) {
            return firstRanked;
        }
        return rewriter.rewrite(query, firstCandidates).map(rq -> {
            Map<String, List<SearchHit>> groups = new LinkedHashMap<>();
            groups.put(query, firstCandidates);
            // 改写路是捞底性质：召回深度独立于运行 topK（ask 默认 topK=5 只捞 20 候选，
            // gold 排位深捞不到——活体教训：评估口径 80 候选能救的题运行点必须也能捞）
            groups.put(rq, retriever.recall(rq, Math.max(k, rewriteRecallTopK)));
            HybridRanker.Ranked second = ranker.rerankScoredMulti(query, groups, k);
            log.info("second-pass 完成: q={} 改写={} 候选={} top1精排分={}→{}", query, rq,
                    firstCandidates.size(),
                    firstRanked.top1RerankScore().map(s -> String.format("%.4f", s)).orElse("降级"),
                    second.top1RerankScore().map(s -> String.format("%.4f", s)).orElse("降级"));
            return second;
        }).orElse(firstRanked);
    }

    /**
     * RAG 问答：缓存查 → 检索（两阶段）→ 拒答门 → 组装 → 生成 → 缓存写。
     * 只有默认 topK（参数 null）走缓存——显式 topK 是评估/调试口径，绕过缓存防污染
     * （不同 k 的答案不同，共享 key 会互相覆盖误命中）。拒答同样缓存（省检索链）。
     */
    public Answer ask(String question, Integer topK) {
        if (topK == null) {
            var cached = cache.get(question);
            if (cached.isPresent()) {
                log.info("问答缓存命中: q={}", question);
                return cached.get();
            }
        }
        int k = clampTopK(topK);
        List<SearchHit> candidates = retriever.recall(question, k);
        HybridRanker.Ranked ranked = rewritePass(question, k, candidates,
                ranker.rerankScored(question, candidates, k));
        List<SearchHit> hits = ranked.hits();
        SearchHit top1 = hits.isEmpty() ? null : hits.get(0);
        log.info("检索完成: q={} 候选={} 返回={} top1精排分={}", question,
                hits.size() >= k ? ">=" + k : hits.size(), hits.size(),
                ranked.top1RerankScore().map(s -> String.format("%.4f", s)).orElse("降级"));

        if (refusalGate.shouldRefuse(top1, ranked.top1RerankScore())) {
            log.info("拒答（rr 主判门）: q={} top1向量={} top1精排={}", question,
                    top1 == null ? "-" : String.format("%.4f", top1.score()),
                    ranked.top1RerankScore().map(s -> String.format("%.4f", s)).orElse("降级"));
            Answer refused = new Answer(question, REFUSAL_ANSWER, List.of(), true);
            if (topK == null) {
                cache.put(refused); // 拒答同样缓存：成本主体是检索链不是 LLM
            }
            return refused;
        }

        ContextAssembler.Assembled assembled = assembler.assemble(hits);
        String userPrompt = assembled.promptContext().isEmpty()
                ? "参考资料：（知识库中没有检索到任何相关内容）\n\n问题：" + question
                : "参考资料：\n" + assembled.promptContext() + "\n问题：" + question;
        String answer;
        try {
            answer = chatClient.prompt()
                    .system(SYSTEM_PROMPT)
                    .user(userPrompt)
                    .call()
                    .content();
        } catch (Exception e) { // 在线端点网络面：给话术不缓存（拒答可缓存，故障不可）
            log.error("RAG 生成失败（在线端点）: q={}", question, e);
            return new Answer(question, GENERATION_ERROR_ANSWER, List.of(), false);
        }
        log.info("RAG 完成: q={} 进prompt块={} 丢弃块={}", question,
                assembled.used().size(), assembled.dropped());
        Answer result = new Answer(question, answer, assembled.used(), false);
        if (topK == null) {
            cache.put(result);
        }
        return result;
    }

    private int clampTopK(Integer topK) {
        if (topK == null || topK < 1) {
            return defaultTopK;
        }
        return Math.min(topK, maxTopK);
    }
}
