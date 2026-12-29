package com.dataocean.module.datasource.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.module.datasource.source.SourceConnection.Type;
import com.dataocean.module.datasource.source.SourceJdbc.TextPair;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.datasource.source.SourceMetadata.Session;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/**
 * 验证只读配置失败、原连接观察不可靠和 PostgreSQL 列比较的处理。
 */
class SourceJdbcRecoveryTest {
    /**
     * 驱动返回的本地模拟连接。
     */
    private final Connection connection = mock(Connection.class);

    /**
     * 只允许合成环回端点。
     */
    private final SourceConnectionProperties policy = new SourceConnectionProperties();

    /**
     * 按真实部署约束组装请求。
     */
    private final SourceJdbc jdbc = new SourceJdbc(policy);

    /**
     * 测试用 PostgreSQL 配置。
     */
    private final SourceConnection target =
            new SourceConnection(Type.POSTGRESQL, "127.0.0.1", 5432, "lab data", List.of("sample"), "reader", 6);
    /**
     * 不允许把无法设置只读的连接交给采集方，建立后设置失败也要关闭。
     */
    @Test
    void closesConnectionWhenReadOnlyCannotBeApplied() throws SQLException {
        policy.setAllowedEndpoints(Set.of("127.0.0.1:5432"));
        policy.setPostgresRootCert("test-ca");
        var unavailable = new SQLException("read-only unavailable");
        doThrow(unavailable).when(connection).setReadOnly(true);
        try (var driver = Mockito.mockStatic(DriverManager.class)) {
            // 隔离驱动边界，不发起真实连接。
            driver.when(() -> DriverManager.getConnection(anyString(), any(Properties.class)))
                    .thenReturn(connection);
            assertThatThrownBy(() -> jdbc.open(target, "synthetic", "do-read-sample"))
                    .isSameAs(unavailable);
            var options = ArgumentCaptor.forClass(Properties.class);
            driver.verify(() ->
                    DriverManager.getConnection(eq("jdbc:postgresql://127.0.0.1:5432/lab%20data"), options.capture()));
            assertThat(options.getValue())
                    .containsEntry("sslmode", "verify-full")
                    .containsEntry("readOnlyMode", "always")
                    .containsEntry("ApplicationName", "do-read-sample");
            assertThat(options.getValue().getProperty("options"))
                    .contains("statement_timeout=6000", "search_path=pg_catalog");
        }
        verify(connection).close();
    }

    /**
     * 后端会话号可能被复用，缺少实例或观察资格均不能推断旧任务已停止。
     */
    @ParameterizedTest
    @ValueSource(strings = {"实例变化", "不可观察", "仍在运行", "已结束"})
    void checksOriginalSessionIdentity(String state) throws SQLException {
        var observer = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(observer);
        when(observer.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getString(1)).thenReturn("实例变化".equals(state) ? "other" : "db");
        when(rows.getBoolean(2)).thenReturn("仍在运行".equals(state));
        when(rows.getBoolean(3)).thenReturn(!"不可观察".equals(state));
        var session = new Session("db", 19L, "time", "marker");
        if (List.of("实例变化", "不可观察").contains(state)) {
            assertThatThrownBy(() -> jdbc.isStopped(connection, target, session))
                    .isInstanceOfSatisfying(SQLException.class, error -> assertThat(error.getSQLState())
                            .isEqualTo("DO004"));
        } else {
            assertThat(jdbc.isStopped(connection, target, session)).isEqualTo("已结束".equals(state));
        }
        verify(observer).setLong(1, 19L);
        verify(observer).setString(2, "marker");
        verify(observer).setString(3, "time");
        verify(rows).close();
    }

    /**
     * 能列出可见范围不代表只读核验已通过。
     */
    @Test
    void refusesUnverifiedReadOnlyAccountDespiteVisibleSchemas() throws SQLException {
        var query = mock(Statement.class);
        var schema = mock(ResultSet.class);
        var safety = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(query);
        when(query.executeQuery(anyString())).thenReturn(schema, safety);
        when(schema.next()).thenReturn(true, true, false);
        when(schema.getString(1)).thenReturn("one", "two");
        assertThat(jdbc.visibleSchemas(connection, target)).containsExactly("one", "two");
        assertThat(jdbc.readOnlySafety(connection, target)).isFalse();
        verify(safety).close();
    }

    /**
     * 按 PostgreSQL 的列类型与排序规则比较；不支持的声明不能退化到 Java 字符相等。
     */
    @ParameterizedTest
    @ValueSource(strings = {"character", "text", "character varying", "numeric", "missing"})
    void requiresColumnComparisonEvidence(String type) throws SQLException {
        var meta = mock(PreparedStatement.class);
        var comparison = mock(PreparedStatement.class);
        var details = mock(ResultSet.class);
        var result = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(meta, comparison);
        when(meta.executeQuery()).thenReturn(details);
        when(details.next()).thenReturn(true, false);
        when(details.getString(1)).thenReturn("missing".equals(type) ? null : "s");
        when(details.getString(2)).thenReturn("text".equals(type) ? null : "local");
        when(details.getString(3)).thenReturn("missing".equals(type) ? "text" : type);
        when(comparison.executeQuery()).thenReturn(result);
        when(result.next()).thenReturn(true);
        when(result.getBoolean(1)).thenReturn(true);
        var pair = new TextPair("stage", "Stage");
        var object = new ObjectRef("lab", "s", "sites", "TABLE", null, null, null);
        if (List.of("numeric", "missing").contains(type)) {
            assertThatThrownBy(() -> jdbc.compareText(connection, Type.POSTGRESQL, object, "region", List.of(pair), 3))
                    .isInstanceOf(SQLException.class);
            verifyNoInteractions(comparison);
            return;
        }
        assertThat(jdbc.compareText(connection, Type.POSTGRESQL, object, "region", List.of(pair), 3))
                .containsEntry(pair, true);
        // 绑定顺序遵循参数对的去重顺序，不能把大小写差异消掉。
        verify(comparison).setString(1, pair.first());
        verify(comparison).setString(2, pair.second());
    }
}
