package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.infrastructure.SecretKeyProvider;
import com.dataocean.infrastructure.persistence.OutboxMapper;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.service.GovernanceNotes;
import com.dataocean.module.datasource.service.GovernanceNotes.Note;
import com.dataocean.module.governance.config.GovernanceAiProperties;
import com.dataocean.module.governance.entity.dto.EntryPreconditionDTO;
import com.dataocean.module.governance.entity.dto.GenerateScopeDTO;
import com.dataocean.module.governance.entity.dto.GenerateTargetDTO;
import com.dataocean.module.governance.entity.po.GovernanceEvidencePO;
import com.dataocean.module.governance.entity.po.GovernanceGenerationPO;
import com.dataocean.module.governance.entity.po.GovernanceItemPO;
import com.dataocean.module.governance.entity.po.GovernanceModelCallPO;
import com.dataocean.module.governance.entity.po.GovernanceSuggestionPO;
import com.dataocean.module.governance.mapper.GovernanceEvidenceMapper;
import com.dataocean.module.governance.mapper.GovernanceGenerationMapper;
import com.dataocean.module.governance.mapper.GovernanceGenerationRecords;
import com.dataocean.module.governance.mapper.GovernanceGenerationRecords.Input;
import com.dataocean.module.governance.mapper.GovernanceGenerationRecords.Target;
import com.dataocean.module.governance.mapper.GovernanceImpactMapper;
import com.dataocean.module.governance.mapper.GovernanceItemMapper;
import com.dataocean.module.governance.mapper.GovernanceModelCallMapper;
import com.dataocean.module.governance.mapper.GovernanceSampleMapper;
import com.dataocean.module.governance.mapper.GovernanceSuggestionMapper;
import com.dataocean.module.governance.service.DefinitionReview;
import com.dataocean.module.governance.service.GovernanceGenerationWire.Call;
import com.dataocean.module.governance.service.GovernanceGenerationWire.Evidence;
import com.dataocean.module.governance.service.GovernanceGenerationWire.Result;
import com.dataocean.module.governance.service.GovernanceGenerationWire.Status;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.iam.entity.vo.ImpactPreviewVO;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.service.MutationService;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.iam.service.ReviewService;
import com.dataocean.module.iam.service.ServiceActorPermission;
import com.dataocean.module.model.service.ModelRegistry;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.json.JsonMapper;

/**
 * 从条目预览到任务采纳，以真实任务、权限、来源和建议服务约束每次绑定。
 */
class GovernanceGenerationFlowTest {

    /**
     * 任务快照。
     */
    final GovernanceGenerationMapper tasks = mock(GovernanceGenerationMapper.class);

    /**
     * 冻结的可建议路径和资料修订。
     */
    final GovernanceGenerationRecords records = mock(GovernanceGenerationRecords.class);

    /**
     * 当前来源。
     */
    final GovernanceCatalog catalog = mock(GovernanceCatalog.class);

    /**
     * 业务说明原件。
     */
    final GovernanceNotes notes = mock(GovernanceNotes.class);

    /**
     * 复用真实目录身份与并发前提。
     */
    final GovernanceEntries entries =
            spy(new GovernanceEntries(catalog, mock(GovernanceItemMapper.class), mock(GovernanceImpactMapper.class)));

    /**
     * 模型调用记账。
     */
    final GovernanceModelCallMapper calls = mock(GovernanceModelCallMapper.class);

    /**
     * 待审核建议和历史结果。
     */
    final GovernanceSuggestionMapper suggestions = mock(GovernanceSuggestionMapper.class);

    /**
     * 固定引文归属。
     */
    final GovernanceEvidenceMapper references = mock(GovernanceEvidenceMapper.class);

    /**
     * 实际采样轮次。
     */
    final GovernanceSampleMapper samples = mock(GovernanceSampleMapper.class);

    /**
     * 动态来源范围。
     */
    final GovernanceSampleAccess access = mock(GovernanceSampleAccess.class);

    /**
     * 已分配的模型修订。
     */
    final ModelRegistry models = mock(ModelRegistry.class);

    /**
     * 代原发起人持续核权。
     */
    final ServiceActorPermission actors = mock(ServiceActorPermission.class);

    /**
     * 查看者资格。
     */
    final PermissionService permissions = mock(PermissionService.class);

    /**
     * 建议前置核对。
     */
    final ReviewService reviews = mock(ReviewService.class);

    /**
     * 受理命令。
     */
    final MutationService commands = mock(MutationService.class);

    /**
     * 观察派发事件。
     */
    final OutboxMapper outbox = mock(OutboxMapper.class);

    /**
     * 不读取本机密钥。
     */
    final SecretKeyProvider secrets = mock(SecretKeyProvider.class);

    /**
     * 原始协议回读。
     */
    final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 每个用例独占一条来源与一条代次。
     */
    private final String id = UUID.randomUUID().toString();

    /**
     * 资料原文仅含固定编号的可验证别名。
     */
    private final Note note = new Note(11, 12, 1, "栏目", "测点编号", List.of());

    /**
     * 管理员选择的已采集来源。
     */
    private final Source source = new Source(1, "测站", "ENABLED", 2L, 2L, 1, false, null, null, null, null);

    /**
     * 从成功目录取得的待处理列。
     */
    private final GovernanceEntries.Context field = GovernanceGenerationTasksTest.columnContext(new GovernanceItemPO());

    /**
     * 保留引用、规范化及建议的真实实现。
     */
    private final GovernanceContent content = new GovernanceContent(json, mock(DefinitionReview.class));

    /**
     * 业务资料的权限投影与固定位置核对。
     */
    private final GovernanceEvidence evidence =
            new GovernanceEvidence(notes, catalog, references, permissions, entries, content, json, secrets);

    /**
     * 真实结果存储入口，不修改人工确认。
     */
    private final GovernanceGenerationResults results = new GovernanceGenerationResults(
            calls, suggestions, references, records, mock(GovernanceDiscovery.class), content, evidence, json);

    /**
     * 发现任务的独立模型绑定。
     */
    private final GovernanceDiscovery discovery = mock(GovernanceDiscovery.class);

    /**
     * 从冻结输入到结果应用的正式生命周期。
     */
    private final GovernanceGenerationTasks service = new GovernanceGenerationTasks(
            mock(GovernanceAiProperties.class),
            tasks,
            records,
            discovery,
            models,
            catalog,
            notes,
            entries,
            mock(GovernanceQueries.class),
            results,
            mock(GovernanceImpacts.class),
            permissions,
            actors,
            commands,
            reviews,
            mock(AuditService.class),
            new GovernanceEvents(outbox, json),
            json,
            access,
            samples);

    /**
     * 模拟持久层已取得唯一租约的任务。
     */
    private final GovernanceGenerationPO task = new GovernanceGenerationPO();

    /**
     * 默认允许原发起人继续执行，不允许无权用户查看资料。
     */
    @BeforeEach
    void setup() {
        var principal = new IamPrincipal(7L, 8L, "reviewer", "审核员");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal, null));
        field.item().setId(13L);
        field.item().setVersion(4);
        task.setRequestId(id);
        task.setRequestedBy(7L);
        task.setAuthenticationVersion(8L);
        task.setSourceId(1L);
        task.setObjectId(3L);
        task.setState("RUNNING");
        task.setRunVersion(1);
        task.setVersion(2);
        task.setLeaseToken("lease");
        task.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        task.setModelRevisionId(9L);
        task.setSnapshotId(2L);
        task.setSampleRowLimits("[5,3]");
        when(catalog.source(eq(1L), anyBoolean())).thenReturn(source);
        doReturn(field).when(entries).get(source, field.target());
        doReturn(field.item()).when(entries).ensure(field.target(), 1);
        when(tasks.selectById(id)).thenReturn(task);
        when(records.lock(id)).thenReturn(task);
        when(records.target(id)).thenReturn(new Target(13, 4, 4, 6L, "[\"meaning\",\"queryAliases\"]", "COLUMN", 5));
        when(records.inputs(id)).thenReturn(List.of(new Input(11, 12, "USED")));
        when(actors.require(7, 8, "governance.view", "governance.suggest")).thenReturn(Set.of("business-notes.view"));
        when(actors.asActor(eq(7L), eq(8L), any(), any(String[].class)))
                .thenAnswer(call -> call.<Supplier<?>>getArgument(2).get());
        when(access.allowsResult(7, 1, 3, List.of())).thenReturn(true);
        when(notes.revision(1, 11, 12)).thenReturn(note);
        when(notes.current(1, 11)).thenReturn(note);
        when(permissions.effective(7)).thenReturn(Set.of("governance.view", "governance.suggest"));
        when(secrets.hmac(anyString())).thenReturn(new byte[] {1});
    }

    /**
     * 用户上下文不得跨用例保留。
     */
    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 固定请求的单列范围。
     */
    private GenerateScopeDTO scope() {
        var expected = new EntryPreconditionDTO();
        expected.setExpectedVersion(4);
        expected.setExpectedStructureRevisionId("6");
        var column = new GenerateTargetDTO();
        column.setKind("COLUMN");
        column.setTargetId("5");
        column.setPrecondition(expected);
        column.setContentPaths(List.of("meaning", "queryAliases"));
        var input = new GenerateScopeDTO();
        input.setTargets(List.of(column));
        input.setReviewToken("reviewed");
        return input;
    }

    /**
     * 用户明确选择的条目与资料修订必须在预览、受理和后续读取中一致。
     */
    @Test
    void acceptsOneFrozenTaskForTheSelectedColumn() {
        var preview = new ImpactPreviewVO();
        preview.setReviewToken("reviewed");
        when(reviews.preview(anyString(), anyString(), any(), any(), anyList(), anyList(), anyList()))
                .thenReturn(preview);
        when(permissions.has("business-notes.view")).thenReturn(true);
        when(notes.active(1)).thenReturn(List.of(note));
        when(models.requireBinding(anyString())).thenReturn(9L);
        var input = scope();
        assertThat(service.preview(1, 3, input).getNotes()).hasSize(1);
        when(commands.execute(anyString(), anyString(), anyString(), eq(input), isNull(), eq(false), eq(false), any()))
                .thenAnswer(call -> call.<Supplier<MutationVO>>getArgument(7).get());
        when(tasks.insert(any(GovernanceGenerationPO.class))).thenAnswer(call -> {
            // 只保存由实际方法分配的编号，受理回执由再次读取产生。
            var row = call.<GovernanceGenerationPO>getArgument(0);
            when(tasks.selectById(row.getRequestId())).thenReturn(row);
            return 1;
        });
        var accepted = service.accept(1, 3, input, id);
        assertThat(accepted.getState()).isEqualTo("PENDING_DISPATCH");
        verify(records).insertTarget(accepted.getRequestId(), 13, 4, 4, 6L, "[\"meaning\",\"queryAliases\"]");
        verify(records).addInput(accepted.getRequestId(), 11, 12);
        verify(notes).reference(1, note, "GOV_TASK_INPUT", accepted.getRequestId());
        verify(outbox).append(any());
    }

    /**
     * 预览阶段也不能越权勾选字段，重复目标和旧编辑基线均须拒绝。
     */
    @ParameterizedTest
    @ValueSource(strings = {"repeated", "foreign", "version", "revision", "duplicateField"})
    void rejectsChangedSelectionBeforeTaskCreation(String condition) {
        var input = scope();
        var selected = input.getTargets().get(0);
        switch (condition) {
            case "repeated" -> input.setTargets(List.of(selected, selected));
            case "foreign" -> selected.setContentPaths(List.of("rowGrain"));
            case "version" -> selected.getPrecondition().setExpectedVersion(3);
            case "revision" -> selected.getPrecondition().setExpectedStructureRevisionId("7");
            case "duplicateField" -> selected.setContentPaths(List.of("meaning", "meaning"));
        }
        assertThatThrownBy(() -> service.preview(1, 3, input)).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(outbox);
        verify(tasks, never()).insert(any(GovernanceGenerationPO.class));
    }

    /**
     * 派发资格只能领取一次，采样必须绑定原列和当前真实授权。
     */
    @Test
    void verifiesLiveEvidenceBeforeEachAdditionalRead() {
        when(tasks.markModelStarted(id, 1)).thenReturn(1);
        service.authorizeModel(id, 1);
        task.setModelStartedAt(task.getCreatedAt());
        assertThatThrownBy(() -> service.authorizeModel(id, 1)).hasMessageContaining("待核查");
        verify(models).invocation(eq(9L), anyInt());
        when(access.readableScope(7, 1)).thenReturn(Optional.of(new AccessScopeVO(null, List.of(), List.of())));
        when(access.allowsField(1, 3, field.field(), false)).thenReturn(true);
        var sample = service.sampleContext(id, 1, "number");
        assertThat(sample.rowLimits()).containsExactly(5, 3);
        assertThat(sample.field().columnId()).isEqualTo(5);
        assertThatThrownBy(() -> service.sampleContext(id, 1, "other")).isInstanceOf(BizIllegalException.class);
        when(notes.current(1, 11)).thenReturn(new Note(11, 13, 2, "新标题", "测点编号", List.of()));
        service.verifyContinuation(id, 1);
        when(notes.current(1, 11)).thenReturn(new Note(11, 14, 3, "栏目", "测量读数", List.of()));
        assertThatThrownBy(() -> service.verifyContinuation(id, 1))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("已变化");
        when(actors.require(7, 8, "governance.view", "governance.suggest")).thenReturn(Set.of());
        assertThatThrownBy(() -> service.context(id, 1)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 合成结果既含有据的字段别名，也含尚需人工核查的说明。
     */
    private Result reported(List<Evidence> refs) {
        return new Result(
                json.mapper().readTree("{\"queryAliases\":\"测点\"}"),
                refs,
                List.of("11"),
                new Call("9", "fixture", "receipt", 100, 12, 4),
                List.of("INPUT_BUDGET", "private", "INPUT_BUDGET"),
                null,
                Map.of("meaning", "CONFLICT"));
    }

    /**
     * 只保留真实证据和受控裁剪原因，迟到重复投递不能产生第二份建议。
     */
    @Test
    void recordsOnlyBoundEvidenceAndOneTerminalReceipt() {
        task.setModelStartedAt(task.getCreatedAt());
        var receipt = new Status(
                1, "SUCCEEDED", null, reported(List.of(new Evidence("queryAliases", "11", null, 0, 2, "BODY"))));
        service.advance(task, receipt);
        task.setState("SUCCEEDED");
        service.advance(task, receipt);
        verify(records).advance(id, "lease", "SUCCEEDED", null, 0);
        verify(records).inputState(id, 11, "USED");
        var call = ArgumentCaptor.forClass(GovernanceModelCallPO.class);
        verify(calls).insert(call.capture());
        assertThat(call.getValue().getInputLimits()).isEqualTo("INPUT_BUDGET");
        var accepted = ArgumentCaptor.forClass(GovernanceSuggestionPO.class);
        verify(suggestions).insert(accepted.capture());
        assertThat(accepted.getValue().getContent()).contains("测点").doesNotContain("private");
        assertThat(accepted.getValue().getIssues()).contains("CONFLICT");
        var saved = ArgumentCaptor.forClass(GovernanceEvidencePO.class);
        verify(references).insert(saved.capture());
        assertThat(saved.getValue().getNoteRevisionId()).isEqualTo(12L);
        assertThat(field.item().getHeadRevisionId()).isNull();
    }

    /**
     * 越界、缺失、空引用或重复位置必须在写入模型记录前明确阻断。
     */
    @ParameterizedTest
    @ValueSource(strings = {"missing", "unknown", "wrong", "duplicate", "null"})
    void rejectsBrokenEvidenceBeforeWriting(String condition) {
        task.setModelStartedAt(task.getCreatedAt());
        var valid = new Evidence("queryAliases", "11", null, 0, 2, "BODY");
        List<Evidence> refs =
                switch (condition) {
                    case "missing" -> List.of();
                    case "unknown" -> List.of(new Evidence("queryAliases", "99", null, 0, 2, "BODY"));
                    case "wrong" -> List.of(new Evidence("unit", "11", null, 0, 2, "BODY"));
                    case "duplicate" -> List.of(valid, valid);
                    default -> Collections.singletonList(null);
                };
        service.advance(task, new Status(1, "SUCCEEDED", null, reported(refs)));
        verify(records).advance(id, "lease", "FAILED", "STALE_INPUT", 0);
        verifyNoInteractions(suggestions, references);
    }

    /**
     * 失去资料权限后不读取建议，查看和持续收流均要复核原任务归属。
     */
    @Test
    void hidesResultsAndDiagnosticsWhenPermissionsChange() {
        task.setState("SUCCEEDED");
        var hidden = service.detail(1, id);
        assertThat(hidden.getNotes()).isNull();
        assertThat(hidden.getTargets().get(0).getSuggestion()).isNull();
        verifyNoInteractions(suggestions);
        var suggestion = new GovernanceSuggestionPO();
        suggestion.setId(70L);
        suggestion.setModelCallId(71L);
        suggestion.setContent("{\"meaning\":\"观测编号\"}");
        suggestion.setIssues("{\"unit\":\"NOT_APPLICABLE\"}");
        when(suggestions.selectOne(any())).thenReturn(suggestion);
        when(permissions.has("business-notes.view")).thenReturn(true);
        var shown = service.detail(1, id);
        assertThat(shown.getNotes()).hasSize(1);
        var result = shown.getTargets().get(0).getSuggestion();
        assertThat(result.getContent().path("meaning").asString()).isEqualTo("观测编号");
        assertThat(result.getModelCallId()).isNull();
        when(permissions.has("diagnostics.view")).thenReturn(true);
        assertThat(service.detail(1, id).getTargets().get(0).getSuggestion().getModelCallId())
                .isEqualTo("71");
        var rights = Set.of("governance.view", "governance.suggest");
        assertThat(service.streamState(1, id, 7, rights).state()).isEqualTo("SUCCEEDED");
        assertThatThrownBy(() -> service.streamState(1, id, 9, rights)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.streamState(2, id, 7, rights)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 远端异常或回执不可信时保留轮询资格，不将字符串版本和冲突终态当作有效失败。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"runVersion\":1}",
                "{\"runVersion\":\"1\",\"state\":\"FAILED\"}",
                "{\"runVersion\":1,\"state\":\"RUNNING\",\"state\":\"FAILED\"}"
            })
    void rejectsAmbiguousQueueStatus(String body) {
        when(records.next()).thenReturn(task);
        var client = RestClient.builder()
                .baseUrl("http://127.0.0.1")
                .requestInterceptor((request, bytes, execution) -> {
                    // 只模拟服务回执，租约仍由实际领取逻辑生成。
                    assertThat(request.getURI().getPath()).endsWith("/governance/" + id + "/1");
                    var response = new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
                    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    return response;
                })
                .build();
        new GovernanceGenerationDispatch(client, service).tick();
        verify(records).advance(id, task.getLeaseToken(), "RUNNING", null, 3);
        verifyNoInteractions(calls, suggestions);
    }

    /**
     * 不可确定结果只能在预算内等待，过期后以是否已实际派发区分不可达与结果未知。
     */
    @Test
    void distinguishesQueueFailureAndUnknownModelOutcome() {
        task.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusDays(1));
        service.advance(task, null);
        verify(records).advance(id, "lease", "FAILED", "QUEUE_UNAVAILABLE", 3);
        task.setModelStartedAt(task.getCreatedAt());
        service.advance(task, null);
        verify(records).advance(id, "lease", "FAILED", "MODEL_RESULT_UNKNOWN", 3);
        var report = ArgumentCaptor.forClass(GovernanceModelCallPO.class);
        verify(calls).insert(report.capture());
        assertThat(report.getValue().getFailureCode()).isEqualTo("MODEL_RESULT_UNKNOWN");
    }

    /**
     * 不能向已失效对象发起候选发现，没有资料权限时也不能冻结其业务说明。
     */
    @ParameterizedTest
    @ValueSource(strings = {"可用", "资料受限", "对象失效"})
    void discoversOnlyFromAvailableTable(String mode) {
        var target = GovernanceTarget.table(1L, 3L);
        var table = new GovernanceEntries.Context(
                target, field.entry(), null, field.item(), "对象失效".equals(mode) ? "RETIRED" : "AVAILABLE", 0);
        when(discovery.node("METRIC")).thenReturn(ModelRegistry.METRIC_DISCOVERY);
        when(models.requireBinding(ModelRegistry.METRIC_DISCOVERY)).thenReturn(91L);
        boolean visible = !"资料受限".equals(mode);
        when(permissions.has("business-notes.view")).thenReturn(visible);
        when(notes.active(1L)).thenReturn(List.of(note));
        doReturn(table).when(entries).get(source, target);
        doReturn(field.item()).when(entries).ensure(target, 1);
        when(commands.execute(anyString(), eq(id), anyString(), eq("METRIC"), isNull(), eq(false), eq(false), any()))
                .thenAnswer(call -> call.<Supplier<MutationVO>>getArgument(7).get());
        when(tasks.insert(any(GovernanceGenerationPO.class))).thenAnswer(call -> {
            // 回执从持久化记录读取，模型修订随任务一起冻结。
            var stored = call.<GovernanceGenerationPO>getArgument(0);
            when(tasks.selectById(stored.getRequestId())).thenReturn(stored);
            assertThat(stored.getDiscoveryKind()).isEqualTo("METRIC");
            assertThat(stored.getModelRevisionId()).isEqualTo(91L);
            return 1;
        });
        if ("对象失效".equals(mode)) {
            assertThatThrownBy(() -> service.discover(1, 3, "METRIC", id)).hasMessageContaining("不可发现");
            verify(tasks, never()).insert(any(GovernanceGenerationPO.class));
            verifyNoInteractions(outbox);
            return;
        }
        var accepted = service.discover(1, 3, "METRIC", id);
        assertThat(accepted.getState()).isEqualTo("PENDING_DISPATCH");
        if (visible) {
            verify(records).addInput(accepted.getRequestId(), 11L, 12L);
        } else {
            verify(notes, never()).active(1L);
            verify(records, never()).addInput(accepted.getRequestId(), 11L, 12L);
        }
        verify(outbox).append(any());
    }

    /**
     * 已实际使用的采样要重新核权，仅具备诊断权限时才披露语句。
     */
    @Test
    void separatesSampleAndDiagnosticVisibility() {
        task.setState("SUCCEEDED");
        var attempts = List.of(new GovernanceSampleMapper.Attempt(1, 5L, "SUCCEEDED", 2, "核对计量单位", "SELECT sample"));
        when(samples.attempts(id)).thenReturn(attempts);
        when(access.allowsResult(7L, 1L, 3L, attempts)).thenReturn(true, true, false);
        when(permissions.has("diagnostics.view")).thenReturn(false, true, true);
        var first = service.detail(1L, id).getTargets().get(0).getSamples();
        assertThat(first.get(0).getReturnedRows()).isEqualTo(2);
        assertThat(first.get(0).getStatement()).isNull();
        assertThat(service.detail(1L, id)
                        .getTargets()
                        .get(0)
                        .getSamples()
                        .get(0)
                        .getStatement())
                .isEqualTo("SELECT sample");
        assertThat(service.detail(1L, id).getTargets().get(0).getSamples()).isNull();
    }
}
