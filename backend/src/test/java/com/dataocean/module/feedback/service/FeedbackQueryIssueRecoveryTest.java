package com.dataocean.module.feedback.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.module.feedback.mapper.FeedbackQueryIssueMapper;
import com.dataocean.module.query.service.QueryFailureEvents;
import com.dataocean.module.query.service.QueryFailureEvents.Evidence;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * 核对问数失败事件按知识缺口合并、技术问题按原请求定位和回执防重。
 */
class FeedbackQueryIssueRecoveryTest extends FeedbackDeliveryFixture {
    /**
     * 失败问数的持久化证据。
     */
    private final QueryFailureEvents failures = mock(QueryFailureEvents.class);

    /**
     * 问题单与原问的关联。
     */
    private final FeedbackQueryIssueMapper issues = mock(FeedbackQueryIssueMapper.class);

    /**
     * 原始失败事件的本地消费。
     */
    private final FeedbackQueryIssueIntake consumer =
            new FeedbackQueryIssueIntake(failures, issues, feedback, outbox, tx);
    /**
     * 按问数侧已记录的类型定位事项，重投不重复建单或写证据。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void linksToRightIssueOnlyOnce(boolean gap) {
        var delivery = claimed("id", "lease");
        var origin = gap ? QueryFailureEvents.KNOWLEDGE_GAP : QueryFailureEvents.TECHNICAL_FAILURE;
        var key = gap ? "gap" : null;
        when(outbox.lockEvent("id")).thenReturn(delivery);
        when(failures.lockEvidence("id")).thenReturn(new Evidence("request", 8L, origin, key));
        when(issues.linkedIssue("request")).thenReturn(null, 42L);
        when(outbox.hasReceipt(eq("id"), anyString())).thenReturn(false, true);
        if (gap) {
            when(issues.openGap(8L, key)).thenReturn(42L);
        } else {
            when(issues.atRequest(origin, "request")).thenReturn(42L);
        }
        assertThat(consumer.consume(delivery)).isTrue();
        assertThat(consumer.consume(delivery)).isTrue();

        verify(issues).intake(8L, origin, "request", gap ? "KNOWLEDGE" : "TECHNICAL", key);
        verify(issues).link("request", 42L);
        verify(outbox).receipt("id", "FEEDBACK_QUERY_ISSUE");
    }

    /**
     * 孤立回执不构成问题已经创建的依据，证据缺失时保留失败待核对。
     */
    @ParameterizedTest
    @ValueSource(strings = {"missing", "orphan", "unlinked"})
    void rejectsInconsistentEvidence(String fault) {
        var delivery = claimed("id", "lease");
        when(outbox.lockEvent("id")).thenReturn(delivery);
        if (!"missing".equals(fault)) {
            when(failures.lockEvidence("id"))
                    .thenReturn(new Evidence("request", 8L, QueryFailureEvents.KNOWLEDGE_GAP, "gap"));
        }
        when(issues.linkedIssue("request")).thenReturn(null);
        when(outbox.hasReceipt(eq("id"), anyString())).thenReturn("orphan".equals(fault));
        when(issues.openGap(8L, "gap")).thenReturn(null);

        assertThatThrownBy(() -> consumer.consume(delivery)).isInstanceOf(DataIntegrityViolationException.class);
        verify(manager).rollback(any());
        verify(outbox, never()).receipt(anyString(), anyString());
        verify(issues, never()).link(anyString(), anyLong());
    }
}
