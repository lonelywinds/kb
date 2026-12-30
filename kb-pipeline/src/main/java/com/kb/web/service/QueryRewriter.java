package com.kb.web.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * 查询改写（检索链 recall 层补强，2026-12-30）：把口语化问题改写成关键词化检索查询，
 * 只在 first-pass 检索弱时触发（两阶段检索的第二阶段入口）。
 *
 * 为什么需要（2026-12-29 基线定位，tools/retrieval-baseline-20261229.json）：
 * guard 层白话 meta 题向量召回不进候选——白话问法与文档术语化表述在 bge-m3 双塔空间
 * 距离远，gold 不进 top20，精排无米下锅（关 sidecar RRF-only 重放已归因 recall 层问题）。
 *
 * 带库内主题反馈（活体首版教训，2026-12-30）：闭门改写只产出通用词（"图片抽取后处理
 * 流程"），拉不动召回——gold 块（"图片抽取→MinIO 转存→VL 描述"）用的术语改写器猜不
 * 到；探针实测把库内术语塞进查询即 rank=1 命中。因此改写提示携带 first-pass 候选的
 * sectionPath 主题列表作词汇反馈，改写器据此对术语；问题与所有主题无关（库外问题）
 * 时输出 NONE → 返回 empty 短路 second-pass，absent 拒答回到秒级。
 *
 * 边界（与 HybridRanker 同哲学，增益环故障不阻断主链）：
 * - 只救 recall：改写查询仅用于第二路召回，候选组间 RRF 融合后精排仍用原问题打分
 *   ——门判（拒答门）与 LLM 生成的口径都以原问题为准；
 * - 触发判据只认 rr（精排降级=rr 未知 → 不触发：sidecar 故障态先修侧车）；
 * - 改写失败（LLM 异常/空响应/NONE）→ Optional.empty()，上层跳过 second-pass。
 */
@Slf4j
@Component
public class QueryRewriter {

    private static final String NONE_MARK = "NONE";

    /**
     * 改写指令：以库内主题列表为术语反馈把口语问题改写成贴近库内表述的检索查询。
     * 主题列表仅供参考（first-pass 近邻的章节路径），不要求问题必属其一——无关即 NONE。
     */
    private static final String REWRITE_PROMPT = """
            你是知识库检索的查询改写器。用户问题在知识库中首次检索得分很低，多半是问法太口语化、与文档用词对不上。

            知识库中与该问题相近的内容主题（章节路径，仅供参考）：
            %s

            请把问题改写为更适合向量检索的查询：
            1. 把口语说法换成上述主题中相关的正式术语（例如问题问"图片抽取后要经过哪些处理"，而主题里有 MinIO/图片转存相关章节，就改写为"图片抽取 MinIO 转存 处理流程"）；
            2. 问题问"这个文档/该文档讲什么"时，改写为上述相关主题的名称加"概述"（例如"E2E验证文档 概述 主要内容"）；
            3. 原样保留问题中的专有名词、编号、型号；
            4. 如果问题与上述所有主题都无关（知识库可能没有相关内容），只输出：NONE；
            5. 只输出一行：改写后的查询，或 NONE，不要任何解释、前缀或引号。""";

    /** 主题反馈条数上限（first-pass 候选章节路径去重后取前 N）。 */
    private static final int MAX_TOPICS = 10;

    /** 单条主题截断长度（章节路径可很长，prompt 省着用）。 */
    private static final int TOPIC_CHARS = 60;

    /** 改写输出上限（字符）：防御性截断，改写查询本该很短。 */
    private static final int MAX_REWRITE_CHARS = 200;

    private final boolean enabled;
    private final double triggerScore;
    private final ChatClient chatClient;

    public QueryRewriter(ChatClient.Builder chatClientBuilder,
                         @Value("${kb.search.rewrite.enabled:true}") boolean enabled,
                         @Value("${kb.search.rewrite.trigger-score:0.15}") double triggerScore) {
        this.enabled = enabled;
        this.triggerScore = triggerScore;
        // 128 token 封顶防跑飞（延迟保险丝：在线端点最坏输出时长有界）。用通用 ChatOptions
        // 而非厂商实现类型——切厂商/切回本地只动 yml 与 LlmRoutingConfig，此处零改动；
        // 次级防线是 clean() 的 200 字符硬截断
        this.chatClient = chatClientBuilder
                .defaultOptions(ChatOptions.builder()
                        .maxTokens(128)
                        .build())
                .build();
    }

    /**
     * 是否触发改写（两阶段触发判据）：first-pass 检索弱 = 空检索，或 top1 精排分
     * 低于 trigger-score（与拒答门 rerank-threshold 同值默认，独立配置——门语义与
     * 改写触发的调参节奏可能不同）。精排降级（rr 未知）不触发。
     */
    public boolean shouldRewrite(HybridRanker.Ranked ranked) {
        if (!enabled) {
            return false;
        }
        if (ranked.hits().isEmpty()) {
            return true; // 空检索：白话题可能被 similarity-threshold 整个滤光，改写是唯一救法
        }
        return ranked.top1RerankScore().isPresent()
                && ranked.top1RerankScore().get() < triggerScore;
    }

    /**
     * 改写问题（带库内主题反馈）。NONE / 失败（异常/空输出）返回 empty，不抛——
     * 上层跳过 second-pass。
     *
     * @param question       原问题
     * @param firstCandidates first-pass 召回候选（弱，但章节路径是库内主题词汇表）
     */
    public Optional<String> rewrite(String question, List<SearchHit> firstCandidates) {
        String topics = topicFeedback(firstCandidates);
        String prompt = REWRITE_PROMPT.formatted(topics.isEmpty() ? "（无）" : topics);
        try {
            String out = chatClient.prompt()
                    .system(prompt)
                    .user(question)
                    .call()
                    .content();
            String cleaned = clean(out);
            if (cleaned.isEmpty()) {
                log.warn("查询改写空输出: q={}", question);
                return Optional.empty();
            }
            if (cleaned.equalsIgnoreCase(NONE_MARK)) {
                log.info("查询改写判定库内无关（NONE）: q={} 主题={}", question, topics);
                return Optional.empty();
            }
            log.info("查询改写: {} -> {}", question, cleaned);
            return Optional.of(cleaned);
        } catch (Exception e) { // LLM 调用任何故障都降级为"不改写"，不阻断检索主链
            log.warn("查询改写失败（跳过 second-pass）: q={} err={}", question, e.getMessage());
            return Optional.empty();
        }
    }

    /** 主题反馈：候选章节路径去重保序（候选已按相关度降序，靠前的是近邻主题），截 N 条。 */
    private static String topicFeedback(List<SearchHit> candidates) {
        return candidates.stream()
                .map(SearchHit::sectionPath)
                .filter(p -> p != null && !p.isBlank())
                .distinct()
                .map(p -> p.length() > TOPIC_CHARS ? p.substring(0, TOPIC_CHARS) : p)
                .limit(MAX_TOPICS)
                .reduce((a, b) -> a + "\n- " + b)
                .map(s -> "- " + s)
                .orElse("");
    }

    /** 清洗 LLM 输出：trim、去包裹引号、去常见前缀、多行只取首行、截断。 */
    private static String clean(String out) {
        if (out == null) {
            return "";
        }
        String s = out.strip();
        if (s.length() > 2 && ((s.startsWith("\"") && s.endsWith("\""))
                || (s.startsWith("“") && s.endsWith("”")))) {
            s = s.substring(1, s.length() - 1).strip();
        }
        for (String prefix : new String[]{"改写后：", "改写后:", "查询：", "查询:"}) {
            if (s.startsWith(prefix)) {
                s = s.substring(prefix.length()).strip();
            }
        }
        int nl = s.indexOf('\n');
        if (nl >= 0) {
            s = s.substring(0, nl).strip();
        }
        return s.length() > MAX_REWRITE_CHARS ? s.substring(0, MAX_REWRITE_CHARS) : s;
    }
}
