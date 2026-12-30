package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.datasource.mapper.CatalogMapper.Observation;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.service.GovernanceNotes;
import com.dataocean.module.datasource.source.SourceMetadata.Key;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.datasource.source.SourceMetadata.Structure;
import com.dataocean.module.governance.config.GovernanceAiProperties;
import com.dataocean.module.governance.entity.po.GovernanceGenerationPO;
import com.dataocean.module.governance.entity.po.GovernanceItemPO;
import com.dataocean.module.governance.entity.po.GovernanceRevisionPO;
import com.dataocean.module.governance.mapper.GovernanceGenerationMapper;
import com.dataocean.module.governance.mapper.GovernanceGenerationRecords;
import com.dataocean.module.governance.mapper.GovernanceSampleMapper;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.governance.service.impl.GovernanceEntries.Context;
import com.dataocean.module.iam.service.ServiceActorPermission;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import tools.jackson.databind.json.JsonMapper;

/**
 * 单一存储异常不能抹掉其它已授权证据，也不能绕过权限。
 */
@ExtendWith(MockitoExtension.class)
class GovernanceGenerationTasksTest {

    /**
     * 原任务、冻结目标及可用配置。
     */
    @Mock
    private GovernanceGenerationMapper tasks;

    /**
     * 当前代次的资料清单。
     */
    @Mock
    private GovernanceGenerationRecords records;

    /**
     * 保留内部服务启用检查。
     */
    @Mock
    private GovernanceAiProperties properties;

    /**
     * 来源和目标使用同一份结构。
     */
    @Mock
    private GovernanceCatalog catalog;

    /**
     * 当前授权目标。
     */
    @Mock
    private GovernanceEntries entries;

    /**
     * 确认资格按生产规则取得。
     */
    @Mock
    private GovernanceQueries queries;

    /**
     * 只模拟发起人的现行权限。
     */
    @Mock
    private ServiceActorPermission actors;

    /**
     * 已交付样本记录。
     */
    @Mock
    private GovernanceSampleMapper samples;

    /**
     * 验证不向模型发送额外字段。
     */
    @Mock
    private GovernanceSampleAccess sampleAccess;

    /**
     * 以真实 JSON 结构读取保存内容。
     */
    @Spy
    private JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 真实工作者上下文装配入口。
     */
    @InjectMocks
    private GovernanceGenerationTasks service;

    /**
     * 用倒序主键、重复索引和不可定位的表达式索引代表目录结构。
     */
    static Context columnContext(GovernanceItemPO item) {
        var primary = List.of(new Key("pk", "number", 2, null, null, true), new Key("pk", "site", 1, null, null, true));
        var indexes = new ArrayList<>(primary);
        indexes.add(new Key("uk", "serial", 1, null, null, true));
        indexes.add(new Key("other", "serial", 1, null, null, true));
        indexes.add(new Key("ordinary", "name", 1, null, null, false));
        indexes.add(new Key("expression", "site", 1, null, null, true));
        indexes.add(new Key("expression", null, 2, null, null, true));
        indexes.add(new Key("missing", "", 1, null, null, true));
        var ref = new ObjectRef("catalog", "public", "stations", "TABLE", "场站", null, null);
        var structure = new Structure(ref, List.of(), primary, List.of(), indexes);
        var observation = new Observation(1, 2, 3L, 4L, null, null, null, structure, null);
        var column = new Column(5, 6, "number", "varchar", false, "编号", 1);
        var entry = new Entry(3, 1, false, observation, List.of(column));
        return new Context(GovernanceTarget.column(1, 3, 5), entry, column, item, "AVAILABLE", 0);
    }

    /**
     * 等价索引只保留一次，表达式索引不能截成单列唯一；表级不能借用列的可空性。
     */
    @Test
    void preservesWholeOrderedPhysicalKeys() {
        var column = columnContext(null);
        var actual = column.physical();
        assertThat(actual.getPrimaryKey()).containsExactly("site", "number");
        assertThat(actual.getUniqueKeys()).containsExactly(List.of("serial"));
        assertThat(actual.getNullable()).isFalse();
        var table = new Context(GovernanceTarget.table(1, 3), column.entry(), null, null, "AVAILABLE", 0);
        assertThat(table.physical().getNullable()).isNull();
    }

    /**
     * 仅发送同版获准字段和适用性声明，不得使用旧对象或旧列的同名定义。
     */
    @Test
    void sendsOnlyConfirmedFieldsFromTheExactSnapshot() {
        var id = UUID.randomUUID().toString();
        var task = new GovernanceGenerationPO();
        task.setRequestId(id);
        task.setState("RUNNING");
        task.setRunVersion(1);
        task.setSourceId(1L);
        task.setObjectId(3L);
        task.setRequestedBy(7L);
        task.setAuthenticationVersion(8L);
        var item = new GovernanceItemPO();
        item.setVersion(1);
        var source = mock(Source.class);
        var current = columnContext(item);
        var revision = new GovernanceRevisionPO();
        revision.setId(9L);
        revision.setObjectRevisionId(4L);
        revision.setColumnRevisionId(6L);
        revision.setContent(
                """
                {"meaning":"场站编号","fieldRole":"IDENTIFIER","timeZoneMode":"LOCAL",
                 "unitRequirement":"OPTIONAL","usageNotes":"不应外发"}
                """);
        when(tasks.selectById(id)).thenReturn(task);
        when(catalog.source(1, false)).thenReturn(source);
        when(records.target(id))
                .thenReturn(new GovernanceGenerationRecords.Target(2L, 1, 4, 6L, "[\"meaning\"]", "COLUMN", 5));
        when(entries.get(source, current.target())).thenReturn(current);
        when(sampleAccess.allowsResult(7, 1, 3, List.of())).thenReturn(true);
        when(queries.confirmedForKnowledge(current, false)).thenReturn(revision);

        var input = service.context(id, 1);
        verify(records).target(id);
        assertThat(input.physical()).isEqualTo(current.physical());
        assertThat(input.targetColumn().nullable()).isFalse();
        assertThat(input.confirmed().revisionId()).isEqualTo("9");
        assertThat(input.confirmed().content().propertyNames())
                .containsExactlyInAnyOrder("meaning", "fieldRole", "timeZoneMode");
        // 单独生成单位时仍需把同版声明交给 Python 核对，不能扩大到其他内容。
        when(records.target(id))
                .thenReturn(new GovernanceGenerationRecords.Target(2L, 1, 4, 6L, "[\"unit\"]", "COLUMN", 5));
        assertThat(service.context(id, 1).confirmed().content().propertyNames())
                .containsExactlyInAnyOrder("unitRequirement", "fieldRole", "timeZoneMode");
        revision.setColumnRevisionId(10L);
        assertThat(service.context(id, 1).confirmed()).isNull();
        revision.setObjectRevisionId(11L);
        assertThat(service.context(id, 1).confirmed()).isNull();
        when(queries.confirmedForKnowledge(current, false)).thenReturn(null);
        assertThat(service.context(id, 1).confirmed()).isNull();
    }

    /**
     * 只将读到的原件加入本次模型入口，同时保留裁剪原因。
     */
    @Test
    void skipsOnlyUnavailableFiles() {
        var notes = mock(GovernanceNotes.class);
        var files = List.of(new GovernanceNotes.File(2, "a.txt", "a", 1), new GovernanceNotes.File(3, "b.txt", "b", 1));
        var note = new GovernanceNotes.Note(1, 2, 1, "任务", "已核对的正文", files);
        when(notes.attachment(note, 2)).thenThrow(new BizIllegalException(ErrorCode.DEPENDENCY_UNAVAILABLE, "不可用"));
        when(notes.attachment(note, 3)).thenReturn(new byte[] {1});
        var limits = new ArrayList<String>();
        var result = GovernanceGenerationTasks.readAttachments(notes, List.of(note), limits);
        assertThat(limits).containsExactly("ATTACHMENT_UNAVAILABLE");
        assertThat(result.get(0).body()).isEqualTo(note.body());
        assertThat(result.get(0).attachments()).singleElement().satisfies(file -> assertThat(file.id())
                .isEqualTo("3"));
        when(notes.attachment(note, 3)).thenThrow(BizIllegalException.denied());
        assertThatThrownBy(() -> GovernanceGenerationTasks.readAttachments(notes, List.of(note), limits))
                .isInstanceOf(BizIllegalException.class);
    }
}
