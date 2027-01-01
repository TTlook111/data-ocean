package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.module.access.entity.vo.AccessSourceOptionVO;
import com.dataocean.module.access.entity.vo.OutputRuleVO;
import com.dataocean.module.datasource.source.SourceMetadata.Session;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.PinnedEvidence;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.mapper.QueryRequestMapper.Request;
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Grouping;
import com.dataocean.module.query.service.QueryProtocol.Hit;
import com.dataocean.module.query.service.QueryProtocol.Intent;
import com.dataocean.module.query.service.QueryProtocol.Memory;
import com.dataocean.module.query.service.QueryProtocol.MemoryTurn;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.QueryGoal;
import com.dataocean.module.query.service.QueryProtocol.Reasoning;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;

import java.sql.SQLException;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 通过实际工作者入口验证回包约束、跨节点调度和执行接管。
 */
class QueryWorkerTest extends QueryServiceFixture {
    /**
     * 规划前核权明确拒绝时，不能改记知识不足或进入任何业务 SQL 路径。
     */
    @Test
    void stopsRestrictedOutputBeforePlanningAndDispatch() throws SQLException {
        ready();
        var names = List.of(new QueryCorpus.OutputColumn("route", "线路", "配送线路", true));
        grant.setRules(List.of(new OutputRuleVO("7", "字段限制", "不得返回字段：12", 1, null)));
        String question = "逐条列出配送线路";
        when(row.question()).thenReturn(question);
        when(corpus.outputColumns(eq(SOURCE), anyList(), eq(Set.of(12L)))).thenReturn(names);
        doThrow(QueryFailure.denied()).when(models).checkRequest(id, question, List.of(), names);
        worker.work();
        verify(requests).stop(eq(id), eq(2), eq("PERMISSION_DENIED"), eq("NOT_SUBMITTED"), any(), any(), isNull());
        verify(models, never()).plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), any());
        verify(requests, never()).permit(any());
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
    }

    /**
     * 知识交付只能携带唯一正文定位，禁止夹带可执行计划、缺失正文或未通过复核的片段。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "missing",
                "negative",
                "operation",
                "date",
                "group",
                "metric",
                "unit",
                "factor",
                "prompt",
                "fields",
                "projection",
                "filters",
                "condition",
                "binding",
                "composed",
                "null",
                "blank",
                "denied",
                "lost"
            })
    void rejectsInvalidKnowledgeReceipt(String change) throws SQLException {
        ready();
        var basis = corpus.basis(SOURCE, new Hit("6", 0, "digest"));
        when(basis.text()).thenReturn("null".equals(change) ? null : "blank".equals(change) ? " " : "正式定义");
        when(basis.composed()).thenReturn("composed".equals(change));
        var knowledge = new Plan(
                "KNOWLEDGE",
                "prompt".equals(change) ? "补充" : null,
                "binding".equals(change) ? "7" : "6",
                "operation".equals(change) ? "VALUES" : null,
                "metric".equals(change) ? "数量" : null,
                "unit".equals(change) ? "件" : null,
                "fields".equals(change) ? null : "projection".equals(change) ? List.of(label) : List.of(),
                "filters".equals(change)
                        ? null
                        : "condition".equals(change) ? List.of(new Condition(label, "甲")) : List.of(),
                "date".equals(change) ? new TimeSelection(label, "DAY", null, null, false) : null,
                "group".equals(change) ? new Grouping(label, null, null) : null,
                "missing".equals(change) ? null : Integer.valueOf("negative".equals(change) ? -1 : 0),
                "factor".equals(change) ? 10 : null);
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(knowledge);
        if ("denied".equals(change)) {
            when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                    .thenReturn("DENY");
        }
        worker.work();
        verify(requests, never()).permit(any());
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
        if ("lost".equals(change)) {
            verify(requests).deliverKnowledge(eq(id), eq(2), eq(BINDING), anyString(), anyString());
            verify(requests).stop(eq(id), eq(2), eq("TECHNICAL_FAILURE"), anyString(), any(), any(), any());
        } else {
            verify(requests, never()).deliverKnowledge(anyString(), anyInt(), anyLong(), anyString(), anyString());
        }
    }

    /**
     * 绑定回包与规划提案分开校验，不能借修改筛选、伪造回指或夹带章节获得许可。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "replan",
                "missing",
                "decision",
                "filters",
                "conditions",
                "section",
                "retain",
                "foreign",
                "extra",
                "unproven",
                "field",
                "group",
                "noFields"
            })
    void refusesUnprovenBindingBeforeExecution(String change) throws SQLException {
        ready();
        var condition = new Condition(label, "东线");
        var candidate = new Plan(
                "decision".equals(change) ? "WAIT" : "READY",
                null,
                "6",
                "VALUES",
                null,
                null,
                "noFields".equals(change)
                        ? null
                        : "field".equals(change) ? List.of(new Field("unknown", "key")) : List.of(label),
                "filters".equals(change) ? null : "unproven".equals(change) ? List.of(condition) : List.of(),
                null,
                "group".equals(change) ? new Grouping(new Field("unknown", "site"), null, null) : null,
                "section".equals(change) ? 0 : null);
        var receipt = new QueryModels.Resolution(
                "replan".equals(change) ? QueryModels.Next.PLAN : QueryModels.Next.READY,
                "missing".equals(change) ? null : candidate,
                null,
                "foreign".equals(change) ? "other" : null,
                "retain".equals(change),
                "conditions".equals(change) ? null : "extra".equals(change) ? List.of(condition) : List.of());
        decision("bind", receipt);
        worker.work();
        verify(requests, never()).permit(any());
        verify(jdbc, never()).compile(any(), any());
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
    }

    /**
     * 新旧时间回执、规划绑定阶段返回能力缺口时均不得编译或派发业务 SQL。
     */
    @ParameterizedTest
    @CsvSource({"frame,2", "route,2", "bind,2", "frame,3", "route,3", "bind,3"})
    void stopsUnsupportedWindowsBeforeJdbc(String stage, int version) throws SQLException {
        ready();
        when(models.workflowVersion()).thenReturn(version);
        if (version == 3 && !"frame".equals(stage)) {
            // 版本三只能按已核验的调度阶段进入首次规划，停止回执不得申请后续审核。
            when(models.dispatch(any(), any())).thenAnswer(call -> {
                var observation = call.<QueryDispatch.Observation>getArgument(1);
                var action =
                        switch (observation.stage()) {
                            case OPEN -> QueryDispatch.Action.UNDERSTAND;
                            case INTENT -> QueryDispatch.Action.RECALL;
                            case HITS -> QueryDispatch.Action.USE_HITS;
                            case EVIDENCE -> QueryDispatch.Action.PLAN;
                            default -> throw new AssertionError(observation.stage());
                        };
                return new QueryDispatch.Decision(observation.stage(), action);
            });
        }
        if ("frame".equals(stage)) {
            // 首次上下文节点已经记录未能表示的两个独立时间窗口。
            var day = time.toInstant(ZoneOffset.UTC)
                    .atZone(ZoneId.of("Asia/Shanghai"))
                    .toLocalDate();
            var intent = new QueryCalendar.TimeIntent(
                    List.of("2025年3月12日至15日", "2025年4月"), QueryCalendar.TimeOutput.SEPARATE);
            var calendar =
                    new QueryCalendar(day, QueryCalendar.Kind.MODEL, null, null, false, false, false, false, intent);
            var history = new QueryHistory(null, QueryHistory.Kind.NEW, null, null, null, null, false, "运费");
            var frame = new QueryModels.Frame(
                    calendar, history, List.of(), null, List.of(), QueryDispatch.Action.UNSUPPORTED_TIME_WINDOWS, null);
            doReturn(frame).when(models).frame(any(), any());
        } else {
            // 兼容已有阶段回执，未获 Python 完整执行决定之前继续停止。
            decision(
                    stage,
                    new QueryModels.Resolution(
                            QueryModels.Next.UNSUPPORTED_TIME_WINDOWS, null, null, null, false, List.of()));
        }
        worker.work();
        verify(requests)
                .stop(
                        eq(id),
                        eq(2),
                        eq("KNOWLEDGE_INSUFFICIENT"),
                        anyString(),
                        eq("UNSUPPORTED_TIME_WINDOWS"),
                        any(),
                        any());
        verify(requests, never()).permit(any());
        verify(jdbc, never()).compile(any(), any());
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
        if (!"bind".equals(stage)) {
            // 早期能力缺口无需调用规划节点。
            verify(models, never()).plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), any());
        }
        if ("frame".equals(stage)) {
            // 未能表达整题时，不调用任何跨阶段调度工具。
            verify(models, never()).dispatch(any(), any());
        }
    }

    /**
     * 历史裁剪只能在原列表内，不能用越界索引回读更多记录或跳过话题冻结。
     */
    @ParameterizedTest
    @ValueSource(strings = {"negative", "pastEnd", "stage", "lost", "restated", "freeze", "lease"})
    void stopsBeforeRecallOnInvalidFrameOrLostLease(String change) throws SQLException {
        ready();
        var day = time.toInstant(ZoneOffset.UTC)
                .atZone(ZoneId.of("Asia/Shanghai"))
                .toLocalDate();
        var calendar = new QueryCalendar(
                day,
                QueryCalendar.Kind.NONE,
                null,
                null,
                false,
                false,
                false,
                Set.of("lost", "restated").contains(change),
                null);
        var history = new QueryHistory(null, QueryHistory.Kind.NEW, null, null, null, null, false, "原问");
        var frame = new QueryModels.Frame(
                calendar,
                history,
                List.of(),
                "negative".equals(change) ? -1 : "pastEnd".equals(change) ? 1 : 0,
                List.of(),
                "stage".equals(change) ? QueryDispatch.Action.PLAN : QueryDispatch.Action.UNDERSTAND,
                null);
        doReturn(frame).when(models).frame(any(), any());
        when(row.previousId()).thenReturn(command);
        if (calendar.restated()) {
            when(row.supplement()).thenReturn("补充后的完整问题");
            when(models.understand(any(), eq(31L), anyInt(), eq("补充后的完整问题"), any()))
                    .thenReturn(new Intent("完整问题", List.of(), false));
        }
        if ("restated".equals(change)) {
            when(requests.freezeDecision(eq(id), eq(2), eq("$.standaloneRound"), anyString()))
                    .thenReturn(1);
        }
        if ("freeze".equals(change)) {
            when(requests.freeze(eq(id), eq(2), anyString())).thenReturn(0);
        }
        if ("lease".equals(change)) {
            when(requests.stage(eq(id), eq(2), anyString())).thenReturn(0);
        }
        worker.work();
        if ("restated".equals(change)) {
            verify(requests).freezeDecision(id, 2, "$.standaloneRound", "0");
            verify(models).retrieve(any(), anyString(), anyList(), anyInt());
        } else {
            verify(requests, never()).permit(any());
        }
    }

    /**
     * 接管过程中原任务可能已被其他工作者交付或换代。失去归属时不得写入失败或重新执行。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "missing",
                "stale",
                "ended",
                "captured",
                "lease",
                "lost",
                "terminal",
                "local",
                "noSession",
                "race"
            })
    void handlesRacesWhenRecoveringExecution(String change) throws SQLException {
        ready();
        var session = new Session("fixture", 9, null, "do-query-fixture");
        when(row.state()).thenReturn("EXECUTING");
        when(row.executionId()).thenReturn("existing");
        when(row.executionState()).thenReturn("UNKNOWN");
        when(row.sourceSession()).thenReturn("noSession".equals(change) ? null : json.write(session));
        when(row.reasoning()).thenReturn(json.write(new Reasoning(null, null, List.of(), List.of(), null, 4L)));
        var next = record("EXECUTING");
        when(next.executionId()).thenReturn("existing");
        if (Set.of("stale", "lease").contains(change)) {
            when(next.runVersion()).thenReturn(3);
        } else if (Set.of("captured", "race").contains(change)) {
            delivered(next);
            when(next.state()).thenReturn("FINALIZING");
            when(requests.get(id)).thenReturn(next);
            when(requests.deliver(id, 2)).thenReturn(1);
        } else {
            when(next.state()).thenReturn("USER_CANCELLED");
        }
        boolean early = Set.of("missing", "stale", "ended", "captured").contains(change);
        Request replacement = Set.of("missing", "lost").contains(change) ? null : next;
        when(requests.byExecution(id, "existing")).thenReturn(early ? replacement : row, replacement);
        when(jdbc.isInFlight("existing")).thenReturn("local".equals(change));
        when(jdbc.isStopped(SOURCE, 4L, session)).thenReturn(true);
        worker.work();
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
        verify(requests, never()).finishMissing(anyString(), anyInt(), anyString());
        verify(requests, times(Set.of("race", "captured").contains(change) ? 1 : 0))
                .deliver(id, 2);
        verify(requests, times(Set.of("noSession", "local").contains(change) ? 1 : 0))
                .verifyExecution(id, 2, "existing");
    }

    /**
     * 只有原验收人可以借用临时候选。即使其他知识可查，也不能用于本题交付。
     */
    @Test
    void verifiesTrialIdentityBeforeDelivering() {
        var guard = new QueryRunAccess(requests, actors, access, catalog, versions);
        assertThatThrownBy(() -> guard.trial(row)).isInstanceOf(QueryFailure.class);
        when(row.validation()).thenReturn(true);
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(BINDING);
        when(versions.validationEvidence(SOURCE, id)).thenReturn(new PinnedEvidence(source, binding, Map.of()));
        var signature = new QueryOutput().signature(grant.getRules());
        guard.verifyRunning(row, BINDING, signature);
        verify(actors).require(USER, 1, "test-cases.view", "test-cases.review");
        assertThatThrownBy(() -> guard.verifyRunning(row, BINDING + 1, signature))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("TECHNICAL_FAILURE");
        verify(versions, never()).requirePinnedForQuery(anyLong(), anyLong());
    }

    /**
     * 原任务代次、取消、终态和当前规则分别约束工作者，排队任务不能越过失效租约。
     */
    @ParameterizedTest
    @ValueSource(strings = {"missing", "version", "expired", "lease", "terminal", "cancel", "rules"})
    void guardsExecutionAgainstStaleOwnership(String change) {
        var guard = new QueryRunAccess(requests, actors, access, catalog, versions);
        var latest = record("RETRIEVING");
        when(requests.get(id)).thenReturn(latest);
        switch (change) {
            case "missing" -> when(requests.get(id)).thenReturn(null);
            case "version" -> when(latest.runVersion()).thenReturn(3);
            case "expired" -> when(latest.leaseUntil()).thenReturn(time.minusMinutes(1));
            case "lease" -> when(latest.leaseUntil()).thenReturn(null);
            case "terminal" -> when(latest.state()).thenReturn("RESULT_DELIVERED");
            case "cancel" -> when(latest.cancelRequested()).thenReturn(true);
        }
        var sig = "rules".equals(change) ? "obsolete" : new QueryOutput().signature(List.of());
        assertThatThrownBy(() -> guard.requireRules(row, sig)).isInstanceOf(QueryFailure.class);
        if (Set.of("missing", "cancel", "terminal", "rules").contains(change)) {
            assertThatThrownBy(() -> guard.verifyRunning(row, BINDING, sig)).isInstanceOf(QueryFailure.class);
        }
        verify(versions, never()).requirePinnedForQuery(anyLong(), anyLong());
    }

    /**
     * 跨代次和并发被领取的任务必须让出，不得以旧线程写入新的失败状态。
     */
    @Test
    void skipsUnavailableClaimsAndTransferredExecutions() throws SQLException {
        ready();
        when(requests.candidates()).thenReturn(List.of(command, id));
        when(requests.next(command)).thenReturn(null);
        when(requests.claim(id, 2)).thenReturn(0, 1);
        assertThat(worker.work()).isFalse();
        verify(models, never()).requireWorker();
        var newer = record("RETRIEVING");
        when(newer.runVersion()).thenReturn(3);
        doAnswer(call -> {
                    when(requests.get(id)).thenReturn(newer);
                    throw QueryFailure.technical();
                })
                .when(models)
                .requireWorker();
        assertThat(worker.work()).isTrue();
        verify(requests, never()).stop(anyString(), anyInt(), anyString(), any(), any(), any(), any());
        verify(requests, never()).permit(any());
    }

    /**
     * 运行期故障必须先读权威执行台账，已派发只核实同一次执行，完成后不能回退。
     */
    @ParameterizedTest
    @ValueSource(strings = {"missing", "newer", "inFlight", "captured", "notIssued"})
    void reconcilesUnexpectedFailureWithLedger(String state) throws SQLException {
        ready();
        var latest = record("inFlight".equals(state) ? "EXECUTING" : "FINALIZING");
        if (!"notIssued".equals(state)) {
            when(latest.executionId()).thenReturn("sent");
        }
        if ("newer".equals(state)) {
            when(latest.runVersion()).thenReturn(3);
        }
        doAnswer(call -> {
                    when(requests.get(id)).thenReturn("missing".equals(state) ? null : latest);
                    var failure = new IllegalStateException("fixture");
                    failure.setStackTrace(new StackTraceElement[0]);
                    throw failure;
                })
                .when(models)
                .requireWorker();
        worker.work();
        verify(requests, times("inFlight".equals(state) ? 1 : 0)).verifyExecution(id, 2, "sent");
        verify(requests, times("notIssued".equals(state) ? 1 : 0))
                .stop(
                        eq(id),
                        eq(2),
                        eq("TECHNICAL_FAILURE"),
                        eq("NOT_SUBMITTED"),
                        eq("QUERY_RUNTIME_FAILURE"),
                        any(),
                        any());
        verify(requests, never()).permit(any());
    }

    /**
     * 平台授权、服务故障与来源知识不可用分别结算，不得把异常原文交付给用户。
     */
    @ParameterizedTest
    @CsvSource({
        "AUTH_REQUIRED,PERMISSION_DENIED",
        "PERMISSION_DENIED,PERMISSION_DENIED",
        "INTERNAL_ERROR,TECHNICAL_FAILURE"
    })
    void stopsAtFailedAccessBoundary(ErrorCode code, String expected) throws SQLException {
        ready();
        when(access.requireSource(USER, SOURCE)).thenThrow(new BizIllegalException(code, "内部诊断"));
        worker.work();
        verify(requests).stop(eq(id), eq(2), eq(expected), eq("NOT_SUBMITTED"), any(), any(), any());
        verify(models, never()).requireWorker();
    }

    /**
     * 错误回包不能触发授权外的模型节点、重复规划或错误的授权继承。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "summary",
                "fixed",
                "crossed",
                "rerank",
                "single",
                "repeat",
                "wait",
                "ambiguous",
                "lost",
                "repair",
                "stop",
                "unavailable",
                "review"
            })
    void followsVersionThreeDispatch(String scenario) throws SQLException {
        ready();
        when(models.workflowVersion()).thenReturn(3);
        boolean fixed = "fixed".equals(scenario);
        boolean summary = fixed || "summary".equals(scenario);
        boolean repair = Set.of("repair", "stop", "unavailable").contains(scenario);
        if (summary) {
            var old = new MemoryTurn("old", null, null, plan);
            when(context.capture(eq(row), anyString()))
                    .thenReturn(new Memory(time.toInstant(ZoneOffset.UTC).toString(), List.of(), List.of(old)));
            if (fixed) {
                frameDecision(QueryDispatch.Action.RECALL, null, null, false, List.of());
            }
        }
        if ("single".equals(scenario)) {
            when(models.rerankRevision()).thenReturn(44L);
        }
        if ("wait".equals(scenario)) {
            decision(
                    "route",
                    new QueryModels.Resolution(QueryModels.Next.WAIT, null, "需要哪个站点？", null, false, List.of()));
            when(requests.waitForAnswer(id, 2, "需要哪个站点？")).thenReturn(1);
        }
        if ("ambiguous".equals(scenario)) {
            when(models.understand(any(), anyLong(), anyInt(), anyString(), any()))
                    .thenReturn(new Intent("名单", List.of(), true, "MEMBERS"));
            when(requests.waitForAnswer(eq(id), eq(2), anyString())).thenReturn(1);
        }
        if ("repeat".equals(scenario)) {
            decision("route", new QueryModels.Resolution(QueryModels.Next.READY, plan, null, null, false, List.of()));
        }
        if (repair) {
            when(models.repairRevision()).thenReturn("unavailable".equals(scenario) ? 0L : 43L);
            when(jdbc.compile(any(), any())).thenThrow(QueryFailure.invalidParameter());
            when(models.repairParameter(
                            any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), any(), any()))
                    .thenReturn(new Plan("CLARIFY", "请选择列", null, null, null, null, List.of(), List.of()));
            when(requests.waitForAnswer(id, 2, "请选择列")).thenReturn(1);
        }
        if ("review".equals(scenario)) {
            when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), any(), any()))
                    .thenThrow(QueryFailure.technical("MODEL_SEMANTIC_RESPONSE_INVALID"));
        }
        var stages = new ArrayList<QueryDispatch.Stage>();
        when(models.dispatch(any(), any())).thenAnswer(call -> {
            var observation = call.<QueryDispatch.Observation>getArgument(1);
            stages.add(observation.stage());
            var action =
                    switch (observation.stage()) {
                        case OPEN -> summary
                                ? QueryDispatch.Action.SUMMARY
                                : "crossed".equals(scenario)
                                        ? QueryDispatch.Action.RECALL
                                        : QueryDispatch.Action.UNDERSTAND;
                        case HISTORY -> fixed ? QueryDispatch.Action.RECALL : QueryDispatch.Action.UNDERSTAND;
                        case INTENT -> "ambiguous".equals(scenario)
                                ? QueryDispatch.Action.WAIT
                                : QueryDispatch.Action.RECALL;
                        case HITS -> Set.of("rerank", "single").contains(scenario)
                                ? QueryDispatch.Action.RERANK
                                : QueryDispatch.Action.USE_HITS;
                        case EVIDENCE -> "wait".equals(scenario)
                                ? QueryDispatch.Action.WAIT
                                : "lost".equals(scenario) ? QueryDispatch.Action.REUSE : QueryDispatch.Action.PLAN;
                        case INVALID -> "repair".equals(scenario)
                                ? QueryDispatch.Action.REPAIR
                                : QueryDispatch.Action.STOP;
                        case COMPILED -> QueryDispatch.Action.REVIEW;
                        case REVIEW_ERROR -> QueryDispatch.Action.STOP;
                    };
            return new QueryDispatch.Decision(observation.stage(), action);
        });
        worker.work();
        if (summary) {
            assertThat(stages)
                    .startsWith(QueryDispatch.Stage.OPEN, QueryDispatch.Stage.HISTORY)
                    .endsWith(QueryDispatch.Stage.COMPILED);
        } else {
            verify(requests, never()).permit(any());
        }
        if (repair) {
            assertThat(stages).endsWith(QueryDispatch.Stage.INVALID);
            verify(models, times("repair".equals(scenario) ? 1 : 0))
                    .repairParameter(
                            any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), any(), any());
        }
        if ("review".equals(scenario)) {
            assertThat(stages).endsWith(QueryDispatch.Stage.REVIEW_ERROR);
        }
        if ("wait".equals(scenario)) {
            verify(requests).waitForAnswer(id, 2, "需要哪个站点？");
        }
        if ("ambiguous".equals(scenario)) {
            verify(models, never()).retrieve(any(), anyString(), anyList(), anyInt());
        }
    }

    /**
     * 混合答复的定义和数值必须基于同一章节，且正文要通过独立披露复核。
     */
    @ParameterizedTest
    @ValueSource(strings = {"missing", "blank", "composed", "denied", "mixed", "data"})
    void requiresVisibleDefinitionForMixedAnswers(String mode) throws SQLException {
        ready();
        var basis = corpus.basis(SOURCE, new Hit("6", 0, "digest"));
        when(basis.composed()).thenReturn("composed".equals(mode));
        when(basis.text()).thenReturn("missing".equals(mode) ? null : "blank".equals(mode) ? " " : "章节正文");
        var answer = new QueryProtocol.AnswerIntent(
                "data".equals(mode) ? QueryProtocol.AnswerMode.DATA : QueryProtocol.AnswerMode.MIXED, List.of());
        var goal = new QueryGoal("线路", null, null, null, null, null, null, null, null, null, null, null, answer, null);
        var intent = new Intent("线路", List.of(), false, null, null, null, goal);
        when(models.understand(any(), anyLong(), anyInt(), anyString(), any())).thenReturn(intent);
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), eq(intent)))
                .thenReturn(plan);
        when(models.check(any(), anyString(), anyLong(), anyInt(), any(), any(), any()))
                .thenReturn("ALLOW");
        restrictedResult("普通说明");
        when(models.revision("output-meaning")).thenReturn(44L);
        if ("denied".equals(mode)) {
            when(models.check(any(), eq("output"), eq(44L), anyInt(), any(), any(), eq(intent)))
                    .thenReturn("DENY");
        }
        worker.work();
        boolean valid = Set.of("data", "mixed").contains(mode);
        verify(requests, times(valid ? 1 : 0)).permit(any());
        if ("mixed".equals(mode) || "denied".equals(mode)) {
            verify(models).check(any(), eq("output"), eq(44L), anyInt(), any(), isNull(), eq(intent));
        }
    }

    /**
     * 限定对象的授权边界同时约束投影、条件、日期和分组，不能借任意一个槽位跨表读取。
     */
    @ParameterizedTest
    @ValueSource(strings = {"projection", "filter", "time", "group", "binding", "incomplete"})
    void rejectsFieldsOutsideExplicitTarget(String change) throws SQLException {
        ready();
        targetTable("logistics", "deliveries");
        var basis = corpus.basis(SOURCE, new Hit("6", 0, "digest"));
        when(basis.tables()).thenReturn(Map.of("deliveries", mock(QueryCorpus.Table.class)));
        when(models.retrieve(any(), anyString(), anyList(), anyInt())).thenReturn(List.of());
        when(corpus.targetedScope(eq(SOURCE), anyList(), anyList(), any()))
                .thenReturn(new QueryTableSelection.Scope(List.of(basis), Set.of("1")));
        var other = new Field("private", "key");
        var window = new TimeSelection("time".equals(change) ? other : label, "DAY", "2026-01-01", "2026-01-01", false);
        var group = new Grouping("group".equals(change) ? other : label, null, null);
        var filters = List.of(
                new Condition("filter".equals(change) ? other : "incomplete".equals(change) ? null : label, "甲"));
        var proposed = new Plan(
                "READY",
                null,
                "binding".equals(change) ? "7" : "6",
                "VALUES",
                null,
                null,
                List.of("projection".equals(change) ? other : label),
                filters,
                window,
                group);
        decision("route", new QueryModels.Resolution(QueryModels.Next.READY, proposed, null, null, false, filters));
        worker.work();
        verify(requests)
                .stop(
                        eq(id),
                        eq(2),
                        eq("TECHNICAL_FAILURE"),
                        eq("NOT_SUBMITTED"),
                        eq("QUERY_PLAN_TARGET_MISMATCH"),
                        anyString(),
                        any());
        verify(jdbc, never()).compile(any(), any());
        verify(requests, never()).permit(any());
    }

    /**
     * 复验用户只可重建自己同源、同会话的前文，并且原提问人仍须具备相同可见范围。
     */
    @ParameterizedTest
    @ValueSource(strings = {"parent", "deleted", "owner", "source", "conversation", "revoked", "scope", "rebuilt"})
    void requiresBothPrincipalsAndMatchingParentForReplay(String change) throws SQLException {
        ready();
        grant.setSource(new AccessSourceOptionVO("72", "物流"));
        String origin = UUID.randomUUID().toString();
        var original = record("RESULT_DELIVERED");
        delivered(original);
        when(requests.get(origin)).thenReturn(original);
        when(row.recheckOriginId()).thenReturn(origin);
        when(row.inheritContext()).thenReturn(true);
        when(row.previousId()).thenReturn("parent".equals(change) ? null : command);
        var previous = record("RESULT_DELIVERED");
        when(requests.get(command)).thenReturn("deleted".equals(change) ? null : previous);
        String conversation = row.conversationId();
        when(previous.conversationId()).thenReturn("conversation".equals(change) ? origin : conversation);
        when(previous.userId()).thenReturn("owner".equals(change) ? USER + 1 : USER);
        when(previous.sourceId()).thenReturn("source".equals(change) ? SOURCE + 1 : SOURCE);
        when(access.findSource(USER, SOURCE))
                .thenReturn("revoked".equals(change) ? Optional.empty() : Optional.of(grant));
        if ("scope".equals(change)) {
            when(original.ruleSignature()).thenReturn("changed");
        }
        worker.work();
        verify(context, times("rebuilt".equals(change) ? 1 : 0)).rebuild(eq(original), eq(previous), anyString());
        verify(requests, never()).permit(any());
        verify(models, never()).retrieve(any(), anyString(), anyList(), anyInt());
    }

    /**
     * 重建授权必须来自原记录。即使复验人有权，也不能复用另一来源或已失效的继承链。
     */
    @Test
    void validatesRecheckOriginEvenWhenCurrentTurnIsDetached() {
        var guard = new QueryRunAccess(requests, actors, access, catalog, versions);
        grant.setSource(new AccessSourceOptionVO("72", "物流"));
        var original = record("RESULT_DELIVERED");
        delivered(original);
        assertThat(guard.mayRebuild(null, grant)).isFalse();
        when(original.sourceId()).thenReturn(SOURCE + 1);
        assertThat(guard.mayRebuild(original, grant)).isFalse();
        when(original.sourceId()).thenReturn(SOURCE);
        when(row.recheckOriginId()).thenReturn(command);
        when(requests.get(command)).thenReturn(original);
        assertThat(guard.actorScope(row)).isSameAs(grant);
        when(original.inheritContext()).thenReturn(true);
        assertThat(guard.actorScope(row)).isSameAs(grant);
        when(original.previousId()).thenReturn("private");
        assertThatThrownBy(() -> guard.actorScope(row)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 派发后捕获回包不明时只能回读同一执行编号，已收尾或确认丢失的编号不能再写。
     */
    @ParameterizedTest
    @ValueSource(strings = {"written", "removed", "closed", "busy"})
    void doesNotOverwriteSettledCapture(String change) throws SQLException {
        ready();
        var original = record("closed".equals(change) ? "FINALIZING" : "EXECUTING");
        if ("written".equals(change)) {
            when(original.result()).thenReturn(json.write(data));
        }
        when(requests.permit(any())).thenReturn(1);
        when(requests.capture(eq(id), anyString(), anyString())).thenReturn(0);
        when(requests.byExecution(eq(id), anyString())).thenReturn("removed".equals(change) ? null : original);
        doAnswer(call -> {
                    call.<Consumer<Session>>getArgument(3).accept(new Session("fixture", 9, null, "local"));
                    var capture = call.<Predicate<QueryDataVO>>getArgument(4);
                    assertThat(capture.test(data)).isEqualTo(!"busy".equals(change));
                    return null;
                })
                .when(jdbc)
                .execute(eq(source), anyString(), any(), any(), any());
        worker.work();
        verify(requests, times("busy".equals(change) ? 2 : 1)).capture(eq(id), anyString(), anyString());
        verify(requests).permit(any());
    }

    /**
     * 交付前重新读取台账，代次或状态已变时不允许保存解释或交付旧结果。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void refusesDeliveryAfterOwnershipTransfer(boolean changedVersion) throws SQLException {
        ready();
        delivered(row);
        when(row.state()).thenReturn("FINALIZING");
        var newer = record(changedVersion ? "FINALIZING" : "USER_CANCELLED");
        when(newer.runVersion()).thenReturn(changedVersion ? 3 : 2);
        when(requests.get(id)).thenReturn(row, newer);
        worker.work();
        verify(requests, never()).deliver(anyString(), anyInt());
        verify(explanations, never()).initial(any(), any());
    }
    /** 第七版从理解到编译只允许语义引擎，等待、缺口、非法提案均不得触发旧节点。 */
    @ParameterizedTest
    @ValueSource(strings = {"READY", "PLAN", "WAIT", "GAP", "KNOWLEDGE", "UNSUPPORTED_TIME_WINDOWS"})
    void unifiedFlowDoesNotReenterProposal(String action) throws SQLException {
        ready();
        when(models.workflowVersion()).thenReturn(7);
        when(models.dispatch(any(), any())).thenAnswer(call -> {
            var o = call.<QueryDispatch.Observation>getArgument(1);
            var next =
                    switch (o.stage()) {
                        case OPEN -> QueryDispatch.Action.UNDERSTAND;
                        case INTENT -> QueryDispatch.Action.RECALL;
                        case HITS -> QueryDispatch.Action.USE_HITS;
                        case EVIDENCE -> QueryDispatch.Action.EXPAND;
                        default -> QueryDispatch.Action.STOP;
                    };
            return new QueryDispatch.Decision(o.stage(), next);
        });
        var changes = new QueryProtocol.Changes("UNSET", "TOTAL", null, null, null, null, "RAW", null);
        var intent = new QueryProtocol.Intent("线路", List.of(), false, null, null, null, null, null, changes);
        var knowledge = "KNOWLEDGE".equals(action);
        var kind = knowledge ? QueryModels.Next.READY : QueryModels.Next.valueOf(action);
        var proposed = knowledge
                ? new Plan("KNOWLEDGE", null, "6", null, null, null, List.of(), List.of(), null, null, 0)
                : plan;
        var resolved = new QueryModels.Resolution(
                kind,
                kind == QueryModels.Next.READY ? proposed : null,
                kind == QueryModels.Next.WAIT ? "请选择线路" : null,
                null,
                false,
                List.of());
        when(models.engine(any(), eq(31L), any(), any(), anyList(), anyList(), any(), isNull()))
                .thenReturn(new QueryModels.EngineReply(intent, resolved));
        worker.work();
        verify(models).engine(any(), eq(31L), any(), any(), anyList(), anyList(), any(), isNull());
        verify(models, never()).revision("sql-generate");
        verify(models, never()).repairRevision();
        verify(models, never()).plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), any());
        verify(models, never()).resolve(any(), anyString(), any(), any(), anyList(), anyList(), any(), any());
        if ("READY".equals(action)) {
            verify(jdbc).compile(any(), eq(plan));
        } else {
            verify(requests, never()).permit(any());
        }
    }
}
