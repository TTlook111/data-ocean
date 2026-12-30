package com.dataocean.module.knowledge.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.datasource.service.GovernanceSourceRows.Count;
import com.dataocean.module.governance.config.GovernanceAiProperties;
import com.dataocean.module.iam.service.IdentityDirectory;
import com.dataocean.module.iam.service.IdentityDirectory.Account;
import com.dataocean.module.iam.service.ServiceActorPermission;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricRuleDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricValuesDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricValuesDTO.Point;
import com.dataocean.module.knowledge.entity.dto.KnowledgeTestDraftDTO.CountRule;
import com.dataocean.module.knowledge.entity.dto.KnowledgeValidationDTO.Judgment;
import com.dataocean.module.knowledge.entity.dto.KnowledgeValidationDTO.Start;
import com.dataocean.module.knowledge.entity.vo.KnowledgeTestVO.Content;
import com.dataocean.module.knowledge.mapper.KnowledgeQueryCheckMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeQueryCheckMapper.Check;
import com.dataocean.module.knowledge.mapper.KnowledgeValidationMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeValidationMapper.Question;
import com.dataocean.module.knowledge.mapper.KnowledgeValidationMapper.Run;
import com.dataocean.module.knowledge.mapper.KnowledgeVersionPauseMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeVersionPauseMapper.Pause;
import com.dataocean.module.knowledge.service.KnowledgeBuildWire.Verified;
import com.dataocean.module.knowledge.service.KnowledgeMetricExecutor;
import com.dataocean.module.knowledge.service.KnowledgeMetricExecutor.Observation;
import com.dataocean.module.knowledge.service.KnowledgeQueryIndex.Chunk;
import com.dataocean.module.knowledge.service.KnowledgeReleasePreflight;
import com.dataocean.module.knowledge.service.KnowledgeValidationQuery;
import com.dataocean.module.knowledge.service.KnowledgeValidationWire.Hit;
import com.dataocean.module.knowledge.service.KnowledgeValidationWire.Receipt;
import com.dataocean.module.knowledge.service.KnowledgeValidationWire.Status;
import com.dataocean.module.query.service.QueryTrial;

import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import cn.hutool.crypto.digest.DigestUtil;

/**
 * 核对冻结题目的资格、召回证据和独立实测，技术失败不得被计成业务拒答或可发布。
 */
class KnowledgeValidationLifecycleTest extends KnowledgeReleaseFixture {

    /**
     * 存储冻结题目与逐题证据。
     */
    final KnowledgeValidationMapper runs = mock(KnowledgeValidationMapper.class);

    /**
     * 独立暂停记录。
     */
    final KnowledgeVersionPauseMapper pauses = mock(KnowledgeVersionPauseMapper.class);

    /**
     * 审核题与构建的依赖检查。
     */
    final KnowledgeReleasePreflight preflight = mock(KnowledgeReleasePreflight.class);

    /**
     * 只读计数执行。
     */
    final KnowledgeValidationQuery counts = mock(KnowledgeValidationQuery.class);

    /**
     * 指标源查询。
     */
    final KnowledgeMetricExecutor metrics = mock(KnowledgeMetricExecutor.class);

    /**
     * 机器服务开关。
     */
    final GovernanceAiProperties transport = mock(GovernanceAiProperties.class);

    /**
     * 当前审核人。
     */
    final IdentityDirectory users = mock(IdentityDirectory.class);

    /**
     * 执行身份复核。
     */
    final ServiceActorPermission actors = mock(ServiceActorPermission.class);

    /**
     * 可重复的授权范围摘要。
     */
    final Fingerprints fingerprints = mock(Fingerprints.class);

    /**
     * 独立问数回执。
     */
    final KnowledgeQueryCheckMapper checks = mock(KnowledgeQueryCheckMapper.class);

    /**
     * 真实问数入口。
     */
    final QueryTrial trials = mock(QueryTrial.class);

    /**
     * 生产校验器负责依据复核和运行状态推进。
     */
    private final KnowledgeValidations engine = new KnowledgeValidations(
            runs,
            pauses,
            versionUse,
            tasks,
            builds,
            documents,
            catalog,
            preflight,
            counts,
            metrics,
            models,
            settings,
            transport,
            access,
            users,
            actors,
            permissions,
            commands,
            audit,
            json,
            fingerprints,
            checks,
            trials);

    /**
     * 来源配置、题单、模型均为当前修订。
     */
    private final Run run =
            new Run("run-41", 341, "build-41", 7, 8, "releases.test", 2, "RUNNING", "lease", now, null, null, 241, 1);

    /**
     * 审核人与启动人分离，只有原审核人能执行问数。
     */
    @BeforeEach
    void validatedBasis() {
        var ready = binding(41, 10, null, null, false);
        task(ready, "READY_FOR_VALIDATION");
        var candidate = builds.candidate(1, 341);
        candidate.setStatus("VALIDATING");
        when(transport.isEnabled()).thenReturn(true);
        when(runs.get("run-41")).thenReturn(run);
        when(builds.chunks("build-41")).thenReturn(List.of(new Chunk(0, "库存规则", "[]", "original")));
        when(actors.asActor(anyLong(), anyLong(), any(), any(String[].class)))
                .thenAnswer(call -> call.<Supplier<?>>getArgument(2).get());
        var scope = new AccessScopeVO(null, List.of(), List.of());
        when(access.findSource(17, 1)).thenReturn(Optional.of(scope));
        when(access.requireSource(17, 1)).thenReturn(scope);
        when(fingerprints.canonical(any(), eq(false))).thenReturn("permitted");
        when(runs.advance(eq(341L), eq(run.id()), anyString())).thenReturn(1);
    }

    /**
     * 同一个已审核修订在开放和结算时使用相同身份。
     */
    private Question row(Content content, String state) {
        return new Question(
                5,
                6,
                7,
                2,
                17,
                18L,
                DigestUtil.sha256Hex("permitted"),
                json.write(content),
                state,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    /**
     * 审核计数保留分类编码前导零。
     */
    private Content numeric() {
        var rule = new CountRule();
        rule.setMetricId("3");
        rule.setRelationId("4");
        rule.setCategoryId("5");
        rule.setCategoryValue("01");
        return new Content("NUMERIC", "CAPABILITY", "受理量", 2L, "", "人工台账", rule, "441", null, null, null);
    }

    /**
     * 回执属于本轮，片段必须同时匹配序号和摘要。
     */
    private Status receipt(List<Hit> hits) {
        return new Status(1, "SUCCEEDED", null, new Receipt("index_41", "proof-41", hits));
    }

    /**
     * 受理工作只按审核人冻结，向量任务不准携带判定值。
     */
    @Test
    void startsFromFrozenQuestionsAndClaimsInputOnce() {
        var account = new Account();
        account.setAuthenticationVersion(18L);
        when(users.account(17)).thenReturn(account);
        when(builds.testRevisions(341)).thenReturn(List.of(6L));
        when(runs.executor(6)).thenReturn(17L);
        when(runs.activate(eq(341L), eq("build-41"), eq("READY_FOR_VALIDATION"), anyString()))
                .thenReturn(1);
        when(runs.questions(anyString())).thenReturn(List.of(row(numeric(), "PENDING")));
        var start = new Start();
        start.setExpectedVersion(4);
        start.setBuildId("build-41");
        var receipt = engine.start(1, 241, command, start);
        verify(runs)
                .addQuestion(
                        anyLong(), eq(receipt.getTargetId()), eq(6L), eq(18L), eq(DigestUtil.sha256Hex("permitted")));
        when(runs.claimInput(run.id())).thenReturn(1, 0);
        var input = engine.claimInput(run.id(), 1);
        assertThat(input.questions().get(0).text()).isEqualTo("受理量");
        assertThat(json.write(input)).doesNotContain("expectedCount", "人工台账", "categoryValue");
        assertThat(input.fragments()).containsExactly(new Verified(0, "original"));
        assertThatThrownBy(() -> engine.claimInput(run.id(), 1)).isInstanceOf(BizIllegalException.class);
        verify(models).invocation(eq(9L), anyInt());
        engine.recheck(run.id(), 1);
        when(access.findSource(17, 1)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> engine.recheck(run.id(), 1)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> engine.claimInput(run.id(), 2)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 重复、跨题和失效片段都要在业务数据源读操作之前识别。
     */
    @ParameterizedTest
    @ValueSource(strings = {"extra", "duplicate", "foreign", "digest", "missing", "empty"})
    void rejectsInconsistentRetrievalBeforeSql(String mode) {
        var valid = new Verified(0, "original");
        var hit = new Hit("5", List.of(valid));
        var hits =
                switch (mode) {
                    case "extra" -> List.of(hit, new Hit("6", List.of(valid)));
                    case "duplicate" -> List.of(hit, hit);
                    case "foreign" -> List.of(new Hit("5", List.of(new Verified(2, "original"))));
                    case "digest" -> List.of(new Hit("5", List.of(new Verified(0, "changed"))));
                    case "missing" -> List.of(new Hit("5", List.of(valid, valid)));
                    default -> List.of(new Hit("5", List.of()));
                };
        var body = numeric();
        // 模拟持久层写入后重读同一道题的明确错误。
        when(runs.questions(run.id()))
                .thenReturn(List.of(row(body, "PENDING")))
                .thenReturn(List.of(row(body, "PENDING")))
                .thenReturn(List.of(row(body, "EXECUTION_ERROR")));
        engine.apply(run, receipt(hits));
        var reason = "empty".equals(mode) ? "NO_EVIDENCE" : "INDEX_READBACK_MISMATCH";
        verify(runs).result(5, "EXECUTION_ERROR", null, null, null, reason);
        verify(runs).settle(run.id(), "VALIDATION_ERROR");
        verifyNoInteractions(counts, metrics, trials);
    }

    /**
     * 计数相等、不同、执行失败、执行后撤权分别形成独立的可回看结论。
     */
    @ParameterizedTest
    @ValueSource(strings = {"same", "different", "failure", "revoked"})
    void distinguishesObservedCountsFromUnavailableExecution(String mode) throws SQLException {
        var body = numeric();
        var state =
                switch (mode) {
                    case "same" -> "PASSED";
                    case "different" -> "FAILED";
                    case "failure" -> "EXECUTION_ERROR";
                    default -> "CONDITIONS_INVALID";
                };
        when(runs.questions(run.id())).thenReturn(List.of(row(body, "PENDING"))).thenReturn(List.of(row(body, state)));
        long measured = "different".equals(mode) ? 3 : 2;
        when(counts.execute(source, List.of(), body.getCountRule())).thenAnswer(call -> {
            // 只代替受控 JDBC 返回，权限变化发生在读操作完成时。
            if ("failure".equals(mode)) {
                throw new SQLException("internal detail");
            }
            if ("revoked".equals(mode)) {
                when(access.findSource(17, 1)).thenReturn(Optional.empty());
            }
            return new Count(measured, "parameterized");
        });
        engine.apply(run, receipt(List.of(new Hit("5", List.of(new Verified(0, "original"))))));
        switch (mode) {
            case "failure" -> verify(runs).result(5, state, null, "[0]", null, "QUERY_FAILED");
            case "revoked" -> verify(runs).result(5, state, null, null, null, "QUERY_BASIS_INVALID");
            default -> verify(runs).result(5, state, measured, "[0]", "parameterized", null);
        }
        if ("same".equals(mode)) {
            // 固定计数通过后还必须单独观察真实问数。
            verify(runs).settle(run.id(), "AGENT_RUNNING");
            verify(trials).enqueue(1, 17, 18, "受理量");
        } else {
            verifyNoInteractions(trials);
        }
    }

    /**
     * 逐日指标以十进制精确比较并保留独立执行凭据。
     */
    @Test
    void persistsOnlyMeasuredMetricValuesAndFingerprint() throws SQLException {
        var day = LocalDate.of(2026, 1, 1);
        var rule = new KnowledgeMetricRuleDTO("9", day, day, List.of());
        var expected = new KnowledgeMetricValuesDTO("件", List.of(new Point(day, "VALUE", "30.0")));
        var actual = new KnowledgeMetricValuesDTO("件", List.of(new Point(day, "VALUE", "30.00")));
        var content = new Content("METRIC", "CAPABILITY", "入库量", null, "", "盘点记录", null, "441", rule, expected, null);
        byte[] fingerprint = {1, 2, 3};
        when(runs.questions(run.id()))
                .thenReturn(List.of(row(content, "PENDING")))
                .thenReturn(List.of(row(content, "PASSED")));
        when(metrics.execute(eq(source), eq(List.of()), eq(rule), eq(List.of()), anyInt(), any()))
                .thenAnswer(call -> {
                    // 实测按原执行资格取得，计量值和参考指纹由独立读操作提供。
                    call.<Runnable>getArgument(5).run();
                    return new Observation(actual, "compiled", fingerprint);
                });
        engine.apply(run, receipt(List.of(new Hit("5", List.of(new Verified(0, "original"))))));
        verify(runs).metricResult(5, "PASSED", json.write(actual), "[0]", "compiled", fingerprint);
        verifyNoInteractions(counts);
    }

    /**
     * 恢复成绩绑定当时的暂停及完整审核集，原有确认不能直接换到下一次暂停。
     */
    @Test
    void invalidatesRecoveryIfTheReviewSetOrPauseChanges() {
        var current = binding(41, 10, null, 41L, true);
        when(versionUse.current(1, 41)).thenReturn(current);
        var recovery = new Run(
                "recover", 341, "build-41", 7, 8, "releases.test", 2, "RECOVERY_PASSED", null, now, 11L, 41L, 241, 1);
        when(pauses.active(110)).thenReturn(new Pause(11, 110, 41, "校验", 7, now, "recover", 41L, null, null, null));
        when(runs.questions("recover")).thenReturn(List.of(row(numeric(), "PASSED")));
        when(preflight.requireRelatedTests(1, 10, 441)).thenReturn(List.of(6L)).thenReturn(List.of(6L, 8L));
        when(permissions.has("test-cases.view")).thenReturn(true);
        assertThat(engine.recoveryIssue(source, recovery)).isNull();
        assertThat(engine.recoveryIssue(source, recovery)).contains("题单已变化");
        when(pauses.active(110)).thenReturn(null);
        assertThat(engine.recoveryIssue(source, recovery)).contains("暂停已变化");
    }

    /**
     * 原题答案与固定对账都通过后，仍要按冻结身份和当前问数回执判定是否可发布。
     */
    @ParameterizedTest
    @ValueSource(strings = {"正常", "原问缺失", "模型切换", "执行人撤权", "运行不匹配", "题单为空", "未通过"})
    void revalidatesLiveTrialBeforePublishing(String change) {
        var task = task(binding(41, 10, null, null, false), "READY_TO_PUBLISH");
        var ready = new Run(
                run.id(), 341, "build-41", 7, 8, "releases.test", 2, "READY_TO_PUBLISH", null, now, null, null, 241, 1);
        when(runs.get(run.id())).thenReturn(ready);
        when(runs.questions(run.id())).thenReturn(List.of(row(numeric(), "未通过".equals(change) ? "FAILED" : "PASSED")));
        when(checks.checks(run.id())).thenReturn(List.of(new Check(5L, "q", "PASSED", "MATCHED", new byte[] {1})));
        when(trials.current("q", 341L)).thenReturn(true);
        var candidate = builds.candidate(1, 341);
        var build = builds.get(task.currentBuildId());
        switch (change) {
            case "正常" -> {
                engine.requirePublishable(source, build, candidate);
                engine.requireRollbackEvidence(source, binding(41, 10, null, 41L, true));
                verify(preflight).requireRollbackTests(1L, 10L, 441L, List.of(), List.of(6L));
                return;
            }
            case "原问缺失" -> when(checks.checks(run.id())).thenReturn(List.of());
            case "模型切换" -> when(trials.current("q", 341L)).thenReturn(false);
            case "执行人撤权" -> when(access.findSource(17, 1)).thenReturn(Optional.empty());
            case "运行不匹配" -> when(runs.get(run.id())).thenReturn(run);
            case "题单为空" -> when(runs.questions(run.id())).thenReturn(List.of());
            case "未通过" -> assertThat(runs.questions(run.id()).get(0).state()).isEqualTo("FAILED");
            default -> throw new AssertionError(change);
        }
        assertThatThrownBy(() -> engine.requirePublishable(source, build, candidate))
                .isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(audit);
    }

    /**
     * 人工裁定不能替换失败的问数回执，失权、旧验证轮次和已裁定的问题不得重复提交。
     */
    @ParameterizedTest
    @ValueSource(strings = {"通过", "问数失败", "旧轮次", "已完成", "无查看权", "原执行人失权", "错误题号", "任务已切版"})
    void bindsJudgmentToCurrentQuestionAndTrial(String state) {
        task(binding(41, 10, null, null, false), "AWAITING_JUDGMENT");
        when(permissions.has("test-cases.view")).thenReturn(!"无查看权".equals(state));
        var input = new Judgment();
        input.setExpectedVersion("任务已切版".equals(state) ? 3 : 4);
        input.setDecision("PASSED");
        input.setReason(" 核对原始依据 ");
        if ("旧轮次".equals(state)) builds.candidate(1, 341).setCurrentValidationId("newer");
        if ("原执行人失权".equals(state)) when(access.findSource(17, 1)).thenReturn(Optional.empty());
        var body =
                new Content("EXPLANATION", "BOUNDARY", "没有依据时能否返回结果", null, "应停止", "说明", null, "441", null, null, null);
        var pending = row(body, "已完成".equals(state) ? "PASSED" : "PENDING_JUDGMENT");
        var judged = new Question(
                5,
                6,
                7,
                2,
                17,
                18L,
                pending.accessDigest(),
                pending.content(),
                "PENDING_JUDGMENT",
                null,
                null,
                "[0]",
                null,
                null,
                "PASSED",
                "核对原始依据",
                7L,
                now);
        when(runs.questions(run.id()))
                .thenReturn(List.of(pending))
                .thenReturn(List.of(pending))
                .thenReturn(List.of(judged));
        when(checks.checks(run.id()))
                .thenReturn(List.of(new Check(5L, "q", "问数失败".equals(state) ? "FAILED" : "PASSED", "MATCHED", null)));
        if (!List.of("通过", "问数失败").contains(state)) {
            assertThatThrownBy(() -> engine.judge(1, 241, run.id(), "错误题号".equals(state) ? 8 : 5, command, input))
                    .isInstanceOf(BizIllegalException.class);
            verify(runs, never()).judge(anyLong(), any(), any(), anyLong());
            verifyNoInteractions(audit);
            return;
        }
        engine.judge(1, 241, run.id(), 5L, command, input);
        verify(runs).judge(5L, "PASSED", "核对原始依据", 7L);
        verify(runs).settle(run.id(), "通过".equals(state) ? "READY_TO_PUBLISH" : "VALIDATION_FAILED");
        verify(audit).record(any());
        var visible = engine.validationDetail(1L, run, List.of(run));
        assertThat(visible.getQuestions()).singleElement().satisfies(question -> {
            assertThat(question.getJudgment().getReason()).isEqualTo("核对原始依据");
            assertThat(question.getEvidence()).hasSize(1);
        });
        when(permissions.has("knowledge.view")).thenReturn(false);
        var limited = engine.validationDetail(1L, run, List.of(run));
        assertThat(limited.getQuestions().get(0).getJudgment().getReason()).isNull();
        assertThat(limited.getQuestions().get(0).getEvidence()).isEmpty();
        when(access.findSource(7L, 1L)).thenReturn(Optional.empty());
        assertThat(engine.validationDetail(1L, run, List.of(run)).getQuestions())
                .isEmpty();
    }
}
