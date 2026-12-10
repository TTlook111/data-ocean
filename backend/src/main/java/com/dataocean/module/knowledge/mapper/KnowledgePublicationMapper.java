package com.dataocean.module.knowledge.mapper;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;

import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 权威生效入口、发布快照及上一版历史。
 */
public interface KnowledgePublicationMapper {

    /**
     * 正式绑定由各自不可变版本组成，直接上一版按竞态保护后的真实入口保存。
     */
    record InsertBinding(
            long id,
            long scope,
            long candidate,
            String build,
            String validation,
            long documentRevision,
            long embeddingRevision,
            Long previous,
            long actor,
            String command) {}

    /**
     * 固定本次切换实际使用的完整版本。
     */
    void insert(InsertBinding binding);

    /**
     * 在来源锁内用预检采用的基础版本做最后的原子比较与切换。
     */
    int switchBinding(
            @Param("source") long source,
            @Param("scope") long scope,
            @Param("previous") Long previous,
            @Param("epoch") long epoch,
            @Param("next") long next);

    /**
     * 发布提交与切换后确认分别更新同一任务阶段。
     */
    int advance(@Param("candidate") long candidate, @Param("previous") String previous, @Param("state") String state);

    /**
     * 只在真实权威组合重新读回后标明已核实时间。
     */
    int markVerified(long id);

    /**
     * 按实际来源读取稳定绑定。
     */
    Binding get(@Param("source") long source, @Param("id") long id);

    /**
     * 显式文档引用在发布时解析成已核实的实际绑定。
     */
    Binding activeForDocument(@Param("source") long source, @Param("document") long document);

    /**
     * 从实际生效修订逆向查找引用方，共享治理引用不参与。
     */
    List<Binding> referrers(@Param("source") long source, @Param("document") long document);

    /**
     * 从原任务取得真实发布快照，包括已被新版替代的历史。
     */
    Binding published(@Param("source") long source, @Param("task") long task);

    /**
     * 当前生效只读取 MySQL 指针命中的完整版本。
     */
    Page<Binding> current(
            Page<Binding> page,
            @Param("source") long source,
            @Param("scope") Long scope,
            @Param("keyword") String keyword,
            @Param("object") String object,
            @Param("before") Long before);
}
