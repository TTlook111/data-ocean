package com.dataocean.module.feedback.mapper;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.module.feedback.entity.vo.FeedbackLifecycleVO.NoticeRound;

import java.time.LocalDateTime;
import java.util.List;


/**
 * 站内回告与处理结果独立保存投递、可见及已读事实。
 */
public interface FeedbackNoticeMapper {

    /**
     * 站内提示只保存模板标识及确切收件人。
     */
    record Notice(
            String id,
            long issueId,
            int completionRound,
            long recipientId,
            String answerId,
            long sourceId,
            String template,
            String state,
            LocalDateTime createdAt,
            LocalDateTime sentAt,
            LocalDateTime readAt) {}

    /**
     * 接收与业务结案和 Outbox 同事务完成。
     */
    void append(Notice notice);

    /**
     * 固定本次回告涵盖的原问，后续纠正合并不会重写已送达历史。
     */
    void linkRequest(String notice, String request);

    /**
     * 同一回告在查看和投递时逐条核对该接收人的原问。
     */
    List<String> requests(String notice);

    /**
     * 回告记录用当期完成轮次，后续办理不改写既往消息。
     */
    Notice latest(long issue);

    /**
     * 重开后继续显示此前各轮的实际送达和已读状态。
     */
    List<NoticeRound> rounds(long issue);

    /**
     * 按派发事件的安全编号串行化站内副作用。
     */
    Notice lock(String id);

    /**
     * 结案事实先落库，后确认站内可见与不可投递情况。
     */
    int deliver(String id, String state);

    /**
     * 产品内收件箱只分页读取本人的已交付回告。
     */
    IPage<Notice> list(Page<Notice> page, long recipient);

    /**
     * 原回答快速定位只返回仍可读取的最新回告。
     */
    Notice forAnswer(long recipient, String answer);

    /**
     * 已读写入只能用当前接收人，重发保留第一次阅读时间。
     */
    int read(String id, long recipient);

    /**
     * 检查已读回放和当前归属，未知消息返回缺失。
     */
    Notice own(String id, long recipient);
}
