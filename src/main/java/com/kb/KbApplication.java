package com.kb;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 知识库流水线入口。
 *
 * 子命令（对应执行清单阶段 1→3）：
 *   parse       : docx → 结构化 JSON（段落+层级+图片引用）
 *   chunk       : 结构化 JSON → chunks.jsonl（唯一数据源头）
 *   ingest      : chunks.jsonl → embedding → Milvus（幂等，可重跑）
 *   ask         : RAG 问答（LangChain4j 实现）
 *   ask-spring  : RAG 问答（Spring AI 实现，Boot 化并存对比）
 *   web         : 上传检索服务（起 Tomcat 8080，其余命令均无端口）
 *
 * 启动方式：先起 Spring 容器（lazy-initialization，见 application.yml），
 * 再把容器交给 picocli 的实例工厂——@Component 命令走注入，普通命令走反射。
 */

@SpringBootApplication
public class KbApplication {
    public static void main(String[] args) {
        SpringApplication.run(KbApplication.class,args);
    }

}
