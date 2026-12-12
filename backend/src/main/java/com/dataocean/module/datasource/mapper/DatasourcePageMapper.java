package com.dataocean.module.datasource.mapper;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.module.datasource.mapper.CatalogMapper.LostAccess;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 平台库跨表列表的显式投影，由现有分页插件负责分页 SQL。
 */
public interface DatasourcePageMapper {

    /**
     * 读取真实来源概况列表，排序列由调用处白名单设置。
     */
    Page<SourceSummary> sourcePage(
            Page<SourceSummary> page,
            @Param("name") String name,
            @Param("type") String type,
            @Param("contact") String contact,
            @Param("lifecycle") String lifecycle);

    /**
     * 统计符合来源列表条件的记录。
     */
    long sourceCount(
            @Param("name") String name,
            @Param("type") String type,
            @Param("contact") String contact,
            @Param("lifecycle") String lifecycle);

    /**
     * 读取单个来源的同口径概况。
     */
    SourceSummary sourceSummary(@Param("source") long source);

    /**
     * 读取成功目录中的可披露观测，按限定名称和观察编号稳定排序。
     */
    Page<CatalogRow> catalogPage(
            Page<CatalogRow> page,
            @Param("source") long source,
            @Param("snapshot") long snapshot,
            @Param("configuration") long configuration,
            @Param("keyword") String keyword,
            @Param("type") String type,
            @Param("state") String state);

    /**
     * 统计同样的成功快照和当前可读 Schema 内对象。
     */
    long catalogCount(
            @Param("source") long source,
            @Param("snapshot") long snapshot,
            @Param("configuration") long configuration,
            @Param("keyword") String keyword,
            @Param("type") String type,
            @Param("state") String state);

    /**
     * 内部读取指定快照的完整成员，支持尚处于候选状态的快照。
     */
    List<CatalogRow> catalogMembers(@Param("snapshot") long snapshot);

    /**
     * 仅在源和成功快照范围内查成员，按调用语义使用观察或稳定对象编号。
     */
    CatalogRow catalogObject(
            @Param("source") long source,
            @Param("snapshot") Long snapshot,
            @Param("object") long object,
            @Param("configuration") long configuration,
            @Param("useCurrentScope") boolean useCurrentScope,
            @Param("observed") boolean observed);

    /**
     * 只在指定源的成功快照中定位待核实变化的观察编号。
     */
    Long currentIdentityObservation(
            @Param("source") long source, @Param("snapshot") long snapshot, @Param("change") long change);

    /**
     * 读取同一可比较范围仍未证实删除的原访问丢失记录。
     */
    List<LostAccess> unresolvedAccess(@Param("source") long source, @Param("snapshot") long candidate);

    /**
     * 读取结构变化记录，最新发现优先。
     */
    Page<ChangeProjection> changePage(
            Page<ChangeProjection> page,
            @Param("source") long source,
            @Param("word") String word,
            @Param("type") String type,
            @Param("stage") String stage,
            @Param("from") LocalDateTime from,
            @Param("until") LocalDateTime until,
            @Param("object") Long object,
            @Param("task") String task);

    /**
     * 对相同变化查询统计总数。
     */
    long changeCount(
            @Param("source") long source,
            @Param("word") String word,
            @Param("type") String type,
            @Param("stage") String stage,
            @Param("from") LocalDateTime from,
            @Param("until") LocalDateTime until,
            @Param("object") Long object,
            @Param("task") String task);

    /**
     * 按来源和编号读取已记录变化。
     */
    ChangeProjection changeDetail(@Param("source") long source, @Param("id") long id);

    /**
     * 在结构核实事务中锁住变化及其查询关联。
     */
    ChangeProjection lockChange(@Param("source") long source, @Param("id") long id);

    /**
     * 来源概要的原始数据库投影，时间列以平台库 UTC 本地时间映射。
     *
     * @param id 数据源编号
     * @param name 数据源展示名
     * @param lifecycle 当前生命周期
     * @param version 当前配置版本
     * @param databaseType 生效配置的数据库类型
     * @param technicalContact 技术联系人显示名
     * @param detectedVersion 最近通过安全检查的数据库版本
     * @param latestState 最近接收的采集任务状态
     * @param latestEnd 最近接收的采集任务结束时间
     * @param committedAt 当前目录成功快照提交时间
     */
    record SourceSummary(
            long id,
            String name,
            String lifecycle,
            int version,
            String databaseType,
            String technicalContact,
            String detectedVersion,
            String latestState,
            LocalDateTime latestEnd,
            LocalDateTime committedAt) {}

    /**
     * 目录观察的原始投影，结构正文在调用方按当前领域模型解码。
     *
     * @param id 观察编号
     * @param snapshotId 观察所属快照
     * @param effectiveObjectId 核实后实际有效的对象身份
     * @param effectiveRevisionId 核实后实际有效的结构修订
     * @param identityChangeId 待核实的身份变化
     * @param objectPathKey 同一快照内的限定路径摘要
     * @param definitionDigest 实际结构摘要
     * @param candidateStructure 原始结构的 JSON 正文
     * @param committedAt 成功快照提交时间
     * @param accessChangeId 仅当前目录补入的原观察携带访问丢失编号
     */
    record CatalogRow(
            long id,
            long snapshotId,
            Long effectiveObjectId,
            Long effectiveRevisionId,
            Long identityChangeId,
            byte[] objectPathKey,
            byte[] definitionDigest,
            String candidateStructure,
            LocalDateTime committedAt,
            Long accessChangeId) {}

    /**
     * 变化、原始观察及人工核实快照的联合投影。
     *
     * @param id 变化记录编号
     * @param sourceId 变化所属数据源
     * @param discoveryTaskId 发现此变化的采集任务
     * @param targetPath 前后观察中的实际限定路径
     * @param changeType 变化类别
     * @param attributeKind 具体的结构属性
     * @param discoveredAt 数据库发现时间
     * @param factState 变化事实的确认状态
     * @param stage 当前处理阶段
     * @param version 当前变化修订
     * @param successorChangeId 后续取代本记录的变化编号
     * @param beforeValue 变更前 JSON 值
     * @param afterValue 变更后 JSON 值
     * @param evidence 留存的结构证据
     * @param decision 对当前变化版本最近一次核实的决定
     * @param actorId 最近核实的操作者编号
     * @param evidenceText 人工核实的依据说明
     * @param reviewedAt 核实提交时间
     * @param beforeObservationId 变化前的实际观察
     * @param afterObservationId 变化后的实际观察
     * @param comparisonObjectId 用于对比的原稳定对象
     */
    record ChangeProjection(
            long id,
            long sourceId,
            String discoveryTaskId,
            String targetPath,
            String changeType,
            String attributeKind,
            LocalDateTime discoveredAt,
            String factState,
            String stage,
            int version,
            Long successorChangeId,
            String beforeValue,
            String afterValue,
            String evidence,
            String decision,
            String actorId,
            String evidenceText,
            LocalDateTime reviewedAt,
            Long beforeObservationId,
            Long afterObservationId,
            Long comparisonObjectId) {}
}
