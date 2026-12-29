package com.dataocean.module.knowledge.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.governance.config.GovernanceAiProperties;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.iam.service.ServiceActorPermission;
import com.dataocean.module.knowledge.entity.dto.KnowledgeTestDraftDTO.CountRule;
import com.dataocean.module.knowledge.entity.po.KnowledgeReleaseCandidatePO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeTestVO.Content;
import com.dataocean.module.knowledge.mapper.KnowledgeBuildMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeBuildMapper.Build;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeQueryCheckMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeQueryCheckMapper.Check;
import com.dataocean.module.knowledge.mapper.KnowledgeValidationMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeValidationMapper.Question;
import com.dataocean.module.knowledge.mapper.KnowledgeValidationMapper.Run;
import com.dataocean.module.knowledge.service.KnowledgeBuildWire.Verified;
import com.dataocean.module.knowledge.service.KnowledgeIndexProperties;
import com.dataocean.module.knowledge.service.KnowledgeQueryIndex.Chunk;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;
import com.dataocean.module.knowledge.service.KnowledgeReleasePreflight;
import com.dataocean.module.knowledge.service.KnowledgeValidationWire.Hit;
import com.dataocean.module.knowledge.service.KnowledgeValidationWire.Receipt;
import com.dataocean.module.knowledge.service.KnowledgeValidationWire.Status;
import com.dataocean.module.query.service.QueryTrial;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.json.JsonMapper;

import cn.hutool.crypto.digest.DigestUtil;

/**
 * 从轮询、题单核对到发布复查，验证任何一项凭据缺失都不会让候选生效。
 */
@ExtendWith(MockitoExtension.class)
class KnowledgeQueryValidationTest {

    /**
     * 独立问数执行状态。
     */
    @Mock
    private QueryTrial trials;

    /**
     * 固定的验证轮次与审核题。
     */
    @Mock
    private KnowledgeValidationMapper runs;

    /**
     * 各题与独立问数的持久绑定。
     */
    @Mock
    private KnowledgeQueryCheckMapper checks;

    /**
     * 只采用当前候选的构建。
     */
    @Mock
    private KnowledgeBuildMapper builds;

    /**
     * 发布前按原修订读回关系。
     */
    @Mock
    private KnowledgeDocumentMapper documents;

    /**
     * 加锁取得真实来源。
     */
    @Mock
    private GovernanceCatalog catalog;

    /**
     * 当前来源访问范围。
     */
    @Mock
    private AccessScopeService access;

    /**
     * 现行输出规则适用性。
     */
    @Mock
    private KnowledgeIndexProperties index;

    /**
     * 执行人实时权限。
     */
    @Mock
    private ServiceActorPermission actors;

    /**
     * 回看人的权限与执行人分开。
     */
    @Mock
    private PermissionService permissions;

    /**
     * 只隔离现有规则的摘要输入。
     */
    @Mock
    private Fingerprints fingerprints;

    /**
     * 发布前再次校验冻结题单。
     */
    @Mock
    private KnowledgeReleasePreflight preflight;

    /**
     * 内部核对启用状态。
     */
    @Mock
    private GovernanceAiProperties transport;

    /**
     * 使用实际存储格式回读题目。
     */
    @Spy
    private JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 保留运行状态机和权限复核本身。
     */
    @InjectMocks
    private KnowledgeValidations validations;

    /**
     * 来源采用确定的连接修订。
     */
    private final Source source = new Source(1, "验收", "ENABLED", 2L, 3L, 1, false, null, null, null, null);

    /**
     * 回执只证明这道题。
     */
    private Content content =
            new Content("EXPLANATION", "BOUNDARY", "计量单位", null, "请澄清", "", null, "9", null, null, "WAITING");

    /**
     * 使原题、执行人和已冻结的授权均可独立核对。
     */
    private Question question() {
        return question("PASSED");
    }

    /**
     * 从待执行到等待裁定期间使用同一冻结正文和执行身份。
     */
    private Question question(String state) {
        return new Question(
                4,
                5,
                6,
                1,
                7,
                8L,
                DigestUtil.sha256Hex("scope"),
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
     * 同一候选只在本次运行的当前构建中有效。
     */
    private Run run(String state) {
        return new Run(
                "run",
                10,
                "build",
                7,
                8,
                "validate",
                2,
                state,
                null,
                LocalDateTime.now(ZoneOffset.UTC),
                null,
                null,
                11,
                1);
    }

    /**
     * 设置候选和已通过常规对账的审核题。
     */
    private KnowledgeReleaseCandidatePO candidate(String state) {
        var candidate = new KnowledgeReleaseCandidatePO();
        candidate.setId(10L);
        candidate.setCurrentBuildId("build");
        candidate.setCurrentValidationId("run");
        candidate.setStatus("VALIDATING");
        when(builds.candidate(1, 10)).thenReturn(candidate);
        when(runs.get("run")).thenReturn(run(state));
        var approved = question();
        when(runs.questions("run")).thenReturn(List.of(approved));
        return candidate;
    }

    /**
     * 模拟已到期问数，进度由调用方设定。
     */
    private KnowledgeReleaseCandidatePO polling() {
        when(checks.next()).thenReturn("run");
        when(catalog.source(1, true)).thenReturn(source);
        return candidate("AGENT_RUNNING");
    }

    /**
     * 账户及来源范围均仍有效。
     */
    private void authorize() {
        when(access.findSource(7, 1)).thenReturn(Optional.of(new AccessScopeVO(null, List.of(), List.of())));
        when(index.allowsValidationRules(1, List.of())).thenReturn(true);
        when(fingerprints.canonical(List.of(List.of(), List.of()), false)).thenReturn("scope");
    }

    /**
     * 同一题从执行中进入明确通过。
     */
    private List<Check> progress(String state) {
        var outcome = "PASSED".equals(state) ? QueryTrial.expectation(content) : null;
        return List.of(new Check(4, "request", state, outcome, null));
    }

    /**
     * 完成召回后必须以原题独立入队，不得提前发布，也不把预期交给执行端。
     */
    @Test
    void enqueuesOnlyAfterVerifyingTheExactReceipt(@Mock Build build) {
        var candidate = candidate("RUNNING");
        candidate.setFingerprint("confirmed");
        authorize();
        var queued = question("PENDING");
        var waiting = question("PENDING_JUDGMENT");
        when(runs.questions("run")).thenReturn(List.of(queued)).thenReturn(List.of(waiting));
        when(catalog.source(1, true)).thenReturn(source);
        when(builds.get("build")).thenReturn(build);
        when(transport.isEnabled()).thenReturn(true);
        when(build.id()).thenReturn("build");
        when(build.state()).thenReturn("SUCCEEDED");
        when(actors.asActor(eq(7L), eq(8L), any(), eq("releases.view"), eq("validate")))
                .thenAnswer(call -> {
                    // 只隔离执行人切换，保留当前候选与冻结题单复核。
                    return call.<Supplier<Build>>getArgument(2).get();
                });
        when(build.collectionName()).thenReturn("index");
        when(builds.chunks("build")).thenReturn(List.of(new Chunk(0, "固定说明", "[]", "digest")));
        var hit = new Hit("4", List.of(new Verified(0, "digest")));
        var receipt = new Receipt("index", "confirmed", List.of(hit));
        when(trials.enqueue(1, 7, 8, "计量单位")).thenReturn("independent");
        validations.apply(run("RUNNING"), new Status(1, "SUCCEEDED", null, receipt));
        verify(runs).result(4, "PENDING_JUDGMENT", null, "[0]", null, null);
        verify(checks).start(4, "independent");
        verify(runs).settle("run", "AGENT_RUNNING");
        verify(runs, never()).advance(anyLong(), anyString(), anyString());
    }

    /**
     * 不完整或含混的回包不得进入题单判定或创建新的验证任务。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"runVersion\":1}",
                "{\"runVersion\":1,\"state\":\"RUNNING\",\"result\":null}",
                "{\"runVersion\":\"1\",\"state\":\"FAILED\"}",
                "{\"runVersion\":1,\"state\":\"RUNNING\",\"state\":\"SUCCEEDED\"}"
            })
    void postponesInvalidValidationReplyOnOriginalLease(String reply) {
        var current = run("RUNNING");
        when(runs.next()).thenReturn(current.id());
        when(runs.get(current.id())).thenReturn(current);
        var client = RestClient.builder()
                .baseUrl("http://127.0.0.1")
                .requestInterceptor((request, bytes, execution) -> {
                    // 通过真实消息转换器核对请求和代次，不访问外网。
                    assertThat(request.getURI().getPath()).endsWith("/tasks/knowledge/validations/run/1");
                    var response = new MockClientHttpResponse(reply.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
                    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    return response;
                })
                .build();
        new KnowledgeValidationDispatch(client, validations).tick();
        verify(runs).postpone(current.id(), current.dispatchToken());
        verifyNoInteractions(catalog, trials, checks);
    }

    /**
     * 没有到期任务或已被替换时绝不更新新候选。
     */
    @Test
    void ignoresIdleOrReplacedRun() {
        validations.observeQueries();
        verifyNoInteractions(runs, trials);
        polling().setCurrentValidationId("other");
        validations.observeQueries();
        verify(runs).settle("run", "CANCELED");
        verify(runs, never()).advance(anyLong(), anyString(), anyString());
        verifyNoInteractions(trials);
    }

    /**
     * 队列中仍在执行时只能推迟观察，不重发 SQL。
     */
    @Test
    void defersPendingWorkAndNeverReplays() {
        polling();
        authorize();
        when(checks.checks("run")).thenReturn(progress("PENDING"));
        validations.observeQueries();
        verify(trials).assess("request", 1, 10, "build", content, null);
        verify(checks).defer("run");
        verify(runs, never()).settle(anyString(), anyString());
        verify(trials, never()).enqueue(anyLong(), anyLong(), anyLong(), any());
    }

    /**
     * 撤权必须作为失败保留，不得让预期拒答替代权限证明。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failsRevokedExecutorOrSource(boolean revokedExecutor) {
        polling();
        if (revokedExecutor) {
            // 保留源授权，单独收回执行人的问数资格。
            authorize();
            when(actors.require(7, 8, "test-cases.review", "test-cases.view"))
                    .thenReturn(Set.of("test-cases.review", "test-cases.view"));
            when(actors.require(7, 8, "query.view", "query.ask")).thenThrow(BizIllegalException.denied());
        }
        when(checks.checks("run")).thenReturn(progress("PENDING")).thenReturn(progress("FAILED"));
        when(runs.advance(10, "run", "VALIDATION_FAILED")).thenReturn(1);
        validations.observeQueries();
        verify(checks).finish(4, "FAILED", "ACCESS_CHANGED");
        verify(runs).settle("run", "VALIDATION_FAILED");
        verifyNoInteractions(trials);
    }

    /**
     * 真实通过的题目仍需覆盖声明的关联，未选择的依赖不增加必测项。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void requiresActualRelationUsage(boolean used) {
        var rule = new CountRule();
        rule.setMetricId("14");
        rule.setCategoryId("15");
        rule.setCategoryValue("01");
        rule.setRelationId("13");
        content = new Content("NUMERIC", "CAPABILITY", "按区域统计人数", 3L, "", "", rule, "9", null, null, null);
        polling();
        authorize();
        when(checks.checks("run")).thenReturn(progress("PENDING")).thenReturn(progress("PASSED"));
        when(trials.assess("request", 1, 10, "build", content, null))
                .thenReturn(new QueryTrial.Result(true, "RESULT_DELIVERED"));
        when(documents.references(9))
                .thenReturn(List.of(
                        new Reference(0, 1, 2, 1, "RELATION", 12, 1, 1, false, "仅依赖"),
                        new Reference(0, 1, 2, 1, "RELATION", 13, 1, 1, true, "主动关联")));
        when(trials.relations("request")).thenReturn(used ? Set.of("13") : Set.of("12"));
        var stage = used ? "READY_TO_PUBLISH" : "VALIDATION_FAILED";
        when(runs.advance(10, "run", stage)).thenReturn(1);
        validations.observeQueries();
        verify(checks).finish(4, "PASSED", "RESULT_DELIVERED");
        verify(runs).settle("run", stage);
    }

    /**
     * 漏题或用其他题目替换都不能通过，失败原因不能被计数掩盖。
     */
    @Test
    void rejectsIncompleteOrSubstitutedResults() {
        polling();
        when(checks.checks("run"))
                .thenReturn(List.of())
                .thenReturn(List.of(new Check(99, "other", "PASSED", "WAITING", null)));
        when(runs.advance(10, "run", "VALIDATION_FAILED")).thenReturn(1);
        validations.observeQueries();
        validations.observeQueries();
        verifyNoInteractions(trials);
        verify(runs, times(2)).settle("run", "VALIDATION_FAILED");
    }

    /**
     * 直到发布前都必须核验原运行、问数权限和模型修订。
     */
    @Test
    void rechecksPassedRunBeforePublishing(@Mock Build build) {
        var candidate = candidate("READY_TO_PUBLISH");
        authorize();
        when(transport.isEnabled()).thenReturn(true);
        when(build.id()).thenReturn("build");
        when(build.state()).thenReturn("SUCCEEDED");
        when(checks.checks("run")).thenReturn(progress("PASSED"));
        when(trials.current("request", 10)).thenReturn(true, false);
        validations.requirePublishable(source, build, candidate);
        assertThatThrownBy(() -> validations.requirePublishable(source, build, candidate))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("模型已变化");
        when(checks.checks("run")).thenReturn(List.of());
        assertThatThrownBy(() -> validations.requirePublishable(source, build, candidate))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("候选问数未通过");
    }

    /**
     * 取消只改当前运行，已落盘的结果不能被抹掉。
     */
    @Test
    void cancelsActiveValidationWithoutOverwritingResults() {
        candidate("AGENT_RUNNING");
        validations.cancelCurrent(1, 10);
        verify(runs).get("run");
        verify(runs).settle("run", "CANCELED");
        verifyNoInteractions(trials);
    }

    /**
     * 保留可见的问数结论，撤去题单权限后不再向界面输出实际内容。
     */
    @Test
    void showsOnlyAuthorizedTrialOutcomes() {
        var actor = new IamPrincipal(7L, 8L, "reviewer", "验收人");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor, null));
        try {
            var run = run("READY_TO_PUBLISH");
            when(permissions.has("test-cases.view")).thenReturn(true, false);
            when(access.findSource(7, 1)).thenReturn(Optional.of(new AccessScopeVO(null, List.of(), List.of())));
            when(index.allowsValidationRules(1, List.of())).thenReturn(true);
            var approved = question();
            when(runs.questions("run")).thenReturn(List.of(approved));
            when(checks.checks("run")).thenReturn(progress("PASSED"));
            var details = validations.validationDetail(1, run, List.of(run));
            assertThat(details.isCanReadEvidence()).isFalse();
            var item = details.getQuestions().get(0);
            assertThat(item.getQueryState()).isEqualTo("PASSED");
            assertThat(item.getQueryOutcome()).isEqualTo("WAITING");
            assertThat(item.getExpectedAction()).isEqualTo("WAITING");
            assertThat(validations.validationDetail(1, run, List.of(run)).getQuestions())
                    .isEmpty();
        } finally {
            // 不污染同一测试进程中的其他访问者。
            SecurityContextHolder.clearContext();
        }
    }
}
