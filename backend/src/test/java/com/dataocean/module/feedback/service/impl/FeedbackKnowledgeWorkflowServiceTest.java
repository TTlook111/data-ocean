package com.dataocean.module.feedback.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.feedback.entity.dto.FeedbackChapterRevisionDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackKnowledgeReviewDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackKnowledgeStepDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackStepAssignmentDTO;
import com.dataocean.module.feedback.entity.dto.ReviewIssueDTO;
import com.dataocean.module.feedback.entity.po.FeedbackWorkflowPO;
import com.dataocean.module.feedback.entity.vo.FeedbackKnowledgeWorkflowVO.Step;
import com.dataocean.module.feedback.mapper.FeedbackKnowledgeWorkflowMapper;
import com.dataocean.module.feedback.mapper.FeedbackKnowledgeWorkflowMapper.Assignment;
import com.dataocean.module.feedback.mapper.FeedbackKnowledgeWorkflowMapper.Chapter;
import com.dataocean.module.feedback.mapper.FeedbackMapper;
import com.dataocean.module.feedback.mapper.FeedbackMapper.Issue;
import com.dataocean.module.feedback.mapper.FeedbackTaskMapper;
import com.dataocean.module.feedback.service.FeedbackChapterAccess;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.service.GovernanceKnowledgeService;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.iam.entity.vo.ChangeVO;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Content;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Reference;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Row;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Section;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.AffectedChapter;
import com.dataocean.module.knowledge.service.KnowledgeDocuments;
import com.dataocean.module.knowledge.service.KnowledgeDraftGenerations;
import com.dataocean.module.knowledge.service.KnowledgeReferences;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 反馈知识命令必须先核齐实际依赖，再追加满足存储契约的阶段活动。
 */
class FeedbackKnowledgeWorkflowServiceTest {

    /**
     * 事项台账和阶段存储用来观察命令是否推进。
     */
    private final FeedbackMapper feedback = mock(FeedbackMapper.class);

    /**
     * 控制知识返工所处步骤以及当前范围版本。
     */
    private final FeedbackKnowledgeWorkflowMapper workflows = mock(FeedbackKnowledgeWorkflowMapper.class);

    /**
     * 同一主体具有本案例的治理和知识办理权限。
     */
    private final FeedbackIssueCommands commands = mock(FeedbackIssueCommands.class);

    /**
     * 控制经办人可执行的知识返工动作。
     */
    private final PermissionService permissions = mock(PermissionService.class);

    /**
     * 提供当前用户获准办理的数据源范围。
     */
    private final AccessScopeService access = mock(AccessScopeService.class);

    /**
     * 提供返工目标所在的来源和元数据目录。
     */
    private final GovernanceCatalog catalog = mock(GovernanceCatalog.class);

    /**
     * 模拟本次返工所绑定的数据源。
     */
    private final Source source = mock(Source.class);

    /**
     * 稳定字段身份和版本化文档来自同一合成来源。
     */
    private final GovernanceKnowledgeService governance = mock(GovernanceKnowledgeService.class);

    /**
     * 控制知识文档及章节的修订状态。
     */
    private final KnowledgeDocuments documents = mock(KnowledgeDocuments.class);

    /**
     * 模拟修订章节依赖的治理依据。
     */
    private final KnowledgeReferences references = mock(KnowledgeReferences.class);

    /**
     * 能耗记录值对应的字段，用于核对返工前后的引用修订。
     */
    private final GovernanceTarget amount = new GovernanceTarget(2, 7, "COLUMN", 39);

    /**
     * 运行真实反馈流程协调，生成与其他流程仅保留依赖接口。
     */
    private final FeedbackKnowledgeWorkflowServiceImpl service = new FeedbackKnowledgeWorkflowServiceImpl(
            feedback,
            workflows,
            mock(FeedbackTaskMapper.class),
            commands,
            mock(FeedbackVerificationPolicy.class),
            permissions,
            access,
            catalog,
            governance,
            documents,
            references,
            mock(FeedbackChapterAccess.class),
            mock(KnowledgeDraftGenerations.class));

    /**
     * 复用正式事项阶段条件，命令测试直接进入已锁定事项的回调。
     */
    @BeforeEach
    void prepare() {
        SecurityContextHolder.getContext()
                .setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                        new IamPrincipal(1L, 1L, "verifier", "验收办理人"), null, List.of()));
        var issue = new Issue(
                9L,
                2L,
                "能耗库",
                "QUERY_KNOWLEDGE_GAP",
                "request",
                "IN_PROGRESS",
                1L,
                "验收办理人",
                8,
                "KNOWLEDGE",
                null,
                null,
                null,
                null,
                null,
                1,
                null,
                1,
                false);
        when(feedback.issue(9L)).thenReturn(issue);
        when(commands.change(eq("9"), eq("command"), any(), any(), eq(8), any(), any()))
                .thenAnswer(call -> {
                    Function<Issue, List<ChangeVO>> mutation = call.getArgument(6);
                    mutation.apply(issue);
                    return new MutationVO("command", "feedback", "9", 9);
                });
        when(workflows.selectById(9L))
                .thenReturn(new FeedbackWorkflowPO(
                        9L, 8, "GOVERNANCE", "GOVERNANCE", 7L, "COLUMN", 39L, 25L, null, null, null));
        when(workflows.handler(9L, "GOVERNANCE")).thenReturn(null);
        when(permissions.has("feedback.evidence")).thenReturn(true);
        when(permissions.has("query.view")).thenReturn(true);
        when(permissions.effective(1L))
                .thenReturn(Set.of(
                        "feedback.process",
                        "governance.view",
                        "governance.confirm",
                        "knowledge.view",
                        "knowledge.edit"));
        when(access.findSource(1L, 2L)).thenReturn(Optional.of(mock(AccessScopeVO.class)));
        when(catalog.source(2L, false)).thenReturn(source);
    }

    /**
     * 清除线程里的真实权限上下文。
     */
    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 外部修复的等待环节沿用受派移交人，复验环节使用独立办理人。
     */
    @ParameterizedTest
    @ValueSource(strings = {"TECHNICAL", "SOURCE_DATA"})
    void externalWaitDisplaysTheDelegatedHandoffHandler(String route) {
        when(workflows.selectById(9L))
                .thenReturn(new FeedbackWorkflowPO(
                        9L, 8, route, "EXTERNAL_WAIT", null, null, null, null, null, null, null));
        when(workflows.assignments(9L))
                .thenReturn(
                        List.of(new Assignment("HANDOFF", 4L, "协办员"), new Assignment("EXTERNAL_VERIFY", 7L, "复验员")));
        when(workflows.handler(9L, "HANDOFF")).thenReturn(4L);

        var view = service.detail("9");
        assertThat(view.currentStep()).isEqualTo("EXTERNAL_WAIT");
        assertThat(view.steps())
                .contains(new Step("EXTERNAL_WAIT", "4", "协办员", true), new Step("EXTERNAL_VERIFY", "7", "复验员", true));
        assertThat(view.canWork()).isFalse();

        // 移交未分派时，等待环节由反馈负责人处理。
        when(workflows.assignments(9L)).thenReturn(List.of());
        when(workflows.handler(9L, "HANDOFF")).thenReturn(null);
        var unassigned = service.detail("9");
        assertThat(unassigned.steps()).contains(new Step("EXTERNAL_WAIT", "1", "验收办理人", false));
        assertThat(unassigned.canWork()).isTrue();
    }

    /**
     * 有原有方向但没有新主线的事项同样能退回待定位。
     */
    @Test
    void unlocatedReviewClearsPreviousDirectionWithoutGuidedWorkflow() {
        when(workflows.selectById(9L)).thenReturn(null);
        when(workflows.reconfirm(9L, 8, "UNDETERMINED")).thenReturn(1);

        service.confirm(
                "9",
                "command",
                new FeedbackKnowledgeReviewDTO(
                        new ReviewIssueDTO(8, "仍需核对跨月单据", null),
                        "UNLOCATED",
                        null,
                        null,
                        null,
                        null,
                        null,
                        List.of(),
                        List.of()));

        verify(workflows).reconfirm(9L, 8, "UNDETERMINED");
    }

    /**
     * 发布前只退回请求指定的确切章节，其他已确认章节继续保留。
     */
    @Test
    void reopensOnlyTheRequestedUnpublishedChapter() {
        when(workflows.handler(9L, "DOCUMENT")).thenReturn(null);
        when(workflows.selectById(9L))
                .thenReturn(new FeedbackWorkflowPO(
                        9L, 8, "GOVERNANCE", "RELEASE", 7L, "COLUMN", 39L, 25L, null, null, null));
        when(workflows.chapters(9L, 8))
                .thenReturn(List.of(
                        new Chapter(24L, 0, 41L, 42L, null, "能耗口径", "净能耗"),
                        new Chapter(24L, 1, 41L, 42L, null, "能耗口径", "时间范围")));
        when(workflows.reopenUnpublishedChapter(9L, 8, 24L, 0, 42L)).thenReturn(1);

        service.reopenChapter("9", "command", new FeedbackChapterRevisionDTO(8, "24", 0, "42"));

        verify(documents).requireUnpublishedRevision(2L, 24L, 42L);
        verify(workflows).step(9L, "DOCUMENT");
        verify(workflows).reopenUnpublishedChapter(9L, 8, 24L, 0, 42L);
        verify(workflows, never()).reopenUnpublishedChapter(9L, 8, 24L, 1, 42L);
        verify(feedback).appendActivity(argThat(item -> "STEP_REOPENED".equals(item.action())));
    }

    /**
     * 环节分派历史的说明满足活动表非空约束。
     */
    @Test
    void assignmentPersistsRequiredActivityNote() {
        service.assign("9", "command", new FeedbackStepAssignmentDTO(8, "DOCUMENT", "1"));

        verify(workflows).assign(9L, "DOCUMENT", 1L);
        verify(feedback)
                .appendActivity(argThat(event -> "STEP_ASSIGNED".equals(event.action())
                        && event.note() != null
                        && !event.note().isBlank()));
    }

    /**
     * 无实际引用时保留治理阶段，不把人工选择的单篇文档作为完整范围。
     */
    @Test
    void missingAffectedChaptersStopsAdvancementBeforeWrites() {
        affectedDocument();

        assertThatThrownBy(() -> service.advance("9", "command", new FeedbackKnowledgeStepDTO(8)))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("尚未找到引用");
        verify(workflows, never()).save(any());
        verify(feedback, never()).touchIssue(9L);
        verify(feedback, never()).appendActivity(any());
    }

    /**
     * 完成治理后固定所有实际引用，并追加非空说明。
     */
    @Test
    void confirmedGovernanceCapturesEveryAffectedChapter() {
        affectedDocument();
        when(documents.affectedChapters(amount))
                .thenReturn(List.of(new AffectedChapter(30L, 0, 31L), new AffectedChapter(40L, 2, 41L)));

        service.advance("9", "command", new FeedbackKnowledgeStepDTO(8));

        verify(workflows)
                .save(argThat(next -> "DOCUMENT".equals(next.getStepCode()) && next.getFactRevisionId() == 74L));
        verify(workflows).addChapter(9, 8, 30, 0, 31);
        verify(workflows).addChapter(9, 8, 40, 2, 41);
        verify(feedback)
                .appendActivity(argThat(event -> "STEP_COMPLETED".equals(event.action())
                        && event.note() != null
                        && !event.note().isBlank()));
    }

    /**
     * 无章节范围的历史文档事项也不能走旧的手动发布捷径。
     */
    @Test
    void documentStageCannotAdvanceWithoutChapterConfirmation() {
        when(workflows.selectById(9L))
                .thenReturn(
                        new FeedbackWorkflowPO(9L, 8, "KNOWLEDGE", "DOCUMENT", null, null, null, null, 30L, 25L, 0));
        when(workflows.handler(9L, "DOCUMENT")).thenReturn(1L);

        assertThatThrownBy(() -> service.advance("9", "command", new FeedbackKnowledgeStepDTO(8)))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("当前环节请通过对应办理入口");
        verify(workflows, never()).save(any());
        verify(feedback, never()).touchIssue(9L);
    }

    /**
     * 只有正文或正式引用变化才算完成修订，维护备注不属于知识依据。
     */
    @ParameterizedTest
    @ValueSource(strings = {"备注", "正文", "引用", "旧版本", "写入冲突"})
    void confirmsEffectiveChapterRevision(String change) {
        var prior = affectedDocument();
        var current = affectedDocument();
        current.setRevisionId("32");
        current.getDocument().setVersion(2);
        current.getDocument().setHeadRevisionId("32");
        current.getContent().getSections().get(0).setEditorNote("维护记录");
        if ("引用".equals(change)) {
            current.getReferences().get(0).setFactRevisionId("74");
        } else if (!"备注".equals(change)) {
            current.getContent().getSections().get(0).setBody("按已确认的单位与原始符号求和");
        }
        when(documents.detail(2L, 30L, 31L)).thenReturn(prior);
        when(workflows.selectById(9L))
                .thenReturn(
                        new FeedbackWorkflowPO(9L, 8, "KNOWLEDGE", "DOCUMENT", null, null, null, null, 30L, 31L, 0));
        when(workflows.chapters(9L, 8)).thenReturn(List.of(new Chapter(30L, 0, 31L, null, null, "能耗口径", "日末净值")));
        when(workflows.confirmChapter(9L, 8, 30L, 0, 32L)).thenReturn("写入冲突".equals(change) ? 0 : 1);
        var input = new FeedbackChapterRevisionDTO(8, "30", 0, "旧版本".equals(change) ? "31" : "32");
        if (List.of("旧版本", "备注", "写入冲突").contains(change)) {
            assertThatThrownBy(() -> service.confirmChapter("9", "command", input))
                    .isInstanceOf(BizIllegalException.class);
            verify(workflows, never()).step(9L, "RELEASE");
            verify(feedback, never()).touchIssue(9L);
            return;
        }
        service.confirmChapter("9", "command", input);
        verify(documents).confirm(eq(2L), eq(30L), eq("command"), argThat(value -> "32".equals(value.getRevisionId())));
        verify(workflows).step(9L, "RELEASE");
        verify(feedback).appendActivity(argThat(row -> "STEP_COMPLETED".equals(row.action())));
    }

    /**
     * 章节保留旧字段引用，治理服务可回读其实际新修订。
     */
    private KnowledgeDocumentVO affectedDocument() {
        var fact = new GovernanceFactVO(amount.view(), "74", 1, "39", "能耗记录值", null, List.of());
        when(governance.require(source, amount)).thenReturn(fact);
        var row = new Row("30", "能耗口径", 1, "31", "31", "CONFIRMED", "1", null);
        var content = new Content("能耗口径", "", "", List.of(), List.of(new Section("日末净值", "按原符号求和")));
        var result = new KnowledgeDocumentVO(
                row,
                "31",
                content,
                List.of(new Reference(0, amount.view(), "25", 1, "39", false, "能耗记录值")),
                List.of(),
                List.of());
        when(documents.detail(2L, 30L, null)).thenReturn(result);
        return result;
    }
}
