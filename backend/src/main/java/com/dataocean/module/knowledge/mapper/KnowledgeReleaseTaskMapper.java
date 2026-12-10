package com.dataocean.module.knowledge.mapper;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import java.time.LocalDateTime;

import org.apache.ibatis.annotations.Param;

/**
 * 管理准备任务及原任务对固定候选的关联。
 */
public interface KnowledgeReleaseTaskMapper {

    /**
     * 单文档任务的准备范围、当前候选及页面进度投影。
     */
    record Task(
            long id,
            long documentId,
            long documentRevisionId,
            Long candidateId,
            Long baseBindingId,
            String title,
            String fingerprint,
            String currentBuildId,
            String status,
            Integer candidateVersion,
            int version,
            LocalDateTime createdAt) {}

    /**
     * 同时限定任务和来源，支持尚未冻结的记录。
     */
    Task get(@Param("source") long source, @Param("id") long id);

    /**
     * 按任务编号、文档和实际阶段查询当前来源。
     */
    Page<Task> list(
            Page<Task> page,
            @Param("source") long source,
            @Param("document") Long document,
            @Param("keyword") String keyword,
            @Param("status") String status);

    /**
     * 记录准备任务和用户核对的目标修订。
     */
    void insert(
            @Param("id") long id,
            @Param("scope") long scope,
            @Param("revision") long revision,
            @Param("title") String title,
            @Param("actor") long actor);

    /**
     * 首次构建事务将固定输入关联到同一任务。
     */
    int attach(@Param("id") long id, @Param("candidate") long candidate);

    /**
     * 来源锁内更换目标文档与基准版本，原当前候选仍归属本任务。
     */
    int adjust(
            @Param("id") long id,
            @Param("scope") long scope,
            @Param("revision") long revision,
            @Param("title") String title,
            @Param("version") int version);

    /**
     * 准备中的任务可以直接取消。
     */
    int cancel(@Param("id") long id);
}
