package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.PageQuery;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.governance.entity.po.GovernanceRevisionPO;
import com.dataocean.module.governance.entity.query.GovernanceColumnQuery;
import com.dataocean.module.governance.entity.query.GovernanceTableQuery;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.mapper.GovernanceKnowledgeMapper;
import com.dataocean.module.governance.mapper.GovernanceKnowledgeMapper.Ref;
import com.dataocean.module.governance.mapper.GovernanceReadMapper.Column;
import com.dataocean.module.governance.mapper.GovernanceReadMapper.Table;
import com.dataocean.module.governance.service.GovernanceTarget;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 从当前目录选择治理依据时先核实权限和有效修订，再向页面交付可见成员及总数。
 */
class GovernanceSearchTest extends GovernanceWorkflowFixture {

    /**
     * 模拟按源筛选的原始候选，权限过滤使用正式查询服务。
     */
    private final GovernanceKnowledgeMapper store = mock(GovernanceKnowledgeMapper.class);

    /**
     * 保留确认资格、历史限制和目标核验。
     */
    private final GovernanceKnowledge knowledge =
            new GovernanceKnowledge(store, entries, queries, json, mock(GovernanceDiscovery.class));

    /**
     * 一个确认项与一个已失去来源的条目可同时命中名称。
     */
    @BeforeEach
    void confirmedColumn() {
        item.setLastConfirmedRevisionId(10L);
        var revision = new GovernanceRevisionPO();
        revision.setId(10L);
        revision.setItemId(8L);
        revision.setContent("{\"meaning\":\"场站编号\"}");
        when(revisions.selectById(10L)).thenReturn(revision);
        when(items.forKnowledge(1, List.of(field.target()))).thenReturn(List.of(item));
        when(store.availableRevisions(1, List.of(8L))).thenReturn(List.of(revision));
    }

    /**
     * 关键词匹配不能暴露已禁止定义，末页被移除后回到最后一页，零条回到首页。
     */
    @Test
    void normalizesThePageAfterFilteringUnreadableMatches() {
        var available = new Ref(3, "COLUMN", 5);
        var notVisible = new Ref(99, "COLUMN", 55);
        var batch = new Page<Ref>(1, 100, false).setRecords(List.of(notVisible, available));
        when(store.confirmed(any(), eq(1L), eq("COLUMN"), isNull(), eq("站"))).thenReturn(batch);
        var query = new PageQuery().setPageNum(3L).setPageSize(1L);
        var result = knowledge.list(source, "COLUMN", null, " 站 ", query);
        assertThat(result.getTotal()).isOne();
        assertThat(result.getPageNum()).isOne();
        assertThat(result.getItems()).singleElement().satisfies(option -> {
            // 空间名称来自对应真实修订，不能用同名候选替代。
            assertThat(option.getFact().getLabel()).isEqualTo("public.stations.number");
            assertThat(option.getFact().getDependencies())
                    .containsExactly(GovernanceTarget.table(1, 3).view());
        });
        when(controls.blocked(1, 3, "COLUMN", 5)).thenReturn(true);
        var empty = knowledge.list(source, "COLUMN", null, "站", query);
        assertThat(empty.getTotal()).isZero();
        assertThat(empty.getItems()).isEmpty();
        assertThat(empty.getPageNum()).isOne();
    }

    /**
     * 过滤后仍有多页时，已有的指定页不被后续匹配覆盖，越界页回落末页。
     */
    @Test
    void keepsRequestedPageUntilItBecomesUnreachable() {
        var rows = List.of(new Ref(3, "TABLE", 3), new Ref(99, "COLUMN", 55), new Ref(3, "COLUMN", 5));
        when(store.confirmed(any(), eq(1L), isNull(), isNull(), eq("站")))
                .thenReturn(new Page<Ref>(1, 100, false).setRecords(rows));
        var query = new PageQuery().setPageSize(1L);
        var first = knowledge.list(source, null, null, "站", query);
        assertThat(first.getTotal()).isEqualTo(2);
        assertThat(first.getItems().get(0).getTarget().getKind()).isEqualTo("TABLE");
        query.setPageNum(3L);
        var last = knowledge.list(source, null, null, "站", query);
        assertThat(last.getPageNum()).isEqualTo(2);
        assertThat(last.getItems().get(0).getTarget().getKind()).isEqualTo("COLUMN");
    }

    /**
     * 批量确认证据不跨源，不按重复引用重建修订，也不借回退豁免开放普通问数。
     */
    @Test
    void resolvesOnlySameSourceAndConfirmedTargets() {
        var key = field.target();
        var facts = knowledge.requireAll(source, List.of(key, key));
        assertThat(facts).containsOnlyKeys(key);
        GovernanceFactVO fact = facts.get(key);
        assertThat(fact.getRevisionId()).isEqualTo("10");
        assertThat(fact.getStructureRevisionId()).isEqualTo("6");
        assertThatThrownBy(() -> knowledge.require(source, GovernanceTarget.column(2, 3, 5)))
                .isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> knowledge.require(source, new GovernanceTarget(1, 3, "TABLE", 5)))
                .isInstanceOf(BizIllegalException.class);
        when(controls.blocked(1, 3, "COLUMN", 5)).thenReturn(true);
        assertThatThrownBy(() -> knowledge.require(source, key)).isInstanceOf(BizIllegalException.class);
        assertThat(knowledge.requireRollbackBasis(source, key).getRevisionId()).isEqualTo("10");
        assertThatThrownBy(() -> knowledge.list(source, "other", null, null, new PageQuery()))
                .isInstanceOf(BizIllegalException.class);
    }

    /**
     * 待办理类型包含表和未确认列。筛选与排序不得扩展到任意枚举。
     */
    @Test
    void listsTheCurrentCatalogWithNormalizedFilters() {
        var table = new Table(
                10, 3L, 1, "public", "stations", "TABLE", "描述", "场站", "采集", 3, 1, false, false, false, "IN_PROGRESS");
        var input = new GovernanceTableQuery();
        input.setKeyword("  站  ");
        input.setPendingKind("COLUMN");
        when(reads.tables(any(), eq(1L), eq(2L), eq(2L), eq(false), eq("站"), eq(""), isNull(), eq("COLUMN"), eq(true)))
                .thenAnswer(call -> {
                    // 使用实际请求页，模拟分页插件写入的总数与记录。
                    var page = call.<Page<Table>>getArgument(0);
                    page.setTotal(1);
                    return page.setRecords(List.of(table));
                });
        var result = queries.tables(1, input);
        assertThat(result.getCurrentSnapshotId()).isEqualTo("2");
        var row = result.getPage().getItems().get(0);
        assertThat(row.getQualifiedName()).isEqualTo("public.stations");
        assertThat(row.getPendingKinds()).containsExactly("TABLE", "COLUMN");
        input.setSortBy("unknown");
        assertThatThrownBy(() -> queries.tables(1, input)).isInstanceOf(BizIllegalException.class);
        input.setProgress("INVALID");
        assertThatThrownBy(() -> queries.tables(1, input)).hasMessageContaining("筛选状态");
    }

    /**
     * 字段导航沿用目录原生列身份，无法访问的筛选状态不能查询。
     */
    @Test
    void reportsPendingColumnsAgainstTheFrozenObject() {
        var input = new GovernanceColumnQuery();
        input.setStatus("PENDING");
        when(reads.columns(any(), eq(1L), eq(3L), eq(4L), eq(""), eq("PENDING")))
                .thenAnswer(call -> {
                    var page = call.<Page<Column>>getArgument(0);
                    page.setTotal(1);
                    return page.setRecords(
                            List.of(new Column(5, 6, "number", "varchar", false, "编号", true, true, "DRAFT")));
                });
        var match = queries.columns(1, 3, input).getItems().get(0);
        assertThat(match.isBlocked()).isTrue();
        assertThat(match.getStructureBasis().getColumnRevisionId()).isEqualTo("6");
        assertThat(match.getTarget()).isEqualTo(field.target().view());
        input.setStatus("UNKNOWN");
        assertThatThrownBy(() -> queries.columns(1, 3, input)).isInstanceOf(BizIllegalException.class);
    }
}
