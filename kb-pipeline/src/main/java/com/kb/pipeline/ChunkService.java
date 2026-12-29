package com.kb.pipeline;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.nio.charset.StandardCharsets;

/**
 * 切块服务：DocNode 序列 → Chunk 列表（纯函数，无 IO）。
 *
 * 切块策略：
 *   H3/H4 只做路径（章 > 节），自身各自单独成块（已知瑕疵"孤儿标题块"，检索噪音源，
 *   检索阶段可按 text 过短过滤）；H5/H6 为主要切块点；图片描述（若有）以 [图: ...] 并入所在块。
 *   超 {@link #MAX_CHARS} 的块不按 800 硬切（保留题目完整性）；但超过嵌入硬上限
 *   （{@link #DEFAULT_EMBED_HARD_LIMIT}，可配 kb.pipeline.embed-hard-limit）会在 flush 时
 *   强制拆分（节点粒度）——超窗输入会让 Ollama 拒绝整批 /api/embed，一个坏块拖死全文档入库
 *   （2026-11-25 实锤：2550 字符块 = 2233 token，超 embed runner 实际窗口 2048）。
 */
@Service
public class ChunkService {

    public static final int MAX_CHARS = 800;

    /**
     * 嵌入硬上限默认值（字符），flush 时强制拆分，区别于 {@link #MAX_CHARS} 的软目标。
     * 定位是防炸保险丝而非窗口适配（窗口根修见 application.yml 的 num-batch: 8192）。
     * 窗口取证（2026-11-25，ollama 0.40.17 源码 + 实测互证）：
     * <ul>
     *   <li>ollama 对 embedding 模型硬编码强制 num_batch=2048（llm.DefaultEmbeddingNumBatch），
     *       Modelfile num_ctx / OLLAMA_CONTEXT_LENGTH 均无法触及；唯一出口是请求显式带
     *       options.num_batch（本项目已在 embedding.options.num-batch 配置 8192）。</li>
     *   <li>未配 num_batch 时窗口 2048：超窗输入或 413（服务端重试截断到 2046 仍救不回——
     *       Detokenize→re-tokenize 往返重组恒定 +1，2046+1+推理 BOS/EOS 2 个=2049 仍超窗，
     *       临界定线：2048 含 special 恰过、2049 必拒）或被静默截断到 2048（嵌入质量无感受损）。</li>
     *   <li>XLM-R 分词纯中文 ≈1.0 token/字（实测最坏），1700 字 ≈1700 token——即使窗口退回
     *       2048（误删 num_batch 配置）或病态文本 byte-fallback 混入，块仍不超窗。</li>
     * </ul>
     */
    public static final int DEFAULT_EMBED_HARD_LIMIT = 1700;

    private final int embedHardLimit;

    public ChunkService(
            @Value("${kb.pipeline.embed-hard-limit:" + DEFAULT_EMBED_HARD_LIMIT + "}") int embedHardLimit) {
        this.embedHardLimit = embedHardLimit;
    }

    static final int PATH_TOP_LEVEL = 3;
    static final int CUT_LEVEL = 5;

    /** 切块（无图片描述）。 */
    public List<Chunk> chunk(String fileId, List<DocNode> nodes) {
        return chunk(fileId, nodes, Map.of());
    }

    /**
     * 切块。imageText：key=图片相对路径（与 DocNode.imagePath 完全一致），value=描述文本
     * （v4 起唯一来源=kb_image.vl_desc，阶段B从 DB 读，旁挂 jsonl 已退役）。
     *
     * fileId 参与 chunk id 计算（文档盐）：id 原为「序号+hash(章节路径+起始index)」，不含
     * 文档标识——不同文档同章节路径（如都叫"第一章 概述"）同序号即主键相撞。Milvus 主键
     * 相撞的行在按 file_id 删除（delete 收集主键后打删标）时会被连带删除：2026-12-29 E2E
     * 实锤，三个同构测试文档的新版块全部被自己的"清旧版"逻辑灭口（插入日志在、行数涨、
     * query 全表扫不到）。加盐后跨文档不撞；同文档同版本重跑 id 仍稳定（盐不变）。
     */
    public List<Chunk> chunk(String fileId, List<DocNode> nodes, Map<String, String> imageText) {
        List<Chunk> chunks = new ArrayList<>();
        String chapter = "";                      // H3 路径
        String section = "";                      // H4 路径
        List<DocNode> bucket = new ArrayList<>(); // 当前块
        int bucketStart = 0;

        for (DocNode n : nodes) {
            if ("heading".equals(n.type()) && n.level() != null) {
                int lv = n.level();
                if (lv == PATH_TOP_LEVEL) {            // H3 新章：刷出当前块，重置路径
                    flush(fileId, chunks, bucket, path(chapter, section), bucketStart, imageText);
                    bucket = new ArrayList<>();
                    chapter = n.text();
                    section = "";
                    bucketStart = n.index();
                    bucket.add(n);
                } else if (lv == PATH_TOP_LEVEL + 1) { // H4 新节：刷出当前块，只更新节
                    flush(fileId, chunks, bucket, path(chapter, section), bucketStart, imageText);
                    bucket = new ArrayList<>();
                    section = n.text();
                    bucketStart = n.index();
                    bucket.add(n);
                } else if (lv >= CUT_LEVEL) {          // H5/H6 新题目块：刷出当前块，路径不变
                    flush(fileId, chunks, bucket, path(chapter, section), bucketStart, imageText);
                    bucket = new ArrayList<>();
                    bucketStart = n.index();
                    bucket.add(n);
                } else {                               // H1/H2：并入当前块，不触发切块
                    if (bucket.isEmpty()) bucketStart = n.index();
                    bucket.add(n);
                }
            } else {
                if (bucket.isEmpty()) bucketStart = n.index();
                bucket.add(n);
            }
        }
        flush(fileId, chunks, bucket, path(chapter, section), bucketStart, imageText);
        return chunks;
    }

    private static String path(String chapter, String section) {
        return section.isEmpty() ? chapter : chapter + " > " + section;
    }

    /** 块 id 的文档域哈希：SHA-256(fileId#路径#起始index) 截 12 hex（48bit，600 块生日碰撞 ~1e-9）。 */
    private static String docScopeHash(String fileId, String sectionPath, int startIdx) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            md.update((fileId + "#" + sectionPath + "#" + startIdx)
                    .getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest()).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 必有 SHA-256", e);
        }
    }

    private void flush(String fileId, List<Chunk> chunks, List<DocNode> bucket, String sectionPath,
                       int startIdx, Map<String, String> imageText) {
        if (bucket.isEmpty()) return;
        List<List<DocNode>> parts = splitBucket(bucket);
        for (int i = 0; i < parts.size(); i++) {
            StringBuilder sb = new StringBuilder();
            List<String> imgs = new ArrayList<>();
            for (DocNode n : parts.get(i)) {
                if ("heading".equals(n.type())) {
                    sb.append("## ").append(n.text()).append('\n');
                } else if ("image".equals(n.type())) {
                    String desc = n.imagePath() != null ? imageText.get(n.imagePath()) : null;
                    if (desc != null && !desc.isBlank()) {
                        sb.append("[图: ").append(desc).append("]\n");
                    }
                    if (n.imagePath() != null) imgs.add(n.imagePath());
                } else {
                    sb.append(n.text()).append('\n');
                }
            }
            String text = sb.toString().strip();
            if (text.isBlank()) continue;
            // 稳定ID：序号 + (fileId+章节路径+起始index) 的 SHA-256 前 12 hex——同文档同版本
            // 重跑 id 不变，跨文档不撞（盐=fileId，见 chunk() javadoc 2026-12-29 主键相撞事故）；
            // 超硬上限拆出的子块追加 -sN 后缀（同源可聚合，id 仍稳定）
            String id = "c%05d_%s".formatted(chunks.size(),
                    docScopeHash(fileId, sectionPath, startIdx))
                    + (parts.size() > 1 ? "-s" + (i + 1) : "");
            chunks.add(new Chunk(id, text, sectionPath, startIdx, String.join(";", imgs)));
        }
    }

    /**
     * 超硬上限分桶：按节点粒度累积，逼近嵌入硬上限即断桶；
     * 单节点自身超限（超长表格/无标题长文）交 {@link #splitNode} 二次切。
     */
    private List<List<DocNode>> splitBucket(List<DocNode> bucket) {
        List<List<DocNode>> parts = new ArrayList<>();
        List<DocNode> cur = new ArrayList<>();
        int len = 0;
        for (DocNode n : bucket) {
            int nLen = nodeLength(n);
            if (nLen > embedHardLimit) {
                // 单节点超限：当前桶（题目/前文）并入拆出的首片，标题不落单
                parts.addAll(splitNode(n, cur));
                cur = new ArrayList<>();
                len = 0;
            } else if (!cur.isEmpty() && len + nLen > embedHardLimit) {
                parts.add(cur);
                cur = new ArrayList<>();
                cur.add(n);
                len = nLen;
            } else {
                cur.add(n);
                len += nLen;
            }
        }
        if (!cur.isEmpty()) parts.add(cur);
        return parts;
    }

    /** 节点装配长度估算：text 按字数，标题加前缀，图片/无字节点按常数。 */
    private static int nodeLength(DocNode n) {
        return n.text() == null ? 16 : n.text().length() + 8;
    }

    /**
     * 单节点二次切：按行聚合，head（题目/前文桶）并入首片；单行仍超限按定长硬切。
     * 切出的行统一转成 text 节点，flush 拼装时以 '\n' 还原行结构。
     */
    private List<List<DocNode>> splitNode(DocNode n, List<DocNode> head) {
        List<List<DocNode>> parts = new ArrayList<>();
        List<DocNode> cur = new ArrayList<>(head);
        int len = cur.stream().mapToInt(ChunkService::nodeLength).sum();
        for (String line : n.text().split("\n", -1)) {
            if (line.length() > embedHardLimit) {
                if (!cur.isEmpty()) {
                    parts.add(cur);
                    cur = new ArrayList<>();
                    len = 0;
                }
                for (int i = 0; i < line.length(); i += embedHardLimit) {
                    parts.add(List.of(new DocNode(n.index(), "text", null,
                            line.substring(i, Math.min(i + embedHardLimit, line.length())), null)));
                }
                continue;
            }
            if (!cur.isEmpty() && len + line.length() + 1 > embedHardLimit) {
                parts.add(cur);
                cur = new ArrayList<>();
                len = 0;
            }
            cur.add(new DocNode(n.index(), "text", null, line, null));
            len += line.length() + 1;
        }
        if (!cur.isEmpty()) parts.add(cur);
        return parts;
    }
}
