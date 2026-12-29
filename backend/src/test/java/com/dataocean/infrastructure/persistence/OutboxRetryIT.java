package com.dataocean.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;

import java.util.UUID;

import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * 用隔离 MySQL 事务验证持久事件重投与迟到确认互斥，结束后回滚整组记录。
 */
class OutboxRetryIT {

    /**
     * 过期工作者不能把其他人领走或已确认的事件退回队列。
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "DO_RECOVERY_TEST_MYSQL_URL", matches = ".+")
    void onlyCurrentLeaseMayRetryAndNeverUndoAcknowledgement() {
        var url = System.getenv("DO_RECOVERY_TEST_MYSQL_URL");
        assertThat(url).matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/do_recovery_[0-9]+(?:\\?.*)?");
        var dataSource = new UnpooledDataSource(
                "com.mysql.cj.jdbc.Driver",
                url,
                System.getenv("DO_RECOVERY_TEST_MYSQL_USER"),
                System.getenv("DO_RECOVERY_TEST_MYSQL_PASSWORD"));
        var config = new MapperTestConfiguration(
                new Environment("outbox-recovery", new JdbcTransactionFactory(), dataSource));
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(OutboxMapper.class);
        try (var session = new MybatisSqlSessionFactoryBuilder().build(config).openSession(false)) {
            try {
                var events = session.getMapper(OutboxMapper.class);
                var row = new OutboxPO();
                var id = UUID.randomUUID().toString();
                var first = UUID.randomUUID().toString();
                var next = UUID.randomUUID().toString();
                row.setEventId(id);
                row.setEventType("iam.authorization.changed");
                row.setAggregateType("department");
                row.setAggregateId("12");
                row.setAggregateVersion(1);
                row.setPayload("{}");
                assertThat(events.append(row)).isOne();
                assertThat(events.claim(id, first)).isOne();
                assertThat(events.retry(id, next)).isZero();
                assertThat(events.lockEvent(id).getLeaseToken()).isEqualTo(first);
                assertThat(events.retry(id, first)).isOne();
                var deferred = events.lockEvent(id);
                assertThat(deferred.getDeliveryState()).isEqualTo("PENDING");
                assertThat(deferred.getLeaseToken()).isNull();
                assertThat(deferred.getLeasedUntil()).isNull();
                assertThat(deferred.getAvailableAt()).isAfter(deferred.getOccurredAt());
                assertThat(deferred.getAttempts()).isOne();
                assertThat(events.delivered(id, first)).isZero();

                // 模拟下一次领取成功，旧租约迟到的故障和成功都不得覆盖当前结论。
                assertThat(events.claim(id, next)).isOne();
                assertThat(events.retry(id, first)).isZero();
                assertThat(events.delivered(id, next)).isOne();
                assertThat(events.retry(id, next)).isZero();
                assertThat(events.lockEvent(id).getDeliveryState()).isEqualTo("DELIVERED");
            } finally {
                // 不向后台任务发布独立验收事件。
                session.rollback(true);
            }
        }
    }
}
