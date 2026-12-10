package com.dataocean.module.datasource.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataocean.module.datasource.entity.po.DatasourceCredentialPO;
import com.dataocean.module.datasource.mapper.DatasourceMapper.CredentialRow;

import org.apache.ibatis.annotations.Param;

/**
 * 提供 DatasourceCredentialPO 对应单表的持久化操作。
 */
public interface DatasourceCredentialMapper extends BaseMapper<DatasourceCredentialPO> {

    /**
     * 使用数据库时钟写入不可变凭据，并通过 JDBC 生成键返回修订编号。
     */
    int create(DatasourceCredentialPO credential);

    /**
     * 按同源配置修订读取已绑定凭据，防止凭据跨来源匹配。
     */
    CredentialRow forConfiguration(@Param("source") long source, @Param("revision") long revision);

    /**
     * 退役且停止确认后解除密文，保留历史快照关联要求的修订身份。
     */
    int eraseRetired(long source);
}
