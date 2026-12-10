package com.dataocean.module.knowledge.mapper;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 保存一次业务发布的真实范围与对原批次的整个回退。
 */
public interface KnowledgePublicationBatchMapper {

    /**
     * @param id 原批次编号
     * @param verifiedAt 整批正式发布核实时间
     */
    record Batch(long id, LocalDateTime verifiedAt) {}

    /**
     * @param id 原回退办理编号
     * @param actorId 确认回退的实际操作者
     * @param reason 此次业务回退依据
     * @param createdAt 已提交切换时间
     * @param verifiedAt 实际核实完成时间
     */
    record Rollback(long id, long actorId, String reason, LocalDateTime createdAt, LocalDateTime verifiedAt) {}

    /**
     * 新发布批次同实际指针事务保存。
     */
    void create(
            @Param("id") long id,
            @Param("source") long source,
            @Param("actor") long actor,
            @Param("command") String command);

    /**
     * 只固定已写入的实际成员。
     */
    void add(@Param("batch") long batch, @Param("binding") long binding);

    /**
     * 任一成员均可定位原发布范围。
     */
    Long forBinding(long binding);

    /**
     * 读取当前源的原发布批次。
     */
    Batch get(@Param("source") long source, @Param("batch") long batch);

    /**
     * 按同一发布顺序读回实际冻结成员。
     */
    List<Long> members(long batch);

    /**
     * 所有成员实际索引和指针通过后才写核实时间。
     */
    int verify(long batch);

    /**
     * 同一批次只记录一次正式回退。
     */
    void rollback(
            @Param("id") long id,
            @Param("batch") long batch,
            @Param("actor") long actor,
            @Param("command") String command,
            @Param("reason") String reason);

    /**
     * 读取原办理的切换、依据和已核实证明。
     */
    Rollback rolled(long batch);

    /**
     * 原问题版本和已恢复的上一版均可回看最近一次实际回退。
     */
    Long latestRollbackBatch(@Param("source") long source, @Param("binding") long binding);

    /**
     * 核实只完成原回退，不再改动指针。
     */
    int verifyRollback(long id);

    /**
     * 回退结果尚未核实时不让其他命令覆盖、不放行普通问数。
     */
    boolean rollbackPending(long scope);
}
