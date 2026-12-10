package com.dataocean.module.governance.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 记录真实读取轮次、预算消耗和非敏感回执。
 */
public interface GovernanceSampleMapper {

    /**
     * 回查读取轮次，用于预算和失败接管判断。
     */
    List<Attempt> attempts(String request);

    /**
     * 实际访问业务源前持久保留一次尝试。
     */
    void reserve(
            @Param("request") String request,
            @Param("attempt") int attempt,
            @Param("field") long field,
            @Param("reason") String reason,
            @Param("sql") String sql);

    /**
     * 只将真实完成或失败的执行更新为终态。
     */
    int finish(
            @Param("request") String request,
            @Param("attempt") int attempt,
            @Param("status") String status,
            @Param("rows") int rows);

    /**
     * @param attempt 实际访问尝试次序
     * @param fieldId 读取的稳定字段编号
     * @param status 运行、成功、失败或拒绝
     * @param returnedRows 从源端实际返回的行数
     * @param reason 需要辅助读取的缺口类型
     * @param statementSql 固定的带参数只读语句
     */
    record Attempt(int attempt, long fieldId, String status, int returnedRows, String reason, String statementSql) {

        /**
         * 区分实际交给工作者的样本和只用于记账的丢弃行数。
         */
        public boolean delivered() {
            return "SUCCEEDED".equals(status) && returnedRows > 0;
        }
    }
}
