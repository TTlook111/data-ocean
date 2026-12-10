package com.dataocean.module.datasource.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Param;

import lombok.Data;

/**
 * 保存不可变连接配置修订及其复合键 Schema 成员。
 */
public interface DatasourceConfigurationMapper {

    /**
     * 读取指定来源下的修订及当前源名称。
     */
    RevisionData revision(@Param("source") long source, @Param("revision") long revision);

    /**
     * 按同一来源和本页所引用的非空配置编号批量读取修订。
     */
    List<RevisionData> revisions(@Param("source") long source, @Param("ids") List<Long> ids);

    /**
     * 按原顺序读取所属来源的配置 Schema。
     */
    List<String> schemas(@Param("source") long source, @Param("revision") long revision);

    /**
     * 批量读取本次修订的 Schema，按配置内原有顺序排列。
     */
    List<RevisionSchema> revisionSchemas(@Param("source") long source, @Param("ids") List<Long> ids);

    /**
     * 批量读取配置时的 Schema 投影。
     *
     * @param revisionId Schema 所属连接修订编号
     * @param schemaName 配置保存的原始 Schema 名称
     */
    record RevisionSchema(long revisionId, String schemaName) {}

    /**
     * 写入固定配置并用数据库时钟生成创建时间，回填修订编号。
     */
    int create(RevisionData row);

    /**
     * 在同一配置修订下保存原 Schema 名、字节身份和显示顺序。
     */
    int addSchema(
            @Param("revision") long revision,
            @Param("name") String name,
            @Param("key") byte[] key,
            @Param("ordinal") int ordinal);

    /**
     * 配置修订的 SQL 读写数据，包含详情所需的来源名称投影。
     */
    @Data
    class RevisionData {

        /**
         * 配置修订编号，由数据库生成并回填。
         */
        private Long id;

        /**
         * 本修订所属的数据源。
         */
        private long sourceId;

        /**
         * 数据源内部的修订序号。
         */
        private int revision;

        /**
         * 关联数据源的当前展示名称，仅供读取投影。
         */
        private String sourceLabel;

        /**
         * 数据库适配器类型。
         */
        private String databaseType;

        /**
         * 经过连接策略核验的主机名。
         */
        private String host;

        /**
         * 源数据库连接端口。
         */
        private Integer port;

        /**
         * 源数据库名称。
         */
        private String databaseName;

        /**
         * 执行平台只读访问的账号名。
         */
        private String account;

        /**
         * 本修订固定使用的凭据版本。
         */
        private Long credentialRevisionId;

        /**
         * 业务用途说明。
         */
        private String purpose;

        /**
         * 技术联系人编号，使用十进制文本。
         */
        private String technicalContactId;

        /**
         * 业务联系人编号，使用十进制文本。
         */
        private String businessContactId;

        /**
         * 连接数上限。
         */
        private Integer maxConnections;

        /**
         * 采集并发上限。
         */
        private Integer collectionConcurrency;

        /**
         * 允许的重试次数。
         */
        private Integer retryLimit;

        /**
         * 采集执行期限，单位为秒。
         */
        private Integer taskTimeoutSeconds;

        /**
         * 单次查询期限，单位为秒。
         */
        private Integer queryTimeoutSeconds;

        /**
         * 只读查询的最大返回行数。
         */
        private Integer rowLimit;

        /**
         * 定时采集周期，单位为小时。
         */
        private Integer syncHours;

        /**
         * 开始时点距业务日零点的分钟数。
         */
        private int windowStartMinute;

        /**
         * 结束时点距业务日零点的分钟数。
         */
        private int windowEndMinute;

        /**
         * 配置经核验的固定采集范围摘要。
         */
        private byte[] scopeKey;

        /**
         * 创建此修订的操作主体编号。
         */
        private Long createdBy;
    }
}
