package com.kb.web;

import com.kb.auth.AuditLogger;
import com.kb.auth.SessionService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web 层配置：注册 API 门禁拦截器（P0 双钥匙 + P1 session 三通道融合）。
 * 钥匙走 env 注入（kb.auth-token / kb.auth-ro-token），不落 git；
 * 双钥匙全空 = 钥匙门禁关闭（本地开发）。ECS 部署必配 KB_AUTH_TOKEN。
 * /api/auth/login 免认证（登录本身不能要求已登录）。
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final AuthInterceptor auth;

    public WebConfig(@Value("${kb.auth-token:}") String rwToken,
                     @Value("${kb.auth-ro-token:}") String roToken,
                     SessionService sessions, AuditLogger audit) {
        this.auth = new AuthInterceptor(rwToken, roToken, sessions, audit);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(auth)
                .excludePathPatterns("/api/auth/login"); // 拦截范围其余由拦截器自决（/api/**）
    }
}
