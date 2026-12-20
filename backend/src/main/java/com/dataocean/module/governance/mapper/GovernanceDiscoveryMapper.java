package com.dataocean.module.governance.mapper;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import org.apache.ibatis.annotations.Param;

/**
 * 持久化候选固定身份、关联对象与逐次审核修订。
 */
public interface GovernanceDiscoveryMapper {

    /**
     * @param id 稳定候选 ID
     * @param requestId 原发现任务
     * @param sourceId 归属源
     * @param objectId 原发现使用的表
     * @param kind 关联或指标
     * @param snapshotId 发现所用目录
     * @param evidence 原发现确切依据
     * @param version 当前草稿或审核版本
     * @param state 当前状态
     * @param content 类型化定义内容
     * @param dependencies 审核时固定的版本
     * @param usedBusinessNotes 原任务是否实际将业务资料送入模型
     * @param usedSamples 原任务是否把实际样本交给工作者
     */
    record Candidate(
            long id,
            String requestId,
            long sourceId,
            long objectId,
            String kind,
            long snapshotId,
            String evidence,
            int version,
            String state,
            String content,
            String dependencies,
            boolean usedBusinessNotes,
            boolean usedSamples) {}

    /**
     * 对同源表的候选作稳定分页，关联两端读取同一条记录。
     */
    Page<Candidate> list(
            Page<Candidate> page,
            @Param("source") long source,
            @Param("object") long object,
            @Param("kind") String kind,
            @Param("state") String state);

    /**
     * 源锁内只允许办理当前页面确切归属的候选。
     */
    Candidate lock(@Param("source") long source, @Param("object") long object, @Param("id") long id);

    /**
     * 按页面所在关系端读取，不占用候选写锁。
     */
    Candidate readForObject(@Param("source") long source, @Param("object") long object, @Param("id") long id);

    /**
     * 供知识交接读取指定对象内的实际审核记录，读操作不占写锁。
     */
    Candidate read(@Param("source") long source, @Param("object") long object, @Param("id") long id);

    /**
     * 定位确切审核修订的稳定编号。
     */
    Long revisionId(@Param("id") long id, @Param("version") int version);

    /**
     * 读取同一发现身份的固定依据，用于判定能否复用原候选。
     */
    String evidenceForIdentity(
            @Param("source") long source, @Param("kind") String kind, @Param("identity") String identity);

    /**
     * 保存候选的初始依据。人工新增没有模型任务。
     */
    void add(
            @Param("id") long id,
            @Param("request") String request,
            @Param("source") long source,
            @Param("object") long object,
            @Param("kind") String kind,
            @Param("identity") String identity,
            @Param("snapshot") long snapshot,
            @Param("evidence") String evidence);

    /**
     * 将各端实际表绑定到同一候选。
     */
    void attach(@Param("candidate") long candidate, @Param("object") long object);

    /**
     * 替换当前可编辑定义的表入口，历史技术依据保留在候选修订。
     */
    void detachObjects(long candidate);

    /**
     * 保存生成、人工作业或确认形成的独立修订。
     */
    void revise(
            @Param("id") long id,
            @Param("candidate") long candidate,
            @Param("version") int version,
            @Param("state") String state,
            @Param("content") String content,
            @Param("dependencies") String dependencies,
            @Param("actor") long actor,
            @Param("basis") String basis);

    /**
     * 推进当前指针，旧版本不能覆盖人工内容。
     */
    int promote(@Param("id") long id, @Param("version") int version);
}
