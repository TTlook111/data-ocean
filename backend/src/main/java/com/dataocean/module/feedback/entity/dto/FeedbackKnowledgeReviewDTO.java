package com.dataocean.module.feedback.entity.dto;

import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * 首次确认反馈归因或修改当前知识修订范围。
 */
public record FeedbackKnowledgeReviewDTO(
        /** 沿用已经验证的事项版本和人工核查结论。 */
        @NotNull @Valid ReviewIssueDTO review,
        /** 归因所确定的治理修订、文档修订或暂未定位。 */
        @NotBlank String route,
        /** 选定的源内治理事实身份。 */
        GovernanceTargetVO fact,
        /** 核查时看到的事实修订，确认前重核。 */
        String factRevisionId,
        /** 现有知识文档的稳定身份。 */
        String documentId,
        /** 所选文档当时的确切修订。 */
        String documentRevisionId,
        /** 从零开始的当前章节位置。 */
        @PositiveOrZero Integer chapterIndex,
        /** 更改归因时处理者确认仍适用的补充核查编号。 */
        @Size(max = 24) List<@Positive Integer> carryCheckIds,
        /** 归因变更后继续相关的独立修复任务。 */
        @Size(max = 24) List<@Positive Integer> carryTaskIds) {}
