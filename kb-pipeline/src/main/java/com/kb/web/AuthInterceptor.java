package com.kb.web;

import com.kb.auth.Actor;
import com.kb.auth.AuditLogger;
import com.kb.auth.SessionService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * API 门禁与权限分级（P0 钥匙 + P1 session 融合，设计见 docs/权限与审计设计.md §4）。
 *
 * 判定顺序：① session（人，登录 cookie KB_SESSION）→ ② 钥匙（机器）→ ③ 401。
 *   session 命中即放行（P1 阶段用户写权不分级——文档可见范围 P2 上线后按 canManage 收口，
 *   当前全程审计兜底「谁干的」可查）；
 *   RW 钥匙 = 跨树全库读写（运维/脚本通道）；RO 钥匙 = 跨树全库只读（写操作 403）。
 *
 * 钥匙语义：401 = 没带/带错凭证（你是谁没答上）；403 = 钥匙对但级别不够（答上了但不行）。
 * 凭证三通道：Authorization: Bearer x / X-Auth-Token: x / cookie kb_auth=x。
 * 比较用 MessageDigest.isEqual 常量时间防时序猜解。
 * 双钥匙全空 = 钥匙门禁关闭（本地开发态，session 通道仍可识别身份）。
 * 静态资源放行——页面本身无秘密，API 才是额度与数据的闸口。
 * 拒绝（401/403）走 AuditLogger 带 60s 聚合窗口落审计（防扫爆表）。
 */
public class AuthInterceptor implements org.springframework.web.servlet.HandlerInterceptor {

    enum Level { NONE, READ_ONLY, READ_WRITE }

    private final byte[] rwToken;
    private final byte[] roToken;
    private final SessionService sessions;
    private final AuditLogger audit;

    public AuthInterceptor(String rwToken, String roToken, SessionService sessions, AuditLogger audit) {
        this.rwToken = (rwToken == null ? "" : rwToken).getBytes(StandardCharsets.UTF_8);
        this.roToken = (roToken == null ? "" : roToken).getBytes(StandardCharsets.UTF_8);
        this.sessions = sessions;
        this.audit = audit;
    }

    /** 钥匙门禁是否启用（至少配了一把钥匙）。 */
    public boolean enabled() {
        return rwToken.length > 0 || roToken.length > 0;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        if (!request.getRequestURI().startsWith("/api/")) {
            return true; // 静态资源放行
        }
        // ① session 通道（人）：命中即放行（/api/auth/login 已在注册处排除）
        String sid = cookie(request.getCookies(), SessionService.COOKIE);
        var session = sessions.get(sid);
        if (session.isPresent()) {
            SessionService.Session s = session.get();
            request.setAttribute(Actor.ATTR, new Actor(Actor.TYPE_USER, String.valueOf(s.userId()),
                    s.username(), s.role(), s.orgId(), s.deptId()));
            return true;
        }
        // ② 钥匙通道（机器）
        if (enabled()) {
            Level level = levelOf(bearer(request.getHeader("Authorization")));
            if (level == Level.NONE) {
                level = levelOf(request.getHeader("X-Auth-Token"));
            }
            if (level == Level.NONE) {
                level = levelOf(cookie(request.getCookies(), "kb_auth"));
            }
            if (level == Level.READ_WRITE) {
                request.setAttribute(Actor.ATTR, Actor.rwKey());
                return true;
            }
            if (level == Level.READ_ONLY) {
                if (isReadMethod(request.getMethod())) {
                    request.setAttribute(Actor.ATTR, Actor.roKey());
                    return true;
                }
                audit.denied(Actor.roKey(), request);
                return deny(response, HttpServletResponse.SC_FORBIDDEN, "forbidden: read-only key");
            }
            audit.denied(Actor.anonymous(), request);
            return deny(response, HttpServletResponse.SC_UNAUTHORIZED, "unauthorized");
        }
        return true; // 钥匙门禁关闭（本地态；session 通道已在上面试过）
    }

    /** GET/HEAD/OPTIONS 视为读（OPTIONS 是浏览器 CORS 预检，必须放行）。 */
    private static boolean isReadMethod(String method) {
        return "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method) || "OPTIONS".equalsIgnoreCase(method);
    }

    private Level levelOf(String presented) {
        if (presented == null || presented.isEmpty()) {
            return Level.NONE;
        }
        byte[] p = presented.getBytes(StandardCharsets.UTF_8);
        if (rwToken.length > 0 && MessageDigest.isEqual(rwToken, p)) {
            return Level.READ_WRITE;
        }
        if (roToken.length > 0 && MessageDigest.isEqual(roToken, p)) {
            return Level.READ_ONLY;
        }
        return Level.NONE;
    }

    private boolean deny(HttpServletResponse response, int status, String error) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"error\":\"" + error + "\"}");
        return false;
    }

    /** "Bearer abc" → "abc"；非 Bearer 前缀返回 null（不用 Authorization 其他 scheme）。 */
    private static String bearer(String header) {
        if (header == null) return null;
        String p = "Bearer ";
        return header.regionMatches(true, 0, p, 0, p.length()) ? header.substring(p.length()).trim() : null;
    }

    private static String cookie(Cookie[] cookies, String name) {
        if (cookies == null) return null;
        for (Cookie c : cookies) {
            if (name.equals(c.getName())) return c.getValue();
        }
        return null;
    }
}
