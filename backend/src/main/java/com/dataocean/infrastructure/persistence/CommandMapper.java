package com.dataocean.infrastructure.persistence;

import org.apache.ibatis.annotations.Param;

/**
 * 公共契约的持久化适配，业务状态和权限由所属服务核验。
 */
public interface CommandMapper {

    /**
     * 按稳定标识读取当前记录，由所属服务继续校验可见性和状态。
     */
    CommandPO find(
            @Param("actor") String actor, @Param("operation") String operation, @Param("command") String command);

    /**
     * 在所属业务事务内保存明确类型记录。
     */
    int insert(
            @Param("actor") long actor,
            @Param("operation") String operation,
            @Param("command") String command,
            @Param("fingerprint") byte[] fingerprint);

    /**
     * 在业务成功后将同主体原命令更新为已提交并保存安全目标引用。
     */
    int complete(
            @Param("actor") long actor,
            @Param("operation") String operation,
            @Param("command") String command,
            @Param("result") String result);
}
