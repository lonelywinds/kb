package com.kb.pipeline.scheduler;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalTime;
import java.util.List;

/**
 * 入库窗口门控（D1 滞留式）：窗口外 pause 两个摄取消费者，窗口内 resume。
 *
 * 滞留语义：web 上传/检索全天照常（事件照发、kb_document 照登记 pending），
 * 重活（拆分/VL/切块/嵌入）只在窗口内消费——白天上传的文件在 Kafka 里过夜，
 * 次日凌晨自动入库。pause（非 stop）保持消费组在组内，不触发 rebalance。
 *
 * tick 式（每分钟）而非 cron 直发：启动即对齐状态（白天重启 app 自动回到 pause），
 * 且窗口判断逻辑可单测。锁屏不影响 @Scheduled（Java 进程级定时，已验证）；
 * 睡眠会冻结核——凌晨窗口要求电源计划"插电永不睡眠"（本机 powercfg 已确认）。
 */
@Slf4j
@Component
public class IngestWindowScheduler {

    /** 摄取链全部消费者（@KafkaListener id）：上游断水则下游（VL 拉取/完成判定）自然停。 */
    static final List<String> INGEST_CONSUMERS = List.of("docSplitConsumer", "docChunkConsumer");

    private final boolean enabled;
    private final LocalTime start;
    private final LocalTime end;
    private final KafkaListenerEndpointRegistry registry;
    private Boolean windowOpen;   // null=未对齐（首 tick 前）；有状态才能只在变化时操作

    public IngestWindowScheduler(@Value("${kb.pipeline.ingest-window.enabled:false}") boolean enabled,
                                 @Value("${kb.pipeline.ingest-window.start:02:00}") String start,
                                 @Value("${kb.pipeline.ingest-window.end:06:00}") String end,
                                 KafkaListenerEndpointRegistry registry) {
        this.enabled = enabled;
        this.start = LocalTime.parse(start);
        this.end = LocalTime.parse(end);
        this.registry = registry;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 2_000)
    public void tick() {
        tickAt(LocalTime.now());
    }

    /** 状态对齐：窗口开合变化时才操作容器（幂等）。时间参数化供单测固定时钟。 */
    void tickAt(LocalTime now) {
        if (!enabled) {
            return;
        }
        boolean open = inWindow(now);
        if (windowOpen != null && windowOpen == open) {
            return; // 状态未变，幂等跳过
        }
        windowOpen = open;
        INGEST_CONSUMERS.forEach(id -> {
            var container = registry.getListenerContainer(id);
            if (container == null) {
                log.warn("入库窗口：listener container 不存在 id={}", id);
                return;
            }
            if (open) {
                container.resume();
                log.info("入库窗口开启 {}-{}：恢复消费 {}", start, end, id);
            } else {
                container.pause();
                log.info("入库窗口关闭（{}-{} 外）：消费滞留 {}", start, end, id);
            }
        });
    }

    /** 窗口判断（含跨午夜形态，如 22:00-04:00）：start 闭、end 开。 */
    boolean inWindow(LocalTime t) {
        if (!start.isAfter(end)) {
            return !t.isBefore(start) && t.isBefore(end);
        }
        return !t.isBefore(start) || t.isBefore(end);
    }
}
