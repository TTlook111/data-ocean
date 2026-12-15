package com.dataocean.module.feedback.entity.vo;

import java.time.Instant;

/**
 * 手动候选和核对页共用的可见原问信息。
 *
 * @param question 当前调用者可回看的原始问题
 * @param asker 原提问人的可见姓名
 * @param askedAt 原问创建时间
 */
public record FeedbackMergePreviewVO(String question, String asker, Instant askedAt) {}
