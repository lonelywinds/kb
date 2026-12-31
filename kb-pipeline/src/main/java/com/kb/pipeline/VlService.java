package com.kb.pipeline;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.util.Assert;

import java.util.List;

/**
 * 图片理解：单图 → VL 模型 → 中文描述文本。
 *
 * 双路由（2026-12-31 在线化对拍后）：provider=ollama（默认，本地 qwen2.5vl:7b）或
 * online（智谱 glm-4.6v-flash 免费档，ECS 无 GPU 迁移用）。模型参数（model/温度/上限）
 * 在 LlmRoutingConfig 的 bean 默认值里各自原生表达，本类不再带 per-call options。
 * prompt 要求"读字+说图"一步到位（VL 吃掉 OCR 的生产趋势），输出直接可进 [图: ...] 拼装。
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

    public VlService(@Qualifier("vlChatModel") ChatModel chatModel,
                     @Value("${kb.pipeline.image-describe.provider:ollama}") String provider,
                     @Nullable @Qualifier("vlOnlineChatModel") ChatModel onlineModel) {
        if ("online".equalsIgnoreCase(provider)) {
            Assert.notNull(onlineModel, "provider=online 但 vlOnlineChatModel 未装配（缺 ZHIPU_API_KEY？）");
            this.chatModel = onlineModel;
            log.info("VL 描述走在线：智谱 glm-4.6v-flash 免费档（provider=online）");
        } else {
            this.chatModel = chatModel;
        }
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
        ChatResponse resp = chatModel.call(new Prompt(message));
        String out = resp.getResult() == null || resp.getResult().getOutput() == null
                ? null : resp.getResult().getOutput().getText();
        return out == null || out.isBlank() ? null : out.strip();
    }
}
