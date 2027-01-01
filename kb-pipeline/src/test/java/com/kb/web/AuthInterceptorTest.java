package com.kb.web;

import com.kb.auth.Actor;
import com.kb.auth.AuditLogger;
import com.kb.auth.SessionService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AuthInterceptor 单测（P0 钥匙 + P1 session 三通道）：矩阵全覆盖——
 * 关闭态放行 / 静态资源放行 / session 优先于钥匙 / session 用户写操作放行（P1 口径）/
 * session 失效回落钥匙 / 钥匙三通道 / RW 全通 / RO 读通写 403 / 错钥匙 401 / 拒绝进审计。
 */
class AuthInterceptorTest {

    private static final String RW = "rw-secret-123";
    private static final String RO = "ro-secret-456";

    private final SessionService sessions = mock(SessionService.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final AuthInterceptor gate = new AuthInterceptor(RW, RO, sessions, audit);
    private final MockHttpServletResponse resp = new MockHttpServletResponse();

    private MockHttpServletRequest req(String method, String uri) {
        MockHttpServletRequest r = new MockHttpServletRequest(method, uri);
        r.setRequestURI(uri);
        return r;
    }

    @Test
    @DisplayName("门禁关闭（双钥匙全空）：任何请求放行（本地开发态，session 通道仍可试）")
    void disabled_passesAll() throws Exception {
        AuthInterceptor off = new AuthInterceptor("", "", sessions, audit);
        assertThat(off.preHandle(req("DELETE", "/api/files/x"), resp, null)).isTrue();
    }

    @Test
    @DisplayName("静态资源放行：非 /api/ 路径不设防")
    void staticResources_passWithoutToken() throws Exception {
        assertThat(gate.preHandle(req("GET", "/"), resp, null)).isTrue();
        assertThat(gate.preHandle(req("GET", "/index.html"), resp, null)).isTrue();
    }

    @Test
    @DisplayName("session 通道：有效登录态放行（含写操作——P1 用户写权不分级，P2 上 canManage）并写入身份")
    void sessionUser_passesAndSetsActor() throws Exception {
        when(sessions.get("sid-ok")).thenReturn(Optional.of(
                new SessionService.Session(7L, "zhang", "MEMBER", 3L, 5L, List.of(3L, 1L), List.of(5L, 2L), null)));
        MockHttpServletRequest r = req("DELETE", "/api/files/2026/x.docx");
        r.setCookies(new Cookie(SessionService.COOKIE, "sid-ok"));
        assertThat(gate.preHandle(r, resp, null)).isTrue();
        Actor actor = (Actor) r.getAttribute(Actor.ATTR);
        assertThat(actor.type()).isEqualTo(Actor.TYPE_USER);
        assertThat(actor.username()).isEqualTo("zhang");
        assertThat(actor.role()).isEqualTo("MEMBER");
    }

    @Test
    @DisplayName("session 失效回落钥匙通道：过期登录 + RW 钥匙仍全通")
    void expiredSession_fallsBackToKey() throws Exception {
        when(sessions.get("sid-old")).thenReturn(Optional.empty());
        MockHttpServletRequest r = req("POST", "/api/files");
        r.setCookies(new Cookie(SessionService.COOKIE, "sid-old"));
        r.addHeader("X-Auth-Token", RW);
        assertThat(gate.preHandle(r, resp, null)).isTrue();
        assertThat(((Actor) r.getAttribute(Actor.ATTR)).type()).isEqualTo(Actor.TYPE_RW_KEY);
    }

    @Test
    @DisplayName("session 优先于钥匙：两者都在时按用户身份走")
    void sessionTakesPrecedence_overKey() throws Exception {
        when(sessions.get("sid-ok")).thenReturn(Optional.of(
                new SessionService.Session(9L, "li", "ORG_ADMIN", 1L, null, List.of(1L), List.of(), null)));
        MockHttpServletRequest r = req("GET", "/api/documents");
        r.setCookies(new Cookie(SessionService.COOKIE, "sid-ok"));
        r.addHeader("X-Auth-Token", RO);
        assertThat(gate.preHandle(r, resp, null)).isTrue();
        assertThat(((Actor) r.getAttribute(Actor.ATTR)).username()).isEqualTo("li");
    }

    @Test
    @DisplayName("管理钥匙：读写全通")
    void rwKey_allMethods() throws Exception {
        assertThat(gate.preHandle(header(req("GET", "/api/search"), "X-Auth-Token", RW), resp, null)).isTrue();
        assertThat(gate.preHandle(header(req("POST", "/api/files"), "X-Auth-Token", RW), resp, null)).isTrue();
        assertThat(gate.preHandle(header(req("DELETE", "/api/files/x"), "X-Auth-Token", RW), resp, null)).isTrue();
    }

    @Test
    @DisplayName("只读钥匙：GET 通，POST/DELETE/PUT 一律 403 且进审计")
    void roKey_readsYesWrites403() throws Exception {
        assertThat(gate.preHandle(header(req("GET", "/api/search"), "X-Auth-Token", RO), resp, null)).isTrue();
        for (String m : new String[]{"POST", "DELETE", "PUT"}) {
            MockHttpServletResponse r = new MockHttpServletResponse();
            assertThat(gate.preHandle(header(req(m, "/api/files"), "X-Auth-Token", RO), r, null)).isFalse();
            assertThat(r.getStatus()).isEqualTo(403);
        }
        verify(audit, org.mockito.Mockito.times(3)).denied(any(Actor.class), any(MockHttpServletRequest.class));
    }

    @Test
    @DisplayName("凭证三通道等价：Bearer / X-Auth-Token / cookie kb_auth")
    void threeChannels_equivalent() throws Exception {
        assertThat(gate.preHandle(bearer(req("GET", "/api/ask"), RO), resp, null)).isTrue();
        MockHttpServletRequest withCookie = req("GET", "/api/ask");
        withCookie.setCookies(new Cookie("kb_auth", RO));
        assertThat(gate.preHandle(withCookie, resp, null)).isTrue();
        // Bearer 大小写前缀不敏感（直接塞 header，别经 bearer() 辅助——它会再拼一层前缀）
        assertThat(gate.preHandle(header(req("GET", "/api/ask"), "Authorization", "bearer " + RW), resp, null)).isTrue();
    }

    @Test
    @DisplayName("错钥匙 401（unauthorized）且进审计；不是 403")
    void wrongToken_401() throws Exception {
        MockHttpServletResponse r = new MockHttpServletResponse();
        assertThat(gate.preHandle(header(req("GET", "/api/search"), "X-Auth-Token", "nope"), r, null)).isFalse();
        assertThat(r.getStatus()).isEqualTo(401);
        assertThat(r.getContentAsString()).contains("unauthorized");
        verify(audit).denied(any(Actor.class), any(MockHttpServletRequest.class));
    }

    @Test
    @DisplayName("无钥匙 401；只配 RW 时 RO 钥匙也 401")
    void noToken_401_and_roKeyInvalidWhenNotConfigured() throws Exception {
        assertThat(gate.preHandle(req("GET", "/api/search"), new MockHttpServletResponse(), null)).isFalse();
        AuthInterceptor rwOnly = new AuthInterceptor(RW, "", sessions, audit);
        MockHttpServletResponse r = new MockHttpServletResponse();
        assertThat(rwOnly.preHandle(header(req("GET", "/api/ask"), "X-Auth-Token", RO), r, null)).isFalse();
        assertThat(r.getStatus()).isEqualTo(401);
    }

    private static MockHttpServletRequest header(MockHttpServletRequest r, String name, String value) {
        r.addHeader(name, value);
        return r;
    }

    private static MockHttpServletRequest bearer(MockHttpServletRequest r, String token) {
        return header(r, "Authorization", "Bearer " + token);
    }
}
