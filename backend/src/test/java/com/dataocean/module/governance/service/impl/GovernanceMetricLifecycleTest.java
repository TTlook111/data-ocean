package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.datasource.mapper.CatalogMapper.Observation;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.service.GovernanceNotes;
import com.dataocean.module.datasource.source.SourceMetadata.Key;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.datasource.source.SourceMetadata.Structure;
import com.dataocean.module.governance.entity.dto.GovernanceCandidateDraftDTO;
import com.dataocean.module.governance.entity.dto.GovernanceCandidateReviewDTO;
import com.dataocean.module.governance.entity.dto.GovernanceFieldPairDTO;
import com.dataocean.module.governance.entity.dto.GovernanceTargetDTO;
import com.dataocean.module.governance.entity.dto.MetricRulesDTO;
import com.dataocean.module.governance.entity.dto.RelationWindowDTO;
import com.dataocean.module.governance.entity.po.GovernanceItemPO;
import com.dataocean.module.governance.entity.po.GovernanceRevisionPO;
import com.dataocean.module.governance.entity.vo.GovernanceCandidateVO.Definition;
import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;
import com.dataocean.module.governance.mapper.GovernanceDiscoveryMapper;
import com.dataocean.module.governance.mapper.GovernanceDiscoveryMapper.Candidate;
import com.dataocean.module.governance.mapper.GovernanceSampleMapper;
import com.dataocean.module.governance.service.DefinitionReview;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.Pair;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.service.MutationService;
import com.dataocean.module.iam.service.PermissionService;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import tools.jackson.databind.json.JsonMapper;

/**
 * 从人工录入到知识引用核对跨表指标。只替换目录、持久化与权限边界，修订内容由实际治理服务生成。
 */
class GovernanceMetricLifecycleTest {
    /**
     * 模拟受认证的定义核验结果，正文解析由 Python 的契约用例独立覆盖。
     */
    private final DefinitionReview review = mock(DefinitionReview.class);

    /**
     * 真实修订及依赖检查在核验通过后继续执行。
     */
    @BeforeEach
    void acknowledgeReview() {
        when(review.inspect(any(Definition.class), any())).thenReturn(new DefinitionReview.Decision(true, List.of()));
    }

    /**
     * 明细和任务属于同一确认快照。
     */
    private final Source source = new Source(2, "能耗", "ACTIVE", 3L, 4L, 1, false, null, null, null, null);

    /**
     * 保存当前测试提交的修订，用于核对回看与知识引用。
     */
    private final GovernanceDiscoveryMapper mapper = mock(GovernanceDiscoveryMapper.class);

    /**
     * 目录引用按稳定表、列编号读取。
     */
    private final GovernanceEntries entries = mock(GovernanceEntries.class);

    /**
     * 只提供每个端点的同版人工确认，不让候选正文替代业务名称。
     */
    private final GovernanceQueries queries = mock(GovernanceQueries.class);

    /**
     * 模拟同一目录的可见表范围。
     */
    private final GovernanceCatalog catalog = mock(GovernanceCatalog.class);

    /**
     * 只执行一次创建命令的业务回调。
     */
    private final MutationService commands = mock(MutationService.class);

    /**
     * 审核权限与普通编辑权限须分别检查。
     */
    private final PermissionService permissions = mock(PermissionService.class);

    /**
     * 核实新增修订的操作人审计。
     */
    private final AuditService audit = mock(AuditService.class);

    /**
     * 创建与审核沿用生产序列化和依赖校验。
     */
    private final GovernanceDiscovery discovery = new GovernanceDiscovery(
            mapper,
            catalog,
            entries,
            queries,
            mock(GovernanceNotes.class),
            permissions,
            new JsonCodec(JsonMapper.builder().build()),
            commands,
            audit,
            mock(GovernanceSampleMapper.class),
            mock(GovernanceSampleAccess.class),
            review);

    /**
     * 测试中只回读已送交持久层的候选，避免手工拼接预期公式和依赖。
     */
    private Candidate saved;

    /**
     * 每条测试绑定独立操作人和命令上下文。
     */
    @BeforeEach
    void prepare() {
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken(
                        new IamPrincipal(7, 1, "reviewer", "指标审核人"), null, List.of()));
        when(catalog.source(2, true)).thenReturn(source);
        when(catalog.source(2, false)).thenReturn(source);
        when(commands.execute(
                        eq("governance.edit"), anyString(), anyString(), any(), isNull(), eq(false), eq(false), any()))
                .thenAnswer(call -> {
                    // 保留真实创建入口及权限检查。
                    Supplier<MutationVO> action = call.getArgument(7);
                    return action.get();
                });
    }

    /**
     * 避免测试审核人影响后续用例。
     */
    @AfterEach
    void clearUser() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 驱动未提供外键名称时分别定位各个目标，不能丢失同源复合键或拼入源外成员。
     */
    @Test
    void resolvesUnnamedCompositeKeyWithinSource() {
        var stations = table(
                2,
                "stations",
                List.of(
                        new Column(21, 121, "region", "int", false, "", 1),
                        new Column(22, 122, "id", "int", false, "", 2)),
                List.of(),
                List.of());
        var readings = table(
                1,
                "readings",
                List.of(
                        new Column(11, 111, "site|region", "int", false, "", 1),
                        new Column(12, 112, "site", "int", false, "", 2)),
                List.of(),
                List.of(
                        new Key(null, "site", 2, "ops.stations", "id", false),
                        new Key(null, "site", 1, "other.stations", "id", false),
                        new Key("gap", "site", 2, "ops.stations", "id", false),
                        new Key("duplicate", "site", 1, "ops.stations", "id", false),
                        new Key("duplicate", "site|region", 1, "ops.stations", "region", false),
                        new Key(null, "site|region", 1, "ops.stations", "region", false)));
        when(catalog.peers(source, 1, 23)).thenReturn(List.of(stations));

        // 发起表必须完整保留键内次序，不能把另一目标的同名字段当作同一组。
        var input = discovery.input(source, readings, "RELATION");
        assertThat(input.scope().tables().get(0).foreignKeys())
                .containsExactly(List.of(new Pair("11", "21"), new Pair("12", "22")));
    }

    /**
     * 明细通过任务主键关联。不存在于本来源的外键不能进入发现结果。
     */
    private Entry directory() {
        var jobs = table(
                2,
                "jobs",
                List.of(new Column(21, 121, "id", "bigint", false, "", 1)),
                List.of(new Key("pk", "id", 1, null, null, true)),
                List.of());
        var readings = table(
                1,
                "readings",
                List.of(
                        new Column(11, 111, "energy", "decimal", false, "", 1),
                        new Column(12, 112, "job", "bigint", false, "", 2)),
                List.of(),
                List.of(
                        new Key("fk_job", "job", 1, "plant.ops.jobs", "id", false),
                        new Key("fk_other", "job", 1, "other.jobs", "id", false)));
        when(catalog.peers(source, 1, 23)).thenReturn(List.of(jobs));
        return readings;
    }

    /**
     * 表和列各有独立的已确认治理修订。
     */
    private Entry table(long id, String name, List<Column> columns, List<Key> primary, List<Key> foreign) {
        var object = new ObjectRef("plant", "ops", name, "TABLE", "", null, null);
        var structure = new Structure(object, List.of(), primary, foreign, List.of());
        var entry = new Entry(
                id, 1, false, new Observation(id, 4, id, 100 + id, null, null, null, structure, null), columns);
        confirm(entry, GovernanceTarget.table(2, id), null);
        for (var column : columns) {
            // 分母键和分子度量均须为真实列。
            confirm(entry, GovernanceTarget.column(2, id, column.columnId()), column);
        }
        return entry;
    }

    /**
     * 固定业务定义的当前版本和最近一次确认版本。
     */
    private void confirm(Entry entry, GovernanceTarget target, Column field) {
        var item = new GovernanceItemPO();
        item.setHeadRevisionId(200 + target.target());
        item.setLastConfirmedRevisionId(item.getHeadRevisionId());
        when(entries.get(source, target))
                .thenReturn(new GovernanceEntries.Context(target, entry, field, item, "AVAILABLE", 0));
    }

    /**
     * 捕获实际落库参数，按候选编号和版本回读同一份内容。
     */
    private long create(String kind, GovernanceCandidateDraftDTO draft) {
        doAnswer(call -> {
                    // 审核前后分别保留服务写入的定义、依赖和目录版本。
                    saved = new Candidate(
                            call.getArgument(1),
                            null,
                            2,
                            1,
                            kind,
                            4,
                            call.getArgument(7),
                            call.getArgument(2),
                            call.getArgument(3),
                            call.getArgument(4),
                            call.getArgument(5),
                            false,
                            false);
                    return null;
                })
                .when(mapper)
                .revise(anyLong(), anyLong(), anyInt(), anyString(), anyString(), anyString(), eq(7L), anyString());
        var command = UUID.randomUUID().toString();
        var result = discovery.create(2, 1, kind, command, draft);
        long id = Long.parseLong(result.getTargetId());
        assertThat(saved.id()).isEqualTo(id);
        verify(audit).record(any());
        when(mapper.lock(2, 1, id)).thenAnswer(call -> saved);
        when(mapper.promote(id, 1)).thenReturn(1);
        return id;
    }

    /**
     * 从页面选择真实列，不提交模型生成的字段表达式。
     */
    private GovernanceTargetDTO column(String object, String field) {
        var target = new GovernanceTargetDTO();
        target.setKind("COLUMN");
        target.setObjectId(object);
        target.setTargetId(field);
        return target;
    }

    /**
     * 先保存预计算列的草稿，再确认跨表均值，知识只读到已确认的公式和全部依赖。
     */
    @Test
    void upgradesDraftAndBlocksKnowledgeAfterDependencyDrift() {
        // 新来源尚无已确认指标，发现仍可读取当前结构。
        when(mapper.list(any(), eq(2L), eq(1L), eq("METRIC"), eq("CONFIRMED"))).thenReturn(new Page<>());
        var anchor = directory();
        var input = discovery.input(source, anchor, "METRIC");
        assertThat(discovery.promptScope(source, anchor, "METRIC").existingMetrics())
                .isEmpty();
        // 回执核对构造目录时无需再次分页读取已确认指标。
        verify(mapper, times(1)).list(any(), eq(2L), eq(1L), eq("METRIC"), eq("CONFIRMED"));
        assertThat(input.scope().tables().get(0).foreignKeys()).containsExactly(List.of(new Pair("12", "21")));
        assertThat(input.scope().tables().get(1).fields().get(0).primary()).isTrue();
        assertThat(input.refs().get("11").label()).isEqualTo("ops.readings.energy");

        // 草稿只引用单表，审核时增加去重键。
        var draft = new GovernanceCandidateDraftDTO();
        draft.setAction("SAVE");
        draft.setName("累计能耗");
        draft.setRule("SUM(readings.energy)");
        draft.setFields(List.of(column("1", "11")));
        long id = create("METRIC", draft);
        when(mapper.readForObject(2, 1, id)).thenReturn(saved);
        assertThat(discovery.detail(2, 1, id).getState()).isEqualTo("DRAFT");

        var review = new GovernanceCandidateReviewDTO();
        review.setVersion(1);
        review.setAction("CONFIRM");
        review.setName("单任务能耗");
        review.setMeaning("累计能耗除以任务数");
        review.setRule("SUM(readings.energy)/COUNT(DISTINCT jobs.id)");
        review.setFields(List.of(column("1", "11"), column("2", "21")));
        review.setMetricRules(new MetricRulesDTO("NONE", null, List.of(), "FIXED", "千瓦时/项", null));
        var result = discovery.review(2, 1, id, review);
        assertThat(result.getState()).isEqualTo("CONFIRMED");
        assertThat(result.getVersion()).isEqualTo(2);
        verify(permissions).require("governance.edit");
        verify(permissions).require("governance.confirm");
        verify(mapper).detachObjects(id);
        verify(mapper).attach(id, 2);

        // 发布引用的修订须与确认版本一致，去重键重新编辑后不得沿用。
        var target = new GovernanceTarget(2, 1, "METRIC", id);
        when(mapper.read(2, 1, id)).thenReturn(saved);
        when(mapper.revisionId(id, 2)).thenReturn(501L);
        var fact = discovery.confirmedForKnowledge(source, target, ref -> entries.get(source, ref));
        assertThat(fact.getRevisionId()).isEqualTo("501");
        assertThat(fact.getContent().path("rule").asString()).isEqualTo(review.getRule());
        assertThat(fact.getContent().path("metricRules").path("unit").asString())
                .isEqualTo("千瓦时/项");
        assertThat(fact.getDependencies())
                .extracting(GovernanceTargetVO::getTargetId)
                .containsExactly("1", "11", "2", "21");
        when(mapper.list(any(), eq(2L), eq(1L), eq("METRIC"), eq("CONFIRMED")))
                .thenReturn(new Page<Candidate>().setRecords(List.of(saved)));
        assertThat(discovery.promptScope(source, anchor, "METRIC").existingMetrics())
                .hasSize(1);
        entries.get(source, GovernanceTarget.column(2, 2, 21)).item().setHeadRevisionId(999L);
        assertThat(discovery.promptScope(source, anchor, "METRIC").existingMetrics())
                .isEmpty();
        assertThatThrownBy(() -> discovery.confirmedForKnowledge(source, target, ref -> entries.get(source, ref)))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("复核");
    }

    /**
     * 人工候选没有模型发现的外键标记，也必须向 Python 提交同版主外键事实。
     */
    @Test
    void confirmsOnlyWithTheSelectedSinglePair() {
        table(
                1,
                "readings",
                List.of(
                        new Column(11, 111, "value", "decimal", false, "", 1),
                        new Column(12, 112, "station_id", "bigint", false, "", 2)),
                List.of(),
                List.of(new Key("fk_station", "station_id", 1, "ops.station", "id", false)));
        table(
                2,
                "station",
                List.of(new Column(21, 121, "id", "bigint", false, "", 1)),
                List.of(new Key("pk", "id", 1, null, null, true)),
                List.of());
        var local = entries.get(source, GovernanceTarget.column(2, 1, 12));
        var peer = entries.get(source, GovernanceTarget.column(2, 2, 21));
        var first = new GovernanceRevisionPO();
        first.setId(212L);
        first.setColumnRevisionId(112L);
        first.setContent("{\"businessName\":\"所属站点\"}");
        var second = new GovernanceRevisionPO();
        second.setId(221L);
        second.setColumnRevisionId(121L);
        second.setContent("{\"businessName\":\"站点编号\"}");
        when(queries.confirmedForKnowledge(local, false)).thenReturn(first);
        when(queries.confirmedForKnowledge(peer, false)).thenReturn(second);

        // 独立的额外字段排在前面，端点须按稳定编号取用。旧结构不能证明键说明。
        var draft = new GovernanceCandidateDraftDTO();
        var pair = new GovernanceFieldPairDTO();
        pair.setLeft(column("2", "21"));
        pair.setRight(column("1", "12"));
        var window = new RelationWindowDTO();
        window.setMode("NONE");
        draft.setAction("CONFIRM");
        draft.setName("观测归属");
        draft.setMeaning("观测关联所属站点");
        draft.setRule("一对多");
        draft.setUsage("按外键与主键连接，按业务粒度聚合。");
        draft.setPairs(List.of(pair));
        draft.setFields(List.of(column("1", "11")));
        draft.setRelationWindow(window);
        var expected = List.of(
                new DefinitionReview.JoinKey("站点编号", true, false), new DefinitionReview.JoinKey("所属站点", false, true));
        when(review.inspect(any(Definition.class), eq(List.of())))
                .thenReturn(new DefinitionReview.Decision(false, List.of()));
        first.setColumnRevisionId(111L);
        assertThatThrownBy(() ->
                        discovery.create(2, 1, "RELATION", UUID.randomUUID().toString(), draft))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("关联适用条件");
        first.setColumnRevisionId(112L);
        create("RELATION", draft);
        verify(review).inspect(any(Definition.class), eq(expected));
        assertThat(saved.state()).isEqualTo("CONFIRMED");
    }

    /**
     * 审核关联时从两个方向重新核对完整键，避免把同一张表内的两列误当跨表关系。
     */
    @Test
    void requiresTwoTablesForTheMetricJoin() {
        directory();
        var pair = new GovernanceFieldPairDTO();
        pair.setLeft(column("1", "12"));
        pair.setRight(column("2", "21"));
        var window = new RelationWindowDTO();
        window.setMode("NONE");
        var draft = new GovernanceCandidateDraftDTO();
        draft.setAction("CONFIRM");
        draft.setName("任务的计量明细");
        draft.setMeaning("多条计量明细关联一个任务");
        draft.setRule("readings.job = jobs.id");
        draft.setPairs(List.of(pair));
        draft.setRelationWindow(window);
        long id = create("RELATION", draft);
        assertThat(saved.state()).isEqualTo("CONFIRMED");
        verify(mapper).attach(id, 2);

        // 仅调整补充依赖时要保留已确认的连接字段对。
        var edit = new GovernanceCandidateReviewDTO();
        edit.setVersion(1);
        edit.setAction("SAVE");
        edit.setName(draft.getName());
        edit.setMeaning(draft.getMeaning());
        edit.setRule(draft.getRule());
        edit.setFields(List.of(column("1", "11")));
        var result = discovery.review(2, 1, id, edit);
        assertThat(result.getDefinition().getPairs()).containsExactly(new Pair("12", "21"));
        assertThat(result.getDefinition().getFields()).containsExactly("11", "12", "21");

        // 旧页面不能覆盖刚保存的内容。按新版提交时，错误的同表连接仍不能创建修订。
        assertThatThrownBy(() -> discovery.review(2, 1, id, edit)).isInstanceOf(BizIllegalException.class);
        edit.setVersion(result.getVersion());
        pair.setRight(column("1", "11"));
        edit.setPairs(List.of(pair));
        assertThatThrownBy(() -> discovery.review(2, 1, id, edit))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("两张同源表");
        assertThat(saved.version()).isEqualTo(2);
    }

    /**
     * 人工保存的公式可待补录，确认前必须逐项补齐当前对象的真实字段、分母依赖和单位。
     */
    @Test
    void rejectsPartialOrUnrelatedMetricEvidence() {
        directory();
        var draft = new GovernanceCandidateDraftDTO();
        draft.setAction("SAVE");
        draft.setName("单任务能耗");
        long id = create("METRIC", draft);
        var review = new GovernanceCandidateReviewDTO();
        review.setAction("CONFIRM");
        review.setVersion(1);
        review.setName(draft.getName());
        review.setMeaning("按任务编号去重后计算平均能耗");
        review.setRule("SUM(readings.energy)/COUNT(DISTINCT jobs.id)");
        assertThatThrownBy(() -> discovery.review(2, 1, id, review))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("选择依赖字段");

        // 单表片段不能证明跨表计算，表级目标也不能用作数值列。
        review.setFields(List.of(column("2", "21")));
        assertThatThrownBy(() -> discovery.review(2, 1, id, review))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("当前治理对象");
        var measure = column("1", "11");
        review.setFields(List.of(measure));
        // Python 提供已解析的完整引用，Java 必须逐一核对实际加入的依赖。
        when(this.review.inspect(any(Definition.class), any()))
                .thenReturn(new DefinitionReview.Decision(true, List.of("readings.energy", "jobs.id")));
        assertThatThrownBy(() -> discovery.review(2, 1, id, review))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("jobs.id");
        measure.setKind("TABLE");
        assertThatThrownBy(() -> discovery.review(2, 1, id, review))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("真实字段");

        // 依赖完整后仍须确认独立的结果单位；以上失败均不得写入新版本。
        review.setFields(List.of(column("1", "11"), column("2", "21")));
        assertThatThrownBy(() -> discovery.review(2, 1, id, review))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("计量单位");
        assertThat(saved.state()).isEqualTo("DRAFT");
        assertThat(saved.version()).isEqualTo(1);
    }
}
