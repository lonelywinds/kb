package com.kb.config;

import io.milvus.client.MilvusServiceClient;
import io.milvus.param.ConnectParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;

/**
 * Milvus 连接（2026-12-31 上云 Zilliz serverless 杭州区）：手建 MilvusServiceClient。
 *
 * 为什么不走 spring.ai.vectorstore.milvus.client.* 配置：1.1.8 autoconfigure 的 milvusClient()
 * 只把 host/port/username/password/secure 接进 ConnectParam——MilvusServiceClientProperties 上的
 * uri/token 字段从未被读取（javap 全类反汇编实证，零 getUri/getToken 调用），配了会静默回落
 * localhost:19530（本地 Milvus 无认证，连得上、无报错，最难察觉）。本 bean 触发其
 * &#64;ConditionalOnMissingBean 让残缺自动配置退位。
 *
 * 连接形态实测（pymilvus 源码对拍 + Java 三变体探针，2026-12-31）：withToken(裸 API key)
 * 即正确姿势（SDK 内部 Base64 编码，与 pymilvus 一致）；db_admin: 前缀反被拒。
 * uri 显式拆 host/port/secure，不依赖 SDK 的 uri 解析（withUri 仅存字段，派生逻辑不透明）。
 */
@Configuration
public class MilvusConnectionConfig {

    @Bean(destroyMethod = "close")
    public MilvusServiceClient milvusServiceClient(
            @Value("${kb.milvus.uri:http://localhost:19530}") String uri,
            @Value("${kb.milvus.token:}") String token,
            @Value("${kb.milvus.database:${MILVUS_DB:default}}") String database) {
        URI u = URI.create(uri.trim());
        boolean secure = "https".equalsIgnoreCase(u.getScheme());
        String host = u.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalStateException("kb.milvus.uri 无法解析出 host: " + uri);
        }
        int port = u.getPort() > 0 ? u.getPort() : (secure ? 443 : 19530);

        ConnectParam.Builder builder = ConnectParam.newBuilder()
                .withHost(host)
                .withPort(port)
                .withSecure(secure)
                .withDatabaseName(database);
        if (!token.isBlank()) {
            // withToken 在 build() 里把 token Base64 编码后放 authorization——这正是 Zilliz 要的
            // 形态（pymilvus 同样 base64.b64encode(token)，2026-12-31 读源码对拍）。勿改成
            // withAuthorization 裸传：Zilliz 对非 Base64 形态直接 UNAUTHENTICATED（三变体探针
            // 实证：hostPort+withToken ✓ / withUri+withToken ✓ / 裸传 ✗ / 无凭据 ✗）。
            builder.withToken(token.trim());
        }
        return new MilvusServiceClient(builder.build());
    }
}
