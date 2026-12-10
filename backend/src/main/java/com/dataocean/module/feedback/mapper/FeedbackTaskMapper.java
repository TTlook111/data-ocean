package com.dataocean.module.feedback.mapper;

import com.dataocean.module.feedback.mapper.FeedbackMapper.Activity;

import java.time.LocalDateTime;
import java.util.List;


/**
 * 事项任务及其当前处理事实，写操作由主事项行锁串行。
 */
public interface FeedbackTaskMapper {

    /**
     * 同一事项下独立分派、核查、提交和复验的任务投影。
     */
    record Task(
            /**
             * 任务所属的主事项。
             */
            long issueId,
            /**
             * 事项内的稳定任务编号。
             */
            int taskId,
            /**
             * 办理所沿用的治理或技术路径。
             */
            String direction,
            /**
             * 当前可提交本任务结果的负责人。
             */
            long assigneeId,
            /**
             * 详情中用于识别处理人的显示名称。
             */
            String assigneeName,
            /**
             * 分派时指定的任务范围，返回前检查证据权限。
             */
            String scopeText,
            /**
             * 决定办理义务的当期任务状态。
             */
            String status,
            /**
             * 当前负责人是否记录本轮核查。
             */
            boolean reviewed,
            /**
             * 当期处理结果在事项台账中所处的版本。
             */
            Integer resultVersion,
            /**
             * 当期人工复验在事项台账中所处的版本。
             */
            Integer verificationVersion,
            /**
             * 任务范围最近变化的 UTC 时间，治理复验必须在此后启动。
             */
            LocalDateTime recheckAfter,
            /**
             * 等待修复生效、源系统修正或同步时保留责任，但不列为当前待办。
             */
            boolean waitingExternal) {}

    /**
     * 详情和写事务使用相同的任务投影。写操作在主事项锁内使用读已提交，避免空任务范围的间隙锁影响其他事项。
     */
    List<Task> list(long issue, boolean lock);

    /**
     * 已取消任务仍待接续的实际影响。
     */
    record RemainingImpact(int taskId, String note) {}

    /**
     * 在主事项锁内按同一任务记录剩余影响，接续成功后清空。
     */
    void setRemainingImpact(long issue, int task, String note);

    /**
     * 回读本事项需要负责人接续的影响。
     */
    List<RemainingImpact> remainingImpacts(long issue);

    /**
     * 取消后的剩余影响由反馈负责人接续，纳入本人待办。
     */
    List<Long> remainingImpactTodos(long actor, List<Long> sources);

    /**
     * @param issueId 当前分页中的反馈事项
     * @param kind 办理入口类型
     * @param taskId 所属事项内的任务编号
     */
    record TaskTodo(long issueId, String kind, int taskId) {}

    /**
     * 一次回读当前页本人的关联工作，复验资格仍由业务服务判断。
     */
    List<TaskTodo> pageTodos(
            List<Long> issues, long actor, boolean canProcess, boolean canAssign, List<Long> checkSources);

    /**
     * 从事项台账取得每条任务当期的跟进内容。
     */
    record Progress(
            /**
             * 当前事项内的任务编号。
             */
            int taskId,
            /**
             * 已做工作，证据受限时为空。
             */
            String workDone,
            /**
             * 下一步安排，证据受限时为空。
             */
            String nextStep) {}

    /**
     * 只在任务最新的非核查动作仍是跟进时返回正文。按本轮查找，与事项历史显示条数无关。
     */
    List<Progress> currentProgress(long issue, boolean includeText);

    /**
     * 建立独立任务，既有单任务的结果可按原版本带入。
     */
    void insert(Task task);

    /**
     * 转派、退出和复验失败更新当期快照，不删除历史处理记录。
     */
    void update(
            Task task,
            long assignee,
            String status,
            boolean reviewed,
            Integer result,
            Integer verification,
            boolean waitingExternal);

    /**
     * 任务范围或处理结果变化时使所有旧复验失效，历史按原版本保留。
     */
    void invalidate(long issue);

    /**
     * 推进主事项版本和阶段，清理原单任务的当前引用。
     */
    int advance(long issue, int version, String status);

    /**
     * 将任务动作附在主事项台账，编号用于区分同方向任务。
     */
    void appendActivity(Activity event, int task);

    /**
     * 重开后在办任务从本轮核查重新开始，退出任务和历史结果不变。
     */
    void reopen(long issue);
}
