package com.dataocean.module.feedback.service.impl;

import com.dataocean.common.Ids;
import com.dataocean.common.Times;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.feedback.entity.vo.FeedbackMergePreviewVO;
import com.dataocean.module.feedback.mapper.FeedbackMapper;
import com.dataocean.module.query.service.QueryService;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * 手动选择、相似推荐和最终核对共用原问披露规则。
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
final class FeedbackMergePreviews {

    /**
     * 调用方已核验反馈证据和问数权限，原问受限时一并隐藏身份和时间。
     */
    static Map<Long, FeedbackMergePreviewVO> load(
            FeedbackMapper feedback, QueryService queries, AccessScopeVO scope, List<Long> ids) {
        if (scope == null || ids.isEmpty()) {
            // 无来源授权或无候选时跳过查询。
            return Map.of();
        }
        var previews = new HashMap<Long, FeedbackMergePreviewVO>();
        long source = Ids.parse(scope.getSource().getId());
        for (var row : feedback.mergeQuestions(ids, source, queries.feedbackRuleSignature(scope))) {
            // 先检查完整原文，避免截断绕过披露校验。
            String question = queries.feedbackText(scope, row.question());
            if (question != null && !question.isBlank()) {
                // 姓名只在当前规则允许时展示。
                previews.put(
                        row.id(),
                        new FeedbackMergePreviewVO(
                                question, queries.feedbackText(scope, row.asker()), Times.instant(row.askedAt())));
            }
        }
        return previews;
    }
}
