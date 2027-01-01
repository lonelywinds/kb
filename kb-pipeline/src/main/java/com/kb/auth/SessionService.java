package com.kb.auth;

import com.kb.repo.KbUser;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存 session（P1 单机量级；换 Redis 无接口变更）。
 *
 * sessionId = 128bit SecureRandom hex，仅经 HttpOnly cookie（KB_SESSION）传递；
 * 12h 滑动过期（get 时惰性续期 + 过期即删）；重启全丢（重新登录，可接受）。
 * 祖先链（ancOrg/ancDept）登录时算好挂在 session 上——热路径不打树缓存，
 * 树变更时全 session 失效重算（P3 管理面接 invalidateAll）。
 */
@Service
public class SessionService {

    public static final String COOKIE = "KB_SESSION";

    /** 登录态（不可变；续期=拷贝替换）。 */
    public record Session(Long userId, String username, String role, Long orgId, Long deptId,
                          List<Long> ancOrg, List<Long> ancDept, Instant expiresAt) {

        Session renewed(Instant newExpiry) {
            return new Session(userId, username, role, orgId, deptId, ancOrg, ancDept, newExpiry);
        }
    }

    private final Map<String, Session> store = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final Duration ttl;

    public SessionService() {
        this(Duration.ofHours(12));
    }

    SessionService(Duration ttl) { // 测试可注入短 TTL
        this.ttl = ttl;
    }

    /** 登录成功建档，返回 sessionId（调用方负责 Set-Cookie）。 */
    public String create(KbUser user, OrgTreeService trees) {
        byte[] raw = new byte[16];
        random.nextBytes(raw);
        String id = HexFormat.of().formatHex(raw);
        List<Long> ancDept = user.getDeptId() != null ? trees.ancDept(user.getDeptId()) : List.of();
        store.put(id, new Session(user.getId(), user.getUsername(), user.getRole(),
                user.getOrgId(), user.getDeptId(), trees.ancOrg(user.getOrgId()), ancDept,
                Instant.now().plus(ttl)));
        return id;
    }

    /** 取登录态（过期即删返空；命中则滑动续期）。 */
    public Optional<Session> get(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return Optional.empty();
        Session s = store.get(sessionId);
        if (s == null) return Optional.empty();
        Instant now = Instant.now();
        if (!s.expiresAt().isAfter(now)) {
            store.remove(sessionId);
            return Optional.empty();
        }
        Session renewed = s.renewed(now.plus(ttl));
        store.replace(sessionId, s, renewed);
        return Optional.of(renewed);
    }

    /** 注销（幂等）。 */
    public boolean revoke(String sessionId) {
        return sessionId != null && store.remove(sessionId) != null;
    }

    /** 树变更后祖先链全部作废（P3 管理面调用；当前全员重登，量级小）。 */
    public void invalidateAll() {
        store.clear();
    }
}
