package com.dataocean.module.feedback.entity.po;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 保存反馈事项当前办理范围。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("fb_issue_knowledge_workflow")
public class FeedbackWorkflowPO {

    /**
     * 所属反馈事项。
     */
    @TableId(type = IdType.INPUT)
    private Long issueId;

    /**
     * 本轮已确认范围的版本。
     */
    private int scopeVersion;

    /**
     * 治理或知识修订方向。
     */
    private String route;

    /**
     * 当前可办理的环节。
     */
    private String stepCode;

    /**
     * 治理对象的稳定身份。
     */
    private Long objectId;

    /**
     * 治理条目类型。
     */
    private String factKind;

    /**
     * 治理条目的稳定身份。
     */
    private Long factTargetId;

    /**
     * 当前办理依据的治理修订。
     */
    private Long factRevisionId;

    /**
     * 已确认的修订文档。
     */
    private Long documentId;

    /**
     * 主流程记录的文档修订。
     */
    private Long documentRevisionId;

    /**
     * 从零开始的目标章节序号。
     */
    private Integer chapterIndex;
}
