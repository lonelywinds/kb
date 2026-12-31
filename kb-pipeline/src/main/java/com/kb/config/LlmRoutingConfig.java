package com.kb.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 模型路由（2026-12-30 生成在线化，对应 yml spring.ai.model.*）：
 *
 * - 生成/改写 → 硅基流动 OpenAI 兼容端点（GLM-4-9B 免费档）。本类显式提供
 *   ChatClient.Builder：VL 的本地 OllamaChatModel 与在线 OpenAiChatModel 并存后
 *   ChatModel 不再单候选，自动装配的 builder 退位（ChatClientAutoConfiguration
 *   @ConditionalOnSingleCandidate），不手动提供则 RagService/QueryRewriter 注入失败。
 *
 * - VL 摄取链 → 本地 ollama qwen2.5vl:7b（在线侧无免费通用 VL）。spring.ai.model.chat=openai
 *   已顶掉 OllamaChatAutoConfiguration，此处手动建 bean 专供 VlService（其调用自带
 *   model/options，不受全局配置漂移影响）。
 *
 * - embedding → 本地 ollama bge-m3（spring.ai.model.embedding=ollama）——同库向量
 *   口径约束，3601 块不做全量重嵌。
 */
@Configuration
public class LlmRoutingConfig {

    /** 通用 ChatClient（生成/改写）：绑免费池（主=硅基流动 GLM-4-9B，备胎见 kb.llm-pool）。 */
    @Bean
    public ChatClient.Builder chatClientBuilder(com.kb.web.service.PooledChatModel pooledChatModel) {
        return ChatClient.builder(pooledChatModel);
    }

    /**
     * VL 专用本地 chat model（VlService 每次 call 自带 model/options，无需默认值）。
     * OllamaApi 自建（2026-12-31 embedding 也切 openai 后，ollama 的 chat+embedding 自动配置
     * 全部退位，容器里不再有自动装配的 OllamaApi bean——注入会 NoSuchBeanDefinition）。
     */
    @Bean
    public OllamaChatModel vlChatModel(
            @Value("${spring.ai.ollama.base-url:http://localhost:11434}") String baseUrl) {
        return OllamaChatModel.builder()
                .ollamaApi(OllamaApi.builder().baseUrl(baseUrl).build())
                .build();
    }
}
