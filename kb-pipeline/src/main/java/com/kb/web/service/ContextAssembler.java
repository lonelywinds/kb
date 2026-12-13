package com.kb.web.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * context 组装器（检索链路第二环）：
 * 1. 相邻块合并：同文档同节且 chunk 序号连续的命中块拼接（还原被切块打断的节级上下文）；
 * 2. 字符保险丝：超 max-context-chars 的块整块丢弃（不截半块，防语义残缺）；
 * 3. [来源N] 标注：供 LLM 在回答中注明引用编号，sources 与 prompt 严格一致。
 */
@Slf4j
@Component
public class ContextAssembler {

    private final int maxContextChars;

    public ContextAssembler(@Value("${kb.search.max-context-chars:6000}") int maxContextChars) {
        this.maxContextChars = maxContextChars;
    }

    /** 组装结果：promptContext 进 LLM；used 为实际进 prompt 的块（=sources，可溯源核对）。 */
    public record Assembled(String promptContext, List<SearchHit> used, int dropped) {
    }

    public Assembled assemble(List<SearchHit> ranked) {
        if (ranked.isEmpty()) {
            return new Assembled("", List.of(), 0);
        }
        List<SearchHit> merged = mergeAdjacent(ranked);
        List<SearchHit> used = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < merged.size(); i++) {
            SearchHit h = merged.get(i);
            String block = "[来源" + (i + 1) + "] " + h.fileId() + " §" + h.sectionPath() + "\n"
                    + h.content() + "\n\n";
            if (sb.length() + block.length() > maxContextChars) {
                int dropped = merged.size() - used.size();
                if (dropped > 0) {
                    log.warn("RAG context 超 {} 字符上限，{} 块只带入 {} 块",
                            maxContextChars, merged.size(), used.size());
                }
                return new Assembled(sb.toString(), List.copyOf(used), dropped);
            }
            sb.append(block);
            used.add(h);
        }
        return new Assembled(sb.toString(), List.copyOf(used), 0);
    }

    /**
     * 相邻合并：分组键相同且 chunkNo 连续（前块+1=后块）→ 合并为一块（score 取 max）。
     * 合并是增益不是替换：若合并会使块超字符预算（会因保险丝整块被丢），则停止合并——
     * 宁可块多些，也不因合并丢内容。
     */
    private List<SearchHit> mergeAdjacent(List<SearchHit> ranked) {
        List<SearchHit> sorted = ranked.stream().sorted().toList(); // 稳定：相似度降序
        List<SearchHit> out = new ArrayList<>();
        int i = 0;
        while (i < sorted.size()) {
            SearchHit cur = sorted.get(i);
            StringBuilder sb = new StringBuilder(cur.content() == null ? "" : cur.content());
            double best = cur.score();
            int j = i + 1;
            while (j < sorted.size()
                    && sorted.get(j).groupKey().equals(cur.groupKey())
                    && sorted.get(j).chunkNo() == sorted.get(j - 1).chunkNo() + 1
                    && sb.length() + 1 + contentLength(sorted.get(j)) <= maxContextChars - LABEL_BUDGET) {
                sb.append('\n').append(sorted.get(j).content());
                best = Math.max(best, sorted.get(j).score());
                j++;
            }
            if (j > i + 1) {
                out.add(new SearchHit(cur.chunkId(), cur.fileId(), cur.sectionPath(),
                        sb.toString().strip(), best));
                log.debug("相邻块合并：{} × {}", cur.groupKey(), j - i);
            } else {
                out.add(cur);
            }
            i = j;
        }
        out.sort(Comparator.reverseOrder()); // 合并后仍按相似度降序排来源
        return out;
    }

    /** 来源标注行预留预算（"[来源N] fileId §sectionPath\n\n" 的保守上界）。 */
    private static final int LABEL_BUDGET = 128;

    private static int contentLength(SearchHit h) {
        return h.content() == null ? 0 : h.content().length();
    }
}
