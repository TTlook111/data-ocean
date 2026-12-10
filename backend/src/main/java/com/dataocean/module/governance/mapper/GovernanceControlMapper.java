package com.dataocean.module.governance.mapper;

import org.apache.ibatis.annotations.Param;

/**
 * 按稳定条目维护权威使用限制及追加式原因。
 */
public interface GovernanceControlMapper {

    /**
     * 对象级限制覆盖本表的所有字段，字段级限制只匹配当前字段。
     */
    boolean blocked(
            @Param("source") long source,
            @Param("object") long object,
            @Param("kind") String kind,
            @Param("target") long target);

    /**
     * 来源防重与当前状态分开记录，允许多个独立风险保留其各自证据。
     */
    boolean recorded(@Param("item") long item, @Param("change") long change);

    /**
     * 锁源后推进该对象限制版本。
     */
    int forbid(long item);

    /**
     * 读取刚登记的权威限制修订。
     */
    int version(long item);

    /**
     * 同事务追加本次使用控制的审计原因。
     */
    int event(
            @Param("item") long item,
            @Param("version") int version,
            @Param("code") String code,
            @Param("reason") String reason,
            @Param("change") Long change,
            @Param("command") String command,
            @Param("actor") Long actor);
}
