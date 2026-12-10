package com.dataocean.module.datasource.catalog;

/**
 * 共用目录查询中，已核实的表身份始终随原快照观察一同读取。
 */
public final class CatalogObservationSql {
    /**
     * 来源列表与治理投影共用的快照、观察和身份核实关联。
     */
    public static final String OBSERVATION_JOINS =
            """
            FROM ds_snapshot_object o JOIN ds_snapshot s ON s.id=o.snapshot_id
            LEFT JOIN ds_change_review r ON r.change_id=o.identity_change_id AND r.resolved_object_id IS NOT NULL
            """;

    /**
     * SQL 片段无需实例状态。
     */
    private CatalogObservationSql() {}
}
