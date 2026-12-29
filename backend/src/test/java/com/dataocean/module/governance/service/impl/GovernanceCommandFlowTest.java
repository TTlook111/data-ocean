package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.FieldValidationException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.persistence.OutboxPO;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.governance.entity.dto.EntryPreconditionDTO;
import com.dataocean.module.governance.entity.dto.GovernanceConfirmDTO;
import com.dataocean.module.governance.entity.dto.GovernanceControlDTO;
import com.dataocean.module.governance.entity.dto.GovernanceDraftDTO;
import com.dataocean.module.governance.entity.dto.GovernanceDraftInputDTO;
import com.dataocean.module.governance.entity.dto.GovernanceGapDTO;
import com.dataocean.module.governance.entity.dto.GovernanceGapResolutionDTO;
import com.dataocean.module.governance.entity.dto.GovernanceImpactTargetsDTO;
import com.dataocean.module.governance.entity.dto.GovernanceTargetDTO;
import com.dataocean.module.governance.entity.dto.SuggestionSelectionDTO;
import com.dataocean.module.governance.entity.po.GovernanceConfirmationPO;
import com.dataocean.module.governance.entity.po.GovernanceGapPO;
import com.dataocean.module.governance.entity.po.GovernanceNoteChangePO;
import com.dataocean.module.governance.entity.po.GovernanceRevisionPO;
import com.dataocean.module.governance.entity.po.GovernanceSuggestionPO;
import com.dataocean.module.governance.entity.query.GovernanceHistoryQuery;
import com.dataocean.module.governance.mapper.GovernanceReadMapper.History;
import com.dataocean.module.governance.service.DefinitionReview.ContentDecision;
import com.dataocean.module.iam.entity.dto.ActionReasonDTO;
import com.dataocean.module.iam.entity.vo.ImpactPreviewVO;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.service.MutationService;
import com.dataocean.module.iam.service.ReviewService;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 使用真实编辑、确认、禁止和历史接口，逐项验证并发前提与权限。
 */
class GovernanceCommandFlowTest extends GovernanceWorkflowFixture {

    /**
     * 仅隔离通用的命令流水，实际执行每个事务回调。
     */
    private final MutationService mutations = mock(MutationService.class);

    /**
     * 不调用模型，直接验证选中的建议是否被原样采纳。
     */
    private final GovernanceGenerationTasks generation = mock(GovernanceGenerationTasks.class);

    /**
     * 使用控制预览与提交共享范围。
     */
    private final ReviewService reviews = mock(ReviewService.class);

    /**
     * 原操作的审计事实。
     */
    private final AuditService audit = mock(AuditService.class);

    /**
     * 保留真实条目、影响、证据、回读和事件服务。
     */
    private final GovernanceCommands commands = new GovernanceCommands(
            mutations,
            permissions,
            catalog,
            entries,
            content,
            evidence,
            generation,
            impacts,
            impactRows,
            revisions,
            confirmations,
            gaps,
            changes,
            queries,
            reviews,
            audit,
            events,
            json);

    /**
     * 每个测试保留独立操作者和版本前提。
     */
    private final String command = UUID.randomUUID().toString();

    /**
     * 只能操作已读取的目录修订与草稿。
     */
    private final EntryPreconditionDTO baseline = new EntryPreconditionDTO();

    /**
     * 两份业务定义必须能够按各自身份回读。
     */
    private GovernanceRevisionPO revision(long id, String meaning) {
        var value = new GovernanceRevisionPO();
        value.setId(id);
        value.setItemId(8L);
        value.setSnapshotId(2L);
        value.setObjectRevisionId(4L);
        value.setColumnRevisionId(6L);
        value.setChangedBy(7L);
        value.setRevision((int) id - 8);
        value.setContent(json.write(json.mapper().createObjectNode().put("meaning", meaning)));
        return value;
    }

    /**
     * 模拟持久层分配修订号，保存后立即从条目查询服务回读。
     */
    @BeforeEach
    void writer() {
        var principal = new IamPrincipal(7L, 8L, "editor", "维护人员");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal, null));
        when(permissions.has("governance.edit")).thenReturn(true);
        when(mutations.execute(anyString(), eq(command), anyString(), any(), any(), eq(false), eq(false), any()))
                .thenAnswer(call -> call.<Supplier<MutationVO>>getArgument(7).get());
        baseline.setExpectedVersion(3);
        baseline.setExpectedStructureRevisionId("6");
        when(revisions.selectById(9L)).thenReturn(revision(9, "原说明"));
        when(revisions.selectById(10L)).thenReturn(revision(10, "新说明"));
        when(revisions.insert(any(GovernanceRevisionPO.class))).thenAnswer(call -> {
            // 模拟数据库回填及后续回读。
            var saved = call.<GovernanceRevisionPO>getArgument(0);
            saved.setId(11L);
            when(revisions.selectById(11L)).thenReturn(saved);
            return 1;
        });
        when(confirmations.insert(any(GovernanceConfirmationPO.class))).thenAnswer(call -> {
            // 生成确认身份后才能关联事件和原影响。
            call.<GovernanceConfirmationPO>getArgument(0).setId(12L);
            return 1;
        });
        when(decisions.content(any())).thenReturn(new ContentDecision(List.of(), List.of()));
    }

    /**
     * 登录上下文仅用于本次测试。
     */
    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 构造用户已经核对的填写内容。
     */
    private GovernanceDraftDTO draft(String text) {
        var input = new GovernanceDraftDTO();
        input.setPrecondition(baseline);
        var body = new GovernanceDraftInputDTO();
        body.setContent(json.mapper().createObjectNode().put("meaning", text));
        input.setDraft(body);
        return input;
    }

    /**
     * 只读工作台只能看原确认；编辑人能追溯草稿差异和修订人。
     */
    @Test
    void restrictsDraftHistoryAndShowsOnlyChangedPaths() {
        var history = new GovernanceHistoryQuery();
        history.setRevision(2);
        when(permissions.has("governance.edit")).thenReturn(false);
        assertThat(queries.item(field.target()).getCurrentRevision().getRevisionId())
                .isEqualTo("9");
        assertThatThrownBy(() -> queries.history(field.target(), history)).isInstanceOf(BizIllegalException.class);
        when(permissions.has("governance.confirm")).thenReturn(true);
        assertThat(queries.item(field.target()).getCurrentRevision().getRevisionId())
                .isEqualTo("10");
        var row = new History("REVISION", 20, 8, 10L, 2, 9L, 7, LocalDateTime.now(), "EDIT", 2, 4, 6L);
        when(reads.history(any(), eq(8L), eq(2))).thenAnswer(call -> {
            var page = call.<Page<History>>getArgument(0);
            page.setTotal(1);
            return page.setRecords(List.of(row));
        });
        var version = queries.history(field.target(), history).getItems().get(0);
        assertThat(version.getChangedPaths()).containsExactly("meaning");
        assertThat(version.getDetail().getContent().path("meaning").asString()).isEqualTo("新说明");
    }

    /**
     * 未变更不制造新修订，真正的变更不得覆盖已确认版本或接受旧页面。
     */
    @Test
    void savesOnlyMaterialChangesAndChecksBothVersions() {
        var unchanged = commands.draft(field.target(), command, draft(" 新说明 "));
        assertThat(unchanged.getVersion()).isEqualTo(3);
        verifyNoInteractions(audit);
        var changed = commands.draft(field.target(), command, draft("修订后的说明"));
        assertThat(changed.getVersion()).isEqualTo(4);
        assertThat(changed.getCurrentRevision().getRevisionId()).isEqualTo("11");
        assertThat(item.getLastConfirmedRevisionId()).isEqualTo(9);
        assertThatThrownBy(() -> commands.draft(field.target(), command, draft("旧页面")))
                .isInstanceOf(BizIllegalException.class);
        baseline.setExpectedVersion(4);
        baseline.setExpectedStructureRevisionId("5");
        assertThatThrownBy(() -> commands.draft(field.target(), command, draft("旧结构")))
                .hasMessageContaining("结构已变化");
        verify(audit).record(any());
    }

    /**
     * 只选择真正采用的字段，手工改写不应记为模型原始建议。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void recordsSuggestionOnlyForUnmodifiedSelection(boolean exact) {
        var input = draft(exact ? "测点编号" : "手工说明");
        var selection = new SuggestionSelectionDTO();
        selection.setSuggestionId("88");
        selection.setContentPaths(List.of("meaning"));
        input.getDraft().setSuggestionSelection(selection);
        var suggestion = new GovernanceSuggestionPO();
        suggestion.setId(88L);
        suggestion.setContent("{\"meaning\":\"测点编号\"}");
        when(generation.adopt(eq(88L), any())).thenReturn(suggestion);
        commands.draft(field.target(), command, input);
        var saved = ArgumentCaptor.forClass(GovernanceRevisionPO.class);
        verify(revisions).insert(saved.capture());
        assertThat(saved.getValue().getOrigin()).isEqualTo(exact ? "AI_ASSISTED" : "MANUAL");
        assertThat(saved.getValue().getSuggestionId()).isEqualTo(exact ? 88L : null);
    }

    /**
     * 缺口未清不得确认；确认过的相同修订再次提交不追加确认和事件。
     */
    @Test
    void blocksUnresolvedGapsAndConfirmsExactlyOnce() {
        var input = new GovernanceConfirmDTO();
        input.setPrecondition(baseline);
        input.setAction("CONFIRM");
        var gap = new GovernanceGapPO();
        gap.setContentPath("meaning");
        when(gaps.selectList(any())).thenReturn(List.of(gap)).thenReturn(List.of());
        assertThatThrownBy(() -> commands.confirm(field.target(), command, input))
                .isInstanceOf(FieldValidationException.class);
        verifyNoInteractions(outbox);
        commands.confirm(field.target(), command, input);
        baseline.setExpectedVersion(4);
        commands.confirm(field.target(), command, input);
        assertThat(item.getLastConfirmedRevisionId()).isEqualTo(10);
        verify(confirmations).insert(any(GovernanceConfirmationPO.class));
        var event = ArgumentCaptor.forClass(OutboxPO.class);
        verify(outbox).append(event.capture());
        assertThat(event.getValue().getEventType()).isEqualTo("governance.item.confirmed");
        assertThat(event.getValue().getPayload()).doesNotContain("新说明");
        input.setDraft(draft("未授权写入").getDraft());
        doThrow(BizIllegalException.denied()).when(permissions).require("governance.edit");
        assertThatThrownBy(() -> commands.confirm(field.target(), command, input))
                .isInstanceOf(BizIllegalException.class);
    }

    /**
     * 治理疑点只能由原条目核清，不适用依据必须来自同版业务核验，条件更新落空不能算成功。
     */
    @Test
    void requiresARealGapTransitionBeforeAdvancingTheItem() {
        var input = draft("新说明");
        var resolution = new GovernanceGapResolutionDTO();
        resolution.setGapId("45");
        resolution.setResolution("  本字段不计量  ");
        input.getDraft().setGapResolutions(List.of(resolution));
        var gap = new GovernanceGapPO();
        gap.setId(45L);
        gap.setItemId(8L);
        gap.setContentPath("unit");
        gap.setState("OPEN");
        when(gaps.selectById(45L)).thenReturn(gap);
        assertThatThrownBy(() -> commands.draft(field.target(), command, input)).hasMessageContaining("请填写实际业务内容");
        when(decisions.content(any())).thenReturn(new ContentDecision(List.of(), List.of("unit")));
        when(gaps.update(any())).thenReturn(0, 1);
        assertThatThrownBy(() -> commands.draft(field.target(), command, input))
                .isInstanceOf(BizIllegalException.class);
        assertThat(item.getVersion()).isEqualTo(3);
        verifyNoInteractions(audit);
        assertThat(commands.draft(field.target(), command, input).getVersion()).isEqualTo(4);
    }

    /**
     * 禁止仅针对已核实的目标，不随重复提交重复通知。
     */
    @Test
    void verifiesTheProposedRestrictionBeforeRecordingIt() {
        var input = new GovernanceControlDTO();
        input.setAction("FORBID");
        input.setExpectedVersion(3);
        input.setProposal(new ActionReasonDTO("目录变化"));
        input.setReviewToken("reviewed");
        var proof = new ImpactPreviewVO();
        proof.setReviewToken("reviewed");
        when(reviews.preview(eq("FORBID"), anyString(), eq(3), any(), anyList(), anyList(), anyList()))
                .thenReturn(proof);
        assertThat(commands.preview(field.target(), input)).isSameAs(proof);
        when(controls.version(8)).thenReturn(1);
        commands.forbid(field.target(), command, input);
        verify(reviews).verify(eq("FORBID"), anyString(), eq(3), any(), eq("reviewed"));
        verify(controls).event(8, 1, "MANUAL", "目录变化", null, command, 7L);
        when(controls.blocked(1, 3, "COLUMN", 5)).thenReturn(true);
        input.setExpectedVersion(4);
        assertThat(commands.forbid(field.target(), command, input).isBlocked()).isTrue();
        verify(outbox).append(any());
        verify(controls).forbid(8);
    }

    /**
     * 资料影响定位必须仍属于当前来源、当前版本且实际写入成功。
     */
    @Test
    void mapsNoteChangesOnlyAfterTheWriteSucceeds() {
        var input = new GovernanceImpactTargetsDTO();
        input.setExpectedVersion(1);
        var selected = new GovernanceTargetDTO();
        selected.setObjectId("3");
        selected.setTargetId("5");
        selected.setKind("COLUMN");
        input.setTargets(List.of(selected));
        var change = new GovernanceNoteChangePO();
        change.setId(33L);
        change.setVersion(1);
        change.setSourceId(1L);
        change.setNoteId(11L);
        change.setMappingState("NEEDS_MAPPING");
        when(changes.selectById(33L)).thenReturn(change);
        assertThatThrownBy(() -> commands.associate(2, 33, command, input)).isInstanceOf(BizIllegalException.class);
        input.setTargets(List.of(selected, selected));
        assertThatThrownBy(() -> commands.associate(1, 33, command, input)).hasMessageContaining("不重复");
        input.setTargets(List.of(selected));
        when(changes.update(any())).thenReturn(0).thenAnswer(call -> {
            // 条件更新命中后，观察服务是否回读持久化的版本。
            change.setVersion(2);
            change.setMappingState("MAPPED");
            return 1;
        });
        assertThatThrownBy(() -> commands.associate(1, 33, command, input)).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(audit);
        assertThat(change.getMappingState()).isEqualTo("NEEDS_MAPPING");
        var mapped = commands.associate(1, 33, command, input);
        assertThat(mapped.getVersion()).isEqualTo(2);
        assertThat(mapped.getMappingState()).isEqualTo("MAPPED");
        verify(audit).record(any());
    }

    /**
     * 补充问题保留发起人和原修订，同一条开放问题不得反复提出。
     */
    @Test
    void deduplicatesAnOpenSupplement() {
        var input = new GovernanceGapDTO();
        input.setContentPath("meaning");
        input.setQuestion("  是否包含停用站点  ");
        input.setPrecondition(baseline);
        when(gaps.exists(any())).thenReturn(false, true);
        assertThat(commands.supplement(field.target(), command, input).getVersion())
                .isEqualTo(4);
        baseline.setExpectedVersion(4);
        assertThat(commands.supplement(field.target(), command, input).getVersion())
                .isEqualTo(4);
        var added = ArgumentCaptor.forClass(GovernanceGapPO.class);
        verify(gaps).insert(added.capture());
        assertThat(added.getValue().getQuestion()).isEqualTo("是否包含停用站点");
        assertThat(added.getValue().getFoundRevisionId()).isEqualTo(10);
        assertThat(added.getValue().getOpenedBy()).isEqualTo(7);
    }
}
