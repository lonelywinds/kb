package com.kb.pipeline;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * VlService 单测：ChatModel 全 mock，钉行为——描述提取、空响应防炸、异常透传。
 */
class VlServiceTest {

    private ChatModel chatModel;

    private VlService service() {
        return new VlService(chatModel, "qwen2.5vl:7b");
    }

    private void stubbing(String text) {
        chatModel = mock(ChatModel.class);
        Generation gen = mock(Generation.class);
        when(gen.getOutput()).thenReturn(new AssistantMessage(text));
        ChatResponse resp = mock(ChatResponse.class);
        when(resp.getResult()).thenReturn(gen);
        when(chatModel.call(any(Prompt.class))).thenReturn(resp);
    }

    @Test
    @DisplayName("描述提取：响应文本 strip 后返回")
    void describe_returnsStrippedText() {
        stubbing("  这是一张流程图，含 5 个步骤。 \n");

        String out = service().describe("图".getBytes(StandardCharsets.UTF_8), "image/png");

        assertThat(out).isEqualTo("这是一张流程图，含 5 个步骤。");
    }

    @Test
    @DisplayName("空响应（null/空白）→ 返回 null，调用方按无描述处理")
    void describe_blankResponse_returnsNull() {
        stubbing("   ");

        assertThat(service().describe(new byte[0], "image/png")).isNull();
    }

    @Test
    @DisplayName("ChatModel 异常透传（交给阶段A的失败率熔断判定）")
    void describe_modelFailurePropagates() {
        chatModel = mock(ChatModel.class);
        when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("ollama 不可达"));

        assertThatThrownBy(() -> service().describe(new byte[0], "image/png"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("ollama 不可达");
    }
}
