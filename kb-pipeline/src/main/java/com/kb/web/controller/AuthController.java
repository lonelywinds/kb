package com.kb.web.controller;

import com.kb.auth.Actor;
import com.kb.auth.AuditLogger;
import com.kb.auth.OrgTreeService;
import com.kb.auth.SessionService;
import com.kb.repo.KbUser;
import com.kb.repo.KbUserRepository;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.time.Duration;
import java.util.Map;

/**
 * 认证端点（P1）：登录换 session cookie（HttpOnly/ SameSite=Lax），BCrypt 校验，
 * 连错 5 次锁 10 分钟（计数落库，重启不丢锁）。
 * 错误信息统一「用户名或密码错误」——不区分用户不存在/密码错（防用户名枚举）。
 * /api/auth/login 已在拦截器注册处排除；me/logout 走正常认证。
 */
@Slf4j
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final int MAX_FAILS = 5;
    private static final Duration LOCK_DURATION = Duration.ofMinutes(10);

    private final KbUserRepository users;
    private final SessionService sessions;
    private final OrgTreeService trees;
    private final AuditLogger audit;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    /** HTTPS 上线后置 true（KB_COOKIE_SECURE=true）：cookie 追加 Secure 标志，仅经 TLS 传输。 */
    private final boolean cookieSecure;

    public AuthController(KbUserRepository users, SessionService sessions, OrgTreeService trees,
                          AuditLogger audit,
                          @org.springframework.beans.factory.annotation.Value("${kb.cookie-secure:false}") boolean cookieSecure) {
        this.users = users;
        this.sessions = sessions;
        this.trees = trees;
        this.audit = audit;
        this.cookieSecure = cookieSecure;
    }

    public record LoginReq(String username, String password) {}

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody LoginReq req, HttpServletRequest http) {
        if (req == null || isBlank(req.username()) || isBlank(req.password())) {
            return ResponseEntity.badRequest().body(Map.of("error", "用户名和密码必填"));
        }
        KbUser u = users.findByUsername(req.username().trim()).orElse(null);
        if (u == null) {
            audit.log(Actor.anonymous(), AuditLogger.A_LOGIN_FAILED, "USER", req.username(),
                    AuditLogger.R_DENIED, "{\"reason\":\"no-such-user\"}", http);
            return unauthorized("用户名或密码错误");
        }
        if (u.getLockedUntil() != null && u.getLockedUntil().isAfter(LocalDateTime.now())) {
            audit.log(Actor.of(u), AuditLogger.A_LOGIN_FAILED, "USER", u.getUsername(),
                    AuditLogger.R_DENIED, "{\"reason\":\"locked\"}", http);
            return unauthorized("尝试次数过多，请约 10 分钟后再试");
        }
        if (!encoder.matches(req.password(), u.getPasswordHash())) {
            registerFailure(u);
            audit.log(Actor.of(u), AuditLogger.A_LOGIN_FAILED, "USER", u.getUsername(),
                    AuditLogger.R_DENIED, "{\"reason\":\"bad-password\"}", http);
            return unauthorized("用户名或密码错误");
        }
        if (!"ACTIVE".equals(u.getStatus())) {
            audit.log(Actor.of(u), AuditLogger.A_LOGIN_FAILED, "USER", u.getUsername(),
                    AuditLogger.R_DENIED, "{\"reason\":\"disabled\"}", http);
            return unauthorized("账号已停用，请联系管理员");
        }
        if (u.getFailedAttempts() != 0 || u.getLockedUntil() != null) {
            u.setFailedAttempts(0);
            u.setLockedUntil(null);
            u.setUpdatedAt(LocalDateTime.now());
            users.save(u);
        }
        String sid = sessions.create(u, trees);
        audit.log(Actor.of(u), AuditLogger.A_LOGIN, "SESSION", sid.substring(0, 8),
                AuditLogger.R_SUCCESS, null, http);
        log.info("登录成功: {} role={}", u.getUsername(), u.getRole());
        return ResponseEntity.ok()
                .header("Set-Cookie", sessionCookie(sid, -1))
                .body(Map.of("username", u.getUsername(), "displayName", u.getDisplayName(),
                        "role", u.getRole()));
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logout(@CookieValue(name = SessionService.COOKIE, required = false) String sid,
                                    HttpServletRequest http) {
        Actor actor = actorOf(http);
        if (sid != null) {
            sessions.revoke(sid);
        }
        audit.log(actor, AuditLogger.A_LOGOUT, "SESSION", null, AuditLogger.R_SUCCESS, null, http);
        return ResponseEntity.ok()
                .header("Set-Cookie", sessionCookie("", 0)) // Max-Age=0 清 cookie
                .body(Map.of("ok", true));
    }

    /** 当前身份（session 或钥匙；拦截器保证到这里必已认证，钥匙门禁关闭的本地态可能匿名）。 */
    @GetMapping("/me")
    public ResponseEntity<?> me(HttpServletRequest http) {
        Actor actor = actorOf(http);
        if (actor == null || Actor.TYPE_ANONYMOUS.equals(actor.type())) {
            return ResponseEntity.status(401).body(Map.of("error", "unauthorized"));
        }
        return ResponseEntity.ok(Map.of(
                "type", actor.type(),
                "username", actor.username() == null ? "" : actor.username(),
                "role", actor.role() == null ? "" : actor.role()));
    }

    private void registerFailure(KbUser u) {
        int fails = u.getFailedAttempts() + 1;
        u.setFailedAttempts(fails);
        if (fails >= MAX_FAILS) {
            u.setLockedUntil(LocalDateTime.now().plus(LOCK_DURATION));
            log.warn("账号锁定 10 分钟: {}（连错 {} 次）", u.getUsername(), fails);
        }
        u.setUpdatedAt(LocalDateTime.now());
        users.save(u);
    }

    private static Actor actorOf(HttpServletRequest http) {
        Object a = http.getAttribute(Actor.ATTR);
        return a instanceof Actor actor ? actor : Actor.anonymous();
    }

    private String sessionCookie(String value, long maxAgeSeconds) {
        // HttpOnly 防 XSS 取 cookie；SameSite=Lax 防 CSRF 基本面；Secure 仅 TLS 链路传 cookie
        String c = SessionService.COOKIE + "=" + value + "; Path=/; HttpOnly; SameSite=Lax";
        if (cookieSecure) c += "; Secure";
        return maxAgeSeconds >= 0 ? c + "; Max-Age=" + maxAgeSeconds : c;
    }

    private static ResponseEntity<Map<String, String>> unauthorized(String message) {
        return ResponseEntity.status(401).body(Map.of("error", message));
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
