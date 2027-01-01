package com.kb.auth;

import com.kb.repo.KbUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SessionService 单测：建档含祖先链 / 滑动续期 / 过期即删 / 注销幂等 / 全员失效。
 * TTL 缩短到毫秒级验证过期路径（不睡真实 12h）。
 */
class SessionServiceTest {

    private final OrgTreeService trees = mock(OrgTreeService.class);
    private final SessionService sessions = new SessionService(Duration.ofMillis(150));

    private KbUser user() {
        KbUser u = new KbUser();
        u.setId(7L);
        u.setUsername("zhang");
        u.setRole("MEMBER");
        u.setOrgId(3L);
        u.setDeptId(5L);
        return u;
    }

    @Test
    @DisplayName("登录建档：sessionId 32 hex；祖先链随 session 携带（检索域热路径不打树缓存）")
    void create_carriesAncestorChains() {
        when(trees.ancOrg(3L)).thenReturn(java.util.List.of(3L, 1L));
        when(trees.ancDept(5L)).thenReturn(java.util.List.of(5L, 2L));
        String sid = sessions.create(user(), trees);
        assertThat(sid).hasSize(32).matches("[0-9a-f]+");
        Optional<SessionService.Session> s = sessions.get(sid);
        assertThat(s).isPresent();
        assertThat(s.get().ancOrg()).containsExactly(3L, 1L);
        assertThat(s.get().ancDept()).containsExactly(5L, 2L);
        assertThat(s.get().role()).isEqualTo("MEMBER");
    }

    @Test
    @DisplayName("无部门用户：ancDept 空集（检索域只剩祖先链 ORG + 本人 PRIVATE）")
    void create_noDept_emptyAncDept() {
        KbUser u = user();
        u.setDeptId(null);
        when(trees.ancOrg(3L)).thenReturn(java.util.List.of(3L));
        String sid = sessions.create(u, trees);
        assertThat(sessions.get(sid).orElseThrow().ancDept()).isEmpty();
    }

    @Test
    @DisplayName("过期即删返空（150ms TTL）")
    void expired_removed() throws InterruptedException {
        String sid = sessions.create(user(), trees);
        Thread.sleep(200);
        assertThat(sessions.get(sid)).isEmpty();
        // 二次 get 也空（惰性删除后不复活）
        assertThat(sessions.get(sid)).isEmpty();
    }

    @Test
    @DisplayName("注销：revoke 后即失效；重复 revoke 幂等返回 false")
    void revoke_idempotent() {
        String sid = sessions.create(user(), trees);
        assertThat(sessions.revoke(sid)).isTrue();
        assertThat(sessions.get(sid)).isEmpty();
        assertThat(sessions.revoke(sid)).isFalse();
        assertThat(sessions.revoke(null)).isFalse();
    }

    @Test
    @DisplayName("全员失效：树变更后祖先链整体作废（拍板 §9 祖先链缓存失效防线）")
    void invalidateAll_dropsEverything() {
        String a = sessions.create(user(), trees);
        String b = sessions.create(user(), trees);
        sessions.invalidateAll();
        assertThat(sessions.get(a)).isEmpty();
        assertThat(sessions.get(b)).isEmpty();
    }

    @Test
    @DisplayName("sessionId 随机性：两次登录不撞号")
    void sessionIds_unique() {
        assertThat(sessions.create(user(), trees))
                .isNotEqualTo(sessions.create(user(), trees));
    }

    @Test
    @DisplayName("get(null)/空串返空（无 cookie 的请求不炸）")
    void get_nullSafe() {
        assertThat(sessions.get(null)).isEmpty();
        assertThat(sessions.get("")).isEmpty();
    }
}
