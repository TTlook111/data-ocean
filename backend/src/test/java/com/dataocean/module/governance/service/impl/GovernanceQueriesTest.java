package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.governance.entity.po.GovernanceItemPO;
import com.dataocean.module.governance.entity.po.GovernanceRevisionPO;
import com.dataocean.module.governance.mapper.GovernanceControlMapper;
import com.dataocean.module.governance.mapper.GovernanceGapMapper;
import com.dataocean.module.governance.mapper.GovernanceKnowledgeMapper;
import com.dataocean.module.governance.mapper.GovernanceRevisionMapper;
import com.dataocean.module.governance.service.DefinitionReview;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.governance.service.impl.GovernanceEntries.Context;
import com.dataocean.module.iam.service.PermissionService;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import tools.jackson.databind.json.JsonMapper;

/**
 * 核验知识只读取当前确认，页面办理权限和展示证据不参与生产核验。
 */
@ExtendWith(MockitoExtension.class)
class GovernanceQueriesTest {
    /**
     * 真实确认判定。
     */
    @InjectMocks
    private GovernanceQueries queries;

    /**
     * 实际使用限制包含父表禁止。
     */
    @Mock
    private GovernanceControlMapper controls;

    /**
     * 技术变更待核实状态。
     */
    @Mock
    private GovernanceImpacts impacts;

    /**
     * 业务缺口。
     */
    @Mock
    private GovernanceGapMapper gaps;

    /**
     * 只允许读取已确认修订。
     */
    @Mock
    private GovernanceRevisionMapper revisions;

    /**
     * 治理页面动作权限不得影响已确认事实的装配。
     */
    @Mock
    private PermissionService permissions;

    /**
     * 授权后按当前目录读取对应目标。
     */
    @Mock
    private GovernanceCatalog catalog;

    /**
     * 包含未物化条目的实际业务视图。
     */
    @Mock
    private GovernanceEntries entries;

    /**
     * 缺项和不适用状态沿用 Python 回执。
     */
    @Mock
    private GovernanceContent content;

    /**
     * 未有修订时提供明确空对象。
     */
    @Spy
    private JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 目录字段还没有草稿时，也须沿用条目读取权限并给出可追踪的反馈。
     */
    @Test
    void reportsCoverageWithoutInventingARevision() {
        var current = GovernanceGenerationTasksTest.columnContext(null);
        var source = mock(Source.class);
        when(catalog.source(1, false)).thenReturn(source);
        when(entries.get(source, current.target())).thenReturn(current);
        when(content.assess(true, "varchar", json.mapper().createObjectNode(), "编号", false))
                .thenReturn(new DefinitionReview.ContentDecision(
                        List.of(DefinitionReview.Missing.meaning), List.of("nullMeaning")));
        var result = queries.coverage(current.target());
        verify(permissions).require("governance.view");
        assertThat(result.getRevisionId()).isNull();
        assertThat(result.getMissing()).containsExactly("meaning");
        assertThat(result.getNotApplicable()).containsExactly("nullMeaning");
    }

    /**
     * 每次批量核验都要读取现行资格，缺失或已切换的正文不得沿用旧确认。
     */
    @Test
    void rejectsMissingOrReplacedBatchRevision() {
        var reads = mock(GovernanceKnowledgeMapper.class);
        var entries = mock(GovernanceEntries.class);
        var knowledge = new GovernanceKnowledge(reads, entries, queries, null, null);
        var source = mock(Source.class);
        when(source.id()).thenReturn(1L);
        var field = GovernanceTarget.column(1, 2, 3);
        var item = new GovernanceItemPO();
        item.setId(4L);
        item.setHeadRevisionId(7L);
        item.setLastConfirmedRevisionId(7L);
        var entry = new Context(field, null, null, item, "AVAILABLE", 0);
        when(entries.reader(source, List.of(field))).thenReturn(key -> entry);
        var changed = new GovernanceRevisionPO();
        changed.setId(8L);
        changed.setItemId(4L);
        when(reads.availableRevisions(1L, List.of(4L))).thenReturn(List.of()).thenReturn(List.of(changed));
        // 重复章节只核验一次，同一条目在下一次授权边界重新取证。
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThatThrownBy(() -> knowledge.requireAll(source, List.of(field, field)))
                    .isInstanceOf(BizIllegalException.class);
        }
    }

    /**
     * 逐次改变实时生产资格，不能跨核验复用上一次放行结果。
     */
    @Test
    void rechecksConfirmedDefinitionWithoutBuildingManagementActions() {
        var item = new GovernanceItemPO();
        item.setId(4L);
        item.setHeadRevisionId(7L);
        item.setLastConfirmedRevisionId(7L);
        var field = GovernanceTarget.column(1, 2, 3);
        var entry = new Context(field, null, null, item, "AVAILABLE", 0);
        var revision = new GovernanceRevisionPO();
        when(revisions.selectById(7L)).thenReturn(revision);
        assertThat(queries.confirmedForKnowledge(entry, false)).isSameAs(revision);

        // 拒绝禁止、待核实、草稿、业务缺口和不可用来源，回退仅豁免使用禁止。
        when(controls.blocked(1, 2, "COLUMN", 3)).thenReturn(true);
        assertThat(queries.confirmedForKnowledge(entry, false)).isNull();
        assertThat(queries.confirmedForKnowledge(entry, true)).isSameAs(revision);
        when(controls.blocked(1, 2, "COLUMN", 3)).thenReturn(false);
        when(impacts.open(4L)).thenReturn(true, false);
        assertThat(queries.confirmedForKnowledge(entry, true)).isNull();
        item.setHeadRevisionId(8L);
        assertThat(queries.confirmedForKnowledge(entry, false)).isNull();
        item.setHeadRevisionId(7L);
        when(gaps.exists(any())).thenReturn(true);
        assertThat(queries.confirmedForKnowledge(entry, false)).isNull();
        assertThat(queries.confirmedForKnowledge(new Context(field, null, null, item, "REMOVED", 0), true))
                .isNull();
        verifyNoInteractions(permissions);
    }
}
