package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.module.datasource.mapper.CatalogMapper.Observation;
import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.service.GovernanceCatalog.Fact;
import com.dataocean.module.datasource.service.SourceStructureChanged;
import com.dataocean.module.datasource.source.SourceMetadata.Key;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.datasource.source.SourceMetadata.Structure;
import com.dataocean.module.governance.entity.po.GovernanceImpactPO;
import com.dataocean.module.governance.entity.po.GovernanceItemPO;
import com.dataocean.module.governance.service.GovernanceTarget;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/**
 * 同一对象重新核实后对照两侧实际主键、依赖和字段，不把短暂不可见误判为删除。
 */
class GovernanceStructureRecoveryTest extends GovernanceWorkflowFixture {

    /**
     * 按稳定身份给每个条目分配不同编号，使误关联能够被发现。
     */
    private void project(String kind, String attribute, Entry before, Entry after) {
        var resolver = mock(GovernanceEntries.class);
        var service = new GovernanceImpacts(
                catalog,
                notes,
                evidence,
                resolver,
                reads,
                items,
                revisions,
                impactRows,
                changes,
                controls,
                events,
                json);
        var event = new SourceStructureChanged(1L, "sample", 31L);
        var fact = new Fact(
                31L,
                kind,
                "OBJECT",
                attribute,
                after.id(),
                before.id(),
                1L,
                2L,
                41L,
                42L,
                null,
                null,
                LocalDateTime.now());
        when(catalog.facts(event)).thenReturn(List.of(fact));
        when(catalog.observed(1L, 41L)).thenReturn(before);
        when(catalog.observed(1L, 42L)).thenReturn(after);
        when(resolver.ensure(any(), anyInt())).thenAnswer(call -> {
            GovernanceTarget target = call.getArgument(0);
            var value = new GovernanceItemPO();
            value.setSourceId(1L);
            value.setId(target.isColumn() ? target.target() : target.object());
            value.setObjectId(target.object());
            value.setKind(target.kind());
            value.setTargetId(target.target());
            return value;
        });
        when(items.selectById(anyLong())).thenAnswer(call -> {
            var value = new GovernanceItemPO();
            value.setSourceId(1L);
            value.setId(call.getArgument(0));
            return value;
        });
        service.structureChanged(event);
    }

    /**
     * 目录键和字段均取自对应观察，不能将新主键映回旧字段。
     */
    private Entry observed(String key, List<Column> columns) {
        var ref = new ObjectRef("db", "s", "sample", "TABLE", null, "1", null);
        var primary = new Key("pk", key, 1, null, null, true);
        var shape = new Structure(ref, List.of(), List.of(primary), List.of(), List.of());
        var observation = new Observation(1, 2, 3L, 4L, null, null, null, shape, null);
        return new Entry(3, 1, false, observation, columns);
    }

    /**
     * 确认为同一对象后，新列、消失列与发生修订的列分别进入不同的办理路径。
     */
    @Test
    void comparesActualColumnIdentitiesWhenVisibilityReturns() {
        var before = observed(
                "code",
                List.of(
                        new Column(5, 1, "code", "int", false, null, 1),
                        new Column(6, 1, "prior", "int", true, null, 2)));
        var after = observed(
                "code",
                List.of(
                        new Column(5, 2, "code", "bigint", false, null, 1),
                        new Column(7, 2, "added", "int", true, null, 2)));
        project("IDENTITY_UNCERTAIN", "IDENTITY", before, after);
        var capture = ArgumentCaptor.forClass(GovernanceImpactPO.class);
        verify(impactRows, times(4)).insert(capture.capture());
        assertThat(capture.getAllValues())
                .extracting(row -> row.getItemId() + "/" + row.getImpactKind())
                .containsExactlyInAnyOrder("3/RECHECK", "5/RECHECK", "6/REMOVAL", "7/NEW_ITEM");
        verify(controls).forbid(6L);
        verify(controls, never()).forbid(5L);
        verify(catalog).link(31L, "USAGE_CONTROL", 6L);
    }

    /**
     * 主键成员发生替换时表说明及新旧键字段都要复核，索引能力变化本身不构成删除。
     */
    @ParameterizedTest
    @ValueSource(strings = {"CONSTRAINT", "INDEX_CAPABILITY", "COMMENT"})
    void distinguishesActualKeyChangeFromMetadataCapability(String attribute) {
        var columns = List.of(
                new Column(5, 1, "first", "int", false, null, 1), new Column(6, 1, "second", "int", false, null, 2));
        project("ATTRIBUTE_CHANGED", attribute, observed("first", columns), observed("second", columns));
        if ("INDEX_CAPABILITY".equals(attribute)) {
            verify(impactRows, never()).insert(any(GovernanceImpactPO.class));
        } else {
            verify(catalog).link(31L, "GOVERNANCE_ITEM", 3L);
            if ("CONSTRAINT".equals(attribute)) {
                verify(catalog).link(31L, "GOVERNANCE_ITEM", 5L);
                verify(catalog).link(31L, "GOVERNANCE_ITEM", 6L);
            } else {
                verify(reads).structuralDependents(1L, 3L, null);
            }
        }
        verifyNoInteractions(controls);
    }
}
