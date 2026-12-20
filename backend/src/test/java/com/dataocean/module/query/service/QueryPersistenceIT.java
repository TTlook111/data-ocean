package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.infrastructure.persistence.MapperTestConfiguration;
import com.dataocean.infrastructure.persistence.MybatisConfig;
import com.dataocean.module.feedback.mapper.FeedbackQueryIssueMapper;
import com.dataocean.module.query.entity.po.QueryConversationPO;
import com.dataocean.module.query.mapper.QueryAiStepMapper;
import com.dataocean.module.query.mapper.QueryConversationMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.EquivalentExecution;
import com.dataocean.module.query.mapper.QueryRequestMapper.Input;
import com.dataocean.module.query.mapper.QueryRequestMapper.Permit;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * 用实际 MySQL 验证问数状态转换，所有记录留在测试事务内。
 */
@EnabledIfEnvironmentVariable(named = "DO_QUERY_TEST_MYSQL_URL", matches = ".+")
class QueryPersistenceIT {

    /**
     * 验证通用 Mapper 保留数据库默认时间、会话范围和 Unicode 标题上限。
     */
    @Test
    void storesAndReadsConversationUsingThePlatformTableMapping() {
        withSession(session -> {
            var conversations = session.getMapper(QueryConversationMapper.class);
            var id = UUID.randomUUID().toString();
            var next = UUID.randomUUID().toString();
            String prefix = "🚢".repeat(QueryConversationMapper.TITLE_LIMIT);
            conversations.create(id, 23, 41, prefix + "末尾", id);

            var stored = conversations.selectById(id);
            assertThat(stored.getTitle()).isEqualTo(prefix);
            assertThat(stored.getCreatedAt()).isNotNull();
            assertThat(stored.getUpdatedAt()).isNotNull();
            assertThat(conversations.history(23, 41))
                    .extracting(row -> row.getId())
                    .contains(id);
            assertThat(conversations.history(24, 41))
                    .extracting(row -> row.getId())
                    .doesNotContain(id);

            // 仅更新该对话的最新轮次位置。
            conversations.use(id, next);
            assertThat(conversations.lock(id).getLatestRequestId()).isEqualTo(next);
        });
    }

    /**
     * 最近列表仍取四十条，检索在同源本人范围内先匹配后分页。
     */
    @Test
    void searchesBeyondRecentConversationsWithoutCrossingUserOrSource() {
        withSession(session -> {
            // 时间显式分开，避免同毫秒插入时由随机编号决定第 40 与第 41 条。
            var mapper = session.getMapper(QueryConversationMapper.class);
            var time = LocalDateTime.of(2026, 11, 1, 0, 0);
            for (int i = 1; i <= 41; i++) {
                // 同一关键词对应四十一条，末项同时包含两个字面通配符。
                var id = UUID.randomUUID().toString();
                var title = i == 41 ? "盘点%_旧仓" : "盘点第" + i + "条";
                mapper.insert(new QueryConversationPO(id, 92001L, 92002L, title, id, time, time.minusMinutes(i)));
            }
            var other = UUID.randomUUID().toString();
            mapper.create(other, 92003, 92002, "盘点%_旧仓", other);
            var another = UUID.randomUUID().toString();
            mapper.create(another, 92001, 92004, "盘点%_旧仓", another);
            assertThat(mapper.history(92001, 92002))
                    .hasSize(40)
                    .extracting(QueryConversationPO::getTitle)
                    .contains("盘点第40条")
                    .doesNotContain("盘点%_旧仓");
            var page = mapper.search(new Page<>(2, 40), 92001, 92002, "盘点");
            assertThat(page.getTotal()).isEqualTo(41);
            assertThat(page.getRecords())
                    .extracting(QueryConversationPO::getTitle)
                    .containsExactly("盘点%_旧仓");
            assertThat(mapper.search(new Page<>(), 92001, 92002, "%_").getTotal())
                    .isOne();
            assertThat(mapper.search(new Page<>(), 92001, 92002, "无匹配").getTotal())
                    .isZero();
        });
    }

    /**
     * 有效捕获可以交付，已清理或过期的结果不能变成已交付。
     */
    @Test
    void deliversOnlyCurrentCapturedResult() {
        withSession(session -> {
            var requests = session.getMapper(QueryRequestMapper.class);
            var missing = seed(session, "FINALIZING", "SUCCEEDED", null, -5, 4, 60, null);
            var expired = seed(session, "FINALIZING", "SUCCEEDED", "{}", -90000, 4, 60, null);
            var current = seed(session, "FINALIZING", "SUCCEEDED", "{}", -5, 4, 60, null);

            assertThat(requests.deliver(missing, 4)).isZero();
            assertThat(requests.deliver(expired, 4)).isZero();
            assertThat(requests.deliver(current, 4)).isOne();
            assertThat(requests.get(current).state()).isEqualTo("RESULT_DELIVERED");
        });
    }

    /**
     * 接管后拒绝旧心跳和新派发，只接受原执行编号的首份完整结果。
     */
    @Test
    void rejectsOldPermitsAndCapturesOnlyTheOriginalExecution() {
        withSession(session -> {
            var requests = session.getMapper(QueryRequestMapper.class);
            var id = seed(session, "CHECKING", "NOT_SUBMITTED", null, 0, 1, -1, null);
            var execution = UUID.randomUUID().toString();
            var fingerprint = new byte[32];

            assertThat(requests.claim(id, 1)).isOne();
            assertThat(requests.renew(id, 1)).isZero();
            assertThat(requests.permit(new Permit(id, 1, execution, 1, "rules", "{}", fingerprint, null, "{}")))
                    .isZero();
            assertThat(requests.permit(new Permit(id, 2, execution, 1, "rules", "{}", fingerprint, null, "{}")))
                    .isOne();
            assertThat(requests.capture(id, UUID.randomUUID().toString(), "{}")).isZero();
            assertThat(requests.capture(id, execution, "{}")).isOne();
            assertThat(requests.capture(id, execution, "{\"different\":true}")).isZero();
            assertThat(requests.get(id).executionId()).isEqualTo(execution);
            assertThat(requests.get(id).sourceSession()).isEqualTo("{}");
        });
    }

    /**
     * 实际台账同时核对租约、代次、步骤和取消状态，保护新工作者的首次调用。
     */
    @Test
    void readsOnlyRegisteredStepsForCurrentLease() {
        withSession(session -> {
            var requests = session.getMapper(QueryRequestMapper.class);
            var steps = session.getMapper(QueryAiStepMapper.class);
            var id = seed(session, "RETRIEVING", "NOT_SUBMITTED", null, 0, 1, -1, null);

            // 旧代次租约已过期，无法登记或回读。
            assertThat(steps.issue(id, 1, "retrieve")).isZero();
            assertThat(steps.canLookup(id, 1, "retrieve")).isFalse();

            // 新代次领取后，在真实登记之前也无法回读，登记后才取得资格。
            assertThat(requests.claim(id, 1)).isOne();
            assertThat(steps.canLookup(id, 2, "retrieve")).isFalse();
            assertThat(steps.issue(id, 2, "retrieve")).isOne();
            assertThat(steps.canLookup(id, 2, "retrieve")).isTrue();
            assertThat(steps.canLookup(id, 1, "retrieve")).isFalse();

            // 取消后既不能回读，也不能登记后续节点。
            assertThat(requests.cancel(id)).isOne();
            assertThat(steps.canLookup(id, 2, "retrieve")).isFalse();
            assertThat(steps.issue(id, 2, "plan")).isZero();
        });
    }

    /**
     * 未知执行按当前用户、来源和指纹保留，不能借不同问题原文绕过核对。
     */
    @Test
    void findsEquivalentUnresolvedExecutionOnlyInSameScope() {
        withSession(session -> {
            var requests = session.getMapper(QueryRequestMapper.class);
            var fingerprint = UUID.randomUUID().toString().replace("-", "").getBytes(StandardCharsets.US_ASCII);
            var staleFingerprint = fingerprint.clone();
            staleFingerprint[0] = 'z';
            var running = seed(session, "EXECUTING", "RUNNING", null, -5, 1, 60, fingerprint);
            var other = UUID.randomUUID().toString();
            int seconds = QueryJdbc.MAX_QUERY_SECONDS;

            assertThat(requests.unresolvedEquivalentExecution(-77301, 1, fingerprint, other, seconds))
                    .isEqualTo(new EquivalentExecution(running, true));

            // 一旦有结果未知或已超时的同指纹执行，应优先维持保护。
            var known = seed(session, "TECHNICAL_FAILURE", "UNKNOWN", null, -5, 1, -1, fingerprint);
            // 夹具直写 JDBC，清理会话中的上一次 Mapper 读结果。
            session.clearCache();
            assertThat(requests.unresolvedEquivalentExecution(-77301, 1, fingerprint, other, seconds))
                    .isEqualTo(new EquivalentExecution(known, false));
            assertThat(requests.unresolvedEquivalentExecution(-77301, 1, fingerprint, known, seconds))
                    .isEqualTo(new EquivalentExecution(running, true));
            assertThat(requests.unresolvedEquivalentExecution(-77301, 2, fingerprint, other, seconds))
                    .isNull();
            assertThat(requests.unresolvedEquivalentExecution(-77302, 1, fingerprint, other, seconds))
                    .isNull();
            assertThat(requests.unresolvedEquivalentExecution(-77301, 1, staleFingerprint, other, seconds))
                    .isNull();

            var stale = seed(session, "EXECUTING", "RUNNING", null, -60, 1, -1, staleFingerprint);
            session.clearCache();
            assertThat(requests.unresolvedEquivalentExecution(-77301, 1, staleFingerprint, other, seconds))
                    .isEqualTo(new EquivalentExecution(stale, false));
        });
    }

    /**
     * Python 可在召回前就要求澄清。只有当前租约的检索或生成阶段可以暂停。
     */
    @Test
    void acceptsWaitOnlyBeforeReviewOnTheActiveLease() {
        withSession(session -> {
            var requests = session.getMapper(QueryRequestMapper.class);
            var source = seedSource(session);
            for (var stage : java.util.List.of("RETRIEVING", "GENERATING", "CHECKING")) {
                var id = UUID.randomUUID().toString();
                requests.insert(new Input(id, -77301, 1, source, id, null, "范围", id, false, null, null, null));
                assertThat(requests.claim(id, 0)).isOne();
                assertThat(requests.stage(id, 1, stage)).isOne();
                assertThat(requests.waitForAnswer(id, 2, "旧代次")).isZero();
                boolean allowed = !"CHECKING".equals(stage);
                assertThat(requests.waitForAnswer(id, 1, "请提供名单")).isEqualTo(allowed ? 1 : 0);
                assertThat(requests.waitForAnswer(id, 1, "重复回执")).isZero();
                var actual = requests.get(id);
                assertThat(actual.state()).isEqualTo(allowed ? "WAITING" : stage);
                assertThat(actual.executionState()).isEqualTo("NOT_SUBMITTED");
                if (allowed) {
                    assertThat(actual.clarification()).isEqualTo("请提供名单");
                }
            }
        });
    }

    /**
     * 实际台账交付知识答复后不能重写或创建业务执行事实。
     */
    @Test
    void deliversKnowledgeOnceWithoutExecution() {
        withSession(session -> {
            var requests = session.getMapper(QueryRequestMapper.class);
            var id = UUID.randomUUID().toString();
            requests.insert(new Input(id, -77301, 1, seedSource(session), id, null, "口径", id, false, null, null, null));
            assertThat(requests.claim(id, 0)).isOne();
            assertThat(requests.stage(id, 1, "CHECKING")).isOne();
            assertThat(requests.deliverKnowledge(id, 2, 6, "rules", "{}")).isZero();
            assertThat(requests.deliverKnowledge(id, 1, 6, "rules", "{}")).isOne();
            assertThat(requests.deliverKnowledge(id, 1, 6, "rules", "{}")).isZero();
            var row = requests.get(id);
            assertThat(row.state()).isEqualTo("KNOWLEDGE_DELIVERED");
            assertThat(row.executionState()).isEqualTo("NOT_SUBMITTED");
            assertThat(row.executedAt()).isNull();
            assertThat(row.executionId()).isNull();
            assertThat(row.result()).isNull();
        });
    }

    /**
     * 实际平台库对不同原问复用开放事项，并按核实的缺口或独立原问保留证据。
     */
    @Test
    void reusesConfirmedOpenGapAcrossQuestions() {
        withSession(session -> {
            // 新建事务内的合成来源，真实反馈外键也参与验证。
            long source = seedSource(session);
            String sameGap = "1".repeat(64);
            long first = intakeGap(session, source, "查订单金额", sameGap);
            long repeated = intakeGap(session, source, "订单总额是多少", sameGap);
            long other = intakeGap(session, source, "查退货数量", "2".repeat(64));
            long unknown = intakeGap(session, source, "查无法确认的口径", null);
            long anotherUnknown = intakeGap(session, source, "查另一个无法确认的口径", null);

            assertThat(repeated).isEqualTo(first);
            assertThat(List.of(first, other, unknown, anotherUnknown)).doesNotHaveDuplicates();
            assertThat(session.getMapper(FeedbackQueryIssueMapper.class).incidents(first))
                    .hasSize(2);
        });
    }

    /**
     * 通过实际结算和入队 SQL 读回指纹、事项编号和原问关联。
     */
    private long intakeGap(SqlSession session, long source, String question, String gap) {
        var requests = session.getMapper(QueryRequestMapper.class);
        var issues = session.getMapper(FeedbackQueryIssueMapper.class);
        var id = UUID.randomUUID().toString();
        requests.insert(new Input(id, -77301, 1, source, id, null, question, id, false, null, null, null));
        assertThat(requests.claim(id, 0)).isOne();
        assertThat(requests.stop(
                        id, 1, "KNOWLEDGE_INSUFFICIENT", "NOT_SUBMITTED", "INSUFFICIENT_KNOWLEDGE", "rules", gap))
                .isOne();

        var settled = requests.get(id);
        assertThat(settled.failureGapKey()).isEqualTo(gap);
        String origin = "QUERY_KNOWLEDGE_GAP";
        issues.intake(source, origin, id, "KNOWLEDGE", settled.failureGapKey());
        long issue = gap == null ? issues.atRequest(origin, id) : issues.openGap(source, gap);
        issues.link(id, issue);
        assertThat(issues.linkedIssue(id)).isEqualTo(issue);
        return issue;
    }

    /**
     * 创建仅在本测试事务中可见的来源，不依赖已有验收数据。
     */
    private long seedSource(SqlSession session) {
        var sql =
                """
                INSERT INTO ds_source(name,name_key,lifecycle,created_by,created_at,updated_at)
                VALUES(?,?,'DRAFT',1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """;
        try (var insert = session.getConnection().prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            // 使用独立名称避免和真实或并行验收记录重复。
            var name = "feedback-gap-" + UUID.randomUUID();
            insert.setString(1, name);
            insert.setString(2, name);
            insert.executeUpdate();
            try (var keys = insert.getGeneratedKeys()) {
                // 证据和事项都使用实际写入的来源编号。
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        } catch (SQLException failure) {
            // 保留底层诊断交给集成测试报告。
            throw new IllegalStateException("无法建立隔离来源", failure);
        }
    }

    /**
     * 将状态转换样例限制在已命名的独立验收平台库。
     */
    private void withSession(Consumer<SqlSession> test) {
        var url = System.getenv("DO_QUERY_TEST_MYSQL_URL");
        assertThat(url)
                .matches(
                        "jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/(?:dataocean_inventory_e2e|do_mp_review)_[0-9]+(?:\\?.*)?");
        var source = new UnpooledDataSource(
                "com.mysql.cj.jdbc.Driver",
                url,
                System.getenv("DO_QUERY_TEST_MYSQL_USER"),
                System.getenv("DO_QUERY_TEST_MYSQL_PASSWORD"));
        var config = new MapperTestConfiguration(new Environment("query-review", new JdbcTransactionFactory(), source));
        config.setMapUnderscoreToCamelCase(true);
        config.setArgNameBasedConstructorAutoMapping(true);
        // 对话搜索按与正式服务相同的插件统计与分页。
        config.addInterceptor(new MybatisConfig().mybatisPlusInterceptor());
        config.addMapper(QueryRequestMapper.class);
        config.addMapper(QueryAiStepMapper.class);
        config.addMapper(FeedbackQueryIssueMapper.class);
        try (var session = new MybatisSqlSessionFactoryBuilder().build(config).openSession(false)) {
            // 真实表只接受未提交的测试记录，其他工作进程不可见。
            try {
                test.accept(session);
            } finally {
                // 此处包含直接 JDBC 写入，断言失败时也强制回滚。
                session.rollback(true);
            }
        }
    }

    /**
     * 精确布置目标状态与数据库时钟下的结果年龄及租约。
     */
    private String seed(
            SqlSession session,
            String state,
            String execution,
            String result,
            int ageSeconds,
            int run,
            int leaseSeconds,
            byte[] fingerprint) {
        var id = UUID.randomUUID().toString();
        var sql =
                """
                INSERT INTO qry_request(id,user_id,authentication_version,source_id,command_id,question,state,
                    execution_state,result,processing_started_at,executed_at,conversation_id,run_version,lease_until,
                    execution_fingerprint)
                VALUES(?,-77301,1,1,?,'数据库边界测试',?,?,?,UTC_TIMESTAMP(3),
                    TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3)),?,?,
                    TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3)),?)
                """;
        try (var insert = session.getConnection().prepareStatement(sql)) {
            insert.setString(1, id);
            insert.setString(2, id);
            insert.setString(3, state);
            insert.setString(4, execution);
            insert.setString(5, result);
            insert.setInt(6, ageSeconds);
            insert.setString(7, id);
            insert.setInt(8, run);
            insert.setInt(9, leaseSeconds);
            if (fingerprint == null) {
                insert.setNull(10, Types.BINARY);
            } else {
                insert.setBytes(10, fingerprint);
            }
            insert.executeUpdate();
            return id;
        } catch (java.sql.SQLException failure) {
            throw new IllegalStateException("无法建立隔离测试记录", failure);
        }
    }
}
