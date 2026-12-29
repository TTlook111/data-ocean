package com.dataocean.module.knowledge.mapper;

import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;

import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 逐题关联隔离问数与固定规则验证，候选身份只能由服务端已登记的真实轮次取得。
 */
public interface KnowledgeQueryCheckMapper {

    /**
     * 当前题目的独立验收状态和实际轮次号。
     */
    record Check(long questionId, String requestId, String state, String outcome, byte[] referenceFingerprint) {}

    /**
     * 只写首次受理的轮次，不允许覆盖未知的执行结果。
     */
    void start(@Param("question") long question, @Param("request") String request);

    /**
     * 从受理关系取得同一执行人的候选绑定，不读取参考答案。
     */
    Binding candidate(@Param("source") long source, @Param("request") String request, @Param("actor") long actor);

    /**
     * 一个运行内的每道题都必须留下独立的验证记录。
     */
    List<Check> checks(String run);

    /**
     * 锁定已等待到核对时间的一次运行。
     */
    String next();

    /**
     * 将仍在问数的运行移到本轮已到期任务之后。
     */
    void defer(String run);

    /**
     * 仅从待执行推进至固定结论。
     */
    int finish(@Param("id") long id, @Param("state") String state, @Param("outcome") String outcome);
}
