package com.kb.pipeline.scheduler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;

import java.time.LocalTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * IngestWindowScheduler 单测：窗口判断（含跨午夜）与 pause/resume 状态迁移。
 * 钉行为：窗口外 pause、窗口内 resume、状态未变幂等跳过、enabled=false 完全不动容器。
 */
class IngestWindowSchedulerTest {

    private final KafkaListenerEndpointRegistry registry = mock(KafkaListenerEndpointRegistry.class);
    private final MessageListenerContainer container = mock(MessageListenerContainer.class);

    private IngestWindowScheduler scheduler(boolean enabled, String start, String end) {
        when(registry.getListenerContainer(anyString())).thenReturn(container);
        return new IngestWindowScheduler(enabled, start, end, registry);
    }

    @Test
    @DisplayName("窗口判断：02:00-06:00 常规窗口，边界 start 闭 end 开")
    void inWindow_standardWindow() {
        IngestWindowScheduler s = scheduler(true, "02:00", "06:00");

        assertThat(s.inWindow(LocalTime.of(1, 59))).isFalse();
        assertThat(s.inWindow(LocalTime.of(2, 0))).isTrue();
        assertThat(s.inWindow(LocalTime.of(3, 30))).isTrue();
        assertThat(s.inWindow(LocalTime.of(5, 59))).isTrue();
        assertThat(s.inWindow(LocalTime.of(6, 0))).isFalse();
        assertThat(s.inWindow(LocalTime.of(23, 0))).isFalse();
    }

    @Test
    @DisplayName("窗口判断：22:00-04:00 跨午夜形态")
    void inWindow_overnightWindow() {
        IngestWindowScheduler s = scheduler(true, "22:00", "04:00");

        assertThat(s.inWindow(LocalTime.of(23, 0))).isTrue();
        assertThat(s.inWindow(LocalTime.of(2, 0))).isTrue();
        assertThat(s.inWindow(LocalTime.of(12, 0))).isFalse();
        assertThat(s.inWindow(LocalTime.of(21, 59))).isFalse();
    }

    @Test
    @DisplayName("状态迁移：连续 tickAt 窗口外 → 两个容器 pause 恰好一次（幂等）")
    void tickAt_outsideWindow_pausesOnce() {
        IngestWindowScheduler s = scheduler(true, "02:00", "06:00");

        s.tickAt(LocalTime.of(12, 0));  // 首次对齐：pause
        s.tickAt(LocalTime.of(12, 1));  // 状态未变：跳过

        verify(container, times(2)).pause();       // 两个消费者各一次
        verify(container, never()).resume();
    }

    @Test
    @DisplayName("状态迁移：窗口开→关→开，resume/pause 各在其变沿")
    void tickAt_windowEdge_transitions() {
        IngestWindowScheduler s = scheduler(true, "02:00", "06:00");

        s.tickAt(LocalTime.of(3, 0));   // 开：resume
        s.tickAt(LocalTime.of(3, 1));   // 未变：跳过
        s.tickAt(LocalTime.of(7, 0));   // 关：pause
        s.tickAt(LocalTime.of(1, 0));   // 未变：跳过
        s.tickAt(LocalTime.of(2, 30));  // 开：resume

        verify(container, times(4)).resume();      // 两个消费者 × 2 次开沿
        verify(container, times(2)).pause();       // 两个消费者 × 1 次关沿
    }

    @Test
    @DisplayName("enabled=false：tickAt 不触碰容器（全天消费）")
    void tickAt_disabled_neverTouchesContainers() {
        IngestWindowScheduler s = scheduler(false, "02:00", "06:00");

        s.tickAt(LocalTime.NOON);

        verify(registry, never()).getListenerContainer(anyString());
    }
}
