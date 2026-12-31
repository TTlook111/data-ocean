package com.dataocean.module.governance.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.PageQuery;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.datasource.mapper.CatalogMapper.Observation;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.service.GovernanceNotes;
import com.dataocean.module.governance.entity.dto.MetricFilterDTO;
import com.dataocean.module.governance.entity.dto.MetricRulesDTO;
import com.dataocean.module.governance.entity.dto.RelationWindowDTO;
import com.dataocean.module.governance.entity.po.GovernanceGenerationPO;
import com.dataocean.module.governance.entity.po.GovernanceItemPO;
import com.dataocean.module.governance.entity.vo.GovernanceCandidateVO.Definition;
import com.dataocean.module.governance.mapper.GovernanceDiscoveryMapper;
import com.dataocean.module.governance.mapper.GovernanceDiscoveryMapper.Candidate;
import com.dataocean.module.governance.mapper.GovernanceImpactMapper;
import com.dataocean.module.governance.mapper.GovernanceItemMapper;
import com.dataocean.module.governance.mapper.GovernanceSampleMapper;
import com.dataocean.module.governance.service.DefinitionReview;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.Basis;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.Field;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.MetricCheck;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.Pair;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.Proposal;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.Scope;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.StructureRef;
import com.dataocean.module.governance.service.GovernanceDiscoveryWire.Table;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.iam.service.MutationService;
import com.dataocean.module.iam.service.PermissionService;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import tools.jackson.databind.json.JsonMapper;

/**
 * 验证只有同源的可定位依据才能成为候选。
 */
class GovernanceDiscoveryTest {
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
        when(discoverySource.id()).thenReturn(2L);
        when(mapper.list(any(), eq(2L), eq(1L), eq("METRIC"), eq("CONFIRMED"))).thenReturn(new Page<>());
        doAnswer(call -> {
                    // 默认没有正式指标重复，专门的判重测试指定逐批回执。
                    var input = call.<DefinitionReview.MetricReview>getArgument(0);
                    return new DefinitionReview.MetricReviewResult(
                            Collections.nCopies(input.proposals().size(), MetricCheck.DISTINCT),
                            Collections.nCopies(input.proposals().size(), List.of()));
                })
                .when(review)
                .compareMetrics(any());
    }

    /**
     * 固定两端同名字段，具体约束由测试提供。
     */
    private static final Pair KEY = new Pair("11", "22");

    /**
     * 捕获持久化边界。
     */
    private final GovernanceDiscoveryMapper mapper = mock(GovernanceDiscoveryMapper.class);

    /**
     * 以当前同源目录回读候选时提供源上下文。
     */
    private final GovernanceCatalog catalog = mock(GovernanceCatalog.class);

    /**
     * 已持有锁的实际发现来源。
     */
    private final Source discoverySource = mock(Source.class);

    /**
     * 提供已确认的表说明和字段定义。
     */
    private final GovernanceEntries entries = mock(GovernanceEntries.class);

    /**
     * 沿用业务服务的类型化 JSON 序列化。
     */
    private final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 默认无原资料查看资格，可单独验证正文披露。
     */
    private final PermissionService permissions = mock(PermissionService.class);

    /**
     * 使用真实候选验证逻辑。
     */
    private final GovernanceDiscovery discovery = new GovernanceDiscovery(
            mapper,
            catalog,
            entries,
            mock(GovernanceQueries.class),
            mock(GovernanceNotes.class),
            permissions,
            json,
            mock(MutationService.class),
            mock(AuditService.class),
            mock(GovernanceSampleMapper.class),
            mock(GovernanceSampleAccess.class),
            review);

    /**
     * 只有同名字段的关系建议不能进入业务记录。
     */
    @Test
    void rejectsSameNameWithoutActualEvidence() {
        discovery.finish(task(), discoverySource, directory(List.of()), List.of(), List.of(relation()));
        verifyNoInteractions(mapper);
    }

    /**
     * 真外键对应的候选只建立一条，并绑定两端对象和待确认修订。
     */
    @Test
    void recordsOneCandidateForBothSidesOfCollectedKey() {
        discovery.finish(task(), discoverySource, directory(List.of(List.of(KEY))), List.of(), List.of(relation()));
        verify(mapper)
                .add(anyLong(), eq("fixture-task"), eq(2L), eq(1L), eq("RELATION"), anyString(), eq(4L), anyString());
        verify(mapper).attach(anyLong(), eq(1L));
        verify(mapper).attach(anyLong(), eq(2L));
        verify(mapper).revise(anyLong(), anyLong(), eq(1), eq("CANDIDATE"), anyString(), eq("[]"), eq(7L), isNull());
    }

    /**
     * AI 发现的三类规则以候选状态入库，执行字段自动纳入可审核依赖。
     */
    @Test
    void recordsMetricRulesAsDraftAndIncludesRuleFieldsInEvidence() {
        var columns = List.of(
                new Field("11", "amount", "decimal", null, false),
                new Field("12", "business_day", "date", null, false),
                new Field("13", "payment_state", "varchar(12)", null, false),
                new Field("14", "currency_code", "varchar(3)", null, false));
        var scope = new Scope("METRIC", "1", List.of(new Table("1", "orders", columns, List.of())), List.of());
        var refs = new HashMap<String, StructureRef>();
        for (var column : columns) {
            // 稳定列编号来自固定成功目录，模型规则只能使用这里的字段。
            refs.put(
                    column.id(),
                    new StructureRef("1", "4", column.id(), column.id(), "orders." + column.name(), column.type()));
        }
        var rules = new MetricRulesDTO(
                "BUSINESS_DAY", "12", List.of(new MetricFilterDTO("13", "PAID")), "COLUMN", null, "14");
        var proposal = new Proposal(
                "订单金额", "已支付订单", "SUM(orders.amount)", "按日和币种核对", List.of(), List.of("11"), List.of(), rules, null);
        var task = task();
        task.setDiscoveryKind("METRIC");
        discovery.finish(
                task,
                discoverySource,
                new GovernanceDiscovery.DiscoveryInput(scope, refs),
                List.of(),
                List.of(proposal));

        verify(mapper)
                .add(
                        anyLong(),
                        eq("fixture-task"),
                        eq(2L),
                        eq(1L),
                        eq("METRIC"),
                        anyString(),
                        eq(4L),
                        argThat(evidence ->
                                json.read(evidence, Basis.class).structures().size() == 4
                                        && json.read(evidence, Basis.class).metricCheck() == MetricCheck.DISTINCT));
        verify(mapper)
                .revise(
                        anyLong(),
                        anyLong(),
                        eq(1),
                        eq("CANDIDATE"),
                        argThat(content -> rules.equals(
                                json.read(content, Definition.class).getMetricRules())),
                        eq("[]"),
                        eq(7L),
                        isNull());
    }

    /**
     * 第四十和第四十一项的已确认正式指标都能在入库前取得 Python 的重复决定。
     */
    @ParameterizedTest
    @ValueSource(ints = {40, 41})
    void checksConfirmedMetricsAcrossReferenceSampleLimit(int rank) {
        metricDependencies();
        var rows = new ArrayList<Candidate>();
        for (int index = 1; index <= 41; index++) {
            // 同一对象内构造固定的当前候选顺序，目标位于模型样本最后一项或下一页。
            rows.add(formalMetric(
                    index, index == rank ? "SUM(products.amount)" : "COUNT(DISTINCT products.amount)", false, false));
        }
        when(mapper.list(any(), eq(2L), eq(1L), eq("METRIC"), eq("CONFIRMED"))).thenAnswer(call -> {
            Page<Candidate> page = call.getArgument(0);
            int start = Math.toIntExact((page.getCurrent() - 1) * page.getSize());
            int end = Math.min(rows.size(), start + Math.toIntExact(page.getSize()));
            return page.setRecords(rows.subList(start, end));
        });
        doAnswer(call -> {
                    // Java 仅传入当前获准的真实定义并根据 Python 回执决定是否入库。
                    var input = call.<DefinitionReview.MetricReview>getArgument(0);
                    assertEquals(1, input.proposals().size());
                    assertEquals(
                            "SUM(products.amount)", input.proposals().get(0).rule());
                    for (int index = 0; index < input.confirmed().size(); index++) {
                        // 正式判重回执引用本页实际获准的定义位置。
                        if ("SUM(products.amount)"
                                .equals(input.confirmed().get(index).rule())) {
                            return new DefinitionReview.MetricReviewResult(
                                    List.of(MetricCheck.DUPLICATE), List.of(List.of(index)));
                        }
                    }
                    return new DefinitionReview.MetricReviewResult(List.of(MetricCheck.DISTINCT), List.of(List.of()));
                })
                .when(review)
                .compareMetrics(any());
        discovery.finish(metricTask(), discoverySource, metricDirectory(), List.of(), List.of(metricProposal()));
        int pages = rank == 40 ? 1 : 2;
        verify(mapper, times(pages)).list(any(), eq(2L), eq(1L), eq("METRIC"), eq("CONFIRMED"));
        verify(review, times(pages)).compareMetrics(any());
        verify(mapper, never())
                .add(anyLong(), anyString(), anyLong(), anyLong(), anyString(), anyString(), anyLong(), anyString());
    }

    /**
     * 失效与受限定义都不能被当作正式复用依据，受限范围则明确留下待核实状态。
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void excludesStaleAndRestrictedDefinitions(boolean hidden) {
        metricDependencies();
        var rows = new ArrayList<Candidate>();
        rows.add(formalMetric(1, "SUM(products.amount)", false, true));
        if (hidden) {
            // 确认定义确实仍有效，但没有业务资料查看资格。
            rows.add(formalMetric(2, "SUM(products.amount)", true, false));
        }
        when(mapper.list(any(), eq(2L), eq(1L), eq("METRIC"), eq("CONFIRMED")))
                .thenReturn(new Page<Candidate>().setRecords(rows));
        var check = hidden ? MetricCheck.UNVERIFIED : MetricCheck.DISTINCT;
        doAnswer(call -> {
                    // 只发送可见且仍有效的正式口径，不将受限正文或旧结构提供给 Python。
                    var input = call.<DefinitionReview.MetricReview>getArgument(0);
                    assertEquals(List.of(), input.confirmed());
                    assertEquals(!hidden, input.complete());
                    return new DefinitionReview.MetricReviewResult(List.of(check), List.of(List.of()));
                })
                .when(review)
                .compareMetrics(any());
        discovery.finish(metricTask(), discoverySource, metricDirectory(), List.of(), List.of(metricProposal()));
        verify(mapper)
                .add(
                        anyLong(),
                        anyString(),
                        eq(2L),
                        eq(1L),
                        eq("METRIC"),
                        anyString(),
                        anyLong(),
                        argThat(evidence -> json.read(evidence, Basis.class).metricCheck() == check));
    }

    /**
     * 正式判重服务中断时，已有模型结果仍保存为待人工核实候选。
     */
    @Test
    void keepsUnverifiedMetricOnReviewFailure() {
        doThrow(BizIllegalException.state("指标判重暂不可用")).when(review).compareMetrics(any());
        discovery.finish(metricTask(), discoverySource, metricDirectory(), List.of(), List.of(metricProposal()));
        verify(mapper)
                .add(
                        anyLong(),
                        anyString(),
                        eq(2L),
                        eq(1L),
                        eq("METRIC"),
                        anyString(),
                        anyLong(),
                        argThat(evidence -> json.read(evidence, Basis.class).metricCheck() == MetricCheck.UNVERIFIED));
    }

    /**
     * 构造只有已确认数字列的固定目录，以单项指标比较核验落库边界。
     */
    private GovernanceDiscovery.DiscoveryInput metricDirectory() {
        var field = new Field("11", "amount", "decimal", null, false);
        return new GovernanceDiscovery.DiscoveryInput(
                new Scope("METRIC", "1", List.of(new Table("1", "products", List.of(field), List.of())), List.of()),
                Map.of("11", new StructureRef("1", "8", "11", "9", "products.amount", "decimal")));
    }

    /**
     * 指标任务与已确认目录使用同一来源和固定快照。
     */
    private GovernanceGenerationPO metricTask() {
        var metric = task();
        metric.setDiscoveryKind("METRIC");
        return metric;
    }

    /**
     * 模拟固定回执提供同公式、不同名称和解释的候选。
     */
    private Proposal metricProposal() {
        return new Proposal(
                "新指标建议",
                "金额的新描述",
                "SUM(products.amount)",
                "汇总",
                List.of(),
                List.of("11"),
                List.of(),
                new MetricRulesDTO("NONE", null, List.of(), "NONE", null, null),
                null);
    }

    /**
     * 确认指针、当前结构及表字段依赖以同一视图回读。
     */
    private void metricDependencies() {
        var entry = new Entry(1L, 1, false, new Observation(3L, 4L, 1L, 8L, null, null, null, null, null), List.of());
        var item = new GovernanceItemPO();
        item.setHeadRevisionId(12L);
        item.setLastConfirmedRevisionId(12L);
        var context = mock(GovernanceEntries.Context.class);
        when(context.availability()).thenReturn("AVAILABLE");
        when(context.entry()).thenReturn(entry);
        when(context.columnRevision()).thenReturn(9L);
        when(context.item()).thenReturn(item);
        when(entries.reader(discoverySource)).thenReturn(target -> context);
    }

    /**
     * 已确认的正式指标保留实际技术依据和固定确认版本。
     */
    private Candidate formalMetric(long id, String rule, boolean hidden, boolean stale) {
        var definition = new Definition(
                "已有指标",
                "正式描述",
                rule,
                "适用说明",
                List.of(),
                List.of("11"),
                false,
                new MetricRulesDTO("NONE", null, List.of(), "NONE", null, null),
                null);
        var dependencies =
                """
                [{"object":1,"kind":"TABLE","target":1,"revision":12},
                 {"object":1,"kind":"COLUMN","target":11,"revision":%d}]
                """
                        .formatted(stale ? 11 : 12);
        return new Candidate(
                id,
                null,
                2,
                1,
                "METRIC",
                4,
                json.write(new Basis(List.copyOf(metricDirectory().refs().values()), List.of(), false)),
                2,
                "CONFIRMED",
                json.write(definition),
                dependencies,
                hidden,
                false);
    }

    /**
     * 审核语法时拒绝混入公式的筛选，修正为纯公式后绑定同一份支付依赖。
     */
    @Test
    void confirmsOnlyExecutableFormulaSeparateFromFixedFilters() {
        var source = mock(Source.class);
        when(source.id()).thenReturn(2L);
        var observation = new Observation(3L, 4L, 1L, 8L, null, null, null, null, null);
        var entry = new Entry(1L, 1, false, observation, List.of());
        var item = new GovernanceItemPO();
        item.setHeadRevisionId(12L);
        item.setLastConfirmedRevisionId(12L);
        var context = mock(GovernanceEntries.Context.class);
        when(context.item()).thenReturn(item);
        when(context.entry()).thenReturn(entry);
        when(context.columnRevision()).thenReturn(9L);
        when(context.availability()).thenReturn("AVAILABLE");
        when(entries.get(eq(source), any())).thenReturn(context);

        var basis = new Basis(
                List.of(
                        new StructureRef("1", "8", "11", "9", "sales.orders.amount", "decimal"),
                        new StructureRef("1", "8", "12", "9", "sales.orders.payment_state", "varchar(12)"),
                        new StructureRef("1", "8", "13", "9", "sales.orders.order_id", "varchar(24)")),
                List.of(),
                false);
        var rules = new MetricRulesDTO("NONE", null, List.of(new MetricFilterDTO("12", "PAID")), "FIXED", "元", null);
        var definition = new Definition(
                "订单金额",
                "仅已支付订单",
                "SUM(sales.orders.amount)，仅已支付",
                "",
                List.of(),
                List.of("11", "12", "13"),
                false,
                rules,
                null);
        var rejected = assertThrows(
                BizIllegalException.class,
                () -> ReflectionTestUtils.invokeMethod(
                        discovery, "confirmDefinition", source, "METRIC", definition, basis, true));
        assertEquals("请填写使用已选依赖的纯计算公式。固定条件请在固定筛选中填写", rejected.getMessage());
        verifyNoInteractions(entries);

        // 保持固定条件不变，纯公式才可固定表和三个字段的确认修订。
        definition.setRule("SUM(sales.orders.amount)");
        List<?> dependencies = ReflectionTestUtils.invokeMethod(
                discovery, "confirmDefinition", source, "METRIC", definition, basis, true);
        assertEquals(4, dependencies.size());

        // 同一个字段不能既是固定常量又要求从本轮提问独立取值。
        rules.setRequiredFilterFieldIds(List.of("12"));
        assertThrows(
                BizIllegalException.class,
                () -> ReflectionTestUtils.invokeMethod(
                        discovery, "confirmDefinition", source, "METRIC", definition, basis, true));
        rules.setRequiredFilterFieldIds(null);

        // 文本编号允许作去重分母，但不能直接相乘或充当求和权重。
        definition.setRule("SUM(orders.amount)/COUNT(DISTINCT orders.order_id)");
        rules.setUnit("元/笔");
        List<?> average = ReflectionTestUtils.invokeMethod(
                discovery, "confirmDefinition", source, "METRIC", definition, basis, true);
        assertEquals(4, average.size());
        definition.setRule("SUM(orders.amount * orders.payment_state)");
        assertThrows(
                BizIllegalException.class,
                () -> ReflectionTestUtils.invokeMethod(
                        discovery, "confirmDefinition", source, "METRIC", definition, basis, true));

        // 占比的子集列不得在公共筛选中重复出现，移除后才可确认。
        definition.setRule("COUNT(DISTINCT CASE WHEN orders.payment_state='PAID' THEN orders.order_id END)"
                + "/COUNT(DISTINCT orders.order_id)");
        rules.setUnit("%");
        assertThrows(
                BizIllegalException.class,
                () -> ReflectionTestUtils.invokeMethod(
                        discovery, "confirmDefinition", source, "METRIC", definition, basis, true));
        rules.setFixedFilters(List.of());
        List<?> share = ReflectionTestUtils.invokeMethod(
                discovery, "confirmDefinition", source, "METRIC", definition, basis, true);
        assertEquals(4, share.size());
    }

    /**
     * 旧依据失效后，同一业务定义能形成新候选，重复发现仍只入库一次。
     */
    @Test
    void rediscoversSameDefinitionWhenStructureRevisionChanges() {
        var persisted = new HashMap<String, String>();
        when(mapper.evidenceForIdentity(eq(2L), eq("RELATION"), anyString()))
                .thenAnswer(invocation -> persisted.get(invocation.getArgument(2)));
        doAnswer(invocation -> {
                    // 在内存保留已入库候选的唯一身份和原依据。
                    persisted.put(invocation.getArgument(5), invocation.getArgument(7));
                    return null;
                })
                .when(mapper)
                .add(anyLong(), anyString(), anyLong(), anyLong(), anyString(), anyString(), anyLong(), anyString());

        var original = directory(List.of(List.of(KEY)));
        var updatedRefs = new HashMap<>(original.refs());
        updatedRefs.put("11", new StructureRef("1", "18", "11", "19", "products.product_id", "bigint"));
        var updated = new GovernanceDiscovery.DiscoveryInput(original.scope(), updatedRefs);
        discovery.finish(task(), discoverySource, original, List.of(), List.of(relation()));
        discovery.finish(task(), discoverySource, updated, List.of(), List.of(relation()));
        discovery.finish(task(), discoverySource, updated, List.of(), List.of(relation()));
        // 同一结构和连接键的新日期窗口仍是独立草稿，重复生成保持幂等。
        var originalDefinition = relation();
        var window = new RelationWindowDTO();
        window.setMode("DATE_RANGE");
        window.setValidFrom("2026-11-01");
        var dated = new Proposal(
                originalDefinition.name(),
                originalDefinition.meaning(),
                originalDefinition.rule(),
                originalDefinition.usage(),
                originalDefinition.pairs(),
                originalDefinition.fields(),
                originalDefinition.evidence(),
                null,
                window);
        discovery.finish(task(), discoverySource, updated, List.of(), List.of(dated));
        discovery.finish(task(), discoverySource, updated, List.of(), List.of(dated));
        assertEquals(3, persisted.size());
        verify(mapper, times(3))
                .add(anyLong(), anyString(), anyLong(), anyLong(), anyString(), anyString(), anyLong(), anyString());
    }

    /**
     * 人工确认不限日期时，仍需要核清关联正文里的额外业务条件。
     */
    @Test
    void leavesUnsupportedRelationConditionsInDraft() {
        when(review.inspect(any(Definition.class), any())).thenReturn(new DefinitionReview.Decision(false, List.of()));
        var source = mock(Source.class);
        var window = new RelationWindowDTO();
        window.setMode("NONE");
        var definition =
                new Definition("适用区域", "关联区域", "多对一", "仅适用于已支付订单", List.of(KEY), List.of(), false, null, window);
        var basis = new Basis(List.of(), List.of(), false);

        var rejected = assertThrows(
                BizIllegalException.class,
                () -> ReflectionTestUtils.invokeMethod(
                        discovery, "confirmDefinition", source, "RELATION", definition, basis, false));
        assertEquals("请核实关联适用条件。日期限制须填写有效适用期，其他筛选条件暂不能确认", rejected.getMessage());
        verifyNoInteractions(entries);
    }

    /**
     * 资料确实发送给模型时，即使无引用，候选正文仍需要资料查看权。
     */
    @Test
    void guardsDefinitionEvenWhenModelDidNotCiteInputs() {
        when(catalog.source(2L, false)).thenReturn(mock(Source.class));
        var definition = new Definition("商品数", "在册商品数", "COUNT(*)", "件", List.of(), List.of("11"), false, null, null);
        var stored = new Candidate(
                17L,
                "fixture-task",
                2L,
                1L,
                "METRIC",
                4L,
                json.write(new Basis(List.of(), List.of(), false)),
                1,
                "CANDIDATE",
                json.write(definition),
                "[]",
                true,
                false);
        when(mapper.list(any(), eq(2L), eq(1L), eq("METRIC"), isNull()))
                .thenReturn(new Page<Candidate>(1, 10, 1).setRecords(List.of(stored)));

        assertNull(discovery
                .list(2L, 1L, "METRIC", new PageQuery())
                .getItems()
                .get(0)
                .getDefinition());
        when(permissions.has("business-notes.view")).thenReturn(true);
        assertEquals(
                definition,
                discovery
                        .list(2L, 1L, "METRIC", new PageQuery())
                        .getItems()
                        .get(0)
                        .getDefinition());
    }

    /**
     * 平台库回读的小编号依赖应参与同一比较，变化后仍能提示复核。
     */
    @Test
    void detectsOnlyRealChangesInConfirmedDependencies() {
        var source = mock(Source.class);
        when(source.id()).thenReturn(2L);
        when(catalog.source(2L, false)).thenReturn(source);
        var observation = new Observation(3L, 4L, 1L, 8L, null, null, null, null, null);
        var table = new Entry(1L, 1, false, observation, List.of());

        // 固定一条使用已确认表说明和字段定义的指标。
        var item = new GovernanceItemPO();
        item.setHeadRevisionId(12L);
        item.setLastConfirmedRevisionId(12L);
        var context = mock(GovernanceEntries.Context.class);
        when(context.item()).thenReturn(item);
        when(context.availability()).thenReturn("AVAILABLE");
        when(context.entry()).thenReturn(table);
        when(context.columnRevision()).thenReturn(9L);
        when(entries.get(source, GovernanceTarget.table(2L, 1L))).thenReturn(context);
        when(entries.get(source, GovernanceTarget.column(2L, 1L, 11L))).thenReturn(context);

        // JSON 库按实际最小数字类型读取这份已保存依赖。
        var field = new StructureRef("1", "8", "11", "9", "products.product_id", "bigint");
        var basis = json.write(new Basis(List.of(field), List.of(), false));
        var definition = json.write(new Definition(
                "商品数",
                "在册商品数",
                "COUNT(DISTINCT products.product_id)",
                "件",
                List.of(),
                List.of("11"),
                false,
                null,
                null));
        var stored = new Candidate(
                17L,
                "fixture-task",
                2L,
                1L,
                "METRIC",
                4L,
                basis,
                3,
                "CONFIRMED",
                definition,
                """
                [{"object":1,"kind":"TABLE","target":1,"revision":12},
                 {"object":1,"kind":"COLUMN","target":11,"revision":12}]
                """,
                false,
                false);
        var page = new Page<Candidate>(1, 10, 1).setRecords(List.of(stored));
        when(mapper.list(any(), eq(2L), eq(1L), eq("METRIC"), isNull())).thenReturn(page);
        assertEquals(
                "CONFIRMED",
                discovery
                        .list(2L, 1L, "METRIC", new PageQuery())
                        .getItems()
                        .get(0)
                        .getState());
        verify(entries).get(source, GovernanceTarget.column(2L, 1L, 11L));

        // 最新确认指向另一修订，候选仍回读原版本并提示复核。
        item.setHeadRevisionId(13L);
        item.setLastConfirmedRevisionId(13L);
        var changed =
                discovery.list(2L, 1L, "METRIC", new PageQuery()).getItems().get(0);
        assertEquals("REVIEW", changed.getState());
        assertEquals(3, changed.getVersion());
        verify(entries, times(2)).get(source, GovernanceTarget.column(2L, 1L, 11L));
    }

    /**
     * 文档复核共用同一对象的结构与待复核计数，新一次复核能读到最新阻断。
     */
    @Test
    void reusesSourceObjectOnlyWithinOneGovernanceRead() {
        var source = new Source(2L, "示例源", "ENABLED", 10L, 11L, 1, false, null, null, null, null);
        var table = GovernanceTarget.table(2L, 1L);
        var field = GovernanceTarget.column(2L, 1L, 11L);
        var current =
                new Entry(1L, 1, false, null, List.of(new Column(11L, 12L, "product_id", "bigint", false, "", 1)));
        when(catalog.current(source, 1L)).thenReturn(current);
        var reader =
                new GovernanceEntries(catalog, mock(GovernanceItemMapper.class), mock(GovernanceImpactMapper.class));

        var batch = reader.reader(source);
        assertEquals("AVAILABLE", batch.apply(table).availability());
        assertEquals("AVAILABLE", batch.apply(field).availability());
        verify(catalog).current(source, 1L);
        verify(catalog).pending(2L, 1L);

        when(catalog.pending(2L, 1L)).thenReturn(1);
        assertEquals("PENDING_SOURCE_REVIEW", reader.reader(source).apply(field).availability());
        verify(catalog, times(2)).current(source, 1L);
    }

    /**
     * 构造实际治理队列已固定的来源身份。
     */
    private GovernanceGenerationPO task() {
        var task = new GovernanceGenerationPO();
        task.setRequestId("fixture-task");
        task.setSourceId(2L);
        task.setObjectId(1L);
        task.setSnapshotId(4L);
        task.setRequestedBy(7L);
        task.setDiscoveryKind("RELATION");
        return task;
    }

    /**
     * 分别提供有、无完整采集键时的相同字段名。
     */
    private GovernanceDiscovery.DiscoveryInput directory(List<List<Pair>> foreignKeys) {
        var left =
                new Table("1", "products", List.of(new Field("11", "product_id", "bigint", null, true)), foreignKeys);
        var right = new Table("2", "display", List.of(new Field("22", "product_id", "bigint", null, true)), List.of());
        return new GovernanceDiscovery.DiscoveryInput(
                new Scope("RELATION", "1", List.of(left, right), List.of()),
                Map.of(
                        "11", new StructureRef("1", "8", "11", "9", "products.product_id", "bigint"),
                        "22", new StructureRef("2", "10", "22", "15", "display.product_id", "bigint")));
    }

    /**
     * 同一个候选正文是否成立取决于真实目录，而不是模型置信度。
     */
    private Proposal relation() {
        return new Proposal(
                "商品与展示",
                "products.product_id = display.product_id",
                "一对一",
                "",
                List.of(KEY),
                List.of(),
                List.of(),
                null,
                null);
    }
}
