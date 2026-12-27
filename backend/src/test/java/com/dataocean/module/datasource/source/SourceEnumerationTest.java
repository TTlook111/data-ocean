package com.dataocean.module.datasource.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import com.dataocean.module.datasource.source.SourceConnection.Type;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * 枚举中断与合法空范围必须能区分，且不能把未读取的对象计入已发现。
 */
class SourceEnumerationTest {

    /**
     * 两个驱动都在真实枚举循环的下一行抛出网络错误，核实数量和原始错误类别。
     */
    @ParameterizedTest
    @EnumSource(Type.class)
    void keepsOnlyCompletedRowsOnInterruption(Type type) throws SQLException {
        var jdbc = spy(new SourceJdbc(new SourceConnectionProperties()));
        var schemas = type == Type.MYSQL ? List.<String>of() : List.of("area");
        var source = new SourceConnection(type, "localhost", 1, "catalog", schemas, "reader", 5);
        var connection = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        doReturn(schemas).when(jdbc).visibleSchemas(connection, source);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        var index = new AtomicInteger();
        var interruption = new SQLException("测试连接中断", "08006");
        when(rows.next()).thenAnswer(invocation -> {
            if (index.get() == 23) {
                throw interruption;
            }
            index.incrementAndGet();
            return true;
        });
        when(rows.getString(1)).thenAnswer(invocation -> type == Type.MYSQL ? "t" + index.get() : "area");
        when(rows.getString(2)).thenAnswer(invocation -> type == Type.MYSQL ? "BASE TABLE" : "t" + index.get());
        when(rows.getString(3)).thenReturn("r");
        var failed = assertThrows(SourceJdbc.PartialEnumeration.class, () -> jdbc.enumerate(connection, source));
        assertThat(failed.getDiscovered()).isEqualTo(23);
        assertThat(failed.getSQLState()).isEqualTo("08006");
        assertThat(failed.getCause()).isSameAs(interruption);
    }
}
