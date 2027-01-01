package com.kb.auth;

import com.kb.repo.KbUser;

/**
 * 请求身份（认证结论）：session 用户 / RW 钥匙 / RO 钥匙 / 匿名。
 * 拦截器认证后塞进 request attribute（ATTR），controller/审计统一从这里取。
 * 不可变 record；role 仅 USER 有真实值，钥匙为固定语义（RW=跨树全库读写，RO=跨树全库只读）。
 */
public record Actor(String type, String id, String username, String role, Long orgId, Long deptId) {

    /** request attribute key（拦截器写入，业务侧读取）。 */
    public static final String ATTR = "kb.actor";

    public static final String TYPE_USER = "USER";
    public static final String TYPE_RW_KEY = "RW_KEY";
    public static final String TYPE_RO_KEY = "RO_KEY";
    public static final String TYPE_ANONYMOUS = "ANONYMOUS";

    /** 已认证用户（登录 session 通道）。 */
    public static Actor of(KbUser u) {
        return new Actor(TYPE_USER, String.valueOf(u.getId()), u.getUsername(), u.getRole(),
                u.getOrgId(), u.getDeptId());
    }

    /** RW 钥匙：跨树全库读写（比任何 ORG_ADMIN 权限都大的运维身份）。 */
    public static Actor rwKey() {
        return new Actor(TYPE_RW_KEY, "rw-key", null, "SUPER", null, null);
    }

    /** RO 钥匙：跨树全库只读。 */
    public static Actor roKey() {
        return new Actor(TYPE_RO_KEY, "ro-key", null, "READ_ONLY", null, null);
    }

    /** 未通过认证（401 前的审计记录用）。 */
    public static Actor anonymous() {
        return new Actor(TYPE_ANONYMOUS, null, null, null, null, null);
    }
}
