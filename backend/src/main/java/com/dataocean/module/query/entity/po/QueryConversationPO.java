package com.dataocean.module.query.entity.po;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;

/**
 * 保存问数会话和最新轮次位置。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("qry_conversation")
public class QueryConversationPO {

    /**
     * 稳定会话编号。
     */
    @TableId(type = IdType.INPUT)
    private String id;

    /**
     * 拥有会话的账号编号。
     */
    private long userId;

    /**
     * 对话所属的唯一数据源。
     */
    private long sourceId;

    /**
     * 通过首轮问题生成的受控长度标题。
     */
    @ToString.Exclude
    private String title;

    /**
     * 最近一次实际受理的轮次编号。
     */
    private String latestRequestId;

    /**
     * 首轮受理时的数据库 UTC 时间。
     */
    private LocalDateTime createdAt;

    /**
     * 最新轮次移动到对话时的数据库 UTC 时间。
     */
    private LocalDateTime updatedAt;
}
