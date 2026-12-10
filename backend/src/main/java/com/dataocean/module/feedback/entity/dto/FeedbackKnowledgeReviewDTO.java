package com.dataocean.module.feedback.entity.dto;

import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 确认反馈归因及当前修订范围，或复核已经保存的范围。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class FeedbackKnowledgeReviewDTO {

    /**
     * 本轮事项版本及人工核查依据。
     */
    @NotNull
    @Valid
    private ReviewIssueDTO review;

    /**
     * 本轮采用的归因编码。
     */
    @NotBlank
    private String route;

    /**
     * 归因选定的同源治理事实。
     */
    private GovernanceTargetVO fact;

    /**
     * 核查时查看的治理事实修订。
     */
    private String factRevisionId;

    /**
     * 受影响知识文档的稳定编号。
     */
    private String documentId;

    /**
     * 核查时选中的正文修订。
     */
    private String documentRevisionId;

    /**
     * 从零开始的文档章节位置。
     */
    @PositiveOrZero
    private Integer chapterIndex;

    /**
     * 改归因后确认继续保留的核查编号。
     */
    @Size(max = 24)
    private List<@Positive Integer> carryCheckIds;

    /**
     * 改归因后确认继续办理的关联修复编号。
     */
    @Size(max = 24)
    private List<@Positive Integer> carryTaskIds;
}
