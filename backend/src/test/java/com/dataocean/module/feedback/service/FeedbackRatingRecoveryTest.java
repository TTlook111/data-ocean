package com.dataocean.module.feedback.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.FieldValidationException;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.SecretKeyProvider;
import com.dataocean.infrastructure.persistence.CommandMapper;
import com.dataocean.infrastructure.persistence.CommandPO;
import com.dataocean.infrastructure.persistence.OutboxPO;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.feedback.entity.FeedbackProtocol.RatingCommand;
import com.dataocean.module.feedback.mapper.FeedbackLifecycleMapper;
import com.dataocean.module.feedback.mapper.FeedbackMapper.Current;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.query.service.QueryProtocol.RatingAnswer;

import java.time.Duration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/**
 * 验证评价回包丢失、内容冲突、证据保护以及保留期限清理。
 */
class FeedbackRatingRecoveryTest extends FeedbackDeliveryFixture {
    /**
     * 命令回执。
     */
    private final CommandMapper commands = mock(CommandMapper.class);

    /**
     * 评价审计。
     */
    private final AuditService audit = mock(AuditService.class);

    /**
     * 命令内容摘要。
     */
    private final Fingerprints fingerprints = mock(Fingerprints.class);

    /**
     * 校验重放内容。
     */
    private final SecretKeyProvider keys = mock(SecretKeyProvider.class);

    /**
     * 补充资料保留。
     */
    private final FeedbackLifecycleMapper lifecycle = mock(FeedbackLifecycleMapper.class);

    /**
     * 评价写入及回执恢复。
     */
    private final FeedbackService service = new FeedbackService(
            query,
            feedback,
            commands,
            mock(AuthorizationGuard.class),
            intake,
            mock(FeedbackNoticeService.class),
            audit,
            fingerprints,
            keys,
            json,
            settings,
            lifecycle);

    /**
     * 原命令的操作名。
     */
    private final String operation = "feedback.rating.submit";
    /**
     * 评价资格和回答修订由问数侧复核。
     */
    @BeforeEach
    void answer() {
        when(query.ratingAnswer(eq("answer"), eq(2), anyBoolean()))
                .thenReturn(new RatingAnswer(ref, 7L, 8L, "execution", null, null, null));
        when(fingerprints.command(eq(operation), eq("answer:2"), any())).thenReturn(new byte[] {1});
    }

    /**
     * 提交后丢弃回包，通过原键找回相同事件，禁止把原因正文带入通道。
     */
    @Test
    void recoversReceiptWithoutDuplicatingRating() {
        var input = new RatingCommand("DISLIKE", "  原因内容　", null);
        var result = service.submit("answer", 2, command, input);
        var row = new CommandPO();
        row.setState("COMMITTED");
        row.setPayloadHmac(new byte[] {1});
        row.setResultRef(json.write(result));
        when(commands.find("7", operation, command)).thenReturn(row);
        when(keys.matches(any(byte[].class), any(byte[].class))).thenReturn(true);

        // 已接收的评价在配置暂停时仍可恢复，不会产生新事件。
        settings.setFeedbackReasonRetention(null);
        assertThat(service.submit("answer", 2, command, input)).isEqualTo(result);
        assertThat(service.receipt("answer", 2, command)).isEqualTo(result);
        verify(feedback)
                .append(argThat(event ->
                        event.id().equals(result.eventId()) && event.reason().equals("原因内容")));
        verify(audit).record(any());
        var captor = ArgumentCaptor.forClass(OutboxPO.class);
        verify(outbox).appendAt(captor.capture());
        assertThat(captor.getValue().getPayload()).isEqualTo("{\"action\":\"DISLIKE\"}");
        assertThat(captor.getValue().getEventId()).isEqualTo(result.eventId());

        when(keys.matches(any(byte[].class), any(byte[].class))).thenReturn(false);
        assertThatThrownBy(() -> service.submit("answer", 2, command, new RatingCommand("LIKE", null, null)))
                .hasMessageContaining("内容不同");
    }

    /**
     * 已改赞或撤销不抹去历史点踩，实际入队后才暴露事项编号。
     */
    @Test
    void keepsQueueProgressIndependentFromCurrentRating() {
        when(feedback.current(7L, ref)).thenReturn(new Current("first", "DISLIKE", "说明", 2, now));
        var receipt = service.submit("answer", 2, command, new RatingCommand("REVOKE", null, 2));
        verify(feedback)
                .updateCurrent(
                        argThat(event ->
                                event.sequence() == 3 && event.previousEventId().equals("first")),
                        eq("NONE"));
        when(feedback.current(7L, ref)).thenReturn(new Current(receipt.eventId(), "NONE", null, 3, now));
        when(feedback.received(7L, ref)).thenReturn(true);
        var received = service.rating("answer", 2);
        assertThat(received.queueState()).isEqualTo("RECEIVED");
        assertThat(received.issueId()).isNull();

        when(feedback.issueId(ref)).thenReturn(27L);
        var queued = service.rating("answer", 2);
        assertThat(queued.rating()).isEqualTo("NONE");
        assertThat(queued.queueState()).isEqualTo("QUEUED");
        assertThat(queued.issueId()).isEqualTo("27");
    }

    /**
     * 空白、越长和不应出现的原因都不能触发审计或投递。
     */
    @ParameterizedTest
    @ValueSource(strings = {"blank", "long", "like"})
    void rejectsUnusableReason(String fault) {
        var input =
                switch (fault) {
                    case "blank" -> new RatingCommand("DISLIKE", "　\uFEFF ", null);
                    case "long" -> new RatingCommand("DISLIKE", "字".repeat(501), null);
                    default -> new RatingCommand("LIKE", "多余", null);
                };
        assertThatThrownBy(() -> service.submit("answer", 2, command, input))
                .isInstanceOf(FieldValidationException.class);
        verifyNoInteractions(audit, commands, outbox);
    }

    /**
     * 重复内容、陈旧版本、无有效保留期限都不可接受为新评价。
     */
    @Test
    void rejectsNoChangeAndDisabledRetention() {
        when(feedback.current(7L, ref)).thenReturn(new Current("event", "LIKE", null, 1, now));
        assertThatThrownBy(() -> service.submit("answer", 2, command, new RatingCommand("LIKE", null, 1)))
                .hasMessageContaining("没有变化");
        assertThatThrownBy(() -> service.submit("answer", 2, command, new RatingCommand("REVOKE", null, 2)))
                .isInstanceOf(BizIllegalException.class);
        settings.setFeedbackReasonRetention(Duration.ZERO);
        assertThatThrownBy(() -> service.submit("answer", 2, command, new RatingCommand("REVOKE", null, 1)))
                .hasMessageContaining("保留期限");
        service.purgeReasons();
        verifyNoInteractions(outbox, audit, lifecycle);
        verify(feedback, never()).purgeReasons(any());

        settings.setFeedbackReasonRetention(Duration.ofDays(3));
        service.purgeReasons();
        verify(feedback).purgeReasons(now.minusDays(3));
        verify(lifecycle).purgeSupplements(now.minusDays(3));
    }
}
