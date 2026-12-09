package com.dataocean.module.feedback.entity.vo;

import java.util.List;

/**
 * 所选生效版本的失败回看，正文仅提供当前权限下可见的部分。
 */
public record FeedbackKnowledgeRetryVO(
        /**
         * 该版本最近一次失败的实际结果，受限时为空。
         */
        String actual,
        /**
         * 该版本最近一次失败的复验依据，受限时为空。
         */
        String dataBasis,
        /**
         * 该版本以前用过且当前仍可见的覆盖及复验依据。
         */
        List<String> usedEvidence) {}
