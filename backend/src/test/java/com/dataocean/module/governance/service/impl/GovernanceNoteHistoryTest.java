package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.PageQuery;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.datasource.service.GovernanceNotes.Note;
import com.dataocean.module.governance.entity.po.GovernanceImpactPO;
import com.dataocean.module.governance.entity.po.GovernanceNoteChangePO;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 资料变更记录必须按当前权限隐藏原件信息，同时保留复核阶段和对象身份。
 */
class GovernanceNoteHistoryTest extends GovernanceWorkflowFixture {
    /**
     * 业务资料的历史变更。
     */
    private final GovernanceNoteChangePO change = new GovernanceNoteChangePO();

    /**
     * 对应字段的影响记录。
     */
    private final GovernanceImpactPO impact = new GovernanceImpactPO();
    /**
     * 使用真实分页转换，资料与影响分别读取。
     */
    @BeforeEach
    void prepare() {
        change.setId(11L);
        change.setSourceId(1L);
        change.setNoteId(12L);
        change.setVersion(4);
        change.setBeforeRevisionId(21L);
        change.setAfterRevisionId(22L);
        change.setOccurredAt(LocalDateTime.of(2026, 1, 1, 2, 0));
        change.setMappingState("MAPPED");
        when(changes.selectById(11L)).thenReturn(change);
        when(changes.selectPage(any(Page.class), any())).thenAnswer(call -> {
            Page<GovernanceNoteChangePO> page = call.getArgument(0);
            page.setTotal(1);
            page.setRecords(List.of(change));
            return page;
        });
        impact.setId(31L);
        impact.setItemId(8L);
        impact.setNoteChangeId(11L);
        impact.setState("PENDING");
        when(impactRows.selectList(any())).thenReturn(List.of(impact));
        when(catalog.historical(1L, 3L, 5L)).thenReturn(field.entry());
    }

    /**
     * 发生失权后回读，不允许从主记录或子影响反推出标题和修订号。
     */
    @Test
    void redactsNoteIdentityAndBothRevisionsAfterRevocation() {
        when(permissions.has("business-notes.view")).thenReturn(true);
        when(notes.revision(1L, 12L, 21L)).thenReturn(new Note(12L, 21L, 1, "旧标题", "旧版本", List.of()));
        when(notes.revision(1L, 12L, 22L)).thenReturn(new Note(12L, 22L, 2, "新标题", "新版本", List.of()));
        var view = queries.noteChanges(1L, 12L, new PageQuery()).getItems().get(0);
        verify(permissions).require("business-notes.view");
        assertThat(view.getStage()).isEqualTo("PENDING_GOVERNANCE");
        assertThat(view.getOrigin().getBeforeRevision()).isEqualTo(1);
        assertThat(view.getOrigin().getAfterRevision()).isEqualTo(2);
        assertThat(view.getTargets().get(0).getOrigin().getNoteTitle()).isEqualTo("新标题");

        // 撤下后只保留历史标题，不创造一个后续修订。
        change.setAfterRevisionId(null);
        var withdrawn = queries.note(change);
        assertThat(withdrawn.getOrigin().getAfterRevision()).isNull();
        assertThat(withdrawn.getOrigin().getNoteTitle()).isEqualTo("旧标题");
        when(permissions.has("business-notes.view")).thenReturn(false);
        clearInvocations(notes);
        var restricted = queries.note(change);
        assertThat(restricted.getOrigin()).isNull();
        assertThat(restricted.getTargets().get(0).getOrigin()).isNull();
        verifyNoInteractions(notes);
    }

    /**
     * 结构证据单独核权，缺少历史观察时保留字段类型和已确认结论。
     */
    @Test
    void showsStructureOnlyToAuthorizedReaders() {
        impact.setNoteChangeId(null);
        impact.setStructureChangeId(51L);
        impact.setConfirmationId(71L);
        when(catalog.historical(1L, 3L, 5L)).thenReturn(null);
        when(permissions.has("collections.view")).thenReturn(false, true);
        var restricted = queries.note(change).getTargets().get(0);
        assertThat(restricted.getOrigin()).isNull();
        assertThat(restricted.getTargetName()).isEqualTo("字段");
        var visible = queries.note(change).getTargets().get(0);
        assertThat(visible.getOrigin().getChangeId()).isEqualTo("51");
        assertThat(visible.getConfirmationId()).isEqualTo("71");
    }

    /**
     * 无说明权限时拒绝具体资料的定位查询。
     */
    @Test
    void refusesSpecificHistoryBeforeReadingRows() {
        doThrow(BizIllegalException.denied()).when(permissions).require("business-notes.view");
        assertThatThrownBy(() -> queries.noteChanges(1L, 12L, new PageQuery())).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(changes, notes);
    }
}
