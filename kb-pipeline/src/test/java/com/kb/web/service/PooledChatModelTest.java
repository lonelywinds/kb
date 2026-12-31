package com.kb.web.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PooledChatModel L0 故障切换单测：主成功不碰备胎 / 主失败按序切换 / 全灭抛主异常 /
 * 状态标记与恢复。全桩零网络。
 */
class PooledChatModelTest {

    /** 可编程桩：返回固定正文或抛固定异常，计数调用。 */
    static final class Stub implements ChatModel {
        final String text;
        final RuntimeException error;
        int calls;

        Stub(String text) {
            this.text = text;
            this.error = null;
        }

        Stub(RuntimeException error) {
            this.text = null;
            this.error = error;
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            calls++;
            if (error != null) {
                throw error;
            }
            return PooledChatModel.response(text);
        }
    }

    private static String answer(ChatResponse r) {
        return r.getResult().getOutput().getText();
    }

    @Test
    @DisplayName("主模型成功：备胎零调用")
    void primaryOk_fallbackUntouched() {
        Stub primary = new Stub("主答");
        Stub fb = new Stub("备答");
        PooledChatModel pool = new PooledChatModel(primary,
                List.of(new PooledChatModel.Fallback("fb", fb)));

        assertThat(answer(pool.call(new Prompt("q")))).isEqualTo("主答");
        assertThat(fb.calls).isZero();
    }

    @Test
    @DisplayName("主模型抛错：第一备胎接管，快照记主失败")
    void primaryFails_firstFallbackTakesOver() {
        Stub primary = new Stub(new RuntimeException("429 boom"));
        Stub fb1 = new Stub(new RuntimeException("fb1 down"));
        Stub fb2 = new Stub("备2答");
        PooledChatModel pool = new PooledChatModel(primary, List.of(
                new PooledChatModel.Fallback("fb1", fb1),
                new PooledChatModel.Fallback("fb2", fb2)));

        assertThat(answer(pool.call(new Prompt("q")))).isEqualTo("备2答");
        assertThat(primary.calls).isEqualTo(1);
        assertThat(fb1.calls).isEqualTo(1);

        var snap = pool.snapshot();
        var primaryStatus = snap.stream().filter(s -> Boolean.TRUE.equals(s.get("primary"))).findFirst().orElseThrow();
        assertThat(primaryStatus.get("available")).isEqualTo(false);
        assertThat(String.valueOf(primaryStatus.get("lastError"))).contains("429 boom");
        var fb2Status = snap.stream().filter(s -> "fb2".equals(s.get("alias"))).findFirst().orElseThrow();
        assertThat(fb2Status.get("available")).isEqualTo(true);
    }

    @Test
    @DisplayName("全灭：抛主模型原异常（错误语义以主为准）")
    void allFail_throwsPrimaryException() {
        RuntimeException primaryEx = new RuntimeException("primary dead");
        PooledChatModel pool = new PooledChatModel(new Stub(primaryEx), List.of(
                new PooledChatModel.Fallback("fb", new Stub(new RuntimeException("fb dead")))));

        assertThatThrownBy(() -> pool.call(new Prompt("q")))
                .isSameAs(primaryEx);
    }

    @Test
    @DisplayName("恢复：主模型失败后再成功，快照翻回 available")
    void primaryRecovers_statusFlipsBack() {
        SwitchableStub sw = new SwitchableStub();
        PooledChatModel pool = new PooledChatModel(sw, List.of());

        sw.fail = true;
        assertThatThrownBy(() -> pool.call(new Prompt("q"))).isInstanceOf(RuntimeException.class);
        sw.fail = false;
        assertThat(answer(pool.call(new Prompt("q")))).isEqualTo("好");

        var primaryStatus = pool.snapshot().stream()
                .filter(s -> Boolean.TRUE.equals(s.get("primary"))).findFirst().orElseThrow();
        assertThat(primaryStatus.get("available")).isEqualTo(true);
        assertThat(((Number) primaryStatus.get("failures")).longValue()).isEqualTo(1L);
    }

    /** 可切换成败的桩（恢复场景用）。 */
    static final class SwitchableStub implements ChatModel {
        boolean fail;

        @Override
        public ChatResponse call(Prompt prompt) {
            if (fail) {
                throw new RuntimeException("flaky");
            }
            return PooledChatModel.response("好");
        }
    }
}
