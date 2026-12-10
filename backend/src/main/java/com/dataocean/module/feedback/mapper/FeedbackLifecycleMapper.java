package com.dataocean.module.feedback.mapper;

import java.time.LocalDateTime;
import java.util.List;


/**
 * 事项关联、原问题补充与结案轮次的持久事实。
 */
public interface FeedbackLifecycleMapper {

    /**
     * 同一原事项下的原问和真实提问人。
     */
    record Origin(long issueId, String requestId, long recipientId, String recipientName, String origin) {}

    /**
     * 原事项中的一次补充记录。实际回复及人工处置分别留存。
     */
    record Supplement(
            String id,
            long issueId,
            String requestId,
            String prompt,
            String answer,
            LocalDateTime requestedAt,
            LocalDateTime answeredAt,
            String disposition,
            String dispositionReason,
            LocalDateTime disposedAt) {
        /**
         * 收到实际回复或人工处置后，该请求不再等待原提问人。
         */
        public boolean pending() {
            return answeredAt == null && disposedAt == null;
        }
    }

    /**
     * 主事项和直接成员各自的原问，自动缺口可能汇集同一提问人的多条问数。
     */
    List<Origin> origins(long issue);

    /**
     * 本人端按服务端原问关系定位原事项，不接收客户端传入的事项或收件人。
     */
    Origin ownOrigin(String request, long actor);

    /**
     * 只读回看当前关联事项，不折叠原始编号。
     */
    List<Long> members(long issue);

    /**
     * 在非空主事项锁下验证当前组内是否有仍被质疑的发布绑定。
     */
    boolean usedBinding(long issue, long binding);

    /**
     * 选择原问题时返回自己的补充记录，待回复优先。
     */
    List<Supplement> forRequest(String request);

    /**
     * 主事项收拢所有成员的待补充及近期回复，正文由服务层按原问题裁剪。
     */
    List<Supplement> forIssue(long issue);

    /**
     * 同一原问题同时只有一个待完成的补充请求。
     */
    Supplement pending(String request);

    /**
     * 定位确切的补充记录及其所属原事项，用于核对当前主从关系。
     */
    Supplement supplement(String id);

    /**
     * 请求补充和主动说明共用原问题关联，主动说明直接记录回复时间。
     */
    void appendSupplement(String id, long issue, String request, String prompt, String answer);

    /**
     * 回复和事项版本一次提交，旧请求或重复提交不能覆盖已收说明。
     */
    int answer(String id, String request, String answer);

    /**
     * 只处置仍然待回复的请求，与回复并发时只有一个动作能更新该记录。
     */
    int dispose(String id, long actor, String disposition, String reason);

    /**
     * 已结束请求的原问补充正文与反馈原因使用同一留存策略。
     */
    int purgeSupplements(LocalDateTime cutoff);

    /**
     * 证据范围变化使当前复验失效，原结果和记录仍可按原版本定位。
     */
    int advance(long issue, int version, boolean invalidate);

    /**
     * 同一主事项下只要还有一条待回复，就不能结束等待。
     */
    boolean groupWaiting(long issue);

    /**
     * 补齐后回到处理，结果仍可据实修订和复验。
     */
    void resumeHandling(long issue);

    /**
     * 保留从事项原阶段，解除关系时恢复办理。
     */
    int merge(long member, int version, long main);

    /**
     * 纠正关系后保持独立路由，已有自动去重事项继续接收新增线索。
     */
    int unmerge(long member, int version, long main);

    /**
     * 重开开启新轮次，旧结果和结案根据原版本保留。
     */
    int reopen(long issue, int version);

    /**
     * 关系事件同时保存原事项轮次及可追溯的关系另一端。
     */
    void activity(long issue, int version, long actor, String action, String note, Long related);
}
