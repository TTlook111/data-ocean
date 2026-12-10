package com.dataocean.module.datasource.service;

import com.dataocean.module.datasource.source.SourceConnection;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * 按固定来源修订提供查询所需的数据库信息和运行连接。
 */
public interface QuerySourceConnections {

    /**
     * 返回编译查询语句所需的数据库类型和名称。
     */
    Database database(long source, long configuration);

    /**
     * 按固定修订打开连接，由调用方关闭会话。
     */
    Opened open(long source, long configuration, int budgetSeconds, String marker) throws SQLException;

    /**
     * @param type 数据库方言标识
     * @param name 固定修订中的数据库名称
     */
    record Database(String type, String name) {}

    /**
     * @param target 用于本次连接的来源参数和时限
     * @param connection 已打开的源端会话
     */
    record Opened(SourceConnection target, Connection connection) {}
}
