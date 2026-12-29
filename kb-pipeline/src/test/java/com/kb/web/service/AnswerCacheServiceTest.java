package com.kb.web.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kb.repo.KbAnswerCache;
import com.kb.repo.KbAnswerCacheRepository;
import com.kb.repo.KbDocVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 问答缓存单测：命中三条件（hash 精确 + 指纹未变 + 未过 TTL）、拒答同缓存、
 * disabled 短路、put 字段完整、question 归一（空白折叠同 key）。
 */
class AnswerCacheServiceTest {

    private static final String RAW = "3:6:2026-12-29 21:00:00|5:2026-12-29 20:00:00";

    private KbAnswerCacheRepository cacheRepo;
    private KbDocVersionRepository versionRepo;
    private AnswerCacheService service;

    @BeforeEach
    void setUp() {
        cacheRepo = mock(KbAnswerCacheRepository.class);
        versionRepo = mock(KbDocVersionRepository.class);
        when(versionRepo.aggregateRaw()).thenReturn(RAW);
        service = new AnswerCacheService(true, java.time.Duration.ofHours(24),
                cacheRepo, versionRepo, new ObjectMapper());
    }

    private KbAnswerCache row(String question, String sourcesJson, boolean refused,
                              String docFp, LocalDateTime expiresAt) {
        return KbAnswerCache.of(AnswerCacheService.hash(question), question,
                refused ? "知识库中没有与该问题相关的内容。" : "答",
                sourcesJson, refused, docFp, expiresAt.minusHours(1), expiresAt);
    }

    private static final String SOURCES_JSON =
            "[{\"chunkId\":\"c00001_ab\",\"fileId\":\"f\",\"sectionPath\":\"s\","
                    + "\"content\":\"正文\",\"score\":0.9}]";

    @Test
    @DisplayName("命中：指纹相同且未过期 → Answer 完整还原（sources 反序列化 + refused）")
    void get_freshMatchingFingerprint_returnsAnswer() {
        when(cacheRepo.findById(anyString())).thenReturn(Optional.of(
                row("q", SOURCES_JSON, false, fp(), LocalDateTime.now().plusHours(1))));

        Optional<RagService.Answer> ans = service.get("q");

        assertThat(ans).isPresent();
        assertThat(ans.get().answer()).isEqualTo("答");
        assertThat(ans.get().refused()).isFalse();
        assertThat(ans.get().sources()).hasSize(1);
        assertThat(ans.get().sources().get(0).chunkId()).isEqualTo("c00001_ab");
        assertThat(ans.get().sources().get(0).score()).isEqualTo(0.9);
    }

    @Test
    @DisplayName("失效-指纹：文档集变了（aggregateRaw 不同）→ miss")
    void get_changedFingerprint_miss() {
        when(cacheRepo.findById(anyString())).thenReturn(Optional.of(
                row("q", SOURCES_JSON, false, "旧的指纹", LocalDateTime.now().plusHours(1))));

        assertThat(service.get("q")).isEmpty();
    }

    @Test
    @DisplayName("失效-TTL：过期行 → miss（行不删，等覆盖）")
    void get_expired_miss() {
        when(cacheRepo.findById(anyString())).thenReturn(Optional.of(
                row("q", SOURCES_JSON, false, fp(), LocalDateTime.now().minusHours(1))));

        assertThat(service.get("q")).isEmpty();
        verify(cacheRepo, never()).delete(any());
    }

    @Test
    @DisplayName("拒答行同样可命中：refused=true + sources 空")
    void get_refusedRow_returnsRefusedAnswer() {
        when(cacheRepo.findById(anyString())).thenReturn(Optional.of(
                row("库外问题", "[]", true, fp(), LocalDateTime.now().plusHours(1))));

        Optional<RagService.Answer> ans = service.get("库外问题");

        assertThat(ans).isPresent();
        assertThat(ans.get().refused()).isTrue();
        assertThat(ans.get().sources()).isEmpty();
    }

    @Test
    @DisplayName("disabled：get 恒空、put 不落库")
    void disabled_neverHitsNorWrites() {
        AnswerCacheService off = new AnswerCacheService(false, java.time.Duration.ofHours(24),
                cacheRepo, versionRepo, new ObjectMapper());

        assertThat(off.get("q")).isEmpty();
        off.put(new RagService.Answer("q", "a", List.of(), false));

        verify(cacheRepo, never()).findById(anyString());
        verify(cacheRepo, never()).save(any());
    }

    @Test
    @DisplayName("put：行字段完整（hash=归一键、fp=当前指纹、TTL 加算）")
    void put_writesFullRow() {
        service.put(new RagService.Answer("q", "答",
                List.of(SearchHit.of("c00001_ab", "f", "s", "正文", 0.9)), false));

        ArgumentCaptor<KbAnswerCache> captor = ArgumentCaptor.forClass(KbAnswerCache.class);
        verify(cacheRepo).save(captor.capture());
        KbAnswerCache row = captor.getValue();
        assertThat(row.getQuestionHash()).isEqualTo(AnswerCacheService.hash("q"));
        assertThat(row.getDocFp()).isEqualTo(fp());
        assertThat(row.getSourcesJson()).contains("c00001_ab");
        assertThat(row.getExpiresAt()).isAfter(LocalDateTime.now());
    }

    @Test
    @DisplayName("question 归一：trim + 空白折叠后同 key（原样问与多空格问命中同行）")
    void hash_normalizesWhitespace() {
        assertThat(AnswerCacheService.hash("  Redis   是什么 ")).isEqualTo(AnswerCacheService.hash("Redis 是什么"));
        assertThat(AnswerCacheService.hash("Redis是什么")).isNotEqualTo(AnswerCacheService.hash("Redis 是什么"));
    }

    /** RAW 的 SHA-256（与实现同算法），构造「写入时刻指纹」一致的行。 */
    private String fp() {
        return AnswerCacheServiceTest.fpOf(RAW);
    }

    static String fpOf(String raw) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(md.digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
