package com.kb.pipeline;

import com.kb.repo.DocStatus;
import com.kb.repo.KbDocVersion;
import com.kb.repo.KbDocVersionRepository;
import com.kb.repo.KbDocument;
import com.kb.repo.KbDocumentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 版本台账推进（V1 版本机制核心）：上传时判定「新文档 / 内容未变 / 版本变更」。
 *
 * doc_key = 规范化文件名（trim + lowercase）作逻辑文档身份——个人单目录场景下
 * 文件名即文档身份；sha256 是内容指纹不能当身份（变了就换身份了）。
 *
 * 三态决策：
 * INIT    无台账行 → version=1 落台账，正常入库；
 * SKIP    sha 与当前版相同 → 重复上传，调用方跳过建档（幂等，不浪费整条管道）；
 * ADVANCE sha 不同 → version+1 换 file_id，返回被取代的旧 file_id 供调用方记账。
 * 旧版块不在此处清（上传时刻旧版可能还在管道中）——清理由新版 markIngested
 * 落终态时自查台账触发（先入后删：新版失败则旧版仍在库，检索不断供）。
 *
 * 并发：个人单机单上传入口，读改写窗口极小，不加锁；同 key 并发上传的极端
 * 情形退化为「后写赢」，最坏产生一次重复入库（幂等清理可收）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocVersionService {

    /** 上传判定结果：type 三态 + 推进后的版本号 + 被取代的旧版 file_id（仅 ADVANCE）。 */
    public record Decision(Type type, String docKey, int version, String supersededFileId) {
        public enum Type { INIT, ADVANCE, SKIP }
    }

    private final KbDocVersionRepository repo;
    private final KbDocumentRepository docRepo;

    /**
     * 上传时推进台账。filename 取上传原件名（kb_document.filename 同值），
     * newFileId 是本次上传的 MinIO 对象名，sha256 为本次内容指纹（可为 null——
     * null 与任何值（含 null）都视为不同，即手工未算指纹的文档每次都推进版本）。
     */
    public Decision advanceOrInit(String filename, String newFileId, String sha256) {
        String docKey = normalize(filename);
        LocalDateTime now = LocalDateTime.now();
        Optional<KbDocVersion> cur = repo.findById(docKey);
        if (cur.isEmpty()) {
            repo.save(KbDocVersion.of(docKey, 1, newFileId, sha256, now));
            log.info("版本台账登记: doc={} v1 file={}", docKey, newFileId);
            return new Decision(Decision.Type.INIT, docKey, 1, null);
        }
        KbDocVersion v = cur.get();
        if (sha256 != null && sha256.equals(v.getSha256())) {
            log.info("版本台账跳过（内容未变）: doc={} v{} file={}", docKey, v.getVersion(), v.getFileId());
            return new Decision(Decision.Type.SKIP, docKey, v.getVersion(), null);
        }
        String superseded = v.getFileId();
        v.setVersion(v.getVersion() + 1);
        v.setFileId(newFileId);
        v.setSha256(sha256);
        v.setUpdatedAt(now);
        repo.save(v);
        log.info("版本推进: doc={} v{} 新file={} 取代file={}", docKey, v.getVersion(), newFileId, superseded);
        return new Decision(Decision.Type.ADVANCE, docKey, v.getVersion(), superseded);
    }

    /** 查某逻辑文档的当前生效版本（删除同步 / 自查用）。 */
    public Optional<KbDocVersion> current(String filename) {
        return repo.findById(normalize(filename));
    }

    /** 页面文档视图：一逻辑文档一行——名称/状态取 kb_document 当前版行，版本取台账。 */
    public record DocumentView(String name, String docKey, int version,
                               String status, String fileId, LocalDateTime updatedAt) {
    }

    /**
     * 知识库文档列表（页面用）：台账当前版为主体；台账外终态行（版本机制上线前的
     * 老文档，如 mini_images）合并为 v1。kb_document 行缺失的台账行（异常态）跳过
     * 不展示。按更新时间倒序。
     */
    public List<DocumentView> listDocuments() {
        List<DocumentView> out = new ArrayList<>();
        Set<String> ledgerKeys = new HashSet<>();
        for (KbDocVersion v : repo.findAll()) {
            ledgerKeys.add(v.getDocKey());
            docRepo.findById(v.getFileId())
                    .ifPresent(d -> out.add(new DocumentView(d.getFilename(), v.getDocKey(),
                            v.getVersion(), d.getStatus().name(), v.getFileId(), d.getUpdatedAt())));
        }
        for (KbDocument d : docRepo.findByStatusIn(List.of(DocStatus.READY, DocStatus.DEGRADED))) {
            if (ledgerKeys.add(normalize(d.getFilename()))) { // add=false → 台账已覆盖同 key
                out.add(new DocumentView(d.getFilename(), normalize(d.getFilename()), 1,
                        d.getStatus().name(), d.getFileId(), d.getUpdatedAt()));
            }
        }
        out.sort(Comparator.comparing(DocumentView::updatedAt).reversed());
        return out;
    }

    /** doc_key 归一：trim + lowercase（null 安全）。删除同步/清理侧共用。 */
    public static String normalize(String filename) {
        return filename == null ? "" : filename.trim().toLowerCase();
    }
}
