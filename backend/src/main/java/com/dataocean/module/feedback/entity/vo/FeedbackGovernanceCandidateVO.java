package com.dataocean.module.feedback.entity.vo;

import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;

/**
 * 反馈归因可选的当前治理确认及其可核对的历史依据。
 *
 * @param target 当前数据源内的稳定治理目标
 * @param revisionId 当前可选的确认修订编号
 * @param label 当前可见的治理名称
 * @param basis 候选依据类别，区分实际执行、引用章节和已选对象
 * @param matchedText 引用章节与原问题的匹配词，其他依据可为空
 * @param previousRevisionId 历史执行、引用或已选对象对应的确认修订编号
 */
public record FeedbackGovernanceCandidateVO(
        GovernanceTargetVO target,
        String revisionId,
        String label,
        String basis,
        String matchedText,
        String previousRevisionId) {}
