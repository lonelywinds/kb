package com.kb.auth;

import com.kb.repo.KbAuditLog;
import com.kb.repo.KbAuditLogRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * 审计落库执行器：专用单线程 + 有界队列（AuditAsyncConfig），绝不阻塞主请求。
 * 队列满即丢（RejectedExecutionHandler 里 warn）——审计可用性让位于业务可用性。
 * 自成一类是 @Async 代理语义要求：同类内自调用不走代理。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuditWriter {

    private final KbAuditLogRepository repo;

    @Async("auditExecutor")
    public void write(Actor actor, String action, String resourceType, String resourceId,
                      String result, String detail, String ip, String userAgent) {
        try {
            KbAuditLog row = new KbAuditLog();
            row.setAt(LocalDateTime.now());
            row.setActorType(actor.type());
            row.setActorId(actor.id());
            row.setUsername(actor.username());
            row.setAction(action);
            row.setResourceType(resourceType);
            row.setResourceId(resourceId);
            row.setResult(result);
            row.setDetail(detail);
            row.setIp(ip);
            row.setUserAgent(userAgent != null && userAgent.length() > 256
                    ? userAgent.substring(0, 256) : userAgent);
            repo.save(row);
        } catch (Exception e) {
            // 异步线程里异常无调用方可抛，必须自吞自记
            log.error("审计落库失败 action={} actor={}", action, actor.id(), e);
        }
    }
}
