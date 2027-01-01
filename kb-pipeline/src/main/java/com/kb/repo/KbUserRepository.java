package com.kb.repo;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/** 用户仓储。 */
public interface KbUserRepository extends JpaRepository<KbUser, Long> {

    /** 登录按用户名取（全局唯一，org 内唯一性由唯一索引保证）。 */
    Optional<KbUser> findByUsername(String username);
}
