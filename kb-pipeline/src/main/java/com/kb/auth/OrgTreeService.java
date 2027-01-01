package com.kb.auth;

import com.kb.repo.KbDeptRepository;
import com.kb.repo.KbOrgRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 组织树/部门树内存缓存（设计见 docs/权限与审计设计.md §2.1/§3）。
 *
 * 双树统一语义「可见域向下广播，管理权向下管辖」的两个原语：
 *   ancOrg/ancDept = 祖先链（含自身）——用户检索域用（挂靠节点在我祖先链上的文档对我可见）；
 *   subtreeOrg/subtreeDept = 节点子树——管理域用（我子树内的资源归我管）。
 *
 * 全量快照缓存，懒加载，树变更（P3 管理面）调 evict() 失效下次重建；
 * 快照不可变（Map.copyOf），读侧无锁。环 = 脏数据，展开时炸出（防拍板 §9 树环风险）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrgTreeService {

    private final KbOrgRepository orgRepo;
    private final KbDeptRepository deptRepo;

    /** 不可变快照：id → parentId（null parent 不入 map）。 */
    private record Trees(Map<Long, Long> orgParent, Map<Long, Long> deptParent) {}

    private volatile Trees trees;

    /** 祖先链（含自身，自身在前、树根在后）；id 不存在 → 仅含自身（脏数据容错，不炸登录链）。 */
    public List<Long> ancOrg(Long id) {
        return walk(id, snapshot().orgParent(), "kb_org");
    }

    public List<Long> ancDept(Long id) {
        return walk(id, snapshot().deptParent(), "kb_dept");
    }

    /** 节点及其全部子孙（含自身）。 */
    public Set<Long> subtreeOrg(Long rootId) {
        return descendants(rootId, snapshot().orgParent());
    }

    public Set<Long> subtreeDept(Long rootId) {
        return descendants(rootId, snapshot().deptParent());
    }

    /** 部门深度：一级=1。超三级属管理面校验范畴，此处只量不算错。 */
    public int deptDepth(Long deptId) {
        return ancDept(deptId).size();
    }

    /** 树变更后失效缓存（下个请求懒重建）。 */
    public void evict() {
        trees = null;
    }

    private Trees snapshot() {
        Trees t = trees;
        if (t == null) {
            synchronized (this) {
                if (trees == null) {
                    Map<Long, Long> org = new HashMap<>();
                    orgRepo.findAll().forEach(o -> {
                        if (o.getParentId() != null) org.put(o.getId(), o.getParentId());
                    });
                    Map<Long, Long> dept = new HashMap<>();
                    deptRepo.findAll().forEach(d -> {
                        if (d.getParentId() != null) dept.put(d.getId(), d.getParentId());
                    });
                    trees = new Trees(Map.copyOf(org), Map.copyOf(dept));
                    log.info("树缓存已加载: org {} 节点 / dept {} 节点", org.size(), dept.size());
                }
                t = trees;
            }
        }
        return t;
    }

    /** 沿 parent 链向上走；visited 防环（环=脏数据，fail fast）。 */
    private static List<Long> walk(Long id, Map<Long, Long> parents, String table) {
        List<Long> chain = new ArrayList<>();
        Set<Long> visited = new HashSet<>();
        Long cur = id;
        while (cur != null) {
            if (!visited.add(cur)) {
                throw new IllegalStateException(table + " 树成环（脏数据）: 节点 " + cur);
            }
            chain.add(cur);
            cur = parents.get(cur);
        }
        return List.copyOf(chain);
    }

    /** 反向 BFS 收子树。 */
    private static Set<Long> descendants(Long rootId, Map<Long, Long> parents) {
        // child → parents 反转成 parent → children
        Map<Long, Set<Long>> children = new HashMap<>();
        parents.forEach((child, parent) -> children.computeIfAbsent(parent, k -> new HashSet<>()).add(child));
        Set<Long> all = new HashSet<>();
        Deque<Long> queue = new ArrayDeque<>();
        queue.add(rootId);
        while (!queue.isEmpty()) {
            Long cur = queue.poll();
            if (!all.add(cur)) continue;
            for (Long c : children.getOrDefault(cur, Set.of())) queue.add(c);
        }
        return Set.copyOf(all);
    }
}
