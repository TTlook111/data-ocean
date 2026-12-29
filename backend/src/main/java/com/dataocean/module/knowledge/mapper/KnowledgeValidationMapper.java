package com.dataocean.module.knowledge.mapper;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 持久化逐题运行、原始技术结果和独立人工裁定。
 */
public interface KnowledgeValidationMapper {

    /**
     * 每轮的固定候选、索引、发起人与派发凭据。
     */
    record Run(
            String id,
            long candidateId,
            String buildId,
            long requestedBy,
            long authenticationVersion,
            String operationCode,
            long connectionRevisionId,
            String state,
            String dispatchToken,
            LocalDateTime createdAt,
            Long recoveryPauseId,
            Long recoveryBindingId,
            long taskId,
            long sourceId) {

        /**
         * 通过验证编号和状态定位执行过程，派发凭据仅供当前租约核验。
         */
        @Override
        public final String toString() {
            return "Run[id=" + id + ", state=" + state + "]";
        }
    }

    /**
     * 实际冻结的审核题、执行人、技术结果与裁定快照。
     */
    record Question(
            long id,
            long testRevisionId,
            long testId,
            int revision,
            long executorId,
            Long authenticationVersion,
            String accessDigest,
            String content,
            String state,
            Long actualCount,
            String actualMetric,
            String observedChunks,
            String statementText,
            String failureCode,
            String decision,
            String reason,
            Long decidedBy,
            LocalDateTime decidedAt) {}

    /**
     * 记录后台运行，实际调度只处理已提交的事务。
     */
    void create(
            @Param("id") String id,
            @Param("candidate") long candidate,
            @Param("build") String build,
            @Param("actor") long actor,
            @Param("auth") long auth,
            @Param("operation") String operation,
            @Param("connection") long connection,
            @Param("pause") Long pause,
            @Param("binding") Long binding);

    /**
     * 原子切换当前运行与任务并发版本。
     */
    int activate(
            @Param("candidate") long candidate,
            @Param("build") String build,
            @Param("previous") String previous,
            @Param("run") String run);

    /**
     * 锁定候选冻结的题目并为本轮记录执行权限快照。
     */
    void addQuestion(
            @Param("id") long id,
            @Param("run") String run,
            @Param("test") long test,
            @Param("auth") Long auth,
            @Param("access") String access);

    /**
     * 执行人由审核事实确定，不能在验证请求中指定。
     */
    long executor(long revision);

    /**
     * 从固定修订回读题目，用写入独立表的裁定覆盖展示状态。
     */
    List<Question> questions(String run);

    /**
     * 原编号回读实际运行。
     */
    Run get(String id);

    /**
     * 查询同一任务的所有旧运行，供详情显示历史入口。
     */
    List<Run> history(long task);

    /**
     * 隔离任务历史仅回读同一次暂停与正式绑定的恢复运行。
     */
    List<Run> recoveryHistory(@Param("pause") long pause, @Param("binding") long binding);

    /**
     * 只领取具备持久派发资格的下一笔运行。
     */
    String next();

    /**
     * 保留短租约，多实例可以继续核实同一编号。
     */
    void reserve(@Param("id") String id, @Param("token") String token);

    /**
     * 等待工作者结果时只延后回读原编号。
     */
    void postpone(@Param("id") String id, @Param("token") String token);

    /**
     * 同一运行只允许取得一次真实外发输入。
     */
    int claimInput(String id);

    /**
     * 固定本题原始技术结果和实际回读证据。
     */
    void result(
            @Param("id") long id,
            @Param("state") String state,
            @Param("count") Long count,
            @Param("hits") String hits,
            @Param("statement") String statement,
            @Param("failure") String failure);

    /**
     * 按原运行行一次写入实际数值、召回章节和无参数模板，重复回报不会覆盖结论。
     */
    void metricResult(long id, String state, String actual, String hits, String statement, byte[] fingerprint);

    /**
     * 原始技术结果不修改，人工依据以独立记录保留。
     */
    void judge(
            @Param("id") long id,
            @Param("decision") String decision,
            @Param("reason") String reason,
            @Param("actor") long actor);

    /**
     * 保存本轮实际汇总结论。
     */
    void settle(@Param("id") String id, @Param("state") String state);

    /**
     * 只有仍挂在该候选上的运行才可以推进当前任务阶段。
     */
    int advance(@Param("candidate") long candidate, @Param("run") String run, @Param("state") String state);
}
