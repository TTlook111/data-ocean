package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.service.GovernanceCatalog.Fact;
import com.dataocean.module.datasource.service.GovernanceNotes.Note;
import com.dataocean.module.datasource.service.SourceNoteChanged;
import com.dataocean.module.datasource.service.SourceStructureChanged;
import com.dataocean.module.governance.entity.po.GovernanceEvidencePO;
import com.dataocean.module.governance.entity.po.GovernanceImpactPO;
import com.dataocean.module.governance.entity.po.GovernanceNoteChangePO;
import com.dataocean.module.governance.entity.po.GovernanceRevisionPO;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

/**
 * 从采集及说明变更入口核对受影响对象、禁止时点和知识办理阶段。
 */
class GovernanceImpactProjectionTest extends GovernanceWorkflowFixture {

    /**
     * 同一列保持物理身份，只改变来源声明和修订号。
     */
    private Entry snapshot(long revision, String type) {
        var value = new Column(5, revision, "number", type, false, "编号", 1);
        return new Entry(3, 1, false, field.entry().observation(), List.of(value));
    }

    /**
     * 目录差异对应真实的两侧观察，不能使用当前名字反推旧身份。
     */
    private void project(String oldType, String newType, String kind, String attribute) {
        var event = new SourceStructureChanged(1, "inspection", 23L);
        var name = "{\"name\":\"number\"}";
        var fact = new Fact(23, kind, "COLUMN", attribute, 3L, 3L, 1, 2, 40L, 41L, name, name, LocalDateTime.now());
        when(catalog.facts(event)).thenReturn(List.of(fact));
        when(catalog.observed(1, 40L)).thenReturn(snapshot(4, oldType));
        when(catalog.observed(1, 41L)).thenReturn(snapshot(6, newType));
        when(controls.version(8)).thenReturn(2);
        impacts.structureChanged(event);
    }

    /**
     * 显示宽度可变化，实际数值范围缩小或负数不再可存时必须禁止原字段。
     */
    @ParameterizedTest
    @CsvSource({
        "bigint,integer,true",
        "int unsigned,int,true",
        "int,bigint unsigned,true",
        "mediumint unsigned,smallint unsigned,true",
        "int(11),int(4),false",
        "tinyint(1) unsigned,smallint,false",
        "INT(11) UNSIGNED ZEROFILL,int(11),true",
        "smallint unsigned,int,false",
        "int unsigned,bigint,false",
        "integer,bigint,false",
        "varchar(16),varchar(8),true",
        "varchar(8),varchar(32),false",
        "'decimal(10,2)','decimal(10,4)',true",
        "'numeric(12,4)','numeric(14,2)',true",
        "'decimal(12,2)','decimal(16,4)',false",
        "timestamp,text,true"
    })
    void blocksOnlyProvenNarrowing(String before, String after, boolean incompatible) {
        project(before, after, "COLUMN_CHANGED", "NATIVE_TYPE");
        var change = ArgumentCaptor.forClass(GovernanceImpactPO.class);
        verify(impactRows).insert(change.capture());
        assertThat(change.getValue().getImpactKind()).isEqualTo("RECHECK");
        assertThat(change.getValue().getBaselineRevisionId()).isEqualTo(9L);
        assertThat(item.getVersion()).isEqualTo(4);
        if (incompatible) {
            // 只有确定不兼容时才额外禁止并通知使用方。
            verify(controls).forbid(8);
            verify(catalog).link(23, "USAGE_CONTROL", 8);
            verify(outbox).append(any());
        } else {
            verifyNoInteractions(controls, outbox);
        }
    }

    /**
     * 同一删除事件再次到达不能重复追加影响或使用控制。
     */
    @Test
    void suppressesRepeatedRemovalAndIgnoresOrdinalOnlyChange() {
        project("int", "int", "COLUMN_CHANGED", "ORDINAL");
        verify(impactRows, never()).insert(any(GovernanceImpactPO.class));
        project("int", "int", "COLUMN_REMOVED", "TYPE");
        var removed = ArgumentCaptor.forClass(GovernanceImpactPO.class);
        verify(impactRows).insert(removed.capture());
        assertThat(removed.getValue().getImpactKind()).isEqualTo("REMOVAL");
        when(impactRows.selectOne(any())).thenReturn(removed.getValue());
        when(controls.recorded(8, 23)).thenReturn(true);
        project("int", "int", "COLUMN_REMOVED", "TYPE");
        verify(controls).forbid(8);
        verify(impactRows).insert(any(GovernanceImpactPO.class));
    }

    /**
     * 标题变化不能使正文引用失效，同一项不同位置受影响时也只生成一个待办。
     */
    @Test
    void checksOnlyTheCitedPortionOfTheOriginalNote() {
        var before = new Note(11, 12, 1, "规定", "按日统计", List.of());
        var title = new Note(11, 13, 2, "改名", "按日统计", List.of());
        var revised = new Note(11, 14, 3, "改名", "按月统计", List.of());
        when(notes.revision(1, 11, 12)).thenReturn(before);
        when(notes.revision(1, 11, 13)).thenReturn(title);
        when(notes.revision(1, 11, 14)).thenReturn(revised);
        impacts.noteChanged(new SourceNoteChanged(1, 11, 2, 12, 13L));
        verifyNoInteractions(changes);
        var ref = new GovernanceEvidencePO();
        ref.setItemRevisionId(10L);
        ref.setNoteRevisionId(12L);
        ref.setLocation("{\"section\":\"BODY\",\"start\":0,\"end\":2}");
        var revision = new GovernanceRevisionPO();
        revision.setItemId(8L);
        when(revisions.selectById(10L)).thenReturn(revision);
        when(reads.currentNoteReferences(1, 11)).thenReturn(List.of(ref, ref));
        when(reads.hasUnmappedNoteUse(1, 11)).thenReturn(true);
        when(changes.insert(any(GovernanceNoteChangePO.class))).thenAnswer(call -> {
            // 模拟数据库为这次真实变更分配的身份。
            call.<GovernanceNoteChangePO>getArgument(0).setId(33L);
            return 1;
        });
        impacts.noteChanged(new SourceNoteChanged(1, 11, 3, 12, 14L));
        var delta = ArgumentCaptor.forClass(GovernanceNoteChangePO.class);
        verify(changes).insert(delta.capture());
        assertThat(delta.getValue().getMappingState()).isEqualTo("NEEDS_MAPPING");
        var linked = ArgumentCaptor.forClass(GovernanceImpactPO.class);
        verify(impactRows).insert(linked.capture());
        assertThat(linked.getValue().getNoteChangeId()).isEqualTo(33);
    }

    /**
     * 治理办结不等于必要文档已经完成撤下或更新，只有终态才释放来源。
     */
    @Test
    void distinguishesGovernanceFromRemainingKnowledgeWork() {
        var record = new GovernanceImpactPO();
        record.setId(70L);
        record.setItemId(8L);
        record.setStructureChangeId(23L);
        record.setImpactKind("RECHECK");
        record.setState("PENDING");
        assertThat(impacts.stage(List.of(record), false)).isEqualTo("PENDING_GOVERNANCE");
        when(impactRows.selectList(any())).thenReturn(List.of(record));
        impacts.started(1, 8);
        record.setState("IN_PROGRESS");
        assertThat(impacts.stage(List.of(record), false)).isEqualTo("GOVERNANCE_IN_PROGRESS");
        assertThat(impacts.resolve(item, 88, false, true)).containsExactly("70");
        record.setState("REVIEWED");
        record.setKnowledgeRequired(true);
        assertThat(impacts.stage(List.of(record), false)).isEqualTo("KNOWLEDGE_IN_PROGRESS");
        when(impactRows.update(any())).thenReturn(1, 0);
        when(impactRows.selectById(70L)).thenReturn(record);
        record.setKnowledgeCompletedAt(LocalDateTime.now());
        impacts.finishWithdrawal(1, 70, 90);
        impacts.finishWithdrawal(1, 70, 90);
        verify(catalog).link(23, "KNOWLEDGE_WORK", 90);
        assertThat(impacts.stage(List.of(record), false)).isEqualTo("COMPLETED");
        assertThat(impacts.stage(List.of(record), true)).isEqualTo("GOVERNANCE_IN_PROGRESS");
    }
}
