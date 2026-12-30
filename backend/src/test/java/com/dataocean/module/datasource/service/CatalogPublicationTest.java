package com.dataocean.module.datasource.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.infrastructure.SecretKeyProvider;
import com.dataocean.module.datasource.entity.po.CollectionSnapshotPO;
import com.dataocean.module.datasource.entity.po.CollectionTaskPO;
import com.dataocean.module.datasource.entity.po.DatasourcePO;
import com.dataocean.module.datasource.mapper.CatalogMapper;
import com.dataocean.module.datasource.mapper.CatalogMapper.LostAccess;
import com.dataocean.module.datasource.mapper.CatalogMapper.Observation;
import com.dataocean.module.datasource.mapper.CollectionMapper;
import com.dataocean.module.datasource.source.SourceMetadata.Field;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.datasource.source.SourceMetadata.Structure;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;

/**
 * 验证目录发布时对象身份、恢复证据和成功事件的一致性。
 */
class CatalogPublicationTest {
    /**
     * 候选目录和变化证据。
     */
    final CatalogMapper catalog = mock(CatalogMapper.class);

    /**
     * 任务终态。
     */
    final CollectionMapper tasks = mock(CollectionMapper.class);

    /**
     * 提交前生成的通知。
     */
    final DatasourceEvents events = mock(DatasourceEvents.class);

    /**
     * 模拟已有定义指纹的比较。
     */
    final SecretKeyProvider signatures = mock(SecretKeyProvider.class);

    /**
     * 已有可用目录的来源。
     */
    final DatasourcePO source = new DatasourcePO();

    /**
     * 生成本次候选的任务。
     */
    final CollectionTaskPO task = new CollectionTaskPO();

    /**
     * 使用实际差异比较和证据序列化。
     */
    final CatalogPublication publication = new CatalogPublication(
            catalog,
            tasks,
            events,
            signatures,
            new JsonCodec(JsonMapper.builder().build()));
    /**
     * 将候选快照与最近的同范围成功快照对比。
     */
    @BeforeEach
    void prepare() {
        source.setId(7L);
        source.setCurrentSnapshotId(10L);
        task.setId("t");
        task.setSourceId(7L);
        var snapshot = new CollectionSnapshotPO();
        snapshot.setId(11L);
        when(tasks.snapshot("t")).thenReturn(snapshot);
        when(tasks.finishSuccess(task)).thenReturn(true);
        when(catalog.comparable(7L, 11L)).thenReturn(10L);
    }

    /**
     * 模拟数据库中尚未绑定目录对象的候选与带有稳定身份的历史观测。
     */
    private Observation observation(boolean historical, String name, String identity, Field... fields) {
        var ref = new ObjectRef("db", "s", name, "TABLE", null, identity, null);
        var structure = new Structure(ref, List.of(fields), List.of(), List.of(), List.of());
        return new Observation(
                historical ? 1L : 2L,
                historical ? 10L : 11L,
                historical ? 31L : null,
                historical ? 41L : null,
                null,
                name.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                new byte[] {1},
                structure,
                null);
    }

    /**
     * 新增对象没有历史身份，按对象查询变化依赖发布时刚刚分配的标识。
     */
    @Test
    void linksAdditionToNewObject() {
        var next = observation(false, "sample", null);
        when(catalog.members(11L)).thenReturn(List.of(next));
        when(catalog.newObject(7L, null, 1, null)).thenReturn(32L);
        when(catalog.newRevision(32L, next, null)).thenReturn(42L);

        publication.publish(source, task);

        verify(catalog).bind(2L, 32L, 42L, null);
        verify(catalog)
                .change(
                        eq(task),
                        eq(10L),
                        eq(11L),
                        isNull(),
                        argThat(row -> Long.valueOf(32L).equals(row.objectId())
                                && Long.valueOf(42L).equals(row.revisionId())),
                        eq("OBJECT_ADDED"),
                        eq("EXISTENCE"),
                        eq("OBJECT"),
                        isNull(),
                        eq("\"sample\""),
                        anyString(),
                        any(),
                        eq(false));
        verify(catalog).publish(7L, 11L, 10L, 10L, "CHANGES_FOUND", 1L);
    }

    /**
     * 有稳定源端身份时重命名与字段变化均应指向同一目录对象。
     */
    @Test
    void keepsRenameAndFieldEvidenceOnSameObject() {
        var prior = observation(true, "old", "oid", new Field("value", "INT", false, null, false, null, 1));
        var next = observation(false, "new", "oid", new Field("value", "BIGINT", true, null, false, null, 1));
        when(catalog.members(10L)).thenReturn(List.of(prior));
        when(catalog.members(11L)).thenReturn(List.of(next));
        when(catalog.newRevision(31L, next, prior)).thenReturn(42L);

        publication.publish(source, task);

        verify(catalog, times(3))
                .change(
                        eq(task),
                        eq(10L),
                        eq(11L),
                        eq(prior),
                        argThat(row -> Long.valueOf(31L).equals(row.objectId())),
                        anyString(),
                        anyString(),
                        anyString(),
                        any(),
                        any(),
                        any(),
                        any(),
                        eq(false));
        verify(catalog).publish(7L, 11L, 10L, 10L, "CHANGES_FOUND", 3L);
        verify(events).catalog(7L, 11L, 0);
    }

    /**
     * 同名对象恢复时，只有稳定身份匹配才能直接沿用历史修订。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void restoresOnlyProvenIdentity(boolean proven) {
        var lost = new LostAccess(8L, 1L, "PENDING", 1);
        var prior = observation(true, "sample", "oid");
        var next = observation(false, "sample", proven ? "oid" : null);
        when(catalog.unresolvedAccess(7L, 11L)).thenReturn(List.of(lost));
        when(catalog.object(7L, null, 1L, 0, false, true)).thenReturn(prior);
        when(catalog.members(11L)).thenReturn(List.of(next));
        when(signatures.matches(prior.definitionDigest(), next.definitionDigest()))
                .thenReturn(true);
        when(catalog.change(
                        eq(task),
                        eq(10L),
                        eq(11L),
                        eq(prior),
                        eq(next),
                        eq("IDENTITY_UNCERTAIN"),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        eq(true)))
                .thenReturn(9L);

        publication.publish(source, task);

        if (proven) {
            // 恢复后继续使用已有修订，避免虚构结构变化。
            verify(catalog).restored(7L, lost, 11L, 2L);
            verify(catalog).bind(2L, 31L, 41L, null);
            verify(catalog).publish(7L, 11L, 10L, 10L, "NO_CHANGE", 0L);
        } else {
            // 缺失稳定身份时保留核实入口。
            verify(catalog, never()).restored(anyLong(), any(), anyLong(), anyLong());
            verify(catalog).bind(2L, null, null, 9L);
        }
    }

    /**
     * 并发取消赢得终态时向外抛出冲突，让调用事务整体回滚。
     */
    @Test
    void rejectsPublicationWhenTaskAlreadyEnded() {
        when(tasks.finishSuccess(task)).thenReturn(false);

        assertThatThrownBy(() -> publication.publish(source, task)).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(events);
    }
}
