package com.kb.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * EmbeddingSchemaGuard 单测：钉死口径护栏的两个行为——tag 匹配放行、不匹配拒绝启动。
 * 防线代码化配套 selftest（教训升级纪律：混嵌类事故不靠文档纪律挡）。
 */
class EmbeddingSchemaGuardTest {

    @Test
    @DisplayName("口径匹配：collection 名含 embedding tag → 正常构造")
    void collectionMatchesTag_passes() {
        assertThatCode(() -> new EmbeddingSchemaGuard("kb_chunks_bgem3_sf_v1", "bgem3_sf"))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("口径不匹配：collection 是旧口径、tag 已换新 → 启动即拒（fail-fast）")
    void collectionMissesTag_failsFast() {
        assertThatThrownBy(() -> new EmbeddingSchemaGuard("kb_chunks_springai", "bgem3_sf"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("向量口径不匹配")
                .hasMessageContaining("全量重嵌");
    }
}
