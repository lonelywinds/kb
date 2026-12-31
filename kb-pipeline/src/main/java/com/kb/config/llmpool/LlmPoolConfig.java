package com.kb.config.llmpool;

import com.kb.web.service.PooledChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * 生成位免费池装配：主模型（自动装配 OpenAiChatModel）+ yml 注册的免费备胎 → PooledChatModel。
 *
 * 备胎按 OpenAI 兼容端点手建（智谱 v4 兼容 /chat/completions，2026-12-31 实测）；
 * env 查找抽成参数以便单测（生产 System::getenv）。
 */
@Configuration
public class LlmPoolConfig {

    private static final Logger log = LoggerFactory.getLogger(LlmPoolConfig.class);
    static final double DEFAULT_TEMPERATURE = 0.1;

    @Bean
    public PooledChatModel pooledChatModel(OpenAiChatModel primary, LlmPoolProperties props) {
        List<PooledChatModel.Fallback> fallbacks =
                buildFallbacks(props.generationFallbacks(), System::getenv);
        log.info("LLM 免费池就绪: primary=spring.ai.openai 主模型, fallbacks={}",
                fallbacks.stream().map(PooledChatModel.Fallback::alias).toList());
        return new PooledChatModel(primary, fallbacks);
    }

    /** 注册表 → 就绪备胎列表；api-key-env 未设的条目跳过（WARN，不阻断）。 */
    static List<PooledChatModel.Fallback> buildFallbacks(
            List<LlmPoolProperties.PoolEntry> entries, Function<String, String> envLookup) {
        List<PooledChatModel.Fallback> out = new ArrayList<>();
        if (entries == null) {
            return out;
        }
        for (LlmPoolProperties.PoolEntry e : entries) {
            String key = envLookup.apply(e.apiKeyEnv());
            if (key == null || key.isBlank()) {
                log.warn("LLM 池备胎跳过（{} 未设置）: alias={} model={}",
                        e.apiKeyEnv(), e.alias(), e.model());
                continue;
            }
            out.add(new PooledChatModel.Fallback(e.alias(), buildModel(e, key)));
        }
        return out;
    }

    static OpenAiChatModel buildModel(LlmPoolProperties.PoolEntry e, String apiKey) {
        OpenAiChatOptions.Builder options = OpenAiChatOptions.builder()
                .model(e.model())
                .temperature(e.temperature() != null ? e.temperature() : DEFAULT_TEMPERATURE);
        if (e.maxTokens() != null) {
            options.maxTokens(e.maxTokens());
        }
        OpenAiApi.Builder api = OpenAiApi.builder()
                .baseUrl(e.baseUrl())
                .apiKey(apiKey);
        if (e.completionsPath() != null && !e.completionsPath().isBlank()) {
            api.completionsPath(e.completionsPath());
        }
        return OpenAiChatModel.builder()
                .openAiApi(api.build())
                .defaultOptions(options.build())
                .build();
    }
}
