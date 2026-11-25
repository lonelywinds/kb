package com.kb;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * 知识库流水线入口。
 *
 * 启动方式：先起 Spring 容器（lazy-initialization，见 application.yml）
 */

@ConfigurationPropertiesScan   // 注册 @ConfigurationProperties bean（MinioProperties 是 record，必须显式绑定）
@SpringBootApplication
public class KbApplication {
    public static void main(String[] args) {
        SpringApplication.run(KbApplication.class,args);
    }

}
