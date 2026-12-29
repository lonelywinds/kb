package com.kb.web.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kb.repo.KbAnswerCache;
import com.kb.repo.KbAnswerCacheRepository;
import com.kb.repo.KbDocVersionRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * 问答缓存（新鲜度优先，2026-12-29 定案）：同问直接回缓存答案，省
 * embed→检索→rerank→生成整条链路（重复问题摩擦 + 冷启动等待的主要缓解）。
 *
 * 命中条件（缺一即 miss 重算）：question_hash 精确相等（normalize 后）且
 * doc_fp 文档集指纹未变（任何入库/变更/删除都改变指纹——宁可少命中不端旧答案）
 * 且未过 TTL。拒答（refused）同样缓存——拒答的成本主体是检索链不是 LLM。
 *
 * 只服务默认 topK 的问答（显式 topK 是评估/调试口径，绕过缓存防污染）。
 * 过期/失效行不主动清：同 key put 覆盖，个人库量级无堆积之虞。
 */
@Slf4j
@Service
public class AnswerCacheService {

    private final boolean enabled;
    private final Duration ttl;
    private final KbAnswerCacheRepository cacheRepo;
    private final KbDocVersionRepository versionRepo;
    private final ObjectMapper mapper;

    public AnswerCacheService(@Value("${kb.search.cache.enabled:true}") boolean enabled,
                              @Value("${kb.search.cache.ttl:PT24H}") Duration ttl,
                              KbAnswerCacheRepository cacheRepo,
                              KbDocVersionRepository versionRepo,
                              ObjectMapper mapper) {
        this.enabled = enabled;
        this.ttl = ttl;
        this.cacheRepo = cacheRepo;
        this.versionRepo = versionRepo;
        this.mapper = mapper;
    }

    /** 查缓存：指纹/TTL 双校验，任一不满足当 miss（行不删，等覆盖）。 */
    public Optional<RagService.Answer> get(String question) {
        if (!enabled) {
            return Optional.empty();
        }
        String fp = fingerprint();
        return cacheRepo.findById(hash(question))
                .flatMap(row -> validRow(row, fp));
    }

    /** 写缓存（refused 与正常答案同等待遇）；序列化失败只警告不挡主链路。 */
    public void put(RagService.Answer ans) {
        if (!enabled) {
            return;
        }
        try {
            String sourcesJson = mapper.writeValueAsString(ans.sources());
            LocalDateTime now = LocalDateTime.now();
            cacheRepo.save(KbAnswerCache.of(
                    hash(ans.question()), ans.question(), ans.answer(), sourcesJson,
                    ans.refused(), fingerprint(), now, now.plus(ttl)));
        } catch (JsonProcessingException e) {
            log.warn("缓存写入失败（不影响答案返回）: q={} cause={}", ans.question(), e.getMessage());
        }
    }

    private Optional<RagService.Answer> validRow(KbAnswerCache row, String fp) {
        if (!fp.equals(row.getDocFp()) || row.getExpiresAt().isBefore(LocalDateTime.now())) {
            return Optional.empty();
        }
        try {
            List<SearchHit> sources = mapper.readValue(row.getSourcesJson(),
                    new TypeReference<List<SearchHit>>() {});
            return Optional.of(new RagService.Answer(
                    row.getQuestion(), row.getAnswer(), sources, row.isRefused()));
        } catch (JsonProcessingException e) {
            log.warn("缓存行反序列化失败（按 miss 处理）: q={} cause={}", row.getQuestion(), e.getMessage());
            return Optional.empty();
        }
    }

    /** 文档集指纹：aggregateRaw（台账+终态行聚合串）的 SHA-256。任何文档变化都会变。 */
    private String fingerprint() {
        String raw = versionRepo.aggregateRaw();
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺 SHA-256", e); // 不可能：JCA 规范内置
        }
    }

    /** 缓存键：sha256(normalize(question))。normalize = trim + 空白折叠（中文问答无大小写问题）。 */
    static String hash(String question) {
        String normalized = question == null ? "" : question.trim().replaceAll("\\s+", " ");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(normalized.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺 SHA-256", e);
        }
    }
}
