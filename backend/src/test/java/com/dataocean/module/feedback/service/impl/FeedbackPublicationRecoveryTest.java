package com.dataocean.module.feedback.service.impl;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.module.feedback.entity.dto.SubmitKnowledgeResultDTO;
import com.dataocean.module.feedback.entity.dto.VerifyIssueDTO;
import com.dataocean.module.feedback.entity.po.FeedbackWorkflowPO;
import com.dataocean.module.feedback.mapper.FeedbackKnowledgeWorkflowMapper;
import com.dataocean.module.feedback.mapper.FeedbackKnowledgeWorkflowMapper.Chapter;
import com.dataocean.module.feedback.mapper.FeedbackLifecycleMapper;
import com.dataocean.module.feedback.mapper.FeedbackMapper;
import com.dataocean.module.feedback.mapper.FeedbackMapper.Issue;
import com.dataocean.module.feedback.mapper.FeedbackResolutionMapper;
import com.dataocean.module.feedback.mapper.FeedbackResolutionMapper.ResultRecord;
import com.dataocean.module.feedback.mapper.FeedbackTaskMapper;
import com.dataocean.module.feedback.service.FeedbackNoticeService;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.iam.entity.vo.ChangeVO;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Content;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Reference;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Section;
import com.dataocean.module.knowledge.entity.vo.KnowledgePublicationBatchVO;
import com.dataocean.module.knowledge.service.KnowledgeDocuments;
import com.dataocean.module.knowledge.service.KnowledgePublicationBatchService;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;
import com.dataocean.module.query.service.QueryService;

import java.util.List;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 按本轮受影响章节复核已发布的文档和批次，避免失效依据作为处理结果。
 */
class FeedbackPublicationRecoveryTest {
    /**
     * 事项及活动。
     */
    private final FeedbackMapper feedback = mock(FeedbackMapper.class);

    /**
     * 变更命令回调。
     */
    private final FeedbackIssueCommands commands = mock(FeedbackIssueCommands.class);

    /**
     * 修复和复验结果。
     */
    private final FeedbackResolutionMapper results = mock(FeedbackResolutionMapper.class);

    /**
     * 历次原问关联。
     */
    private final FeedbackLifecycleMapper lifecycle = mock(FeedbackLifecycleMapper.class);

    /**
     * 已核验的发布及当前办理权限。
     */
    private final FeedbackVerificationPolicy policy = mock(FeedbackVerificationPolicy.class);

    /**
     * 本轮受影响文档及章节。
     */
    private final FeedbackKnowledgeWorkflowMapper workflows = mock(FeedbackKnowledgeWorkflowMapper.class);

    /**
     * 已确认与已发布章节。
     */
    private final KnowledgeDocuments documents = mock(KnowledgeDocuments.class);

    /**
     * 实际整批生效记录。
     */
    private final KnowledgePublicationBatchService batches = mock(KnowledgePublicationBatchService.class);

    /**
     * 原反馈事项。
     */
    private final Issue issue = mock(Issue.class);

    /**
     * 实行业务范围和逐章核对。
     */
    private final FeedbackWorkServiceImpl work = new FeedbackWorkServiceImpl(
            feedback,
            mock(AuthorizationGuard.class),
            mock(PermissionService.class),
            mock(QueryService.class),
            results,
            mock(FeedbackNoticeService.class),
            mock(FeedbackTaskMapper.class),
            lifecycle,
            commands,
            policy,
            workflows,
            documents,
            batches);

    /**
     * 本轮文档修订范围。
     */
    private final FeedbackWorkflowPO flow =
            new FeedbackWorkflowPO(9L, 4, "KNOWLEDGE", "RELEASE", null, null, null, null, 11L, 100L, 0);

    /**
     * 声明待核实的发布组。
     */
    private final SubmitKnowledgeResultDTO input = new SubmitKnowledgeResultDTO(6, "51", "更新统计口径", "补充字段依据");
    /**
     * 以指定平台用户执行，方法结束后清理线程上下文。
     */
    void login(long id) {
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken(
                        new IamPrincipal(id, 1L, "user" + id, "办理人"), null, List.of()));
    }

    /**
     * 避免身份泄漏到其他用例。
     */
    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 两份文档均已确认，正式发布可能使用更晚的修订，须核对实际内容。
     */
    @BeforeEach
    void prepare() {
        when(commands.change(eq("9"), eq("command"), any(), eq(6), any(), any()))
                .thenAnswer(call -> {
                    call.<Function<Issue, List<ChangeVO>>>getArgument(5).apply(issue);
                    return new MutationVO("command", "feedback", "9", 7);
                });
        login(7L);
        when(issue.id()).thenReturn(9L);
        when(issue.sourceId()).thenReturn(2L);
        when(issue.version()).thenReturn(6);
        when(commands.change(eq("9"), eq("command"), any(), any(), eq(6), any(), any()))
                .thenAnswer(call -> {
                    call.<Function<Issue, List<ChangeVO>>>getArgument(6).apply(issue);
                    return new MutationVO("command", "feedback", "9", 7);
                });
        when(workflows.selectById(9L)).thenReturn(flow);
        when(policy.canSubmitKnowledge(issue, null, 7L)).thenReturn(true);
        when(workflows.chapters(9L, 4)).thenReturn(List.of(chapter(11L, 101L, null), chapter(12L, 102L, null)));
        for (long id : List.of(11L, 12L)) {
            // 被确认的修订和正式发布只允许存在维护备注的差异。
            var binding = mock(Binding.class);
            when(binding.id()).thenReturn(id + 40);
            when(binding.documentId()).thenReturn(id);
            when(binding.documentRevisionId()).thenReturn(id + 100);
            when(policy.publishedBinding(2L, id + 40, true)).thenReturn(binding);
            when(documents.detail(2L, id, id + 90)).thenReturn(document("统一有效正文", "20", "旧注"));
            when(documents.detail(2L, id, id + 100)).thenReturn(document("统一有效正文", "20", "新注"));
        }
        input.setBindingIds(List.of("51", "52"));
        input.setBatchId("33");
        when(batches.result(2L, 33L))
                .thenReturn(new KnowledgePublicationBatchVO.Result(
                        "33", "PUBLISHED", List.of(member("51"), member("52")), null));
        when(results.submit(9L, 6, 7)).thenReturn(1);
    }

    /**
     * 用修订和发布版本标识区分已返工与本轮保留章节。
     */
    private Chapter chapter(long id, Long revision, Long binding) {
        return new Chapter(id, 0, 90L, revision, binding, "核对资料", "指标口径");
    }

    /**
     * 保留发布批次实际返回的成员身份。
     */
    private KnowledgePublicationBatchVO.Row member(String id) {
        return new KnowledgePublicationBatchVO.Row("task", "指标", null, null, null, null, null, false, id, 1);
    }

    /**
     * 构造单章引用，正文和确认事实均独立可变。
     */
    private KnowledgeDocumentVO document(String body, String revision, String note) {
        var content = new Content("资料", "", "", List.of(), List.of(new Section("计量", body, note)));
        return new KnowledgeDocumentVO(
                null,
                revision,
                content,
                List.of(new Reference(0, null, revision, 1, "1", true, "依据")),
                List.of(),
                List.of());
    }

    /**
     * 单份返工后保留另一已生效的章节，整批时登记全部发布引用。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void acceptsOnlyRequiredMembersAndKeepsPriorBinding(boolean rework) {
        if (rework) {
            when(workflows.chapters(9L, 4)).thenReturn(List.of(chapter(11L, 101L, null), chapter(12L, 102L, 52L)));
            input.setBindingIds(null);
            input.setBatchId(null);
        }

        work.submitKnowledge("9", null, "command", input);

        verify(workflows).bindResult(9L, 7, 51L);
        verify(workflows).bindResult(9L, 7, 52L);
        verify(workflows).bindChapters(9L, 4, 11L, 111L, 51L);
        verify(workflows, times(rework ? 0 : 1)).bindChapters(9L, 4, 12L, 112L, 52L);
        verify(workflows).step(9L, "VERIFY");
        verify(results).appendResult(argThat(row -> row.knowledgeBindingId() == 51L));
    }

    /**
     * 未核齐、发布范围错位、正文或引用变化、重复失败依据均不能写成功结果。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "主版本缺失", "无批次", "批次未生效", "成员不齐", "未确认", "无范围", "漏文档", "单篇带批次", "章节缺失", "正文不同", "引用不同", "质疑原版", "旧依据",
                "失权"
            })
    void rejectsUnverifiedPublication(String fault) {
        switch (fault) {
            case "主版本缺失" -> input.setBindingIds(List.of("52"));
            case "无批次" -> input.setBatchId(null);
            case "批次未生效", "成员不齐" -> when(batches.result(2L, 33L))
                    .thenReturn(new KnowledgePublicationBatchVO.Result(
                            "33", "成员不齐".equals(fault) ? "PUBLISHED" : "PENDING", List.of(member("51")), null));
            case "未确认" -> when(workflows.chapters(9L, 4)).thenReturn(List.of(chapter(11L, null, null)));
            case "无范围" -> when(workflows.chapters(9L, 4)).thenReturn(List.of());
            case "漏文档" -> {
                input.setBatchId(null);
                input.setBindingIds(null);
            }
            case "单篇带批次" -> input.setBindingIds(null);
            case "章节缺失" -> {
                var empty = document("正文", "20", null);
                empty.getContent().setSections(List.of());
                when(documents.detail(2L, 11L, 111L)).thenReturn(empty);
            }
            case "正文不同" -> when(documents.detail(2L, 11L, 111L)).thenReturn(document("其他定义", "20", null));
            case "引用不同" -> when(documents.detail(2L, 11L, 111L)).thenReturn(document("统一有效正文", "21", null));
            case "质疑原版" -> when(lifecycle.usedBinding(9L, 51L)).thenReturn(true);
            case "旧依据" -> when(results.failedKnowledgeEvidence(9L, 51L)).thenReturn(List.of(" 补充字段依据  "));
            case "失权" -> when(policy.canSubmitKnowledge(issue, null, 7L)).thenReturn(false);
            default -> throw new AssertionError(fault);
        }
        assertThatThrownBy(() -> work.submitKnowledge("9", null, "command", input))
                .isInstanceOf(BizIllegalException.class);
        verify(results, never()).appendResult(any());
        verify(workflows, never()).step(9L, "VERIFY");
        verify(feedback, never()).appendActivity(any());
    }

    /**
     * 即使本次批次中的文档已修正，仍有其他正式文档引用旧值时不能登记完成。
     */
    @Test
    void refusesUnresolvedPublishedDependents() {
        flow.setRoute("GOVERNANCE");
        flow.setObjectId(90L);
        flow.setFactKind("COLUMN");
        flow.setFactTargetId(91L);
        flow.setFactRevisionId(92L);
        var target = new GovernanceTarget(2L, 90L, "COLUMN", 91L);
        when(documents.stalePublishedFact(target, 92L)).thenReturn(true);

        assertThatThrownBy(() -> work.submitKnowledge("9", null, "command", input))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("仍有生效文档引用旧治理依据");
        verify(results, never()).appendResult(any());
        verify(workflows, never()).step(9L, "VERIFY");
    }

    /**
     * 核实现有单份发布时，仍需核齐关联修复，不可附带无关的发布批次。
     */
    @Test
    void currentPublicationStillRequiresAssociatedRepairs() {
        flow.setRoute("EXISTING");
        flow.setStepCode("EXISTING");
        when(workflows.chapters(9L, 4)).thenReturn(List.of());
        assertThatThrownBy(() -> work.submitKnowledge("9", null, "command", input))
                .hasMessageContaining("多文档");
        input.setBatchId(null);
        input.setBindingIds(null);
        when(policy.associatedVerified(issue, true)).thenReturn(false, true);
        assertThatThrownBy(() -> work.submitKnowledge("9", null, "command", input))
                .hasMessageContaining("必要关联修复");
        verify(results, never()).appendResult(any());
        work.submitKnowledge("9", null, "command", input);
        verify(results).appendResult(argThat(record -> record.knowledgeBindingId() == 51L));
        verify(workflows).step(9L, "VERIFY");
    }

    /**
     * 返回复验失败时按实际范围选择退回环节，只重开被指明的未通过章节。
     */
    @ParameterizedTest
    @ValueSource(strings = {"章节", "范围缺失", "写入竞争", "既有版本", "源数据", "治理", "重新撤权", "回执不符"})
    void returnsOnlyFailedScopeForRework(String reason) {
        var correction = mock(ResultRecord.class);
        when(correction.knowledgeBindingId()).thenReturn(51L);
        when(correction.version()).thenReturn(5);
        when(policy.currentResult(issue, null)).thenReturn(correction);
        when(policy.readyForVerification(issue, null)).thenReturn(true);
        when(policy.eligibleHandler(issue, null)).thenReturn(true);
        when(policy.canVerifyStep(issue, null, 7L)).thenReturn(true);
        when(policy.verificationContext(7L, 2L)).thenReturn("重新撤权".equals(reason) ? null : "current");
        when(policy.matchesRecheck(issue, null, correction, 7L, "recheck", false, true))
                .thenReturn(!"回执不符".equals(reason));
        when(results.verify(9L, 6, 7, "IN_PROGRESS")).thenReturn(1);
        when(workflows.reopenChapter(9L, 4, 12L, 0)).thenReturn("写入竞争".equals(reason) ? 0 : 1);
        flow.setStepCode("VERIFY");
        var input = new VerifyIssueDTO(6, "FAILED", "同源同一修订", "已确认单位", "当前缺少单位", "按原始记录对账", "recheck");
        if (!"范围缺失".equals(reason)) {
            input.setReturnDocumentId("12");
            input.setReturnChapterIndex(0);
        }
        switch (reason) {
            case "治理" -> {
                flow.setRoute("GOVERNANCE");
                input.setReturnStep("GOVERNANCE");
            }
            case "源数据" -> {
                flow.setRoute("SOURCE_DATA");
                when(correction.knowledgeBindingId()).thenReturn(null);
                when(correction.impact()).thenReturn("SOURCE_DATA");
            }
            case "既有版本" -> flow.setRoute("EXISTING");
            default -> flow.setRoute("KNOWLEDGE");
        }
        if (List.of("范围缺失", "写入竞争", "重新撤权", "回执不符").contains(reason)) {
            assertThatThrownBy(() -> work.verify("9", null, "command", input)).isInstanceOf(BizIllegalException.class);
            verify(workflows, never()).step(eq(9L), any());
            return;
        }

        work.verify("9", null, "command", input);
        var step =
                switch (reason) {
                    case "治理" -> "GOVERNANCE";
                    case "源数据" -> "EXTERNAL_WAIT";
                    case "既有版本" -> "EXISTING";
                    default -> "DOCUMENT";
                };
        verify(workflows).step(9L, step);
        verify(workflows, never()).reopenChapter(9L, 4, 11L, 0);
        verify(workflows, times("章节".equals(reason) ? 1 : 0)).reopenChapter(9L, 4, 12L, 0);
    }
}
