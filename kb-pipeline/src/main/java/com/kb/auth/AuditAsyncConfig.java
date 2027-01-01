package com.kb.auth;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

/**
 * 审计专用异步执行器：单线程 + 有界队列 1000，满则丢弃并 warn
 * （审计可用性让位于业务可用性——阻塞主请求是更糟的故障）。
 */
@Slf4j
@Configuration
@EnableAsync
public class AuditAsyncConfig {

    @Bean(name = "auditExecutor")
    public Executor auditExecutor() {
        ThreadPoolTaskExecutor ex = new ThreadPoolTaskExecutor();
        ex.setCorePoolSize(1);
        ex.setMaxPoolSize(1);
        ex.setQueueCapacity(1000);
        ex.setThreadNamePrefix("audit-");
        ex.setRejectedExecutionHandler((r, executor) ->
                log.warn("审计队列满（1000），本条丢弃——疑似 DENIED 洪水或 DB 写入阻塞"));
        ex.initialize();
        return ex;
    }
}
