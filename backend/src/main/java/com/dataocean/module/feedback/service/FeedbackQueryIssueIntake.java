package com.dataocean.module.feedback.service;

import com.dataocean.infrastructure.persistence.OutboxMapper;
import com.dataocean.infrastructure.persistence.OutboxPO;
import com.dataocean.module.feedback.mapper.FeedbackMapper;
import com.dataocean.module.feedback.mapper.FeedbackQueryIssueMapper;
import com.dataocean.module.iam.service.OutboxLocalConsumer;
import com.dataocean.module.query.service.QueryFailureEvents;

import java.util.Objects;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.RequiredArgsConstructor;

/**
 * 消费问数失败事件，同一事务写入反馈事项、证据关联和消费回执。
 */
@Service
@RequiredArgsConstructor
public class FeedbackQueryIssueIntake implements OutboxLocalConsumer {

    /**
     * 可靠事件使用现有消费标识去重。
     */
    private static final String CONSUMER = "FEEDBACK_QUERY_ISSUE";

    /**
     * 从问数模块取得当前消费事务锁定的失败证据。
     */
    private final QueryFailureEvents failures;

    /**
     * 维护自动事项与原问的证据关联。
     */
    private final FeedbackQueryIssueMapper issues;

    /**
     * 使用数据库时间核对事件租约。
     */
    private final FeedbackMapper feedback;

    /**
     * 核对可靠事件的实际租约和已有消费回执。
     */
    private final OutboxMapper outbox;

    /**
     * 使用现有事务包住事件消费及事项写入。
     */
    private final TransactionTemplate transactions;

    /**
     * 只消费问数模块发布的失败事件。
     */
    @Override
    public String eventType() {
        return QueryFailureEvents.TYPE;
    }

    /**
     * 在确切租约下创建事项及证据，重放复用原关联。
     */
    @Override
    public boolean consume(OutboxPO delivery) {
        return Boolean.TRUE.equals(transactions.execute(status -> {
            // 先锁原问，再核对可靠事件，保持派发和消费的统一锁顺序。
            var evidence = failures.lockEvidence(delivery.getEventId());
            var lease = outbox.lockEvent(delivery.getEventId());
            if (lease == null
                    || !"CLAIMED".equals(lease.getDeliveryState())
                    || !Objects.equals(lease.getLeaseToken(), delivery.getLeaseToken())
                    || !lease.getLeasedUntil().isAfter(feedback.now())) {
                // 租约过期或换手后由实际持有者办理。
                return false;
            }
            if (evidence == null) {
                // 只有确切关联到原问终态的事件可以建事项。
                throw inconsistent();
            }
            Long linked = issues.linkedIssue(evidence.requestId());
            boolean received = outbox.hasReceipt(delivery.getEventId(), CONSUMER);
            if (linked == null) {
                // 已持久化的回执须与既有事项关联一致。
                if (received) {
                    throw inconsistent();
                }
                String gap = evidence.gapKey();
                String origin = evidence.origin();
                issues.intake(
                        evidence.sourceId(),
                        origin,
                        evidence.requestId(),
                        QueryFailureEvents.KNOWLEDGE_GAP.equals(origin) ? "KNOWLEDGE" : "TECHNICAL",
                        gap);
                Long item = gap == null
                        ? issues.atRequest(origin, evidence.requestId())
                        : issues.openGap(evidence.sourceId(), gap);
                if (item == null) {
                    // 缺少权威事项时回退本次消费。
                    throw inconsistent();
                }
                issues.link(evidence.requestId(), item);
            }
            if (!received) {
                // 同一事务留下消费回执，重试复用关联。
                outbox.receipt(delivery.getEventId(), CONSUMER);
            }
            return true;
        }));
    }

    /**
     * 只描述持久状态的矛盾，错误正文不进入日志或事项。
     */
    private DataIntegrityViolationException inconsistent() {
        return new DataIntegrityViolationException("问数失败事件与事项关联不一致");
    }
}
