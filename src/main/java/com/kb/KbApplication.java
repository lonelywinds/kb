package com.kb;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 知识库流水线入口（v4 图级摄取管道：上传登记 → 拆分消费者 → 轮询 VL → 切块入库）。
 */
@EnableScheduling             // PipelineScheduler 的 @Scheduled 需要显式开启
@ConfigurationPropertiesScan   // 注册 @ConfigurationProperties bean（MinioProperties 是 record，必须显式绑定）
@SpringBootApplication
public class KbApplication {
    public static void main(String[] args) {
        SpringApplication.run(KbApplication.class,args);
    }

}
