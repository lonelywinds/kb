package com.kb.web;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * API 门禁与权限分级（2027-01-01 外网开放配套）。
 *
 * 两把钥匙，env 注入，空 = 该级别不存在：
 *   KB_AUTH_TOKEN   读管理钥匙（RW）：全部 /api/**；
 *   KB_AUTH_RO_TOKEN 只读钥匙（RO）：仅 GET（问答/检索/文档列表）——分享给别人演示用，
 *                   上传/删除等写操作一律 403。
 * 两把都空 = 门禁整体关闭（本地开发态）。
 *
 * 语义：401 = 没带/带错钥匙（你是谁没答上）；403 = 钥匙对但级别不够（答上了但不行）。
 * 凭证三通道：Authorization: Bearer x / X-Auth-Token: x / cookie kb_auth=x
 * （浏览器静态页与 curl/脚本各取所便）。比较用 MessageDigest.isEqual 常量时间防时序猜解。
 * 静态资源放行——页面本身无秘密，API 才是额度与数据的闸口。
 */
public class AuthInterceptor implements org.springframework.web.servlet.HandlerInterceptor {

    enum Level { NONE, READ_ONLY, READ_WRITE }

    private final byte[] rwToken;
    private final byte[] roToken;

    public AuthInterceptor(String rwToken, String roToken) {
        this.rwToken = (rwToken == null ? "" : rwToken).getBytes(StandardCharsets.UTF_8);
        this.roToken = (roToken == null ? "" : roToken).getBytes(StandardCharsets.UTF_8);
    }

    /** 门禁是否启用（至少配了一把钥匙）。 */
    public boolean enabled() {
        return rwToken.length > 0 || roToken.length > 0;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws java.io.IOException {
        if (!enabled() || !request.getRequestURI().startsWith("/api/")) {
            return true;
        }
        Level level = levelOf(bearer(request.getHeader("Authorization")));
        if (level == Level.NONE) {
            level = levelOf(request.getHeader("X-Auth-Token"));
        }
        if (level == Level.NONE) {
            level = levelOf(cookie(request.getCookies(), "kb_auth"));
        }
        if (level == Level.NONE) {
            return deny(response, HttpServletResponse.SC_UNAUTHORIZED, "unauthorized");
        }
        if (level == Level.READ_ONLY && !isReadMethod(request.getMethod())) {
            return deny(response, HttpServletResponse.SC_FORBIDDEN, "forbidden: read-only key");
        }
        return true;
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

    private boolean deny(HttpServletResponse response, int status, String error) throws java.io.IOException {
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
