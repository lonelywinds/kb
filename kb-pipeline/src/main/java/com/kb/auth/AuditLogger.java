package com.kb.auth;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 功能日志入口（设计见 docs/权限与审计设计.md §7）。
 * DENIED 聚合：同 (ip, action) 60 秒窗口只落一条——被扫时防审计表爆量。
 * 同步方法做聚合判定（原子性在调用线程），落库走 AuditWriter 异步。
 */
@Service
@RequiredArgsConstructor
public class AuditLogger {

    public static final String A_LOGIN = "LOGIN";
    public static final String A_LOGIN_FAILED = "LOGIN_FAILED";
    public static final String A_LOGOUT = "LOGOUT";
    public static final String A_DENIED = "DENIED";
    public static final String A_UPLOAD = "UPLOAD";
    public static final String A_DELETE = "DELETE";

    public static final String R_SUCCESS = "SUCCESS";
    public static final String R_DENIED = "DENIED";
    public static final String R_ERROR = "ERROR";

    private static final long DENIED_WINDOW_SECONDS = 60;

    private final AuditWriter writer;
    private final Map<String, Instant> deniedLast = new ConcurrentHashMap<>();

    /** 业务动作审计（成功路径显式调用）。 */
    public void log(Actor actor, String action, String resourceType, String resourceId,
                    String result, String detail, HttpServletRequest request) {
        writer.write(actor, action, resourceType, resourceId, result, detail,
                clientIp(request), request.getHeader("User-Agent"));
    }

    /** 401/403 拒绝审计（带聚合窗口）。 */
    public void denied(Actor actor, HttpServletRequest request) {
        String ip = clientIp(request);
        String key = ip + "|DENIED";
        Instant now = Instant.now();
        Instant last = deniedLast.put(key, now);
        if (last != null && now.minusSeconds(DENIED_WINDOW_SECONDS).isBefore(last)) {
            return; // 窗口内吞掉
        }
        writer.write(actor, A_DENIED, null, null, R_DENIED, null, ip, request.getHeader("User-Agent"));
    }

    /** 客户端 IP：X-Forwarded-For 首跳（反代场景）优先，否则 remoteAddr。 */
    public static String clientIp(HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            return (comma > 0 ? xff.substring(0, comma) : xff).trim();
        }
        return request.getRemoteAddr();
    }
}
