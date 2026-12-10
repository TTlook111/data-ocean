package com.dataocean.module.query.mapper;

import java.time.LocalDateTime;
import java.util.List;


/**
 * 解释可失败和再次生成，查询结果事实由原请求独立维护。
 */
public interface QueryExplanationMapper {

    /**
     * 独立解释修订的内部状态。
     */
    record Explanation(
            String requestId,
            int revision,
            String commandId,
            String status,
            String text,
            Long modelRevisionId,
            String failureCode,
            LocalDateTime leaseUntil,
            LocalDateTime createdAt,
            LocalDateTime updatedAt) {}

    /**
     * 当前页面只读最新修订。
     */
    Explanation latest(String id);

    /**
     * 只读取反馈发生前已经交付的说明，后续补写的新解释不冒充原回答。
     */
    String completedTextAt(String id, LocalDateTime at);

    /**
     * 相同解释命令在任何时刻都返回原修订。
     */
    Explanation byCommand(String id, String command);

    /**
     * 在事务内与结果或手动重试命令同时接收。
     */
    void add(String id, int revision, String command, String status);

    /**
     * 可信序列的计算说明与结果在同一事务交付，不登记模型调用。
     */
    void addCompleted(String id, String text);

    /**
     * 仅寻找候选，领取前按请求在先、解释在后的顺序锁定。
     */
    List<Explanation> candidates();

    /**
     * 请求行已经锁定后，读取该解释的当前真实状态。
     */
    Explanation lock(String id, int revision);

    /**
     * 绑定独立修订模型和租约，网络或进程未知时只保留失败。
     */
    int claim(String id, int revision, Long model);

    /**
     * 只接受同一实际解释修订的结果。
     */
    int finish(String id, int revision, String status, String text, String code);

    /**
     * 用户停止解释不改写已交付结果、时间或 SQL 执行编号。
     */
    void stop(String id);

    /**
     * 中断或过期解释可以由用户明确开启新修订。
     */
    void expire();
}
