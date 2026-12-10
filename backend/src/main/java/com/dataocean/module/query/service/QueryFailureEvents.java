package com.dataocean.module.query.service;

import com.dataocean.common.Ids;
import com.dataocean.infrastructure.DataOceanProperties;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.infrastructure.persistence.OutboxMapper;
import com.dataocean.infrastructure.persistence.OutboxPO;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.Request;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 问数模块原子登记失败事件，并向反馈消费方提供锁定的最小业务证据。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QueryFailureEvents {

    /**
     * 已发布的可靠事件类型，历史事件沿用同一消费入口。
     */
    public static final String TYPE = "feedback.query.failure.recorded";

    /**
     * 反馈事项中已有的知识缺口来源。
     */
    public static final String KNOWLEDGE_GAP = "QUERY_KNOWLEDGE_GAP";

    /**
     * 反馈事项中已有的技术失败来源。
     */
    public static final String TECHNICAL_FAILURE = "QUERY_TECHNICAL_FAILURE";

    /**
     * 问数失败终态和权威事件绑定。
     */
    private final QueryRequestMapper requests;

    /**
     * 原问事件标记和可靠事件共用同一事务。
     */
    private final OutboxMapper outbox;

    /**
     * 每个被扫描的请求独立领取，单项失败不影响其他请求。
     */
    private final TransactionTemplate transactions;

    /**
     * 沿用已发布事件的序列化契约。
     */
    private final JsonCodec json;

    /**
     * 完全无生效知识时，按已核验的原授权范围固定事项指纹。
     */
    private final Fingerprints fingerprints;

    /**
     * 沿用平台已有的可靠事件派发开关。
     */
    private final DataOceanProperties properties;

    /**
     * 反馈只使用已关联事件的最小可信证据。
     *
     * @param requestId 原问轮次编号
     * @param sourceId 原问所属数据源
     * @param origin 事项来源，对应知识缺口或技术失败
     * @param gapKey 用于合并开放事项的已核验缺口指纹，可为空
     */
    public record Evidence(String requestId, long sourceId, String origin, String gapKey) {}

    /**
     * 从已提交终态分批生成可靠事件，依赖恢复后重读待派发记录。
     */
    @Scheduled(fixedDelay = 1200)
    void promote() {
        if (!properties.isOutboxEnabled()) {
            // 关闭派发时保留原问终态和待派发资格。
            return;
        }
        try {
            for (var id : requests.pendingIssueRequests()) {
                // 单个请求的异常不阻断同批其他线索。
                try {
                    transactions.executeWithoutResult(status -> enqueue(requests.lock(id)));
                } catch (DataAccessException unavailable) {
                    // 本次事务失败后，下一批仍可重新领取。
                    log.warn(
                            "问数失败线索待派发，requestId={}，errorType={}",
                            id,
                            unavailable.getClass().getSimpleName());
                }
            }
        } catch (DataAccessException unavailable) {
            // 扫描中断时保留下一次调度重读机会。
            log.warn("问数失败线索扫描暂不可用，errorType={}", unavailable.getClass().getSimpleName());
        }
    }

    /**
     * 在原问行锁内写入稳定事件编号，并原子提交可靠事件。
     */
    private void enqueue(Request request) {
        String origin = origin(request);
        if (origin == null || request.failureEventId() != null) {
            // 其他事务已经派发或当前终态不可建事项。
            return;
        }
        String event = UUID.nameUUIDFromBytes((TYPE + ":" + request.id()).getBytes(StandardCharsets.UTF_8))
                .toString();
        if (requests.markIssueEvent(request.id(), event) != 1) {
            // 权威标记与事件必须同时写入，记录矛盾直接回滚。
            throw new DataIntegrityViolationException("问数失败事件登记不一致");
        }
        var payload = json.write(Map.of("requestId", request.id(), "origin", origin));
        outbox.appendAt(new OutboxPO(
                event,
                TYPE,
                1,
                "query_request",
                request.id(),
                Math.max(1, request.runVersion()),
                request.commandId(),
                payload,
                null,
                0,
                null,
                null,
                null,
                request.updatedAt(),
                null,
                null));
    }

    /**
     * 在消费方事务中先锁原轮次，保持与 Outbox 的既定锁顺序。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Evidence lockEvidence(String eventId) {
        var requestId = requests.issueEventRequest(eventId);
        if (requestId == null) {
            // 接收载荷不能替代数据库中确切的事件绑定。
            throw new DataIntegrityViolationException("问数失败事件没有关联原问");
        }
        var request = requests.lock(requestId);
        String origin = origin(request);
        if (origin == null || !eventId.equals(request.failureEventId())) {
            // 消费方核对可靠事件租约后再判定证据是否仍可办理。
            return null;
        }
        return new Evidence(request.id(), request.sourceId(), origin, gapKey(request));
    }

    /**
     * 优先使用问数已核实的缺口，还原完全无生效知识时的既有指纹。
     */
    private String gapKey(Request request) {
        if (request.failureGapKey() != null) {
            // 指纹已包含来源、原提问人、原输出范围及实际缺口身份。
            return request.failureGapKey();
        }
        return "NO_PUBLISHED_KNOWLEDGE".equals(request.failureCode()) && request.failureRuleSignature() != null
                ? HexFormat.of()
                        .formatHex(fingerprints.command(
                                "feedback.query.noPublishedKnowledge",
                                Ids.text(request.sourceId()),
                                List.of(request.userId(), request.failureRuleSignature())))
                : null;
    }

    /**
     * 按原问的真实终态和固定失败码确定反馈来源。
     */
    private String origin(Request request) {
        if (request == null || request.failureCode() == null) {
            // 未记录失败或历史终态没有固定失败码时不产生自动事项。
            return null;
        }
        return switch (request.state()) {
            case "KNOWLEDGE_INSUFFICIENT" -> KNOWLEDGE_GAP;
            case "TECHNICAL_FAILURE" -> TECHNICAL_FAILURE;
            default -> null;
        };
    }
}
