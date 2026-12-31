package com.kb.config.llmpool;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * 生成位免费池注册表（application.yml 的 kb.llm-pool.* 段）。
 * record 构造绑定：字段名即属性名（kebab-case 自动映射驼峰），同 MinioProperties。
 *
 * generation-fallbacks 只登记备胎——第 0 位恒为自动装配的 spring.ai.openai 主模型
 * （硅基流动 GLM-4-9B 免费档），主模型的模型名/温度等仍在 spring.ai.openai.chat.options
 * 配，池子不重复配。纪律（2026-12-31 用户裁定：优先免费）：只入免费模型；赠送额度
 * 垫付的模型（智谱 5.3-flash 等）不算免费，不入池。
 */
@ConfigurationProperties(prefix = "kb.llm-pool")
public record LlmPoolProperties(List<PoolEntry> generationFallbacks) {

    /**
     * api-key-env 缺失（环境变量没设）的条目启动时跳过并 WARN——备胎缺席不阻断启动
     * （与主模型 fail-fast 语义区分：主模型缺 key 直接起不来）。
     *
     * completions-path：OpenAI 兼容端点的对话路径。Spring AI 默认拼 /v1/chat/completions
     * ——baseUrl 已带版本段的服务（智谱 /api/paas/v4）必须显式给 /chat/completions，
     * 否则实际请求打到 /api/paas/v4/v1/chat/completions 404，备胎形同虚设（2026-12-31 排雷）。
     */
    public record PoolEntry(String alias, String baseUrl, String apiKeyEnv, String model,
                            Double temperature, Integer maxTokens, String completionsPath) {
    }
}
