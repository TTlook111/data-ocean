package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.infrastructure.persistence.MapperTestConfiguration;
import com.dataocean.module.datasource.entity.dto.RuntimePolicyDTO;
import com.dataocean.module.datasource.entity.dto.SourceConfigurationDTO;
import com.dataocean.module.datasource.mapper.DatasourceMapper;
import com.dataocean.module.datasource.mapper.DatasourceMapper.CredentialRow;
import com.dataocean.module.datasource.mapper.DatasourceMapper.RevisionRow;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.service.impl.QuerySourceConnectionsServiceImpl;
import com.dataocean.module.datasource.source.SourceConnection.Type;
import com.dataocean.module.datasource.source.SourceConnectionProperties;
import com.dataocean.module.datasource.source.SourceJdbc;
import com.dataocean.module.datasource.source.SourceMetadata.Session;
import com.dataocean.module.datasource.source.SourceSecretCodec;
import com.dataocean.module.governance.service.DefinitionReview;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.IdentityDirectory;
import com.dataocean.module.query.entity.vo.QueryColumnVO;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.Permit;
import com.dataocean.module.query.service.QueryProtocol.Reasoning;
import com.dataocean.module.query.service.QuerySql.Compiled;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.apache.ibatis.mapping.Environment;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

/**
 * 以两个 JVM、真实平台台账和独立的只读源连接验证问数接管。
 */
@EnabledIfEnvironmentVariable(named = "DO_QUERY_RECOVERY_LIVE", matches = "true")
class QueryRecoveryIT {

    /**
     * 唯一一次源端执行所用的测试配置修订。
     */
    private static final long CONFIGURATION = 4L;

    /**
     * 连接、调用与台账只含本次合成验收使用的依赖。
     */
    private static final JsonCodec JSON = new JsonCodec(JsonMapper.builder().build());

    /**
     * 只迁移新建的回环隔离库。
     */
    @BeforeAll
    static void migrateFixture() {
        var platform = platform();
        Flyway.configure().dataSource(platform).load().migrate();
    }

    /**
     * 先接管 PostgreSQL 原查询并确认仍在运行，再由用户请求停止。
     */
    @Test
    void cancelsPostgresAfterTakeover() throws Exception {
        takesOverWithoutSendingAnotherBusinessStatement(Type.POSTGRESQL, "CANCEL_AFTER_TAKEOVER");
    }

    /**
     * 原进程唯一派发，接管进程观察原会话并按成功捕获、停止或已结束无结果结算。
     */
    @ParameterizedTest
    @ValueSource(strings = {"CAPTURE", "RETRY", "CANCEL", "MISSING", "KILL", "EXIT_AFTER_READ"})
    void takesOverMysqlWithoutRedispatch(String mode) throws Exception {
        takesOverWithoutSendingAnotherBusinessStatement(Type.MYSQL, mode);
    }

    /**
     * PostgreSQL 套件可按独立源端环境执行，沿用同一套接管断言。
     */
    @ParameterizedTest
    @ValueSource(strings = {"CAPTURE", "CANCEL", "MISSING"})
    void takesOverPostgresWithoutRedispatch(String mode) throws Exception {
        takesOverWithoutSendingAnotherBusinessStatement(Type.POSTGRESQL, mode);
    }

    /**
     * MySQL 和 PostgreSQL 分别作为真实只读源验证原执行编号。
     */
    private void takesOverWithoutSendingAnotherBusinessStatement(Type type, String mode) throws Exception {
        String request = UUID.randomUUID().toString();
        String execution = UUID.randomUUID().toString();
        var platform = platform();
        var sql = new JdbcTemplate(platform);
        seed(sql, request);
        var requests = requests(platform);
        var jdbc = spy(sourceJdbc(type));
        var models = mock(QueryModels.class);
        var worker = worker(platform, requests, jdbc, models);

        try {
            // 第一个进程实际派发，当前 JVM 扮演独立接管者。
            var process = launchOriginal(type, mode, request, execution);
            try {
                await(() -> "EXECUTING".equals(requests.get(request).state()));
                var dispatched = requests.byExecution(request, execution);
                var original = JSON.read(dispatched.sourceSession(), Session.class);
                assertThat(jdbc.isStopped(1, CONFIGURATION, original)).isFalse();
                assertThat(jdbc.isInFlight(execution)).isFalse();
                if ("CANCEL".equals(mode)) {
                    // 用户先登记停止，原查询仍在执行时不能当作已停止。
                    assertThat(requests.cancel(request)).isOne();
                }
                expireLease(sql, request);
                worker.work();
                var pending = requests.byExecution(request, execution);
                assertThat(pending.runVersion()).isEqualTo(2);
                assertThat(pending.state()).isEqualTo("EXECUTING");
                assertThat(pending.executionState()).isEqualTo("UNKNOWN");
                assertThat(pending.cancelRequested()).isEqualTo("CANCEL".equals(mode));
                var blocked = requests.unresolvedEquivalentExecution(
                        -77301, 1, new byte[32], "another", QueryJdbc.MAX_QUERY_SECONDS);
                assertThat(blocked.id()).isEqualTo(request);
                assertThat(blocked.canWait()).isFalse();

                if ("CANCEL_AFTER_TAKEOVER".equals(mode)) {
                    // 接管已经记录为待核实，停止意图只能在同一原执行上登记。
                    assertThat(requests.cancel(request)).isOne();
                    var stopping = requests.byExecution(request, execution);
                    assertThat(stopping.cancelRequested()).isTrue();
                    assertThat(stopping.state()).isEqualTo("EXECUTING");
                    assertThat(stopping.executionState()).isEqualTo("UNKNOWN");
                    assertThat(stopping.runVersion()).isEqualTo(pending.runVersion());
                }
                if (cancellation(mode)) {
                    // 通知原执行者开始已登记的 JDBC 取消。
                    process.getOutputStream().write("stop\n".getBytes(StandardCharsets.UTF_8));
                    process.getOutputStream().flush();
                }
                if ("KILL".equals(mode)) {
                    // 接管者已核实源查询仍在运行，此时直接中断原执行 JVM。
                    process.destroyForcibly();
                }
                assertThat(process.waitFor(cancellation(mode) ? 10 : 35, TimeUnit.SECONDS))
                        .isTrue();
                if ("EXIT_AFTER_READ".equals(mode)) {
                    // 子进程必须到达已读取但未提交结果的指定位置，不能把其他崩溃算作通过。
                    assertThat(process.exitValue()).isEqualTo(74);
                } else {
                    assertThat(process.exitValue() != 0).as("仅强停时原子进程非正常退出").isEqualTo("KILL".equals(mode));
                }

                await(() -> noSession(jdbc, original));
                expireLease(sql, request);
                worker.work();
                var result = requests.byExecution(request, execution);
                switch (mode) {
                    case "CAPTURE", "RETRY" -> {
                        // 提交后丢失回包仍只能捕获一次，接管者继续交付原值。
                        assertThat(result.state()).isEqualTo("RESULT_DELIVERED");
                        assertThat(JSON.read(result.result(), QueryDataVO.class).getRows())
                                .containsExactly(List.of("4"));
                        assertThat(result.executionState()).isEqualTo("SUCCEEDED");
                    }
                    case "CANCEL", "CANCEL_AFTER_TAKEOVER" -> {
                        // 原连接确认消失之后才以用户停止结束。
                        assertThat(result.state()).isEqualTo("USER_CANCELLED");
                        assertThat(result.executionState()).isEqualTo("ENDED");
                    }
                    default -> {
                        // 原会话结束并再次确认无结果后，才释出防重占位。
                        assertThat(result.state()).isEqualTo("TECHNICAL_FAILURE");
                        assertThat(result.executionState()).isEqualTo("ENDED");
                        assertThat(result.failureCode()).isEqualTo("SOURCE_RESULT_NOT_RECOVERED");
                    }
                }
                assertThat(result.executionId()).isEqualTo(execution);
                assertThat(requests.unresolvedEquivalentExecution(
                                -77301, 1, new byte[32], "another", QueryJdbc.MAX_QUERY_SECONDS))
                        .isNull();
                verifyNoInteractions(models);
                verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
            } finally {
                // 只结束本次创建的子进程。
                if (process.isAlive()) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                }
            }
        } finally {
            // 验收只清理当前独立编号的数据。
            sql.update("DELETE FROM qry_request WHERE id=?", request);
        }
    }

    /**
     * 第一个 JVM 从真实源读一次，使用与服务相同的许可、捕获和取消方法。
     */
    public static void main(String[] arguments) throws Exception {
        var type = Type.valueOf(arguments[0]);
        String mode = arguments[1];
        String request = arguments[2];
        String execution = arguments[3];
        var platform = platform();
        var actual = requests(platform);
        var requests = mock(QueryRequestMapper.class, delegatesTo(actual));
        if ("CAPTURE".equals(mode)) {
            // 真实 Mapper 已提交后，在调用边界注入一次丢回包。
            doAnswer(call -> {
                        int written = actual.capture(request, execution, call.getArgument(2));
                        assertThat(written).isOne();
                        throw new TransientDataAccessResourceException("验收注入的提交回包丢失");
                    })
                    .when(requests)
                    .capture(eq(request), eq(execution), anyString());
        } else if ("RETRY".equals(mode)) {
            // 首次写入和紧接的回读均不可用，下一次必须先查询原执行，再在同一执行号上补写。
            doThrow(new TransientDataAccessResourceException("首次写入暂不可用"))
                    .doAnswer(call -> actual.capture(request, execution, call.getArgument(2)))
                    .when(requests)
                    .capture(eq(request), eq(execution), anyString());
            doThrow(new TransientDataAccessResourceException("首次回读暂不可用"))
                    .doAnswer(call -> actual.byExecution(request, execution))
                    .when(requests)
                    .byExecution(request, execution);
        }
        var captureAttempted = new AtomicBoolean();
        var jdbc = sourceJdbc(type);
        var worker = worker(platform, requests, jdbc, mock(QueryModels.class));
        var opened = new Semaphore(0);
        var cancellation = Executors.newSingleThreadExecutor();
        try {
            if (cancellation(mode)) {
                // 主进程确认已接管且仍在等候后，才模拟原进程的取消观察到达。
                cancellation.submit(() -> {
                    if (opened.tryAcquire(30, TimeUnit.SECONDS)
                            && System.in.read() == 's'
                            && actual.get(request).cancelRequested()) {
                        // 使用原进程仍持有的 JDBC 语句执行取消。
                        jdbc.cancel(execution);
                    }
                    return null;
                });
            }
            try {
                jdbc.execute(
                        source(),
                        execution,
                        compiled(type, mode),
                        session -> {
                            // 执行编号与源端证据在业务 SQL 之前写入真实平台库。
                            assertThat(requests.permit(new Permit(
                                            request,
                                            1,
                                            execution,
                                            6L,
                                            "rules",
                                            reasoning(),
                                            new byte[32],
                                            null,
                                            JSON.write(session))))
                                    .isOne();
                            opened.release();
                        },
                        data -> {
                            if ("EXIT_AFTER_READ".equals(mode)) {
                                // 仅退出由父测试启动的独立 JVM，平台尚未捕获本次 JDBC 已返回的真实行。
                                assertThat(data.getRows()).containsExactly(List.of("4"));
                                System.exit(74);
                            }
                            // 无结果故障模拟原读取完毕但未能保存，停止场景只核实连接。
                            if (!"CAPTURE".equals(mode) && !"RETRY".equals(mode)) {
                                return true;
                            }
                            return Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(
                                    worker,
                                    "capture",
                                    request,
                                    execution,
                                    JSON.write(data),
                                    captureAttempted.getAndSet(true)));
                        });
                if ("RETRY".equals(mode)) {
                    // 真实台账仍持有原执行占位。恢复后只运行保存任务，重复调度不再改写原结果。
                    assertThat(actual.byExecution(request, execution).result()).isNull();
                    jdbc.retryCaptures();
                    String captured = actual.byExecution(request, execution).result();
                    assertThat(captured).isNotNull();
                    jdbc.retryCaptures();
                    assertThat(actual.byExecution(request, execution).result()).isEqualTo(captured);
                }
            } catch (SQLException failure) {
                if (!cancellation(mode) || !actual.get(request).cancelRequested()) {
                    // 非预期的实际 JDBC 异常由子进程报告。
                    throw failure;
                }
            }
        } finally {
            // 结束子进程使用的取消观察线程。
            cancellation.shutdownNow();
        }
    }

    /**
     * 使用平台真实事务与 Mapper，模型与权限由固定合成输入提供。
     */
    private static QueryWorker worker(
            DriverManagerDataSource platform, QueryRequestMapper requests, QueryJdbc jdbc, QueryModels models) {
        var authorizer = mock(QueryRunAccess.class);
        when(authorizer.verifyBinding(any(), anyLong(), anyString(), eq(CONFIGURATION)))
                .thenReturn(List.of());
        var context = mock(QueryContext.class);
        var corpus = mock(QueryCorpus.class);
        return new QueryWorker(
                mock(AuthorizationGuard.class),
                requests,
                mock(IdentityDirectory.class),
                context,
                mock(QueryExplanations.class),
                authorizer,
                corpus,
                models,
                new QueryReviews(Runnable::run),
                jdbc,
                new TransactionTemplate(new JdbcTransactionManager(platform)),
                JSON,
                mock(Fingerprints.class),
                new QueryEvidenceRetrieval(authorizer, corpus, context, models, requests, JSON));
    }

    /**
     * 使用同一源库配置及受控证书新建真正独立的 JDBC 服务。
     */
    private static QueryJdbc sourceJdbc(Type type) {
        String name = type == Type.MYSQL ? "MYSQL" : "PG";
        var config = new SourceConfigurationDTO();
        config.setDatabaseType(type.name());
        config.setHost("127.0.0.1");
        config.setPort(Integer.parseInt(env("DO_QUERY_RECOVERY_" + name + "_PORT")));
        config.setDatabaseName(env("DO_QUERY_RECOVERY_" + name + "_DB"));
        config.setAccount(env("DO_QUERY_RECOVERY_" + name + "_USER"));
        config.setSchemas(List.of());
        var limits = new RuntimePolicyDTO();
        limits.setQueryTimeoutSeconds(30);
        var sources = mock(DatasourceMapper.class);
        when(sources.revision(1, CONFIGURATION))
                .thenReturn(new RevisionRow(CONFIGURATION, 1, 3L, config, limits, null));
        when(sources.credential(1, CONFIGURATION)).thenReturn(new CredentialRow("fixture", new byte[] {1}));
        var cipher = mock(SourceSecretCodec.class);
        when(cipher.decrypt(any(), anyString(), anyString()))
                .thenReturn(env("DO_QUERY_RECOVERY_" + name + "_PASSWORD"));
        var policy = new SourceConnectionProperties();
        policy.setAllowedEndpoints(Set.of("127.0.0.1:" + config.getPort()));
        if (type == Type.MYSQL) {
            // 本机 MySQL 使用单独 CA，证书验证仍走正式 JDBC 开关。
            policy.setMysqlVerifyCaOnly(true);
            policy.setMysqlTrustStore(env("DO_QUERY_RECOVERY_MYSQL_TRUST"));
            policy.setMysqlTrustStorePassword(env("DO_QUERY_RECOVERY_MYSQL_TRUST_PASSWORD"));
        } else {
            // 临时 PostgreSQL 源确认回环 IP 的证书身份。
            policy.setPostgresRootCert(env("DO_QUERY_RECOVERY_PG_CERT"));
        }
        var jdbc = new SourceJdbc(policy);
        return new QueryJdbc(
                new QuerySourceConnectionsServiceImpl(sources, jdbc, cipher),
                jdbc,
                org.mockito.Mockito.mock(DefinitionReview.class));
    }

    /**
     * 隔离库的连接配置必须明确指向本机验收 Schema。
     */
    private static DriverManagerDataSource platform() {
        var url = env("DO_QUERY_TEST_MYSQL_URL");
        assertThat(url).matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/dataocean_inventory_e2e_[0-9]+(?:\\?.*)?");
        return new DriverManagerDataSource(url, env("DO_QUERY_TEST_MYSQL_USER"), env("DO_QUERY_TEST_MYSQL_PASSWORD"));
    }

    /**
     * 使用正式 Mapper 注册方式以真实 MySQL 执行请求状态转换。
     */
    private static QueryRequestMapper requests(DriverManagerDataSource platform) {
        var config = new MapperTestConfiguration(
                new Environment("recovery-test", new SpringManagedTransactionFactory(), platform));
        config.setMapUnderscoreToCamelCase(true);
        config.setArgNameBasedConstructorAutoMapping(true);
        config.addMapper(QueryRequestMapper.class);
        return new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config))
                .getMapper(QueryRequestMapper.class);
    }

    /**
     * 启动独立 JVM，进程参数只用合成请求标识。
     */
    private static Process launchOriginal(Type type, String mode, String request, String execution) throws Exception {
        return new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                        QueryRecoveryIT.class.getName(),
                        type.name(),
                        mode,
                        request,
                        execution)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                .start();
    }

    /**
     * 两种停止时序共用原进程里的实际 JDBC 取消动作。
     */
    private static boolean cancellation(String mode) {
        return "CANCEL".equals(mode) || "CANCEL_AFTER_TAKEOVER".equals(mode);
    }

    /**
     * 测试源返回固定行并留出实际会话核实窗口。
     */
    private static Compiled compiled(Type type, String mode) {
        int seconds = cancellation(mode) || "KILL".equals(mode) ? 25 : 9;
        String sql = type == Type.MYSQL
                ? "SELECT IF(SLEEP(" + seconds + ") = 0, '4', 'stopped')"
                : "SELECT '4' FROM pg_sleep(" + seconds + ")";
        return new Compiled(
                sql,
                List.of(),
                List.of(new QueryColumnVO("数值", "TEXT")),
                List.of(),
                "",
                "",
                false,
                null,
                new QueryUsage(1, List.of(), List.of(), List.of(), List.of()),
                Set.of());
    }

    /**
     * 本次请求固定合成来源和最小执行依据。
     */
    private static Source source() {
        return new Source(1, "接管验收", "ENABLED", CONFIGURATION, 1L, 1, false, null, null, null, null);
    }

    /**
     * 只用于接管者定位原连接配置。
     */
    private static String reasoning() {
        return JSON.write(new Reasoning(null, null, List.of(), List.of(), null, CONFIGURATION));
    }

    /**
     * 以前序核验已完成的轮次开始实际派发验收。
     */
    private static void seed(JdbcTemplate sql, String request) {
        sql.update(
                """
                INSERT INTO qry_request(id,user_id,authentication_version,source_id,command_id,question,state,
                    conversation_id,run_version,lease_until)
                VALUES(?,-77301,1,1,?,'接管验收','CHECKING',?,1,TIMESTAMPADD(SECOND,120,UTC_TIMESTAMP(3)))
                """,
                request,
                request,
                request);
    }

    /**
     * 通过挪动本轮租约模拟原调度者失去心跳，无需停止源连接。
     */
    private static void expireLease(JdbcTemplate sql, String request) {
        sql.update("UPDATE qry_request SET lease_until=TIMESTAMPADD(SECOND,-1,UTC_TIMESTAMP(3)) WHERE id=?", request);
    }

    /**
     * 在有界时间内等待真实平台记录或源会话达到预期。
     */
    private static void await(BooleanSupplier ready) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
        while (!ready.getAsBoolean() && System.nanoTime() < deadline) {
            // 只轮询本次合成请求。
            TimeUnit.MILLISECONDS.sleep(100);
        }
        assertThat(ready.getAsBoolean()).isTrue();
    }

    /**
     * 探针异常交给验收报告，不能作为会话消失的证据。
     */
    private static boolean noSession(QueryJdbc jdbc, Session original) {
        try {
            return jdbc.isStopped(1, CONFIGURATION, original);
        } catch (SQLException failure) {
            // 该夹具验证的是可靠探针。
            throw new IllegalStateException("无法核实验收源会话", failure);
        }
    }

    /**
     * 取验收唯一指定的配置，错误文本只提示变量名。
     */
    private static String env(String name) {
        var value = System.getenv(name);
        assertThat(value).as(name).isNotBlank();
        return value;
    }
}
