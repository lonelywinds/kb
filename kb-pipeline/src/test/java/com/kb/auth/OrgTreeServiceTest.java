package com.kb.auth;

import com.kb.repo.KbDept;
import com.kb.repo.KbDeptRepository;
import com.kb.repo.KbOrg;
import com.kb.repo.KbOrgRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * OrgTreeService 单测：双树原语（祖先链=检索域 / 子树=管理域）+ 环检测 + 缓存失效。
 * 场景树（部门三级）：研发中心(1) → 后端组(2) → 平台小组(3)；独立部门 测试组(9)。
 */
class OrgTreeServiceTest {

    private final KbOrgRepository orgRepo = mock(KbOrgRepository.class);
    private final KbDeptRepository deptRepo = mock(KbDeptRepository.class);
    private OrgTreeService trees;

    @BeforeEach
    void setUp() {
        trees = new OrgTreeService(orgRepo, deptRepo);
        when(orgRepo.findAll()).thenReturn(List.of(org(1L, null), org(2L, 1L), org(3L, 2L)));
        // 部门：1←2←3 三级 + 独立 9
        when(deptRepo.findAll()).thenReturn(List.of(dept(1L, null), dept(2L, 1L), dept(3L, 2L), dept(9L, null)));
    }

    @Test
    @DisplayName("祖先链：含自身、自身在前、树根在后（三级部门向上全链）")
    void ancDept_fullChain() {
        assertThat(trees.ancDept(3L)).containsExactly(3L, 2L, 1L);
        assertThat(trees.ancDept(1L)).containsExactly(1L);
        assertThat(trees.ancOrg(3L)).containsExactly(3L, 2L, 1L);
    }

    @Test
    @DisplayName("子树：节点+全部子孙；叶节点=仅自身")
    void subtree_containsAllDescendants() {
        assertThat(trees.subtreeDept(1L)).containsExactlyInAnyOrder(1L, 2L, 3L);
        assertThat(trees.subtreeDept(3L)).containsExactly(3L);
        assertThat(trees.subtreeOrg(1L)).containsExactlyInAnyOrder(1L, 2L, 3L);
        // 兄弟部门不串门：测试组(9)不在研发中心(1)子树
        assertThat(trees.subtreeDept(1L)).doesNotContain(9L);
    }

    @Test
    @DisplayName("广播语义基础：向下广播不向上漏——挂 2 的文档部门 3 可见、部门 9 不可见；挂 3 的文档父部门 2 不可见")
    void broadcastSemantics_visibilityByAncestorChain() {
        // 文档挂 2：子树 {2,3} → 部门 3 的用户可见（祖先链判定：2 ∈ ancDept(3)={3,2,1}）
        assertThat(trees.subtreeDept(2L)).contains(3L);
        assertThat(trees.ancDept(3L)).contains(2L);
        // 兄弟部门不串门：部门 9 不在挂 2 文档的可见域
        assertThat(trees.subtreeDept(2L)).doesNotContain(9L);
        // 向下广播不向上漏：文档挂 3（叶子），父部门 2 不在其子树 → 不可见
        assertThat(trees.subtreeDept(3L)).doesNotContain(2L);
    }

    @Test
    @DisplayName("部门深度：一级=1，三级=3（拍板①上限的度量基础）")
    void deptDepth() {
        assertThat(trees.deptDepth(1L)).isEqualTo(1);
        assertThat(trees.deptDepth(2L)).isEqualTo(2);
        assertThat(trees.deptDepth(3L)).isEqualTo(3);
    }

    @Test
    @DisplayName("环 = 脏数据 fail fast（拍板 §9 树环风险防线）")
    void cycle_throws() {
        when(deptRepo.findAll()).thenReturn(List.of(dept(1L, 2L), dept(2L, 1L)));
        trees.evict();
        assertThatThrownBy(() -> trees.ancDept(1L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("成环");
    }

    @Test
    @DisplayName("evict 后重建：缓存变更可见")
    void evict_rebuilds() {
        assertThat(trees.ancDept(2L)).containsExactly(2L, 1L);
        // 管理面移动：2 改挂 9
        when(deptRepo.findAll()).thenReturn(List.of(dept(1L, null), dept(2L, 9L), dept(9L, null)));
        trees.evict();
        assertThat(trees.ancDept(2L)).containsExactly(2L, 9L);
    }

    @Test
    @DisplayName("不存在的节点：祖先链仅含自身（脏数据容错，不炸登录链）")
    void unknownNode_tolerated() {
        assertThat(trees.ancDept(404L)).containsExactly(404L);
        assertThat(trees.subtreeDept(404L)).containsExactly(404L);
    }

    private static KbOrg org(Long id, Long parentId) {
        KbOrg o = new KbOrg();
        o.setId(id);
        o.setParentId(parentId);
        o.setName("org-" + id);
        return o;
    }

    private static KbDept dept(Long id, Long parentId) {
        KbDept d = new KbDept();
        d.setId(id);
        d.setParentId(parentId);
        d.setOrgId(1L);
        d.setName("dept-" + id);
        return d;
    }
}
