package com.kb.pipeline;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 图片理解：单图 → VL 模型（ollama qwen2.5vl）→ 中文描述文本。
 *
 * 冒烟实测（2026-11-25，qwen2.5vl:7b）：单图 15~20s，描述质量高（图类型/文字内容/要点）。
 * prompt 要求"读字+说图"一步到位（VL 吃掉 OCR 的生产趋势），输出直接可进 [图: ...] 拼装。
 * 模型名可配（kb.pipeline.image-describe.model），options 显式带 model——不受全局 chat 配置漂移影响。
 * 异常透传不吞：调用方（ImageDescribeConsumer）按失败率熔断决定跳过还是整批重试。
 */
@Slf4j
@Service
public class VlService {

    /** 描述提示词：图类型 + 文字内容 + 关键要点，限长防跑飞。 */
    static final String PROMPT =
            "用中文描述这张图片：图片类型（流程图/表格/截图/照片等）、图中文字内容、"
                    + "关键数据或要点。简洁准确，200字以内，不要开场白。";

    private final ChatModel chatModel;
    private final String model;

    public VlService(@Qualifier("vlChatModel") ChatModel chatModel,
                     @Value("${kb.pipeline.image-describe.model:qwen2.5vl:7b}") String model) {
        this.chatModel = chatModel;
        this.model = model;
    }

    /** 单图描述；空响应返回 null（调用方按无描述降级）。推理异常透传。 */
    public String describe(byte[] image, String mimeType) {
        Media media = Media.builder()
                .mimeType(org.springframework.util.MimeTypeUtils.parseMimeType(mimeType))
                .data(new ByteArrayResource(image))
                .build();
        UserMessage message = UserMessage.builder()
                .text(PROMPT)
                .media(List.of(media))
                .build();
        ChatResponse resp = chatModel.call(new Prompt(message, OllamaChatOptions.builder()
                .model(model)
                .temperature(0.2)
                .numPredict(300)
                .build()));
        String out = resp.getResult() == null || resp.getResult().getOutput() == null
                ? null : resp.getResult().getOutput().getText();
        return out == null || out.isBlank() ? null : out.strip();
    }
}
