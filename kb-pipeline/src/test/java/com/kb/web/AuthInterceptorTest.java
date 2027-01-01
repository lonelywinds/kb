package com.kb.web;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AuthInterceptor 单测（认证 + 读写权限分级）：双钥匙矩阵全覆盖——
 * 关闭态放行 / 静态资源放行 / 三凭证通道 / RW 全通 / RO 读通写 403 / 错钥匙 401 / 空钥匙 401。
 */
class AuthInterceptorTest {

    private static final String RW = "rw-secret-123";
    private static final String RO = "ro-secret-456";

    private final AuthInterceptor gate = new AuthInterceptor(RW, RO);
    private final MockHttpServletResponse resp = new MockHttpServletResponse();

    private MockHttpServletRequest req(String method, String uri) {
        MockHttpServletRequest r = new MockHttpServletRequest(method, uri);
        r.setRequestURI(uri);
        return r;
    }

    @Test
    @DisplayName("门禁关闭（双钥匙全空）：任何请求放行（本地开发态）")
    void disabled_passesAll() throws Exception {
        AuthInterceptor off = new AuthInterceptor("", "");
        assertThat(off.preHandle(req("DELETE", "/api/files/x"), resp, null)).isTrue();
    }

    @Test
    @DisplayName("静态资源放行：非 /api/ 路径不设防")
    void staticResources_passWithoutToken() throws Exception {
        assertThat(gate.preHandle(req("GET", "/"), resp, null)).isTrue();
        assertThat(gate.preHandle(req("GET", "/index.html"), resp, null)).isTrue();
    }

    @Test
    @DisplayName("管理钥匙：读写全通")
    void rwKey_allMethods() throws Exception {
        assertThat(gate.preHandle(header(req("GET", "/api/search"), "X-Auth-Token", RW), resp, null)).isTrue();
        assertThat(gate.preHandle(header(req("POST", "/api/files"), "X-Auth-Token", RW), resp, null)).isTrue();
        assertThat(gate.preHandle(header(req("DELETE", "/api/files/x"), "X-Auth-Token", RW), resp, null)).isTrue();
    }

    @Test
    @DisplayName("只读钥匙：GET 通，POST/DELETE 一律 403")
    void roKey_readsYesWrites403() throws Exception {
        assertThat(gate.preHandle(header(req("GET", "/api/search"), "X-Auth-Token", RO), resp, null)).isTrue();
        for (String m : new String[]{"POST", "DELETE", "PUT"}) {
            MockHttpServletResponse r = new MockHttpServletResponse();
            assertThat(gate.preHandle(header(req(m, "/api/files"), "X-Auth-Token", RO), r, null)).isFalse();
            assertThat(r.getStatus()).isEqualTo(403);
        }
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
    @DisplayName("错钥匙 401（unauthorized），不是 403")
    void wrongToken_401() throws Exception {
        MockHttpServletResponse r = new MockHttpServletResponse();
        assertThat(gate.preHandle(header(req("GET", "/api/search"), "X-Auth-Token", "nope"), r, null)).isFalse();
        assertThat(r.getStatus()).isEqualTo(401);
        assertThat(r.getContentAsString()).contains("unauthorized");
    }

    @Test
    @DisplayName("无钥匙 401；只配 RW 时 RO 钥匙也 401")
    void noToken_401_and_roKeyInvalidWhenNotConfigured() throws Exception {
        assertThat(gate.preHandle(req("GET", "/api/search"), new MockHttpServletResponse(), null)).isFalse();
        AuthInterceptor rwOnly = new AuthInterceptor(RW, "");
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
