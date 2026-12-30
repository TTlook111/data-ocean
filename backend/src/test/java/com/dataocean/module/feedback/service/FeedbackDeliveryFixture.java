package com.dataocean.module.feedback.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.infrastructure.DataOceanProperties;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.infrastructure.persistence.OutboxMapper;
import com.dataocean.infrastructure.persistence.OutboxPO;
import com.dataocean.module.feedback.mapper.FeedbackMapper;
import com.dataocean.module.feedback.mapper.FeedbackMapper.Event;
import com.dataocean.module.query.entity.vo.QueryAnswerRefVO;
import com.dataocean.module.query.service.QueryProtocol.FeedbackOrigin;
import com.dataocean.module.query.service.QueryService;

import java.time.Duration;
import java.time.LocalDateTime;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

/**
 * 使用同一回答修订和持久化时间还原评价与入队现场。
 */
abstract class FeedbackDeliveryFixture {
    /**
     * 原回答及归属核验。
     */
    final QueryService query = mock(QueryService.class);

    /**
     * 评价事件和事项证据。
     */
    final FeedbackMapper feedback = mock(FeedbackMapper.class);

    /**
     * 持久化队列和消费回执。
     */
    final OutboxMapper outbox = mock(OutboxMapper.class);

    /**
     * 入队事务边界。
     */
    final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);

    /**
     * 按真实模板执行捕获回滚。
     */
    final TransactionTemplate tx = new TransactionTemplate(manager);

    /**
     * 评价保留及派发配置。
     */
    final DataOceanProperties settings = new DataOceanProperties();

    /**
     * 真实序列化协议。
     */
    final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 评价到后台事项的投递入口。
     */
    final FeedbackIntake intake = new FeedbackIntake(feedback, query, outbox, tx, json, settings);

    /**
     * 固定的接收时间。
     */
    final LocalDateTime now = LocalDateTime.of(2026, 1, 2, 3, 4);

    /**
     * 必须按回答和修订定位。
     */
    final QueryAnswerRefVO ref = new QueryAnswerRefVO("answer", 2);

    /**
     * 原请求编号。
     */
    final String command = "e40d337e-02f1-4cd6-a6aa-21f7e3b35512";
    /**
     * 持久化时间、回答身份及消费资格不依赖真实业务库。
     */
    @BeforeEach
    void prepare() {
        when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(feedback.now()).thenReturn(now);
        // 查询无记录返回空值，不能把数值类型的模拟默认值零当作事项编号。
        when(feedback.linkedIssue(org.mockito.ArgumentMatchers.anyString())).thenReturn(null);
        when(feedback.issueId(ref)).thenReturn(null);
        when(query.lockFeedbackOrigin("answer")).thenReturn(new FeedbackOrigin(7L, 8L));
        settings.setFeedbackReasonRetention(Duration.ofDays(3));
    }

    /**
     * 只向队列提供最小载荷，实际动作以持久化事件为准。
     */
    Event rating(String id, String action) {
        return new Event(id, 7L, "answer", 2, 3, "earlier", action, "原因", command, now.minusMinutes(2));
    }

    /**
     * 独立构造投递记录和数据库租约，模拟旧工作者继续提交。
     */
    OutboxPO claimed(String id, String token) {
        var row = new OutboxPO();
        row.setEventId(id);
        row.setDeliveryState("CLAIMED");
        row.setLeaseToken(token);
        row.setLeasedUntil(now.plusSeconds(10));
        return row;
    }
}
