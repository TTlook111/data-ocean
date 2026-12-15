package com.dataocean.module.feedback.entity.vo;

import java.time.Instant;

/**
 * 相似推荐独立返回事项类型和状态，不依赖当前手动搜索页。
 *
 * @param id 已核对的候选事项编号
 * @param question 当前调用者可回看的原始问题
 * @param asker 原提问人的可见姓名
 * @param askedAt 原问创建时间
 * @param summary 公开的反馈类型摘要
 * @param status 当前对外展示的办理状态
 */
public record FeedbackSimilarityCandidateVO(
        String id, String question, String asker, Instant askedAt, String summary, String status) {}
