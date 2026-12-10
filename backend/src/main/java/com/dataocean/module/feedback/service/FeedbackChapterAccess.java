package com.dataocean.module.feedback.service;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.feedback.mapper.FeedbackKnowledgeWorkflowMapper;
import com.dataocean.module.feedback.mapper.FeedbackMapper;
import com.dataocean.module.iam.service.PermissionService;

import java.util.Objects;
import java.util.Set;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/**
 * 知识任务在受理、外发和交付时复核反馈办理归属及当前章节。
 */
@Service
@RequiredArgsConstructor
public class FeedbackChapterAccess {

    /**
     * @param issueId 所属反馈事项
     * @param scopeVersion 启动时实际确认的范围版本
     * @param documentId 目标文档
     * @param chapterIndex 从零开始的目标章节
     * @param objectId 知识事项选用的治理对象
     * @param factKind 治理依据类型
     * @param factTargetId 治理条目稳定身份
     * @param factRevisionId 已确认办理依据的治理版本
     */
    public record Scope(
            long issueId,
            int scopeVersion,
            long documentId,
            int chapterIndex,
            Long objectId,
            String factKind,
            Long factTargetId,
            Long factRevisionId) {}

    /**
     * 权威事项身份和当前补充状态。
     */
    private final FeedbackMapper feedback;

    /**
     * 当前知识修订范围及阶段办理人。
     */
    private final FeedbackKnowledgeWorkflowMapper workflows;

    /**
     * 外发时仍须具有当前反馈办理及证据访问资格。
     */
    private final PermissionService permissions;

    /**
     * 分派身份不扩展实际源授权。
     */
    private final AccessScopeService access;

    /**
     * 只让当前章节办理人对已经确认且仍有效的范围发起建议。
     */
    public void require(long source, long issue, int scope, long document, int chapter, long actor) {
        var row = feedback.issue(issue);
        var flow = workflows.selectById(issue);
        if (row == null || row.sourceId() != source || flow == null) {
            // 按所属来源访问，避免从其他反馈编号推断任务存在。
            throw BizIllegalException.missing();
        }
        var handler = workflows.handler(issue, "DOCUMENT");
        if (!Objects.equals(handler == null ? row.assigneeId() : handler, actor)) {
            // 环节变更后旧办理人不能继续接收生成结果。
            throw BizIllegalException.denied();
        }
        if (!permissions
                        .effective(actor)
                        .containsAll(Set.of(
                                "feedback.view",
                                "feedback.process",
                                "feedback.evidence",
                                "query.view",
                                "knowledge.view",
                                "knowledge.edit"))
                || access.findSource(actor, source).isEmpty()) {
            throw BizIllegalException.denied();
        }
        var affected = workflows.chapters(issue, scope);
        boolean inScope = affected.isEmpty()
                ? Objects.equals(flow.getDocumentId(), document) && Objects.equals(flow.getChapterIndex(), chapter)
                : affected.stream()
                        .anyMatch(item -> item.documentId() == document
                                && item.chapterIndex() == chapter
                                && item.confirmedRevisionId() == null);
        if (row.pendingSupplement()
                || !Set.of("IN_PROGRESS", "PENDING_VERIFICATION").contains(row.status())
                || !"DOCUMENT".equals(flow.getStepCode())
                || flow.getScopeVersion() != scope
                || !inScope
                || workflows.waitingOnCheck(issue)) {
            // 更换归因、对象或阶段后，冻结的章节建议退出当前办理。
            throw BizIllegalException.state("反馈章节办理范围已变化，请重新核对");
        }
    }
}
