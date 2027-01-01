package com.kb.auth;

import com.kb.repo.KbOrg;
import com.kb.repo.KbOrgRepository;
import com.kb.repo.KbUser;
import com.kb.repo.KbUserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 首个 ORG_ADMIN 引导（幂等）：kb_user 空且配了 kb.bootstrap-admin-password 时，
 * 建根组织「默认组织」+ admin 账号（ORG_ADMIN，无部门）。用户表非空即跳过。
 * 密码只走 env（KB_BOOTSTRAP_ADMIN_PASSWORD），不落 git；不配 = 不引导（本地开发态）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdminBootstrap implements ApplicationRunner {

    private final KbUserRepository users;
    private final KbOrgRepository orgs;

    @Value("${kb.bootstrap-admin-password:}")
    private String bootstrapPassword;

    @Override
    public void run(ApplicationArguments args) {
        if (bootstrapPassword == null || bootstrapPassword.isBlank()) {
            return; // 未配置：不引导
        }
        if (users.count() > 0) {
            return; // 已有用户：幂等跳过
        }
        LocalDateTime now = LocalDateTime.now();
        KbOrg org = new KbOrg();
        org.setName("默认组织");
        org.setCreatedAt(now);
        org = orgs.save(org);

        KbUser admin = new KbUser();
        admin.setOrgId(org.getId());
        admin.setUsername("admin");
        admin.setPasswordHash(new BCryptPasswordEncoder().encode(bootstrapPassword));
        admin.setDisplayName("管理员");
        admin.setRole("ORG_ADMIN");
        admin.setStatus("ACTIVE");
        admin.setCreatedAt(now);
        admin.setUpdatedAt(now);
        users.save(admin);
        log.info("引导完成: 根组织 id={} + ORG_ADMIN 账号 admin（改密/建部门走后续管理面）", org.getId());
    }
}
