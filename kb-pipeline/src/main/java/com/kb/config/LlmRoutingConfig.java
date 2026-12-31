package com.kb.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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
 * - VL 摄取链 → 双路由（2026-12-31 在线化对拍后）：默认本地 ollama qwen2.5vl:7b；
 *   provider=online 切智谱 glm-4.6v-flash 免费档（对拍 12/12：延迟 19.9s vs 本地 77s，
 *   遵守 200 字约束、无幻觉截断；ECS 无 GPU 迁移的必选项）。模型参数（温度/上限）
 *   移到 bean 默认值，VlService 不再带 per-call options——两协议选项类型不同，
 *   放 bean 上各自原生表达。
 *
 * - embedding → 硅基流动 bge-m3（2026-12-31 在线化）。
 */
@Configuration
public class LlmRoutingConfig {

    /** 通用 ChatClient（生成/改写）：绑免费池（主=硅基流动 GLM-4-9B，备胎见 kb.llm-pool）。 */
    @Bean
    public ChatClient.Builder chatClientBuilder(com.kb.web.service.PooledChatModel pooledChatModel) {
        return ChatClient.builder(pooledChatModel);
    }

    /**
     * VL 专用本地 chat model（默认路径）。OllamaApi 自建（2026-12-31 embedding 也切
     * openai 后，ollama 的 chat+embedding 自动配置全部退位，容器里不再有自动装配的
     * OllamaApi bean——注入会 NoSuchBeanDefinition）。
     */
    @Bean
    public OllamaChatModel vlChatModel(
            @Value("${spring.ai.ollama.base-url:http://localhost:11434}") String baseUrl,
            @Value("${kb.pipeline.image-describe.model:qwen2.5vl:7b}") String model) {
        return OllamaChatModel.builder()
                .ollamaApi(OllamaApi.builder().baseUrl(baseUrl).build())
                .defaultOptions(OllamaChatOptions.builder()
                        .model(model).temperature(0.2).numPredict(300).build())
                .build();
    }

    /**
     * VL 在线 chat model（provider=online 时装配，ECS 无 GPU 场景）。
     * completionsPath 显式 /chat/completions——智谱 baseUrl 带版本段，Spring AI 默认
     * 拼 /v1 会 404（与 LlmPoolConfig 同坑，2026-12-31）。
     */
    @Bean
    @ConditionalOnProperty(name = "kb.pipeline.image-describe.provider", havingValue = "online")
    public OpenAiChatModel vlOnlineChatModel(
            @Value("${kb.pipeline.image-describe.online.base-url:https://open.bigmodel.cn/api/paas/v4}") String baseUrl,
            @Value("${kb.pipeline.image-describe.online.model:glm-4.6v-flash}") String model,
            @Value("${kb.pipeline.image-describe.online.max-tokens:800}") int maxTokens,
            @Value("${ZHIPU_API_KEY:}") String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("kb.pipeline.image-describe.provider=online 需要 ZHIPU_API_KEY（智谱免费档 VL）");
        }
        return OpenAiChatModel.builder()
                .openAiApi(OpenAiApi.builder()
                        .baseUrl(baseUrl).apiKey(apiKey)
                        .completionsPath("/chat/completions")
                        .build())
                .defaultOptions(OpenAiChatOptions.builder()
                        .model(model).temperature(0.2).maxTokens(maxTokens).build())
                .build();
    }
}
