package com.dataocean.module.query.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.module.query.entity.po.QueryConversationPO;

import java.util.List;

/**
 * 对话只用于拥有者同源的轮次导航与上下文边界。
 */
public interface QueryConversationMapper extends BaseMapper<QueryConversationPO> {

    /**
     * 对话标题的数据库字符数上限。
     */
    int TITLE_LIMIT = 120;

    /**
     * 回看仅提供最近的有限对话。
     */
    String HISTORY_LIMIT_SQL = "LIMIT 40";

    /**
     * 在事务内锁定对话，串行接受同源轮次。
     */
    QueryConversationPO lock(String id);

    /**
     * 按已经核验的账号和来源读取最近对话。
     */
    default List<QueryConversationPO> history(long user, long source) {
        return selectList(Wrappers.<QueryConversationPO>lambdaQuery()
                .eq(QueryConversationPO::getUserId, user)
                .eq(QueryConversationPO::getSourceId, source)
                .orderByDesc(QueryConversationPO::getUpdatedAt, QueryConversationPO::getId)
                .last(HISTORY_LIMIT_SQL));
    }

    /**
     * 账号、来源和字面关键词均在分页前限定，百分号和下划线不作为通配符。
     */
    default Page<QueryConversationPO> search(Page<QueryConversationPO> page, long user, long source, String keyword) {
        return selectPage(
                page,
                Wrappers.<QueryConversationPO>lambdaQuery()
                        .eq(QueryConversationPO::getUserId, user)
                        .eq(QueryConversationPO::getSourceId, source)
                        .apply("LOCATE({0}, title) > 0", keyword)
                        .orderByDesc(QueryConversationPO::getUpdatedAt, QueryConversationPO::getId));
    }

    /**
     * 在新对话受理时创建首轮位置，数据库初始化时间。
     */
    default void create(String id, long user, long source, String title, String request) {
        // 以 Unicode 字符缩短标题，保留原数据库 LEFT 的字符数语义。
        int characters = Math.min(TITLE_LIMIT, title.codePointCount(0, title.length()));
        var row = new QueryConversationPO();
        row.setId(id);
        row.setUserId(user);
        row.setSourceId(source);
        row.setTitle(title.substring(0, title.offsetByCodePoints(0, characters)));
        row.setLatestRequestId(request);
        insert(row);
    }

    /**
     * 在已锁定对话受理新轮次后移动最新位置。
     */
    default void use(String id, String request) {
        update(Wrappers.<QueryConversationPO>lambdaUpdate()
                .eq(QueryConversationPO::getId, id)
                .set(QueryConversationPO::getLatestRequestId, request)
                .setSql("updated_at=UTC_TIMESTAMP(3)"));
    }

    /**
     * 读取同一对话的轮次导航摘要。
     */
    List<QueryRequestMapper.History> turns(String conversation);
}
