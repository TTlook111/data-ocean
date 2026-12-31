package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.entity.vo.OutputRuleVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.ServiceActorPermission;
import com.dataocean.module.knowledge.service.KnowledgeVersionService;
import com.dataocean.module.query.entity.vo.QueryColumnVO;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.entity.vo.QuerySeriesWindowVO;
import com.dataocean.module.query.mapper.QueryExplanationMapper;
import com.dataocean.module.query.mapper.QueryExplanationMapper.Explanation;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.Request;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

/**
 * 对工业能耗和物流结果的说明验证数值符号、实际预算、授权、重试及原快照。
 */
class QueryExplanationsTest {
    /**
     * 模拟权威平台状态和可控的模型响应。
     */
    private final String id = UUID.randomUUID().toString();

    /**
     * 一次结果说明操作的幂等标识。
     */
    private final String command = UUID.randomUUID().toString();

    /**
     * 同一用例中用于比较说明时限的 UTC 时间。
     */
    private final LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

    /**
     * 控制原问数的交付和取消状态。
     */
    private final QueryRequestMapper queries = mock(QueryRequestMapper.class);

    /**
     * 模拟结果说明修订的读取与状态变更。
     */
    private final QueryExplanationMapper revisions = mock(QueryExplanationMapper.class);

    /**
     * 隔离解释模型的配置和调用结果。
     */
    private final QueryModels models = mock(QueryModels.class);

    /**
     * 核对说明修订事务的提交与回滚。
     */
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    /**
     * 模拟当前用户对原结果所属来源的权限。
     */
    private final AccessScopeService access = mock(AccessScopeService.class);

    /**
     * 提供原问数轮次及执行状态。
     */
    private final Request row = mock(Request.class);

    /**
     * 按正式序列化规则构造结果与说明数据。
     */
    private final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 使用各场景的原轮次和修订状态验证说明流程。
     */
    private QueryExplanations service;

    /**
     * 使用原账号、已交付快照及当前规则，真实说明逻辑不依赖数据库定时。
     */
    @BeforeEach
    void setup() {
        SecurityContextHolder.getContext()
                .setAuthentication(
                        new UsernamePasswordAuthenticationToken(new IamPrincipal(7, 1, "fixture", "能耗操作员"), null));
        var actors = mock(ServiceActorPermission.class);
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(actors.asActor(anyLong(), anyLong(), any(), anyString(), anyString()))
                .thenAnswer(call -> call.<Supplier<?>>getArgument(2).get());
        when(access.requireSource(7, 71)).thenReturn(new AccessScopeVO(null, List.of(), List.of()));
        when(row.id()).thenReturn(id);
        when(row.userId()).thenReturn(7L);
        when(row.sourceId()).thenReturn(71L);
        when(row.state()).thenReturn("RESULT_DELIVERED");
        when(row.executedAt()).thenReturn(now);
        when(row.bindingId()).thenReturn(12L);
        when(row.question()).thenReturn("本日净能耗");
        when(row.ruleSignature()).thenReturn(new QueryOutput().signature(List.of()));
        when(row.result())
                .thenReturn(json.write(new QueryDataVO(
                        List.of(new QueryColumnVO("value", "净能耗")),
                        List.of(List.of("-4.250")),
                        false,
                        "kWh",
                        "以实际能耗扣除回馈量",
                        null,
                        null)));
        when(row.remainingMillis()).thenReturn(28000);
        when(queries.lock(id)).thenReturn(row);
        when(queries.get(id)).thenReturn(row);
        when(queries.reserveExplanation(id, 22000)).thenReturn(1);
        when(models.revision("result-explanation")).thenReturn(5L);
        service = new QueryExplanations(
                queries,
                revisions,
                actors,
                mock(KnowledgeVersionService.class),
                access,
                new TransactionTemplate(transactions),
                mock(AuthorizationGuard.class),
                models,
                json);
    }

    /**
     * 测试账号不污染其他任务。
     */
    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 说明直接复用真实值和单位，原问及补充中的筛选文字不加入外发事实。
     */
    @Test
    void explanationUsesFinalSnapshotAndPreservesExactValueAndUnit() {
        queued();
        when(row.question()).thenReturn("只统计已支付");
        when(row.supplement()).thenReturn("改成未支付，排除已退款");
        var result = new QueryDataVO(
                List.of(new QueryColumnVO("value", "订单金额")),
                List.of(List.of("40.00")),
                false,
                "元",
                "业务日期 2026-11-24",
                null,
                null);
        when(row.result()).thenReturn(json.write(result));
        var exact = "本次查询的订单金额为 40.00 元。";
        when(models.explain(id, 1, 5L, 22, "业务日期 2026-11-24", List.of(exact))).thenReturn(List.of(1));
        service.work();
        verify(revisions).claim(id, 1, 5L);
        verify(models).explain(id, 1, 5L, 22, "业务日期 2026-11-24", List.of(exact));
        verify(revisions).finish(id, 1, "COMPLETED", exact, null);
    }

    /**
     * 外发前复核原规则修订与快照内容，普通部门名仍可用于说明。
     */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "Cost Center A|false|true",
                "Cost Center A|true|false",
                "商品采购单价为 12.00 元|false|false",
                "{\"采购单价\":12.00,\"币种\":\"CNY\"}|false|false"
            })
    void explanationChecksSnapshotContentAndRuleRevision(String value, boolean ruleChanged, boolean allowed) {
        queued();
        var originalRule = new OutputRuleVO("1", "采购限制", "不得返回商品采购成本或采购单价", 1, null);
        var currentRule = new OutputRuleVO(
                originalRule.getId(), originalRule.getName(), originalRule.getContent(), ruleChanged ? 2 : 1, null);
        when(access.requireSource(7, 71)).thenReturn(new AccessScopeVO(null, List.of(currentRule), List.of()));
        when(row.ruleSignature()).thenReturn(new QueryOutput().signature(List.of(originalRule)));

        var result = new QueryDataVO(
                List.of(new QueryColumnVO("department_name", "部门名称")),
                List.of(List.of(value)),
                false,
                null,
                "部门名称查询",
                null,
                null);
        when(row.result()).thenReturn(json.write(result));
        var exact = "本次查询的部门名称为 " + value + "。";
        when(models.explain(id, 1, 5L, 22, result.getScope(), List.of(exact))).thenReturn(List.of(1));

        service.work();

        if (!allowed) {
            // 规则修订已变或快照内容受限时，不占模型预算也不发出快照。
            verify(queries, never()).reserveExplanation(anyString(), anyInt());
            verify(models, never()).explain(anyString(), anyInt(), anyLong(), anyInt(), anyString(), any());
            verify(revisions).finish(id, 1, "FAILED", null, "NOT_AVAILABLE");
        } else {
            // 名称里的 Cost 是查询值，沿用已确认的部门列义。
            verify(revisions).finish(id, 1, "COMPLETED", exact, null);
        }
    }

    /**
     * 负值和小数尾零直接从快照交付。
     */
    @Test
    void negativeValueKeepsItsOriginalPrecision() {
        queued();
        var exact = "本次查询的净能耗为 -4.250 kWh。";
        when(models.explain(id, 1, 5L, 22, "以实际能耗扣除回馈量", List.of(exact))).thenReturn(List.of(1));
        service.work();
        verify(revisions).finish(id, 1, "COMPLETED", exact, null);
    }

    /**
     * 多行说明只交付选中行，业务日期不附带金额单位。
     */
    @Test
    void selectedTrendRowsKeepColumnMeaningAndUnits() {
        queued();
        var result = new QueryDataVO(
                List.of(new QueryColumnVO("date", "业务日期"), new QueryColumnVO("value", "订单金额")),
                List.of(List.of("2026-11-24", "40.00"), List.of("2026-11-25", "60.00")),
                false,
                "元",
                "业务日期 2026-11-24 至 2026-11-25",
                null,
                null);
        when(row.result()).thenReturn(json.write(result));
        var first = "第 1 行，业务日期为 2026-11-24，订单金额为 40.00 元。";
        var second = "第 2 行，业务日期为 2026-11-25，订单金额为 60.00 元。";
        when(models.explain(id, 1, 5L, 22, result.getScope(), List.of(first, second)))
                .thenReturn(List.of(2));
        service.work();
        verify(revisions).finish(id, 1, "COMPLETED", second, null);
    }

    /**
     * 两条合法长事实同时入选时仍交付完整正文，后续能容纳的事实可以补入。
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explanationKeepsWholeFactsWithinTextLimit(boolean includesShorterFact) {
        queued();
        var columns = List.of(
                new QueryColumnVO("summary", "摘要"),
                new QueryColumnVO("details", "情况"),
                new QueryColumnVO("notes", "备注"));
        var first = List.of("甲".repeat(180), "乙".repeat(180), "丙".repeat(180));
        var second = List.of("丁".repeat(180), "戊".repeat(180), "己".repeat(180));
        var shorter = List.of("庚".repeat(140), "辛".repeat(139), "壬".repeat(139));
        var rows = includesShorterFact ? List.of(first, second, shorter) : List.of(first, second);
        var result = new QueryDataVO(columns, rows, false, null, "合成查询", null, null);
        when(row.result()).thenReturn(json.write(result));

        var firstFact = "第 1 行，摘要为 " + first.get(0) + "，情况为 " + first.get(1) + "，备注为 " + first.get(2) + "。";
        var secondFact = "第 2 行，摘要为 " + second.get(0) + "，情况为 " + second.get(1) + "，备注为 " + second.get(2) + "。";
        var shorterFact = "第 3 行，摘要为 " + shorter.get(0) + "，情况为 " + shorter.get(1) + "，备注为 " + shorter.get(2) + "。";
        var facts = includesShorterFact ? List.of(firstFact, secondFact, shorterFact) : List.of(firstFact, secondFact);
        var selected = includesShorterFact ? List.of(2, 1, 3) : List.of(1, 2);
        var expected = includesShorterFact ? secondFact + shorterFact : firstFact;
        assertThat(firstFact.length() + secondFact.length()).isEqualTo(1122);
        assertThat(secondFact.length() + shorterFact.length()).isEqualTo(1000);
        when(models.explain(id, 1, 5L, 22, result.getScope(), facts)).thenReturn(selected);

        service.work();

        verify(queries).reserveExplanation(id, 22000);
        verify(revisions).finish(id, 1, "COMPLETED", expected, null);
    }

    /**
     * 单条事实已超限时，只有仍可完整交付的事实才能进入模型候选。
     */
    @Test
    void explanationOnlyOffersFactsThatFitOnTheirOwn() {
        queued();
        var label = "a".repeat(63);
        var columns = List.of(
                new QueryColumnVO(label + "1", label + "1"),
                new QueryColumnVO(label + "2", label + "2"),
                new QueryColumnVO(label + "3", label + "3"),
                new QueryColumnVO(label + "4", label + "4"));
        var longCell = "甲".repeat(200);
        var result = new QueryDataVO(
                columns,
                List.of(List.of(longCell, longCell, longCell, longCell), List.of("甲", "乙", "丙", "丁")),
                false,
                null,
                "合成查询",
                null,
                null);
        when(row.result()).thenReturn(json.write(result));
        var expected = "第 2 行，" + label + "1为 甲，" + label + "2为 乙，" + label + "3为 丙，" + label + "4为 丁。";
        when(models.explain(id, 1, 5L, 22, result.getScope(), List.of(expected)))
                .thenReturn(List.of(1));

        service.work();

        verify(revisions).finish(id, 1, "COMPLETED", expected, null);
    }

    /**
     * 确定性说明只能按已捕获的时间轴和原计划构造，不能把普通明细当作时间序列。
     */
    @Test
    void preparesOnlyVerifiedTimeSeriesAndPreservesReversePeriodOrder() {
        var data = datedAmounts(List.of(List.of("2026-12", "23"), List.of("2026-11", "11")));
        data.setColumns(List.of(new QueryColumnVO("comparison_month", "月份"), new QueryColumnVO("value", "实收")));
        when(row.result()).thenReturn(json.write(data));
        assertThat(service.series(row)).isNull();
        var window = new QueryProtocol.TimeSelection(null, "MONTH_COMPARE", "2026-12-01", "2026-11-30", false);
        var plan = new QueryProtocol.Plan("READY", null, "1", "SUM", "实收", "元", List.of(), List.of(), window);
        when(row.reasoning())
                .thenReturn(json.write(new QueryProtocol.Reasoning(null, "", List.of(), List.of(), plan, 1L)));
        var input = service.series(row);
        assertThat(input.start()).isEqualTo("2026-12");
        assertThat(input.end()).isEqualTo("2026-11");
        assertThat(input.rows()).isEqualTo(data.getRows());
        when(models.summarizeSeries(id, input)).thenThrow(QueryFailure.modelUnavailable());
        assertThat(service.compute(id, input)).isNull();
        when(row.result()).thenReturn(null);
        assertThat(service.series(row)).isNull();
    }

    /**
     * 计算服务未返回可用说明时，不得重新调用模型或伪造说明。
     */
    @Test
    void unavailableSeriesDoesNotConsumeModelBudget() {
        when(row.result()).thenReturn(json.write(datedAmounts(List.of())));
        queued();
        service.work();
        verify(revisions).finish(id, 1, "UNAVAILABLE", null, "NOT_AVAILABLE");
        verify(queries, never()).reserveExplanation(anyString(), anyInt());
    }

    /**
     * 取数实际覆盖一周时，与结果同时交付两端极值，首行不会冒充区间结论。
     */
    @Test
    void deliversRangeExtremaWithDatesWithoutCallingModel() {
        var data = datedAmounts(List.of(
                List.of("2026-11-10", "1192.33"),
                List.of("2026-11-11", "7392.60"),
                List.of("2026-11-12", "2193.20"),
                List.of("2026-11-13", "3648.40"),
                List.of("2026-11-14", "745.70"),
                List.of("2026-11-15", "2851.00"),
                List.of("2026-11-16", "1739.01")));
        when(row.result()).thenReturn(json.write(data));
        when(row.remainingMillis()).thenReturn(0);

        when(models.summarizeSeries(eq(id), any()))
                .thenReturn("单日净实收最低为 745.70 元（2026-11-14），最高为 7392.60 元（2026-11-11）。");
        service.initial(row, service.compute(id, service.series(row)));

        verify(revisions).addCompleted(id, "单日净实收最低为 745.70 元（2026-11-14），最高为 7392.60 元（2026-11-11）。");
        verify(revisions, never()).add(anyString(), anyInt(), anyString(), anyString());
        verify(queries, never()).reserveExplanation(anyString(), anyInt());
    }

    /**
     * 同一真实金额跨多日并列，缺测日期和负数不被误记为零。
     */
    @Test
    void completesPreviouslyQueuedRangeWithTiesAndMissingDays() {
        var data = datedAmounts(List.of(List.of("2026-11-16", "-2.500"), List.of("2026-11-10", "-2.50")));
        when(row.result()).thenReturn(json.write(data));
        queued();
        when(models.summarizeSeries(eq(id), any())).thenReturn("有数据的日期中，单日净实收最低和最高均为 -2.500 元（2026-11-10、2026-11-16）。");

        service.work();

        verify(revisions).claim(id, 1, null);
        verify(revisions).finish(id, 1, "COMPLETED", "有数据的日期中，单日净实收最低和最高均为 -2.500 元（2026-11-10、2026-11-16）。", null);
        verify(models, never()).explain(anyString(), anyInt(), anyLong(), anyInt(), anyString(), any());
        verify(queries, never()).reserveExplanation(anyString(), anyInt());
    }

    /**
     * 日期结果被截断时保留原说明入口，不把部分明细当成完整范围。
     */
    @Test
    void doesNotPresentTruncatedSeriesAsFullRange() {
        var data = datedAmounts(List.of(List.of("2026-11-10", "1192.33")));
        data.setTruncated(true);
        when(row.result()).thenReturn(json.write(data));

        service.initial(row, null);

        verify(revisions, never()).addCompleted(anyString(), anyString());
        verify(revisions).add(id, 1, id, "QUEUED");
    }

    /**
     * 构造带有已验证日期窗口的金额结果。
     */
    private QueryDataVO datedAmounts(List<List<String>> rows) {
        return new QueryDataVO(
                List.of(new QueryColumnVO("date", "业务日期"), new QueryColumnVO("value", "净实收")),
                rows,
                false,
                "元",
                "以成功支付扣除退款",
                null,
                new QuerySeriesWindowVO("2026-11-10", "2026-11-16"));
    }

    /**
     * 没有能完整交付的事实时，首次入队、详情、重试和旧队列领取按同一长度限制处理。
     */
    @Test
    void explanationWithoutDeliverableFactsDoesNotUseModelBudget() {
        var label = "a".repeat(63);
        var columns = List.of(
                new QueryColumnVO(label + "1", label + "1"),
                new QueryColumnVO(label + "2", label + "2"),
                new QueryColumnVO(label + "3", label + "3"),
                new QueryColumnVO(label + "4", label + "4"));
        var longCell = "甲".repeat(200);
        var result = new QueryDataVO(
                columns, List.of(List.of(longCell, longCell, longCell, longCell)), false, null, "合成查询", null, null);
        when(row.result()).thenReturn(json.write(result));
        when(revisions.latest(id)).thenReturn(revision("UNAVAILABLE", 1));

        service.initial(row, null);
        verify(revisions).add(id, 1, id, "UNAVAILABLE");
        var view = service.snapshot(row, result);
        assertThat(view.getStatus()).isEqualTo("UNAVAILABLE");
        assertThat(view.getBlockedReason()).isEqualTo("结果中的单条事实超出说明长度限制");
        assertThatThrownBy(() -> service.retry(id, command))
                .isInstanceOf(BizIllegalException.class)
                .hasMessage(view.getBlockedReason());
        verify(revisions, never()).add(eq(id), eq(2), anyString(), anyString());

        queued();
        service.work();
        verify(revisions).finish(id, 1, "UNAVAILABLE", null, "NOT_AVAILABLE");
        verify(queries, never()).reserveExplanation(anyString(), anyInt());
        verify(models, never()).explain(anyString(), anyInt(), anyLong(), anyInt(), anyString(), any());
    }

    /**
     * 不交付越界编号对应的说明。
     */
    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 2})
    void rejectsReferencesOutsideCurrentSnapshot(int index) {
        queued();
        when(models.explain(eq(id), eq(1), eq(5L), eq(22), eq("以实际能耗扣除回馈量"), any()))
                .thenReturn(List.of(index));
        service.work();
        verify(revisions).finish(id, 1, "FAILED", null, "EXPLANATION_FAILED");
    }

    /**
     * 目录失效、解释额度不足或结果被清理时，领取不发外部解释。
     */
    @ParameterizedTest
    @ValueSource(strings = {"resource", "reserved", "rules", "result", "missing"})
    void unavailableSnapshotDoesNotLeaveQueueWithData(String state) {
        queued();
        switch (state) {
            case "resource" -> when(row.remainingMillis()).thenReturn(1900);
            case "reserved" -> when(queries.reserveExplanation(id, 22000)).thenReturn(0);
            case "rules" -> when(row.ruleSignature()).thenReturn("other");
            case "result" -> when(row.executedAt()).thenReturn(now.minusDays(2));
            case "missing" -> {
                // 已经丢失原快照的旧记录也按现有路径结束。
                when(queries.tryLockForExplanation(id)).thenReturn(null);
                when(queries.get(id)).thenReturn(null);
            }
            default -> throw new AssertionError(state);
        }
        service.work();
        verify(revisions).finish(id, 1, "resource".equals(state) ? "UNAVAILABLE" : "FAILED", null, "NOT_AVAILABLE");
        verify(models, never()).explain(anyString(), anyInt(), anyLong(), anyInt(), anyString(), any());
    }

    /**
     * 当另一个消费者正锁住队列头时，跳到下一项，随后看到已领取的旧候选也不会重复调用。
     */
    @Test
    void skipsBusyRequestAndDoesNotDispatchAnAlreadyClaimedRevision() {
        queued();
        var held = UUID.randomUUID().toString();
        var head = new Explanation(held, 1, command, "QUEUED", null, null, null, null, now, now);
        when(revisions.candidates()).thenReturn(List.of(head, revision("QUEUED", 1)));
        when(queries.get(held)).thenReturn(mock(Request.class));
        when(revisions.lock(id, 1)).thenReturn(revision("QUEUED", 1), revision("GENERATING", 1));
        when(models.explain(eq(id), eq(1), eq(5L), eq(22), anyString(), any())).thenReturn(List.of(1));

        service.work();
        service.work();

        verify(revisions, never()).lock(held, 1);
        verify(revisions).claim(id, 1, 5L);
        verify(queries).reserveExplanation(id, 22000);
        verify(models).explain(eq(id), eq(1), eq(5L), eq(22), anyString(), any());
    }

    /**
     * 说明接收失败时退回同事务的预算，未取得修订的线程不能发起模型。
     */
    @Test
    void rollsBackBudgetWhenRevisionClaimDoesNotSucceed() {
        queued();
        when(revisions.claim(id, 1, 5L)).thenReturn(0);

        service.work();

        verify(transactions).commit(argThat(status -> status.isRollbackOnly()));
        verify(queries).reserveExplanation(id, 22000);
        verify(models, never()).explain(anyString(), anyInt(), anyLong(), anyInt(), anyString(), any());
        verify(revisions, never()).finish(anyString(), anyInt(), anyString(), any(), any());
    }

    /**
     * 重试只登记新修订，重复命令直接回读，已完成结果不再覆盖。
     */
    @Test
    void explanationRetryIsIdempotentAndBounded() {
        when(revisions.latest(id)).thenReturn(revision("FAILED", 2));
        assertThat(service.retry(id, command).getRevision()).isEqualTo(3);
        verify(revisions).add(id, 3, command, "QUEUED");
        when(revisions.byCommand(id, command)).thenReturn(revision("QUEUED", 3));
        assertThat(service.retry(id, command).getStatus()).isEqualTo("QUEUED");
        when(revisions.byCommand(id, command)).thenReturn(null);
        when(revisions.latest(id)).thenReturn(revision("COMPLETED", 3), revision("FAILED", 4));
        assertThatThrownBy(() -> service.retry(id, command)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.retry(id, command)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.retry("invalid", command)).isInstanceOf(BizIllegalException.class);
        service.initial(row, null);
        service.stop(id);
        service.expire();
        verify(revisions).add(id, 1, id, "QUEUED");
        verify(revisions).stop(id);
        verify(revisions).expire();
    }

    /**
     * 旧版在调用前终止的说明可以在当前额度内重新生成。
     */
    @Test
    void retriesLegacyExplanationThatStoppedBeforeCallingTheModel() {
        when(revisions.latest(id)).thenReturn(revision("UNAVAILABLE", 1));
        assertThat(service.view(QueryService.readHead(row, service.latest(id))).getStatus())
                .isEqualTo("NOT_GENERATED");
        var view = service.snapshot(row, json.read(row.result(), QueryDataVO.class));
        assertThat(view.getStatus()).isEqualTo("NOT_GENERATED");
        assertThat(view.getBlockedReason()).isNull();
        assertThat(service.retry(id, command).getStatus()).isEqualTo("QUEUED");
        verify(revisions).add(id, 2, command, "QUEUED");
    }

    /**
     * 首次说明按交付后预算和实际快照判断，两个临界值以内仍可入队。
     */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {"1|1999|UNAVAILABLE|本次说明的可用处理预算已用完", "21|28000|UNAVAILABLE|结果超过 20 行，无法生成说明", "20|2000|QUEUED|"})
    void initialUsesDeliveryBudgetAndResultSize(int rows, int budget, String expected, String reason) {
        var data = dataWithRows(rows);
        when(row.remainingMillis()).thenReturn(budget);
        when(row.result()).thenReturn(json.write(data));
        service.initial(row, null);
        verify(revisions).add(id, 1, id, expected);

        // 升级前若已有首条任务排队，也直接反映当前限制。
        when(revisions.latest(id)).thenReturn(revision("QUEUED", 1));
        var view = service.snapshot(row, data);
        assertThat(view.getStatus()).isEqualTo(expected);
        assertThat(view.getBlockedReason()).isEqualTo(reason);
    }

    /**
     * 旧命令回放保留原说明修订，当前生成资格由最新修订统一决定。
     */
    @Test
    void replayReturnsOriginalRevisionWithLatestRetryEligibility() {
        when(revisions.byCommand(id, command)).thenReturn(revision("FAILED", 2));
        when(revisions.latest(id)).thenReturn(revision("FAILED", 4));

        var replay = service.retry(id, command);
        assertThat(replay.getRevision()).isEqualTo(2);
        assertThat(replay.getStatus()).isEqualTo("FAILED");
        assertThat(replay.getBlockedReason()).isEqualTo("本次说明的重试次数已用完");
        assertThatThrownBy(() -> service.retry(id, UUID.randomUUID().toString()))
                .isInstanceOf(BizIllegalException.class)
                .hasMessage(replay.getBlockedReason());
        verify(revisions, never()).add(anyString(), anyInt(), anyString(), anyString());
    }

    /**
     * 21 行快照在入队前拦截，旧队列领取也不发模型，20 行仍可生成。
     */
    @Test
    void oversizedResultBlocksNewRevisionAndLegacyQueue() {
        when(revisions.latest(id)).thenReturn(revision("FAILED", 1));
        var aboveLimit = dataWithRows(21);
        when(row.result()).thenReturn(json.write(aboveLimit));
        var view = service.snapshot(row, aboveLimit);
        assertThat(view.getStatus()).isEqualTo("UNAVAILABLE");
        assertThat(view.getBlockedReason()).isEqualTo("结果超过 20 行，无法生成说明");
        assertThatThrownBy(() -> service.retry(id, command))
                .isInstanceOf(BizIllegalException.class)
                .hasMessage(view.getBlockedReason());
        verify(revisions, never()).add(anyString(), anyInt(), anyString(), anyString());

        // 升级前遗留的队列也会结束为不可用。
        queued();
        service.work();
        verify(revisions).finish(id, 1, "UNAVAILABLE", null, "NOT_AVAILABLE");
        verify(queries, never()).reserveExplanation(anyString(), anyInt());
        verify(models, never()).explain(anyString(), anyInt(), anyLong(), anyInt(), anyString(), any());

        // 端点边界包含第 20 行。
        when(row.result()).thenReturn(json.write(dataWithRows(20)));
        assertThat(service.retry(id, command).getStatus()).isEqualTo("QUEUED");
        verify(revisions).add(id, 2, command, "QUEUED");
    }

    /**
     * 预算耗尽与次数耗尽使用各自原因，前端详情与接口拒绝保持一致。
     */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {"1999|1|本次说明的可用处理预算已用完", "28000|4|本次说明的重试次数已用完"})
    void exhaustedExplanationShowsExactReasonAndCannotRetry(int budget, int version, String reason) {
        when(row.remainingMillis()).thenReturn(budget);
        when(revisions.latest(id)).thenReturn(revision("FAILED", version));
        var view = service.snapshot(row, json.read(row.result(), QueryDataVO.class));
        assertThat(view.getBlockedReason()).isEqualTo(reason);
        assertThatThrownBy(() -> service.retry(id, command))
                .isInstanceOf(BizIllegalException.class)
                .hasMessage(reason);
        verify(revisions, never()).add(anyString(), anyInt(), anyString(), anyString());
    }

    /**
     * 构造跨行数上限的合成结果。
     */
    private QueryDataVO dataWithRows(int size) {
        var rows = IntStream.rangeClosed(1, size)
                .mapToObj(number -> List.of(Integer.toString(number)))
                .toList();
        return new QueryDataVO(List.of(new QueryColumnVO("value", "净能耗")), rows, false, "kWh", "合成结果", null, null);
    }

    /**
     * 只领取权威状态仍处于排队的修订。
     */
    private void queued() {
        var revision = revision("QUEUED", 1);
        when(revisions.candidates()).thenReturn(List.of(revision));
        when(queries.tryLockForExplanation(id)).thenReturn(row);
        when(revisions.lock(id, 1)).thenReturn(revision);
        when(revisions.claim(eq(id), eq(1), any())).thenReturn(1);
    }

    /**
     * 构造带有固定版本及原请求的内部快照。
     */
    private Explanation revision(String state, int version) {
        return new Explanation(id, version, command, state, null, null, null, now.plusMinutes(1), now, now);
    }

    /**
     * 日期序列必须完整且有明确的值列，不对残缺或超限快照给出整段结论。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "null", "rows", "columns", "long", "first", "second", "key", "start", "end", "single", "plan", "mode"
            })
    void rejectsIncompleteSeries(String change) {
        var data = datedAmounts(List.of());
        var date = new QueryColumnVO("date", "日期");
        var value = new QueryColumnVO("value", "数值");
        switch (change) {
            case "rows" -> data.setRows(null);
            case "columns" -> data.setColumns(null);
            case "long" -> data.setRows(Collections.nCopies(QueryJdbc.MAX_RESULT_ROWS + 1, List.of("2026-11-10", "1")));
            case "first" -> data.setColumns(Arrays.asList(null, value));
            case "second" -> data.setColumns(Arrays.asList(date, null));
            case "key" -> data.setColumns(List.of(date, date));
            case "start" -> data.setSeries(new QuerySeriesWindowVO(null, "2026-11-16"));
            case "end" -> data.setSeries(new QuerySeriesWindowVO("2026-11-10", null));
            case "single" -> data.setSeries(new QuerySeriesWindowVO("2026-11-10", "2026-11-10"));
            case "plan", "mode" -> {
                data.setColumns(List.of(new QueryColumnVO("comparison_month", "月份"), value));
                var plan = new QueryProtocol.Plan("READY", null, "1", "VALUES", null, null, List.of(), List.of());
                when(row.reasoning())
                        .thenReturn(json.write(new QueryProtocol.Reasoning(
                                null, "", List.of(), List.of(), "plan".equals(change) ? null : plan, 1L)));
            }
        }
        when(row.result()).thenReturn("null".equals(change) ? "null" : json.write(data));
        assertThat(service.series(row)).isNull();
        if (Set.of("null", "rows").contains(change)) {
            service.initial(row, null);
            verify(revisions).add(id, 1, id, "UNAVAILABLE");
        }
    }

    /**
     * 模型只能引用本次快照中的有效事实，不得用重复、空或越界序号拼装正文。
     */
    @ParameterizedTest
    @ValueSource(strings = {"null", "empty", "excess", "repeat", "missing"})
    void refusesInvalidFactSelection(String kind) {
        queued();
        List<Integer> selection =
                switch (kind) {
                    case "null" -> null;
                    case "empty" -> List.of();
                    case "excess" -> IntStream.rangeClosed(1, 100).boxed().toList();
                    case "repeat" -> List.of(1, 1);
                    default -> Collections.singletonList(null);
                };
        when(models.explain(eq(id), eq(1), eq(5L), eq(22), any(), any())).thenReturn(selection);
        service.work();
        verify(revisions).finish(id, 1, "FAILED", null, "EXPLANATION_FAILED");
    }

    /**
     * 空记录、空值和零必须生成不同的事实，空单位不应带来额外空格。
     */
    @ParameterizedTest
    @CsvSource({"empty,本次查询没有匹配记录。", "missing,净能耗暂无数据。", "zero,本次查询的净能耗为 0。"})
    void preservesAbsenceAndZero(String kind, String text) {
        queued();
        var data = dataWithRows(1);
        data.setRows(
                "empty".equals(kind)
                        ? List.of()
                        : List.of(Collections.singletonList("zero".equals(kind) ? "0" : null)));
        // 有单位的空值不附带单位，空白单位的实测零照常保留。
        data.setUnit("missing".equals(kind) ? "千瓦时" : " ");
        when(row.result()).thenReturn(json.write(data));
        when(models.explain(id, 1, 5L, 22, data.getScope(), List.of(text))).thenReturn(List.of(1));
        service.work();
        verify(revisions).finish(id, 1, "COMPLETED", text, null);
    }

    /**
     * 重试只针对本人现存结果，首次重试和回放分别使用各自的版本。
     */
    @Test
    void onlyOwnerCanRetryExistingSnapshot() {
        var data = dataWithRows(1);
        assertThat(service.snapshot(row, data)).isNull();
        assertThat(service.retry(id, command).getRevision()).isOne();
        when(row.userId()).thenReturn(8L);
        assertThatThrownBy(() -> service.retry(id, command)).isInstanceOf(BizIllegalException.class);
        when(queries.lock(id)).thenReturn(null);
        assertThatThrownBy(() -> service.retry(id, command)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.retry(null, command)).isInstanceOf(BizIllegalException.class);
    }
}
