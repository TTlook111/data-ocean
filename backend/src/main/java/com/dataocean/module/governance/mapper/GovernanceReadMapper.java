package com.dataocean.module.governance.mapper;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.module.governance.entity.po.GovernanceEvidencePO;
import com.dataocean.module.governance.entity.po.GovernanceItemPO;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 将 B 批成功目录和治理事实合并为工作台的一致分页投影。
 */
public interface GovernanceReadMapper {

    /**
     * 在数据库按一致条件筛选和分页，排序只接收服务端参数。
     */
    Page<Table> tables(
            Page<Table> page,
            @Param("source") long source,
            @Param("snapshot") long snapshot,
            @Param("configuration") long configuration,
            @Param("drafts") boolean drafts,
            @Param("word") String word,
            @Param("progress") String progress,
            @Param("pendingImpact") Boolean pendingImpact,
            @Param("pendingKind") String pendingKind,
            @Param("ascending") boolean ascending);

    /**
     * 当前字段导航与审核状态在同一结构修订内计算。
     */
    Page<Column> columns(
            Page<Column> page,
            @Param("source") long source,
            @Param("object") long object,
            @Param("revision") long revision,
            @Param("word") String word,
            @Param("state") String state);

    /**
     * 按当前草稿与最后确认仍实际采用的资料反查，历史引用不生成新工作。
     */
    List<GovernanceEvidencePO> currentNoteReferences(@Param("source") long source, @Param("note") long note);

    /**
     * 当前定义已采用的建议实际取用资料，但没有可以定位影响的确切引用。
     */
    boolean hasUnmappedNoteUse(@Param("source") long source, @Param("note") long note);

    /**
     * 结构变化沿已确认对象或字段的显式引用定向传播。
     */
    List<GovernanceItemPO> structuralDependents(
            @Param("source") long source, @Param("object") long object, @Param("column") Long column);

    /**
     * 同一对象的已治理条目，移除表时仍保留各字段历史。
     */
    List<GovernanceItemPO> items(@Param("source") long source, @Param("object") long object);

    /**
     * 以追加内容或确认的实际发生时间提供统一的历史页。
     */
    Page<History> history(Page<History> page, @Param("item") long item, @Param("revision") Integer revision);

    /**
     * 工作台一行表的实际结构和治理汇总。
     *
     * @param observationId 成功观察编号
     * @param objectId 对象稳定身份，未核实时为空
     * @param generation 对象世代
     * @param namespace 数据库目录或 Schema
     * @param name 源对象名称
     * @param objectType 来源对象类型
     * @param sourceComment 来源原注释
     * @param businessName 可披露的治理名称
     * @param purpose 可披露的治理用途
     * @param totalCount 当前对象和字段的必要项数
     * @param confirmedCount 当前已经有效确认的项数
     * @param tableConfirmed 表说明是否已完成治理
     * @param hasPendingImpact 是否存在来源复核
     * @param sourcePending 当前表存在待核实事实
     * @param progress 表及字段的实际进度
     */
    record Table(
            long observationId,
            Long objectId,
            Integer generation,
            String namespace,
            String name,
            String objectType,
            String sourceComment,
            String businessName,
            String purpose,
            int totalCount,
            int confirmedCount,
            boolean tableConfirmed,
            boolean hasPendingImpact,
            boolean sourcePending,
            String progress) {}

    /**
     * 同一结构修订下的字段和当前完成情况。
     *
     * @param columnId 稳定字段编号
     * @param revisionId 字段结构修订
     * @param name 字段源端名称
     * @param nativeType 原生类型
     * @param nullable 是否允许空值
     * @param sourceComment 原注释
     * @param pendingReview 有来源复核待处理
     * @param blocked 当前禁止使用
     * @param state 当前归一的治理状态
     */
    record Column(
            long columnId,
            long revisionId,
            String name,
            String nativeType,
            boolean nullable,
            String sourceComment,
            boolean pendingReview,
            boolean blocked,
            String state) {}

    /**
     * 从两个独立时间序列整理的历史记录。
     *
     * @param kind 实际记录类型
     * @param id 来源事件编号
     * @param itemId 历史稳定条目
     * @param revisionId 当时采用的内容修订
     * @param revision 业务修订序号
     * @param previousRevisionId 实际前修订
     * @param actor 保存或确认的操作者
     * @param occurredAt 实际操作时刻
     * @param action 确认或移除动作
     * @param snapshotId 结构依据的快照
     * @param objectRevisionId 结构依据的对象修订
     * @param columnRevisionId 结构依据的字段修订
     */
    record History(
            String kind,
            long id,
            long itemId,
            Long revisionId,
            Integer revision,
            Long previousRevisionId,
            long actor,
            LocalDateTime occurredAt,
            String action,
            long snapshotId,
            long objectRevisionId,
            Long columnRevisionId) {}
}
