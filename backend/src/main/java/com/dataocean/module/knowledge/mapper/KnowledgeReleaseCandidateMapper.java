package com.dataocean.module.knowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataocean.module.knowledge.entity.po.KnowledgeReleaseCandidatePO;

import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 保存候选、来源范围及固定题单修订。
 */
public interface KnowledgeReleaseCandidateMapper extends BaseMapper<KnowledgeReleaseCandidatePO> {

    /**
     * 当前范围身份及其权威基础指针。
     */
    record Scope(long id, Long activeBindingId, long bindingEpoch) {}

    /**
     * 旧候选的冻结文档和原处理阶段。
     */
    record HistoricalCandidate(
            long id, String title, long documentId, long documentRevisionId, int revision, String status) {}

    /**
     * 读取原任务的旧候选。当前指针为空时保留全部历史。
     */
    List<HistoricalCandidate> history(@Param("task") long task);

    /**
     * 仅按同一来源及文档定位发布范围。
     */
    Scope scope(@Param("source") long source, @Param("document") long document);

    /**
     * 回读某个实际绑定的可读修订，仅限同源范围。
     */
    Integer bindingRevision(@Param("source") long source, @Param("binding") long binding);

    /**
     * 在持有源锁的业务事务内登记首次使用的范围。
     */
    void createScope(@Param("id") long id, @Param("source") long source, @Param("document") long document);

    /**
     * 为本候选持久化一个实际审核题的修订身份。
     */
    void attachTest(@Param("id") long id, @Param("revision") long revision);
}
