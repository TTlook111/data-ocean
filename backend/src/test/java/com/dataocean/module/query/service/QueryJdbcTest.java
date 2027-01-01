package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.module.datasource.entity.dto.RuntimePolicyDTO;
import com.dataocean.module.datasource.entity.dto.SourceConfigurationDTO;
import com.dataocean.module.datasource.mapper.CatalogMapper.Observation;
import com.dataocean.module.datasource.mapper.DatasourceMapper;
import com.dataocean.module.datasource.mapper.DatasourceMapper.CredentialRow;
import com.dataocean.module.datasource.mapper.DatasourceMapper.RevisionRow;
import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.service.impl.QuerySourceConnectionsServiceImpl;
import com.dataocean.module.datasource.source.SourceConnection.Type;
import com.dataocean.module.datasource.source.SourceJdbc;
import com.dataocean.module.datasource.source.SourceJdbc.TextPair;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.datasource.source.SourceMetadata.Session;
import com.dataocean.module.datasource.source.SourceMetadata.Structure;
import com.dataocean.module.datasource.source.SourceSecretCodec;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.service.DefinitionReview;
import com.dataocean.module.query.entity.vo.QueryColumnVO;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryCorpus.Table;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QuerySql.Compiled;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import tools.jackson.databind.json.JsonMapper;

/**
 * 补齐大量结果、可疑执行账号、计量字段与源端取消失败。
 */
class QueryJdbcTest {
    /**
     * 使用同一来源和可核对的已编译计划。
     */
    private final Source source = new Source(71, "工业能耗", "ENABLED", 5L, 1L, 1, false, null, null, null, null);

    /**
     * 模拟源连接的申请、只读核对与会话识别。
     */
    private final SourceJdbc sourceJdbc = mock(SourceJdbc.class);

    /**
     * 本轮执行独占的业务库连接。
     */
    private final Connection connection = mock(Connection.class);

    /**
     * 记录执行时限、参数绑定和查询动作。
     */
    private final PreparedStatement statement = mock(PreparedStatement.class);

    /**
     * 控制业务源实际返回的行与列值。
     */
    private final ResultSet rows = mock(ResultSet.class);

    /**
     * 核对派发前是否交付了可追踪的源会话身份。
     */
    private final Consumer<Session> permit = mock();

    /**
     * 在模拟驱动上验证实际只读查询流程。
     */
    private QueryJdbc query;

    /**
     * 业务 SQL 仍经过实际执行实现，替身只模拟 JDBC 极端场景。
     */
    @BeforeEach
    void jdbc() throws SQLException {
        var sources = mock(DatasourceMapper.class);
        var config = new SourceConfigurationDTO();
        config.setDatabaseType("MYSQL");
        config.setHost("127.0.0.1");
        config.setPort(3306);
        config.setDatabaseName("energy");
        config.setAccount("reader");
        config.setSchemas(List.of());
        var limits = new RuntimePolicyDTO();
        limits.setQueryTimeoutSeconds(10);
        when(sources.revision(71, 5)).thenReturn(new RevisionRow(5, 1, 3L, config, limits, null));
        when(sources.credential(71, 5)).thenReturn(new CredentialRow("fixture", new byte[] {1}));
        when(sourceJdbc.open(any(), any(), eq("do-query-x"))).thenReturn(connection);
        when(connection.prepareStatement("SELECT value FROM energy")).thenReturn(statement);
        when(sourceJdbc.readOnlySafety(eq(connection), any())).thenReturn(true);
        when(statement.executeQuery()).thenReturn(rows);
        var connections = new QuerySourceConnectionsServiceImpl(sources, sourceJdbc, mock(SourceSecretCodec.class));
        query = new QueryJdbc(connections, sourceJdbc, mock(DefinitionReview.class));
    }

    /**
     * 上限后的实际行仅用于确认截断。执行取消异常不会伪造已取消。
     */
    @Test
    void truncatesRowsAndReleasesTheCancelledStatement() throws SQLException {
        var n = new AtomicInteger();
        when(rows.next()).thenAnswer(call -> n.getAndIncrement() < 2001);
        when(rows.getString(1)).thenReturn("1");
        doThrow(new SQLException("already idle")).when(statement).cancel();
        var captured = new AtomicReference<QueryDataVO>();
        query.execute(source, "x", plan(false), session -> query.cancel("x"), data -> {
            // 本次测试完整收下原结果。
            captured.set(data);
            return true;
        });
        var data = captured.get();
        assertThat(data.getRows()).hasSize(2000);
        assertThat(data.isTruncated()).isTrue();
        query.cancel("x");
        verify(statement).cancel();
        verify(statement).setMaxRows(2001);
        verify(statement).setQueryTimeout(10);
        verify(statement).setObject(1, "zone-a");
        verify(statement).close();
    }

    /**
     * 完整读取后即使 JDBC 关闭报错，原结果也已捕获。
     */
    @Test
    void capturesOriginalRowsBeforeJdbcCloseFailure() throws SQLException {
        when(rows.next()).thenReturn(true, false);
        when(rows.getString(1)).thenReturn("4");
        doThrow(new SQLException("close disconnected")).when(statement).close();
        var captured = new AtomicReference<QueryDataVO>();

        assertThatThrownBy(() -> query.execute(source, "x", plan(false), permit, data -> {
                    // 本次测试完整收下原结果。
                    captured.set(data);
                    return true;
                }))
                .isInstanceOf(SQLException.class);
        assertThat(captured.get().getRows()).containsExactly(List.of("4"));
        assertThat(query.isInFlight("x")).isFalse();
        verify(statement).executeQuery();
    }

    /**
     * 台账暂不可用时保留原读结果和来源会话，补写完成后只关闭一次连接。
     */
    @Test
    void keepsOriginalSessionUntilPendingResultIsWritten() throws SQLException {
        when(rows.next()).thenReturn(true, false);
        when(rows.getString(1)).thenReturn("4");
        var attempts = new AtomicInteger();
        query.execute(source, "x", plan(false), permit, data -> {
            // 第二次只补写已完整读取的同一结果。
            assertThat(data.getRows()).containsExactly(List.of("4"));
            return attempts.incrementAndGet() == 2;
        });

        assertThat(query.isInFlight("x")).isTrue();
        verify(connection, never()).close();

        query.retryCaptures();
        assertThat(query.isInFlight("x")).isFalse();
        assertThat(attempts).hasValue(2);
        verify(connection).close();
        verify(statement).executeQuery();
    }

    /**
     * 未满足源端只读门控时连执行许可也不得发放。
     */
    @Test
    void failedReadOnlyProbeStopsBeforeExecution() throws SQLException {
        when(sourceJdbc.readOnlySafety(eq(connection), any())).thenReturn(false);
        assertThatThrownBy(() -> query.execute(source, "x", plan(false), permit, captured -> {
                    // 故障路径无可捕获的结果。
                    return true;
                }))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("PERMISSION_DENIED");
        verify(permit, never()).accept(any());
        verify(statement, never()).executeQuery();
    }

    /**
     * 超大单元和不一致计量列都不能交付。
     */
    @Test
    void rejectsLargeCellsAndMixedUnitsBetweenDays() throws SQLException {
        when(rows.next()).thenReturn(true, false);
        when(rows.getString(1)).thenReturn("x".repeat(201));
        assertThatThrownBy(() -> query.execute(source, "x", plan(false), permit, captured -> {
                    // 故障路径无可捕获的结果。
                    return true;
                }))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("RESOURCE_EXCEEDED");
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getString(1)).thenReturn("4.0");
        when(rows.getString(2)).thenReturn("kWh", "MWh");
        when(rows.getBoolean(3)).thenReturn(true);
        when(rows.getBoolean(4)).thenReturn(true);
        assertThatThrownBy(() -> query.execute(source, "x", plan(true), permit, captured -> {
                    // 故障路径无可捕获的结果。
                    return true;
                }))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("KNOWLEDGE_INSUFFICIENT");
    }

    /**
     * 按查询核验列区分有效单位、混用、空白、空计数和缺失单位。
     */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "110|kg_CO2e|true|true|true",
                "110|' '|true|true|false",
                "110|mWh|false|true|false",
                "0||false|true|true",
                "110||false|false|false"
            })
    void deliversOnlyVerifiedUnitsOrAnEmptyCount(
            String value, String unit, boolean uniform, boolean complete, boolean delivers) throws SQLException {
        when(rows.next()).thenReturn(true, false);
        when(rows.getString(1)).thenReturn(value);
        when(rows.getString(2)).thenReturn(unit);
        when(rows.getBoolean(3)).thenReturn(uniform);
        when(rows.getBoolean(4)).thenReturn(complete);

        if (delivers) {
            // 零值保留为空范围的真实计数，非空范围采用确认通过的实际单位。
            var captured = new AtomicReference<QueryDataVO>();
            query.execute(source, "x", plan(true), permit, data -> {
                // 本次测试完整收下原结果。
                captured.set(data);
                return true;
            });
            var data = captured.get();
            assertThat(data.getRows()).containsExactly(List.of(value));
            assertThat(data.getUnit()).isEqualTo(unit == null ? "" : unit);
        } else {
            // 混用、空白及参与行缺少单位都不能交付金额。
            assertThatThrownBy(() -> query.execute(source, "x", plan(true), permit, captured -> {
                        // 故障路径无可捕获的结果。
                        return true;
                    }))
                    .isInstanceOf(QueryFailure.class)
                    .hasMessage("KNOWLEDGE_INSUFFICIENT");
        }
    }

    /**
     * 比较固定和用户筛选时使用实际源列与只读身份，故障不会降级为猜测等值。
     */
    @Test
    void usesTheFrozenPhysicalColumnAndReadOnlySourceForTextComparison() throws SQLException {
        var object = new ObjectRef("energy", "energy", "meter", "TABLE", null, null, null);
        var structure = new Structure(object, List.of(), List.of(), List.of(), List.of());
        var observation = new Observation(1, 1, 1L, 1L, null, null, null, structure, null);
        var column = new Column(2, 3, "site", "varchar", false, "", 1);
        var table = new Table(new Entry(1, 1, false, observation, List.of(column)), Map.of("site", "站点"));
        var site = new Field("meter", "site");
        var basis = new Basis(source, null, 0, "", Map.of("meter", table), Map.of(), Map.of(), Map.of(site, "站点"));
        var plan = new Plan("READY", null, "6", "VALUES", null, null, List.of(site), List.of());
        assertThat(query.compile(basis, plan).sql()).contains("FROM `energy`.`meter`");

        when(sourceJdbc.open(any(), any(), eq("do-query-compare"))).thenReturn(connection);
        var pair = new TextPair("华东", "華東");
        when(sourceJdbc.compareText(connection, Type.MYSQL, object, "site", List.of(pair), 3))
                .thenReturn(Map.of(pair, true))
                .thenThrow(new SQLException("no confirmed collation"));
        assertThat(query.compareText(basis, site, List.of(pair), 3)).containsEntry(pair, true);
        assertThatThrownBy(() -> query.compareText(basis, site, List.of(pair), 3))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("TECHNICAL_FAILURE");

        when(sourceJdbc.readOnlySafety(eq(connection), any())).thenReturn(false);
        assertThatThrownBy(() -> query.compareText(basis, site, List.of(pair), 3))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("PERMISSION_DENIED");
        verify(statement, never()).executeQuery();
    }

    /**
     * 五个名单成员在同列上只访问一次源库。反向比较复用结果，每批前后核权。
     */
    @Test
    void batchesSymmetricMemberComparisonsWithinOneColumn() {
        var jdbc = mock(QueryJdbc.class);
        var access = mock(Runnable.class);
        var site = new Field("meter", "site");
        var entry = new Entry(1, 1, false, null, List.of(new Column(2, 3, "site", "varchar", false, "", 1)));
        var table = new Table(entry, Map.of("site", "站点"));
        var basis = new Basis(source, null, 0, "", Map.of("meter", table), Map.of(), Map.of(), Map.of(site, "站点"));
        var members = List.of("甲", "乙", "丙", "丁", "戊");
        var compare = new QueryTextComparison(jdbc, access, members);
        when(jdbc.compareText(eq(basis), eq(site), any(), eq(30))).thenAnswer(call -> {
            // 每个无序对只绑定一次。
            List<TextPair> pairs = call.getArgument(2);
            assertThat(pairs).hasSize(10).doesNotHaveDuplicates();
            var answers = new HashMap<TextPair, Boolean>();
            pairs.forEach(pair -> answers.put(pair, false));
            return answers;
        });
        for (String left : members) {
            for (String right : members) {
                // 自身相同不发出请求，不同文本按源端结果决定。
                assertThat(compare.same(basis, site, left, right)).isEqualTo(left.equals(right));
            }
        }
        verify(jdbc).compareText(eq(basis), eq(site), any(), eq(30));
        verify(access, times(2)).run();
    }

    /**
     * 构造有绑定参数的限量输出，与正式编译的执行协议一致。
     */
    private Compiled plan(boolean verifyUnit) {
        return new Compiled(
                "SELECT value FROM energy",
                List.of("zone-a"),
                List.of(new QueryColumnVO("value", "读数")),
                List.of(),
                verifyUnit ? "" : "kWh",
                "",
                verifyUnit,
                null,
                null,
                Set.of());
    }

    /**
     * 成员和治理编码复用源端排序规则。批量读取有限且不能越过列名和本轮核权。
     */
    @Test
    void boundsAndReusesOnlyVerifiedMappingComparisons() {
        var jdbc = mock(QueryJdbc.class);
        var access = mock(Runnable.class);
        var site = new Field("meter", "site");
        var entry = new Entry(1, 1, false, null, List.of(new Column(2, 3, "site", "varchar", false, "", 1)));
        var table = new Table(entry, Map.of("site", "站点"));
        var content = JsonMapper.builder().build().createObjectNode();
        var mappings = content.putArray("valueMappings");
        mappings.addObject().put("code", " ");
        for (int i = 0; i < 80; i++) {
            mappings.addObject().put("code", "C" + i);
        }
        var fact = mock(GovernanceFactVO.class);
        when(fact.getContent()).thenReturn(content);
        var basis = new Basis(
                source, null, 0, "", Map.of("meter", table), Map.of(), Map.of("COLUMN:2", fact), Map.of(site, "站点"));
        var comparison = new QueryTextComparison(jdbc, access, List.of("甲", "乙"));
        when(jdbc.compareText(eq(basis), eq(site), any(), eq(30))).thenAnswer(call -> {
            List<TextPair> pairs = call.getArgument(2);
            assertThat(pairs).hasSize(SourceJdbc.MAX_TEXT_PAIRS).doesNotHaveDuplicates();
            var result = new HashMap<TextPair, Boolean>();
            for (var pair : pairs) {
                result.put(pair, pair.equals(new TextPair("乙", "C0")));
            }
            return result;
        });
        assertThat(comparison.same(basis, site, "甲", "外部值")).isFalse();
        assertThat(comparison.same(basis, site, "C0", "乙")).isTrue();
        assertThat(comparison.same(basis, site, 1, "1")).isFalse();
        assertThat(comparison.same(basis, site, "1", 1)).isFalse();
        verify(access, times(2)).run();
        verify(jdbc).compareText(eq(basis), eq(site), any(), eq(30));
    }

    /**
     * 来源没有返回指定值对时不能推断不等，任何失败都必须再次复查访问资格。
     */
    @Test
    void missingComparisonReceiptNeverMeansInequality() {
        var jdbc = mock(QueryJdbc.class);
        var access = mock(Runnable.class);
        var field = new Field("meter", "site");
        var table = new Table(
                new Entry(1, 1, false, null, List.of(new Column(2, 3, "site", "varchar", false, "", 1))), Map.of());
        var basis = new Basis(source, null, 0, "", Map.of("meter", table), Map.of(), Map.of(), Map.of(field, "站点"));
        for (var members : List.of(List.of("原值"), Collections.nCopies(9, "原值"))) {
            var comparison = new QueryTextComparison(jdbc, access, members);
            assertThatThrownBy(() -> comparison.same(basis, field, "原值", "候选")).hasMessage("TECHNICAL_FAILURE");
        }
        verify(access, times(4)).run();
    }

    /**
     * 没有剩余预算时禁止开连接，空值行不应污染同组其它有效值的单位。
     */
    @Test
    void exhaustsBudgetBeforeJdbcAndKeepsSparseValues() throws SQLException {
        assertThatThrownBy(() -> query.execute(source, "x", plan(false), 0, permit, ignored -> true))
                .hasMessage("QUERY_BUDGET_EXHAUSTED");
        verify(sourceJdbc, never()).open(any(), any(), any());
        when(rows.next()).thenReturn(true, true, true, false);
        when(rows.getString(1)).thenReturn(null, "4", "5");
        when(rows.getString(2)).thenReturn("kWh");
        when(rows.getBoolean(3)).thenReturn(true);
        when(rows.getBoolean(4)).thenReturn(true);
        var saved = new AtomicReference<QueryDataVO>();
        query.execute(source, "x", plan(true), permit, data -> {
            saved.set(data);
            return true;
        });
        assertThat(saved.get().getUnit()).isEqualTo("kWh");
        assertThat(saved.get().getRows()).containsExactly(Collections.singletonList(null), List.of("4"), List.of("5"));
    }

    /**
     * 独立成员存在性核实只传入两个绑定值。无权限或结果不明时不能伪造存在性。
     */
    @Test
    void memberEvidenceIsReadOnlyBoundAndReauthorized() throws SQLException {
        var object = new ObjectRef("energy", "energy", "meter", "TABLE", null, null, null);
        var structure = new Structure(object, List.of(), List.of(), List.of(), List.of());
        var observation = new Observation(1, 1, 1L, 1L, null, null, null, structure, null);
        var column = new Column(2, 3, "site", "varchar", false, "", 1);
        var table = new Table(new Entry(1, 1, false, observation, List.of(column)), Map.of("site", "站点"));
        var site = new Field("meter", "site");
        var basis = new Basis(
                source,
                null,
                0,
                "",
                Map.of("meter", table),
                Map.of("2", site),
                Map.of("COLUMN:2", mock(GovernanceFactVO.class)),
                Map.of(site, "站点"));
        var access = mock(Runnable.class);
        var request = new QueryModels.MemberQuery(new QueryProtocol.Condition(site, "青峰站点"), "青峰");
        var sql = new QuerySql().memberStatement(basis, site, true, "energy");
        assertThat(sql).doesNotContain("青峰").contains("EXISTS");
        when(sourceJdbc.open(any(), any(), eq("do-query-membership"))).thenReturn(connection);
        when(connection.prepareStatement(sql)).thenReturn(statement);
        when(rows.next()).thenReturn(true, false);
        when(rows.getBoolean(1)).thenReturn(false);
        when(rows.getBoolean(2)).thenReturn(true);
        assertThat(query.presence(basis, request, access)).isEqualTo(new QueryModels.Presence(false, true));
        verify(access, times(3)).run();
        verify(statement).setString(1, "青峰站点");
        verify(statement).setString(2, "青峰");
        verify(statement).setMaxRows(1);
        verify(statement).setQueryTimeout(3);
        verify(rows, never()).getString(1);

        // 无结果时不能把两个值都当作不存在。
        assertThatThrownBy(() -> query.presence(basis, request, access)).isInstanceOf(QueryFailure.class);
        when(sourceJdbc.readOnlySafety(eq(connection), any())).thenReturn(false);
        assertThatThrownBy(() -> query.presence(basis, request, access)).hasMessage("PERMISSION_DENIED");
        verify(statement, times(2)).executeQuery();
        // 驱动只返回重名标志，不能输出名录中的原始记录。
        when(sourceJdbc.readOnlySafety(eq(connection), any())).thenReturn(true);
        var directory = new QuerySql().memberStatement(basis, site, true, "energy", true);
        assertThat(directory).contains("LIMIT 1 OFFSET 1").doesNotContain("青峰");
        when(connection.prepareStatement(directory)).thenReturn(statement);
        when(rows.next()).thenReturn(true);
        when(rows.getBoolean(1)).thenReturn(true);
        when(rows.getBoolean(3)).thenReturn(true, false);
        var exact = new QueryModels.MemberQuery(
                request.condition(), request.condition().value(), "DIRECTORY");
        assertThat(query.presence(basis, exact, access)).isEqualTo(new QueryModels.Presence(true, false, true));
        assertThat(query.presence(basis, exact, access)).isEqualTo(new QueryModels.Presence(true, false, false));
        // 驱动异常不输出业务值。
        when(statement.executeQuery()).thenThrow(new SQLException("offline"));
        assertThatThrownBy(() -> query.presence(basis, request, access)).hasMessage("TECHNICAL_FAILURE");
    }
}
