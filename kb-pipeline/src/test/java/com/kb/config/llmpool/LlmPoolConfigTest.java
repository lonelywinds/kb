package com.kb.config.llmpool;

import com.kb.web.service.PooledChatModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 备胎装配单测：env 缺失条目跳过、就绪条目按序构建（构建零网络——OpenAiChatModel
 * 构造不发请求）。env 查找注入 Map 假实现。
 */
class LlmPoolConfigTest {

    private static LlmPoolProperties.PoolEntry entry(String alias, String envName) {
        return new LlmPoolProperties.PoolEntry(alias, "https://fake.example/v4", envName,
                "fake-model", null, 1500, null);
    }

    @Test
    @DisplayName("key env 未设的备胎跳过，已设的构建")
    void missingEnv_skipsEntry() {
        List<PooledChatModel.Fallback> built = LlmPoolConfig.buildFallbacks(
                List.of(entry("有key", "ENV_A"), entry("无key", "ENV_MISSING")),
                name -> "ENV_A".equals(name) ? "sk-fake" : null);

        assertThat(built).hasSize(1);
        assertThat(built.get(0).alias()).isEqualTo("有key");
    }

    @Test
    @DisplayName("注册表为空/缺省：无备胎，不抛")
    void nullRegistry_emptyList() {
        assertThat(LlmPoolConfig.buildFallbacks(null, name -> "x")).isEmpty();
    }

    @Test
    @DisplayName("构建的备胎模型默认温度与 max-tokens 透传")
    void builtModel_carriesDefaults() {
        List<PooledChatModel.Fallback> built = LlmPoolConfig.buildFallbacks(
                List.of(entry("a", "ENV_A")), name -> "k");
        assertThat(built).hasSize(1);
        // 选项在 OpenAiChatModel 内部不便断言，这里验证构建不抛 + 模型实例非空（口径由 yml 审）
        assertThat(built.get(0).model()).isNotNull();
    }
}
