package com.dataocean.module.datasource.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.module.datasource.entity.dto.RuntimePolicyDTO;
import com.dataocean.module.datasource.entity.dto.SourceConfigurationDTO;
import com.dataocean.module.datasource.mapper.DatasourceMapper;
import com.dataocean.module.datasource.mapper.DatasourceMapper.CredentialRow;
import com.dataocean.module.datasource.mapper.DatasourceMapper.RevisionRow;
import com.dataocean.module.datasource.source.SourceJdbc;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.datasource.source.SourceSecretCodec;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 验证治理采样标识符引用、参数绑定、遮盖和读取异常后的资源释放。
 */
class GovernanceSourceRowsTest {
    /**
     * 采样使用的配置修订。
     */
    private final DatasourceMapper sources = mock(DatasourceMapper.class);

    /**
     * 只读 JDBC 入口。
     */
    private final SourceJdbc jdbc = mock(SourceJdbc.class);

    /**
     * 隔离私有连接配置。
     */
    private final SourceSecretCodec cipher = mock(SourceSecretCodec.class);

    /**
     * 执行正式采样逻辑。
     */
    private final GovernanceSourceRows rows = new GovernanceSourceRows(sources, jdbc, cipher);

    /**
     * 已授权的采样来源。
     */
    private final GovernanceCatalog.Source source = mock(GovernanceCatalog.Source.class);

    /**
     * 受控连接。
     */
    private final Connection connection = mock(Connection.class);

    /**
     * 参数化只读请求。
     */
    private final PreparedStatement statement = mock(PreparedStatement.class);

    /**
     * 原始样本。
     */
    private final ResultSet data = mock(ResultSet.class);

    /**
     * 来源方言和目录。
     */
    private final SourceConfigurationDTO config = new SourceConfigurationDTO();

    /**
     * 含需转义引号的对象。
     */
    private final ObjectRef object = new ObjectRef("db", "s\"1", "site\u0060station", "TABLE", null, null, null);
    /**
     * 元数据和运行凭据来自同一来源同一配置。
     */
    @BeforeEach
    void prepare() throws SQLException {
        when(source.id()).thenReturn(7L);
        when(source.configurationId()).thenReturn(8L);
        config.setDatabaseName("db");
        config.setDatabaseType("MYSQL");
        config.setPort(3306);
        when(sources.revision(7L, 8L))
                .thenReturn(new RevisionRow(8L, 1, 9L, config, new RuntimePolicyDTO(), new byte[] {1}));
        when(sources.credential(7L, 8L)).thenReturn(new CredentialRow("v", new byte[] {1}));
        when(cipher.decrypt(any(), eq("datasource:credential:7"), eq("v"))).thenReturn("synthetic");
        when(jdbc.open(any(), eq("synthetic"), anyString())).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(data);
    }

    /**
     * 样本仅返回安全短值。空白与空值保留，长编号及非普通文本被遮盖。
     */
    @Test
    void masksSamplesAndEnforcesPageBudget() throws SQLException {
        var sql = rows.statement(source, object, "code");
        assertThat(sql).contains("\u0060db\u0060.\u0060site\u0060\u0060station\u0060", "LIMIT ? OFFSET ?");
        when(data.next()).thenReturn(true, true, true, true, true, true, false);
        when(data.getString(1)).thenReturn("北区", " ", null, "A12345678", "a@b", "字".repeat(33));
        assertThat(rows.read(source, sql, 6, 12)).containsExactly("北区", " ", null, "[已遮盖]", "[已遮盖]", "[已遮盖]");
        verify(statement).setMaxRows(6);
        verify(statement).setInt(1, 6);
        verify(statement).setInt(2, 12);
        verify(statement).setQueryTimeout(3);
        verify(data).close();
        verify(statement).close();
        verify(connection).close();
    }

    /**
     * 空计数没有结果行时不能伪装成零。真实零值仍应保留，过滤值始终独立绑定。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void separatesMissingCountAndActualZero(boolean present) throws SQLException {
        config.setDatabaseType("POSTGRESQL");
        var other = new ObjectRef("db", "detail", "observations", "TABLE", null, null, null);
        when(data.next()).thenReturn(present);
        String value = "O'Brien";
        if (present) {
            var result = rows.countDistinct(source, object, "id", other, "station_id", "category", value);
            assertThat(result.value()).isZero();
            assertThat(result.statement())
                    .contains("COUNT(DISTINCT", "\"s\"\"1\"", "\"detail\".\"observations\"")
                    .doesNotContain(value);
        } else {
            assertThatThrownBy(() -> rows.countDistinct(source, object, "id", other, "station_id", "category", value))
                    .isInstanceOf(SQLException.class)
                    .hasMessage("MISSING_COUNT");
        }
        verify(statement).setString(1, value);
        verify(data).close();
        verify(statement).close();
        verify(connection).close();
    }
}
