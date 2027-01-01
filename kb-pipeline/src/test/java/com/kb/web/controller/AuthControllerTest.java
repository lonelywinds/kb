package com.kb.web.controller;

import com.kb.auth.Actor;
import com.kb.auth.AuditLogger;
import com.kb.auth.OrgTreeService;
import com.kb.auth.SessionService;
import com.kb.repo.KbUser;
import com.kb.repo.KbUserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AuthController 单测（全依赖 mock）：登录成功（Set-Cookie/审计/失败计数清零）/
 * 错密码（统一话术防枚举）/5 次锁定（落库）/停用拒登/logout 清 cookie + 幂等。
 */
class AuthControllerTest {

    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder();
    private static final String RAW = "right-password";

    private final KbUserRepository users = mock(KbUserRepository.class);
    private final SessionService sessions = mock(SessionService.class);
    private final OrgTreeService trees = mock(OrgTreeService.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private AuthController controller;

    @BeforeEach
    void setUp() {
        controller = new AuthController(users, sessions, trees, audit, false);
        when(sessions.create(any(), any())).thenReturn("0123456789abcdef0123456789abcdef");
        when(trees.ancOrg(1L)).thenReturn(List.of(1L));
    }

    private KbUser activeUser() {
        KbUser u = new KbUser();
        u.setId(7L);
        u.setUsername("zhang");
        u.setPasswordHash(ENCODER.encode(RAW));
        u.setDisplayName("张三");
        u.setRole("MEMBER");
        u.setStatus("ACTIVE");
        u.setOrgId(1L);
        return u;
    }

    private static MockHttpServletRequest http() {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr("203.0.113.9");
        return r;
    }

    @Test
    @DisplayName("登录成功：200 + HttpOnly cookie + 成功审计 + 失败计数清零落库")
    void login_success() {
        KbUser u = activeUser();
        u.setFailedAttempts(2);
        when(users.findByUsername("zhang")).thenReturn(Optional.of(u));
        ResponseEntity<?> res = controller.login(new AuthController.LoginReq("zhang", RAW), http());
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        String cookie = res.getHeaders().getFirst("Set-Cookie");
        assertThat(cookie).contains("KB_SESSION=0123456789abcdef").contains("HttpOnly").contains("SameSite=Lax");
        assertThat(u.getFailedAttempts()).isZero();
        verify(users).save(u);
        verify(audit).log(any(Actor.class), eq(AuditLogger.A_LOGIN), eq("SESSION"), any(),
                eq(AuditLogger.R_SUCCESS), any(), any());
    }

    @Test
    @DisplayName("错密码：401 统一话术（防用户名枚举）+ 计数 +1 + LOGIN_FAILED 审计")
    void login_wrongPassword_unifiedMessage() {
        KbUser u = activeUser();
        when(users.findByUsername("zhang")).thenReturn(Optional.of(u));
        ResponseEntity<?> res = controller.login(new AuthController.LoginReq("zhang", "wrong"), http());
        assertThat(res.getStatusCode().value()).isEqualTo(401);
        assertThat(((Map<?, ?>) res.getBody()).get("error")).isEqualTo("用户名或密码错误");
        assertThat(u.getFailedAttempts()).isEqualTo(1);
        verify(audit).log(any(), eq(AuditLogger.A_LOGIN_FAILED), eq("USER"), eq("zhang"),
                eq(AuditLogger.R_DENIED), contains("bad-password"), any());
    }

    @Test
    @DisplayName("连错 5 次锁定：lockedUntil 落库；锁定期内正确密码也拒")
    void login_locksAfter5Fails() {
        KbUser u = activeUser();
        u.setFailedAttempts(4);
        when(users.findByUsername("zhang")).thenReturn(Optional.of(u));
        // 第 5 错：触发锁定
        controller.login(new AuthController.LoginReq("zhang", "wrong"), http());
        assertThat(u.getLockedUntil()).isAfter(LocalDateTime.now());
        // 锁定期内：密码对了也 401，且不再校验密码（不消耗计数）
        ResponseEntity<?> res = controller.login(new AuthController.LoginReq("zhang", RAW), http());
        assertThat(res.getStatusCode().value()).isEqualTo(401);
        assertThat(((Map<?, ?>) res.getBody()).get("error")).asString().contains("10 分钟");
        verify(audit).log(any(), eq(AuditLogger.A_LOGIN_FAILED), any(), any(), any(), contains("locked"), any());
    }

    @Test
    @DisplayName("用户不存在：401 同样话术（不泄露有无此号）+ 审计 reason=no-such-user")
    void login_noSuchUser_sameMessage() {
        when(users.findByUsername("ghost")).thenReturn(Optional.empty());
        ResponseEntity<?> res = controller.login(new AuthController.LoginReq("ghost", "x"), http());
        assertThat(res.getStatusCode().value()).isEqualTo(401);
        assertThat(((Map<?, ?>) res.getBody()).get("error")).isEqualTo("用户名或密码错误");
        verify(audit).log(any(), eq(AuditLogger.A_LOGIN_FAILED), eq("USER"), eq("ghost"),
                eq(AuditLogger.R_DENIED), contains("no-such-user"), any());
    }

    @Test
    @DisplayName("停用账号：密码正确也拒登（reason=disabled）")
    void login_disabled_rejected() {
        KbUser u = activeUser();
        u.setStatus("DISABLED");
        when(users.findByUsername("zhang")).thenReturn(Optional.of(u));
        ResponseEntity<?> res = controller.login(new AuthController.LoginReq("zhang", RAW), http());
        assertThat(res.getStatusCode().value()).isEqualTo(401);
        verify(audit).log(any(), eq(AuditLogger.A_LOGIN_FAILED), any(), any(), any(), contains("disabled"), any());
    }

    @Test
    @DisplayName("空用户名/密码：400，不碰用户表")
    void login_blank_400() {
        ResponseEntity<?> res = controller.login(new AuthController.LoginReq("", ""), http());
        assertThat(res.getStatusCode().value()).isEqualTo(400);
        verify(users, never()).findByUsername(any());
    }

    @Test
    @DisplayName("cookie Secure 开关：kb.cookie-secure=true 时 cookie 带 Secure（HTTPS 上线配套）")
    void login_secureCookie() {
        when(users.findByUsername("zhang")).thenReturn(Optional.of(activeUser()));
        AuthController https = new AuthController(users, sessions, trees, audit, true);
        ResponseEntity<?> res = https.login(new AuthController.LoginReq("zhang", RAW), http());
        assertThat(res.getHeaders().getFirst("Set-Cookie")).contains("Secure");
    }

    @Test
    @DisplayName("logout：注销 session + Max-Age=0 清 cookie + 审计；无 cookie 也幂等 200")
    void logout_idempotent() {
        MockHttpServletRequest r = http();
        r.setAttribute(Actor.ATTR, Actor.anonymous());
        ResponseEntity<?> res = controller.logout("sid-x", r);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("Set-Cookie")).contains("Max-Age=0");
        verify(sessions).revoke("sid-x");
        ResponseEntity<?> noCookie = controller.logout(null, r);
        assertThat(noCookie.getStatusCode().value()).isEqualTo(200);
    }
}
