package com.kb.pipeline;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * VlService 单测：ChatModel 全 mock，钉行为——描述提取、空响应防炸、异常透传、
 * provider 路由（ollama 默认 / online 切换 / online 缺 bean fail-fast）。
 */
class VlServiceTest {

    private ChatModel chatModel;

    private VlService service() {
        return new VlService(chatModel, "ollama", null);
    }

    private void stubbing(ChatModel target, String text) {
        Generation gen = mock(Generation.class);
        when(gen.getOutput()).thenReturn(new AssistantMessage(text));
        ChatResponse resp = mock(ChatResponse.class);
        when(resp.getResult()).thenReturn(gen);
        when(target.call(any(Prompt.class))).thenReturn(resp);
    }

    private void stubbing(String text) {
        chatModel = mock(ChatModel.class);
        stubbing(chatModel, text);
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

    @Test
    @DisplayName("provider=online：走在线 bean，不带 per-call options（默认值在 bean 上）")
    void providerOnline_usesOnlineModel() {
        ChatModel local = mock(ChatModel.class);
        ChatModel online = mock(ChatModel.class);
        stubbing(online, "在线描述");

        VlService svc = new VlService(local, "online", online);
        String out = svc.describe(new byte[0], "image/png");

        assertThat(out).isEqualTo("在线描述");
        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(online).call(captor.capture());
        assertThat(captor.getValue().getOptions()).isNull(); // 参数在 bean 默认值，非 per-call
        verify(local, org.mockito.Mockito.never()).call(any(Prompt.class));
    }

    @Test
    @DisplayName("provider=online 但在线 bean 未装配：启动即 fail-fast")
    void providerOnline_missingBean_failsFast() {
        ChatModel local = mock(ChatModel.class);

        assertThatThrownBy(() -> new VlService(local, "online", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("vlOnlineChatModel");
    }
}
