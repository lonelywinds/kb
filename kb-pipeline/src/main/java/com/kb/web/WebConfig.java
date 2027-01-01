package com.kb.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web 层配置：注册 API 门禁拦截器（认证 + 读写权限分级）。
 * 双钥匙走 env 注入（kb.auth-token / kb.auth-ro-token 属性绑定），不落 git；
 * 全空 = 门禁关闭（本地开发）。ECS 部署必配 KB_AUTH_TOKEN（deploy/app.env.example 有占位）。
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final AuthInterceptor auth;

    public WebConfig(@Value("${kb.auth-token:}") String rwToken,
                     @Value("${kb.auth-ro-token:}") String roToken) {
        this.auth = new AuthInterceptor(rwToken, roToken);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(auth); // 拦截范围由拦截器自决（/api/**，静态资源放行）
    }
}
