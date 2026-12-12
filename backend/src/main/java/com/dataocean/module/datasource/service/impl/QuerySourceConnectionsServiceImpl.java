package com.dataocean.module.datasource.service.impl;

import com.dataocean.module.datasource.mapper.DatasourceMapper;
import com.dataocean.module.datasource.service.QuerySourceConnections;
import com.dataocean.module.datasource.source.SourceConnection;
import com.dataocean.module.datasource.source.SourceJdbc;
import com.dataocean.module.datasource.source.SourceSecretCodec;

import java.sql.SQLException;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/**
 * 从同一固定修订读取连接配置、查询时限和凭据。
 */
@Service
@RequiredArgsConstructor
public class QuerySourceConnectionsServiceImpl implements QuerySourceConnections {

    /**
     * 按来源和固定修订查找连接配置及加密凭据。
     */
    private final DatasourceMapper sources;

    /**
     * 用本轮标识打开业务源连接，供执行和停止核实定位同一会话。
     */
    private final SourceJdbc jdbc;

    /**
     * 仅在建立连接前解密该修订的源账号凭据。
     */
    private final SourceSecretCodec cipher;

    /**
     * 读取固定修订的数据库类型与库名，供本轮选择 SQL 方言和限定查询范围。
     */
    @Override
    public Database database(long source, long configuration) {
        var config = sources.revision(source, configuration).configuration();
        return new Database(config.getDatabaseType(), config.getDatabaseName());
    }

    /**
     * 按固定修订打开带执行标识的连接，查询时限取源端配置与本轮剩余预算的较小值。
     */
    @Override
    public Opened open(long source, long configuration, int budgetSeconds, String marker) throws SQLException {
        var revision = sources.revision(source, configuration);
        var config = revision.configuration();
        var target = new SourceConnection(
                SourceConnection.Type.valueOf(config.getDatabaseType()),
                config.getHost(),
                config.getPort(),
                config.getDatabaseName(),
                config.getSchemas(),
                config.getAccount(),
                Math.min(budgetSeconds, revision.limits().getQueryTimeoutSeconds()));
        var credential = sources.credential(source, configuration);
        var password =
                cipher.decrypt(credential.ciphertext(), "datasource:credential:" + source, credential.keyVersion());
        return new Opened(target, jdbc.open(target, password, marker));
    }
}
