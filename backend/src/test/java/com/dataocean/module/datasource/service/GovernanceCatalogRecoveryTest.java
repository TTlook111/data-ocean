package com.dataocean.module.datasource.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.datasource.entity.dto.RuntimePolicyDTO;
import com.dataocean.module.datasource.entity.dto.SourceConfigurationDTO;
import com.dataocean.module.datasource.entity.po.CatalogObjectPO;
import com.dataocean.module.datasource.entity.po.CollectionSnapshotPO;
import com.dataocean.module.datasource.entity.po.DatasourcePO;
import com.dataocean.module.datasource.mapper.CatalogMapper;
import com.dataocean.module.datasource.mapper.CatalogMapper.Observation;
import com.dataocean.module.datasource.mapper.CatalogObjectMapper;
import com.dataocean.module.datasource.mapper.CollectionSnapshotMapper;
import com.dataocean.module.datasource.mapper.DatasourceMapper;
import com.dataocean.module.datasource.mapper.DatasourceMapper.RevisionRow;
import com.dataocean.module.datasource.mapper.GovernanceCatalogMapper;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 目录恢复时保留各自的范围修订，只向治理提供身份已确认且仍有效的对象。
 */
class GovernanceCatalogRecoveryTest {
    /**
     * 来源当前配置。
     */
    private final DatasourceMapper sources = mock(DatasourceMapper.class);

    /**
     * 最近成功快照。
     */
    private final CollectionSnapshotMapper snapshots = mock(CollectionSnapshotMapper.class);

    /**
     * 稳定对象观测。
     */
    private final CatalogMapper catalog = mock(CatalogMapper.class);

    /**
     * 对象归属和有效性。
     */
    private final CatalogObjectMapper objects = mock(CatalogObjectMapper.class);

    /**
     * 未核实的结构变化。
     */
    private final GovernanceCatalogMapper changes = mock(GovernanceCatalogMapper.class);

    /**
     * 治理可见目录。
     */
    private final GovernanceCatalog governance = new GovernanceCatalog(sources, snapshots, catalog, objects, changes);

    /**
     * 已调整范围的来源。
     */
    private final DatasourcePO source = new DatasourcePO();

    /**
     * 原快照成功时刻。
     */
    private final LocalDateTime at = LocalDateTime.of(2026, 3, 1, 2, 0);
    /**
     * 数据源切换范围后保留上一次成功快照的真实配置。
     */
    @BeforeEach
    void prepare() {
        source.setId(7L);
        source.setCurrentConnectionRevisionId(5L);
        source.setCurrentSnapshotId(10L);
        source.setScopeChangedAt(at.plusMinutes(5));
        when(sources.lock(7L)).thenReturn(source);
        when(sources.get(7L)).thenReturn(source);
        when(sources.lockForRead(7L)).thenReturn(source);
        when(sources.revision(7L, 5L)).thenReturn(revision("current"));
        when(sources.revision(7L, 4L)).thenReturn(revision("previous"));
        var snapshot = new CollectionSnapshotPO();
        snapshot.setConfigRevisionId(4L);
        snapshot.setCommittedAt(at);
        when(snapshots.selectById(10L)).thenReturn(snapshot);
    }

    /**
     * 配置范围由单个独立的命名空间标识。
     */
    private RevisionRow revision(String schema) {
        var config = new SourceConfigurationDTO();
        config.setDatabaseType("POSTGRESQL");
        config.setSchemas(List.of(schema));
        return new RevisionRow(1L, 1, 2L, config, new RuntimePolicyDTO(), new byte[] {1});
    }

    /**
     * 提供带有稳定对象身份的同版观测。
     */
    private Observation row(long id) {
        var observed = new Observation(10L + id, 10L, id, 51L, null, null, null, null, at);
        var object = new CatalogObjectPO();
        object.setSourceId(7L);
        object.setId(id);
        object.setGeneration(1);
        when(objects.selectById(id)).thenReturn(object);
        when(catalog.object(7L, 10L, id, 5L, true, false)).thenReturn(observed);
        return observed;
    }

    /**
     * 新范围只有采集成功才可消除待复核状态，历史范围仍可准确回读。
     */
    @Test
    void comparesConfiguredAndCommittedScopeAtSnapshotTime() {
        var changed = governance.source(7L, true);
        assertThat(changed.scopePending()).isTrue();
        assertThat(changed.effectiveScope().getSchemas()).containsExactly("current");
        assertThat(changed.snapshotScope().getSchemas()).containsExactly("previous");
        assertThat(governance.lockConnectionRevisionForRead(7L)).isEqualTo(5L);
        source.setScopeChangedAt(at);
        assertThat(governance.source(7L, false).scopePending()).isFalse();
        source.setCurrentSnapshotId(null);
        var empty = governance.source(7L, false);
        assertThat(empty.scopePending()).isTrue();
        assertThat(governance.current(empty, 11L)).isNull();
        assertThat(governance.peers(empty, 11L, 10)).isEmpty();
    }

    /**
     * 候选过滤排除自身、未核实变化、重复身份和已退役对象。
     */
    @Test
    void removesUnavailableNeighborsAndKeepsHistoricalReference() {
        var anchor = row(11L);
        var available = row(12L);
        var pending = row(13L);
        var retired = row(14L);
        objects.selectById(14L).setRetiredAt(at);
        when(changes.pending(7L, 13L)).thenReturn(1);
        when(catalog.members(10L)).thenReturn(List.of(retired, available, pending, available, anchor));
        var current = governance.source(7L, false);
        assertThat(governance.peers(current, 11L, 10)).extracting(Entry::id).containsExactly(12L);
        when(changes.lastObservation(7L, 14L, null)).thenReturn(24L);
        when(catalog.object(7L, null, 24L, 0L, false, true)).thenReturn(retired);
        assertThat(governance.historical(7L, 14L, null).retired()).isTrue();
        objects.selectById(12L).setSourceId(8L);
        assertThatThrownBy(() -> governance.current(current, 12L)).isInstanceOf(BizIllegalException.class);
    }
}
