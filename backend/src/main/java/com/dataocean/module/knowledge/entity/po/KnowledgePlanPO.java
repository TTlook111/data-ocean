package com.dataocean.module.knowledge.entity.po;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;
import lombok.ToString;

/**
 * 保存知识规划的冻结输入和执行状态。
 */
@Data
@TableName("kn_document_plan")
public class KnowledgePlanPO {

    /**
     * 平台任务编号。
     */
    @TableId(type = IdType.INPUT)
    private Long id;

    /**
     * 当前数据源编号。
     */
    private long sourceId;

    /**
     * 实际发起人。
     */
    private long requestedBy;

    /**
     * 发起时的认证版本。
     */
    private long authenticationVersion;

    /**
     * 节点冻结的模型修订。
     */
    private long modelRevisionId;

    /**
     * 规划输入快照。
     */
    @ToString.Exclude
    private String snapshot;

    /**
     * 当前任务状态。
     */
    private String state;

    /**
     * 成功建议。
     */
    @ToString.Exclude
    private String result;

    /**
     * 可披露失败分类。
     */
    private String failureCode;

    /**
     * 规划与正文分别使用自身输入和结果契约。
     */
    private String operation;

    /**
     * 正文所采纳的原规划编号。
     */
    private Long parentPlanId;

    /**
     * 本次采纳的规划建议序号，从零开始。
     */
    private Integer suggestionIndex;

    /**
     * 明确采纳后保存的文档编号。
     */
    private Long appliedDocumentId;

    /**
     * 标准题建议所依据的文档。
     */
    private Long questionDocumentId;

    /**
     * 标准题建议固定的文档确认修订。
     */
    private Long questionRevisionId;
}
