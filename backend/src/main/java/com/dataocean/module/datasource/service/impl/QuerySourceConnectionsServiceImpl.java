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

    private final DatasourceMapper sources;
    private final SourceJdbc jdbc;
    private final SourceSecretCodec cipher;

    @Override
    public Database database(long source, long configuration) {
        var config = sources.revision(source, configuration).configuration();
        return new Database(config.getDatabaseType(), config.getDatabaseName());
    }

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
