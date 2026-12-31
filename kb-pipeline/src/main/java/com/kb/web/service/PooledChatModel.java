package com.kb.web.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 生成位免费池·L0 故障切换包装（2026-12-31，优先免费——池内只放免费模型）。
 *
 * 形态：主模型（自动装配的 spring.ai.openai，硅基流动 GLM-4-9B 免费档）+ 按序备胎
 * （kb.llm-pool.generation-fallbacks 注册，跨供应商免费档如智谱 4.7-flash）。
 * call(Prompt) 主模型抛 RuntimeException（429/5xx/超时等）即按序切备胎；全灭抛主模型
 * 原异常（错误语义以主模型为准）。只包 call 非流式路径——RagService/QueryRewriter
 * 均走 ChatClient.call()，stream 用默认实现（不支持即报错，不静默）。
 *
 * 边界（L0 有意不做）：无健康探测主动切换、无自动恢复回切之外的粘性、无按延迟择优。
 * 备胎质量低于主模型（智谱 4.7-flash 白天 429 频发且常开思考）——它是"免费兜底"，
 * 不是平行主力；failover 发生即池子已在降级态，靠 /api/llm-pool 与周探活暴露。
 */
public class PooledChatModel implements ChatModel {

    private static final Logger log = LoggerFactory.getLogger(PooledChatModel.class);
    static final String PRIMARY_ALIAS = "primary";

    /** 一个备胎位：别名 + 就绪的模型实例。 */
    public record Fallback(String alias, ChatModel model) {
    }

    /** 池成员运行状态（/api/llm-pool 暴露）。 */
    public record MemberStatus(String alias, boolean primary, boolean available, String lastError,
                               Instant lastErrorAt, AtomicLong calls, AtomicLong failures) {
    }

    private final ChatModel primary;
    private final List<Fallback> fallbacks;
    private final Map<String, MemberStatus> status = new ConcurrentHashMap<>();

    public PooledChatModel(ChatModel primary, List<Fallback> fallbacks) {
        this.primary = primary;
        this.fallbacks = List.copyOf(fallbacks);
        status.put(PRIMARY_ALIAS, new MemberStatus(PRIMARY_ALIAS, true, true, null, null,
                new AtomicLong(), new AtomicLong()));
        for (Fallback fb : this.fallbacks) {
            status.put(fb.alias(), new MemberStatus(fb.alias(), false, true, null, null,
                    new AtomicLong(), new AtomicLong()));
        }
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        try {
            ChatResponse r = primary.call(prompt);
            mark(PRIMARY_ALIAS, true, null);
            return r;
        } catch (RuntimeException primaryEx) {
            mark(PRIMARY_ALIAS, false, primaryEx);
            for (Fallback fb : fallbacks) {
                try {
                    ChatResponse r = fb.model().call(prompt);
                    mark(fb.alias(), true, null);
                    log.warn("LLM 池故障切换: primary 失败({}) -> {} 接管",
                            primaryEx.getMessage(), fb.alias());
                    return r;
                } catch (RuntimeException ex) {
                    mark(fb.alias(), false, ex);
                }
            }
            throw primaryEx;
        }
    }

    @Override
    public ChatOptions getDefaultOptions() {
        return primary.getDefaultOptions();
    }

    private void mark(String alias, boolean ok, Exception e) {
        MemberStatus s = status.get(alias);
        if (s == null) {
            return;
        }
        s.calls().incrementAndGet();
        if (ok) {
            status.replace(alias, new MemberStatus(alias, s.primary(), true, null, null,
                    s.calls(), s.failures()));
        } else {
            s.failures().incrementAndGet();
            status.replace(alias, new MemberStatus(alias, s.primary(), false,
                    String.valueOf(e.getMessage()), Instant.now(), s.calls(), s.failures()));
        }
    }

    /** /api/llm-pool 状态快照：主模型 + 备胎的可用性/最近错误/调用计数。 */
    public List<Map<String, Object>> snapshot() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (MemberStatus s : status.values()) {
            out.add(Map.of(
                    "alias", s.alias(),
                    "primary", s.primary(),
                    "available", s.available(),
                    "lastError", s.lastError() == null ? "" : s.lastError(),
                    "lastErrorAt", s.lastErrorAt() == null ? "" : s.lastErrorAt().toString(),
                    "calls", s.calls().get(),
                    "failures", s.failures().get()));
        }
        return out;
    }

    /** 测试辅助：构造带正文的 ChatResponse（1.1.8 的 Generation 取 AssistantMessage）。 */
    static ChatResponse response(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
}
