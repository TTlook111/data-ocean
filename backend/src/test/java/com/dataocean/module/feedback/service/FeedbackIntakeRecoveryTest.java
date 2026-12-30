package com.dataocean.module.feedback.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.module.feedback.mapper.FeedbackMapper.Backlog;
import com.dataocean.module.query.service.QueryProtocol.FeedbackOrigin;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * 核对点踩入队、旧租约防护、重复消费和补偿恢复。
 */
class FeedbackIntakeRecoveryTest extends FeedbackDeliveryFixture {

    /**
     * 评价已被改赞时，迟到的原点踩仍要入队；同一事件重投不能再推进版本。
     */
    @Test
    void createsOneIssueAndOneReceiptOnRedelivery() {
        var row = claimed("id", "lease");
        when(outbox.lockEvent("id")).thenReturn(row);
        when(feedback.event("id")).thenReturn(rating("id", "DISLIKE"));
        when(feedback.issueId(ref)).thenReturn(null, 42L);
        when(feedback.linkedIssue("id")).thenReturn(null, 42L);
        when(outbox.hasReceipt("id", "FEEDBACK_ISSUE_INTAKE")).thenReturn(false, true);

        assertThat(intake.consume(row)).isTrue();
        assertThat(intake.consume(row)).isTrue();
        verify(feedback).createIssue(8L, ref);
        verify(feedback).link("id", 42L);
        verify(outbox).receipt("id", "FEEDBACK_ISSUE_INTAKE");
        verify(feedback, never()).touchIssue(anyLong());
        verify(feedback, never()).current(anyLong(), any());
    }

    /**
     * 已有事项的新证据推进一次版本，只有回执丢失时不重复增加证据。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void repairsReceiptWithoutTouchingLinkedIssue(boolean linked) {
        var row = claimed("id", "lease");
        when(outbox.lockEvent("id")).thenReturn(row);
        when(feedback.event("id")).thenReturn(rating("id", "DISLIKE"));
        when(feedback.issueId(ref)).thenReturn(42L);
        when(feedback.linkedIssue("id")).thenReturn(linked ? 42L : null);
        assertThat(intake.consume(row)).isTrue();

        verify(feedback, times(linked ? 0 : 1)).touchIssue(42L);
        verify(feedback, times(linked ? 0 : 1)).link("id", 42L);
        verify(outbox).receipt("id", "FEEDBACK_ISSUE_INTAKE");
    }

    /**
     * 不一致事实必须显式中止，不能制造空关联或留下成功回执。
     */
    @ParameterizedTest
    @ValueSource(strings = {"建单未落盘", "原回答不符", "关联不符", "仅有回执"})
    void rejectsInconsistentIntake(String failure) {
        var row = claimed("id", "lease");
        when(outbox.lockEvent("id")).thenReturn(row);
        when(feedback.event("id")).thenReturn(rating("id", "DISLIKE"));
        switch (failure) {
            case "原回答不符" -> when(query.lockFeedbackOrigin("answer")).thenReturn(new FeedbackOrigin(9L, 8L));
            case "关联不符" -> when(feedback.linkedIssue("id")).thenReturn(27L);
            case "仅有回执" -> when(outbox.hasReceipt("id", "FEEDBACK_ISSUE_INTAKE"))
                    .thenReturn(true);
            case "建单未落盘" -> when(feedback.issueId(ref)).thenReturn(null);
            default -> throw new AssertionError(failure);
        }

        assertThatThrownBy(() -> intake.consume(row)).isInstanceOf(DataIntegrityViolationException.class);
        verify(manager).rollback(any());
        verify(feedback, never()).link(anyString(), anyLong());
        verify(outbox, never()).receipt(anyString(), anyString());
    }

    /**
     * 过期和已转交的租约不得写入事项。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void skipsExpiredOrReassignedDelivery(boolean expired) {
        var locked = claimed("id", expired ? "old" : "new");
        if (expired) {
            locked.setLeasedUntil(now);
        }
        when(outbox.lockEvent("id")).thenReturn(locked);
        when(feedback.event("id")).thenReturn(rating("id", "DISLIKE"));

        assertThat(intake.consume(claimed("id", "old"))).isFalse();
        verify(feedback, never()).createIssue(anyLong(), any());
        verify(outbox, never()).receipt(anyString(), anyString());
    }

    /**
     * 对账中遇到坏记录后，继续恢复缺失队列和缺少回执的其他事件。
     */
    @Test
    void repairsMissingOutboxAndRequeuesIncompleteDelivery() {
        when(feedback.backlog()).thenReturn(new Backlog(2, now.minusMinutes(1)));
        when(feedback.reconcileCandidates()).thenReturn(List.of("bad", "missing", "partial", "complete"));
        for (String id : List.of("missing", "partial", "complete")) {
            // 坏记录缺少持久化事实，其他记录可单独恢复。
            when(feedback.event(id)).thenReturn(rating(id, "DISLIKE"));
        }
        for (String id : List.of("partial", "complete")) {
            var delivered = claimed(id, "lease");
            delivered.setDeliveryState("DELIVERED");
            when(outbox.lockEvent(id)).thenReturn(delivered);
            when(feedback.linkedIssue(id)).thenReturn(42L);
        }
        when(outbox.hasReceipt("complete", "FEEDBACK_ISSUE_INTAKE")).thenReturn(true);

        intake.reconcile();

        verify(outbox)
                .appendAt(argThat(event -> event.getEventId().equals("missing")
                        && event.getOccurredAt().equals(now.minusMinutes(2))
                        && !event.getPayload().contains("原因")));
        verify(outbox).requeue("partial");
        verify(outbox, never()).requeue("complete");
        verify(feedback, never()).createIssue(anyLong(), any());
    }
}
