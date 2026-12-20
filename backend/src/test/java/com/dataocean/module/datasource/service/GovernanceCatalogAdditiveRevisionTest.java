package com.dataocean.module.datasource.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import com.dataocean.module.datasource.mapper.CatalogMapper;
import com.dataocean.module.datasource.mapper.CatalogMapper.Observation;
import com.dataocean.module.datasource.mapper.CatalogObjectMapper;
import com.dataocean.module.datasource.mapper.CollectionSnapshotMapper;
import com.dataocean.module.datasource.mapper.DatasourceMapper;
import com.dataocean.module.datasource.mapper.GovernanceCatalogMapper;
import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.source.SourceMetadata.Field;
import com.dataocean.module.datasource.source.SourceMetadata.Key;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.datasource.source.SourceMetadata.Structure;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 区分无关新增字段与实际原依赖变化，保留关联键和对象身份的安全边界。
 */
class GovernanceCatalogAdditiveRevisionTest {

    /**
     * 使用同一稳定对象的不可变成功观察模拟采集产生的新修订。
     */
    private Entry entry(long revision, List<Field> fields, List<Column> columns, List<Key> keys) {
        var object = new ObjectRef("business", "", "events", "TABLE", "", null, null);
        var structure = new Structure(object, fields, keys, List.of(), List.of());
        return new Entry(
                12L,
                1,
                false,
                new Observation(revision, revision, 12L, revision, null, null, null, structure, null),
                columns);
    }

    /**
     * 新增列保持原依据，任意原字段、字段身份或物理键变化均需复核。
     */
    @Test
    void allowsOnlyIndependentAdditions() {
        var changes = mock(GovernanceCatalogMapper.class);
        var catalog = spy(new GovernanceCatalog(
                mock(DatasourceMapper.class),
                mock(CollectionSnapshotMapper.class),
                mock(CatalogMapper.class),
                mock(CatalogObjectMapper.class),
                changes));
        var source = new Source(3, "验收", "ENABLED", 1L, 2L, 1, false, null, null, null, null);
        var key = new Key("PRIMARY", "id", 1, null, null, true);
        var field = new Field("id", "int", false, null, false, "", 1);
        var column = new Column(4, 5, "id", "int", false, "", 1);
        var extra = new Field("remark", "varchar", true, null, false, "", 2);
        var extraColumn = new Column(6, 7, "remark", "varchar", true, "", 2);
        var before = entry(10, List.of(field), List.of(column), List.of(key));
        var after = entry(11, List.of(field, extra), List.of(column, extraColumn), List.of(key));
        when(changes.revisionObservation(3, 12, 10)).thenReturn(101L);
        doReturn(before).when(catalog).observed(3, 101L);

        assertThat(catalog.additiveRevision(source, after, 10)).isTrue();
        // 原键被移除、实际列修订变化和不可定位历史均不能沿用。
        assertThat(catalog.additiveRevision(
                        source, entry(11, List.of(field, extra), List.of(column, extraColumn), List.of()), 10))
                .isFalse();
        var changed = new Column(4, 8, "id", "int", false, "", 1);
        assertThat(catalog.additiveRevision(
                        source, entry(11, List.of(field, extra), List.of(changed, extraColumn), List.of(key)), 10))
                .isFalse();
        assertThat(catalog.additiveRevision(source, after, 999)).isFalse();
    }
}
