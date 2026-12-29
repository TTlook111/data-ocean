package com.dataocean.module.governance.service.impl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.infrastructure.SecretKeyProvider;
import com.dataocean.infrastructure.persistence.OutboxMapper;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.service.GovernanceNotes;
import com.dataocean.module.governance.config.GovernanceAiProperties;
import com.dataocean.module.governance.entity.po.GovernanceGapPO;
import com.dataocean.module.governance.entity.po.GovernanceImpactPO;
import com.dataocean.module.governance.entity.po.GovernanceItemPO;
import com.dataocean.module.governance.entity.po.GovernanceNoteChangePO;
import com.dataocean.module.governance.mapper.GovernanceConfirmationMapper;
import com.dataocean.module.governance.mapper.GovernanceControlMapper;
import com.dataocean.module.governance.mapper.GovernanceEvidenceMapper;
import com.dataocean.module.governance.mapper.GovernanceGapMapper;
import com.dataocean.module.governance.mapper.GovernanceImpactMapper;
import com.dataocean.module.governance.mapper.GovernanceItemMapper;
import com.dataocean.module.governance.mapper.GovernanceNoteChangeMapper;
import com.dataocean.module.governance.mapper.GovernanceReadMapper;
import com.dataocean.module.governance.mapper.GovernanceRevisionMapper;
import com.dataocean.module.governance.service.DefinitionReview;
import com.dataocean.module.iam.service.PermissionService;

import java.util.List;

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;

import tools.jackson.databind.json.JsonMapper;

/**
 * 治理变更和人工命令共用同一份成功目录、稳定身份和受控存储边界。
 */
abstract class GovernanceWorkflowFixture {

    /**
     * 来源和目录的成功快照。
     */
    final GovernanceCatalog catalog = mock(GovernanceCatalog.class);

    /**
     * 企业业务说明的修订。
     */
    final GovernanceNotes notes = mock(GovernanceNotes.class);

    /**
     * 同源依赖查找。
     */
    final GovernanceReadMapper reads = mock(GovernanceReadMapper.class);

    /**
     * 当前条目版本。
     */
    final GovernanceItemMapper items = mock(GovernanceItemMapper.class);

    /**
     * 变更影响的当前办理状态。
     */
    final GovernanceImpactMapper impactRows = mock(GovernanceImpactMapper.class);

    /**
     * 不可变人工和生成修订。
     */
    final GovernanceRevisionMapper revisions = mock(GovernanceRevisionMapper.class);

    /**
     * 最终确认人记录。
     */
    final GovernanceConfirmationMapper confirmations = mock(GovernanceConfirmationMapper.class);

    /**
     * 资料变更和关联状态。
     */
    final GovernanceNoteChangeMapper changes = mock(GovernanceNoteChangeMapper.class);

    /**
     * 使用控制与变更事实独立存储。
     */
    final GovernanceControlMapper controls = mock(GovernanceControlMapper.class);

    /**
     * 人工待核清项。
     */
    final GovernanceGapMapper gaps = mock(GovernanceGapMapper.class);

    /**
     * 实际选中的证据。
     */
    final GovernanceEvidenceMapper sources = mock(GovernanceEvidenceMapper.class);

    /**
     * 当前操作资格。
     */
    final PermissionService permissions = mock(PermissionService.class);

    /**
     * Python 已核实的适用性回执。
     */
    final DefinitionReview decisions = mock(DefinitionReview.class);

    /**
     * 可追溯事件写入。
     */
    final OutboxMapper outbox = mock(OutboxMapper.class);

    /**
     * 业务内容按真实快照读写。
     */
    final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 目录列的稳定业务身份。
     */
    final GovernanceItemPO item = new GovernanceItemPO();

    /**
     * 重用已有测试的场站字段、技术类型和索引声明。
     */
    final GovernanceEntries.Context field = GovernanceGenerationTasksTest.columnContext(item);

    /**
     * 当前生效目录与结构快照。
     */
    final Source source = new Source(1, "站点", "ENABLED", 2L, 2L, 1, false, null, null, null, null);

    /**
     * 保留真实并发版本和来源校验。
     */
    final GovernanceEntries entries = new GovernanceEntries(catalog, items, impactRows);

    /**
     * 业务定义按正式协议规范化。
     */
    final GovernanceContent content = new GovernanceContent(json, decisions);

    /**
     * 正文位置与可见性由正式实现处理。
     */
    final GovernanceEvidence evidence = new GovernanceEvidence(
            notes, catalog, sources, permissions, entries, content, json, mock(SecretKeyProvider.class));

    /**
     * 变更事件用已声明的实际序列化器组装。
     */
    final GovernanceEvents events = new GovernanceEvents(outbox, json);

    /**
     * 投影、影响办理、使用控制均执行真实逻辑。
     */
    final GovernanceImpacts impacts = new GovernanceImpacts(
            catalog, notes, evidence, entries, reads, items, revisions, impactRows, changes, controls, events, json);

    /**
     * 命令完成后按操作者当前权限回读。
     */
    final GovernanceQueries queries = new GovernanceQueries(
            mock(GovernanceAiProperties.class),
            catalog,
            notes,
            entries,
            reads,
            items,
            permissions,
            revisions,
            confirmations,
            gaps,
            changes,
            impacts,
            controls,
            evidence,
            json,
            content);

    /**
     * 不启动数据库，用实际 PO 注解解析版本更新语句涉及的列。
     */
    @BeforeAll
    static void metadata() {
        var configuration = new MybatisConfiguration();
        for (var type : List.of(
                GovernanceItemPO.class,
                GovernanceImpactPO.class,
                GovernanceGapPO.class,
                GovernanceNoteChangePO.class)) {
            // 实际执行 LambdaUpdateWrapper 的字段映射，避免把版本控制替换成测试分支。
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, ""), type);
        }
    }

    /**
     * 最新草稿为第十号修订，上一确认仍指向第九号修订。
     */
    @BeforeEach
    void currentEntry() {
        item.setId(8L);
        item.setSourceId(1L);
        item.setObjectId(3L);
        item.setKind("COLUMN");
        item.setTargetId(5L);
        item.setGeneration(1);
        item.setHeadRevisionId(10L);
        item.setLastConfirmedRevisionId(9L);
        item.setVersion(3);
        when(catalog.source(eq(1L), anyBoolean())).thenReturn(source);
        when(catalog.current(source, 3)).thenReturn(field.entry());
        when(items.selectById(8L)).thenReturn(item);
        when(items.selectOne(any())).thenReturn(item);
        when(items.update(any())).thenReturn(1);
    }
}
