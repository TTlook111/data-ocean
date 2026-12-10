package com.dataocean.module.knowledge.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 保存显式文档依赖及发布时核对过的确切绑定。
 */
public interface KnowledgeDocumentDependencyMapper {

    /**
     * 在新正文修订下固定必要引用。
     */
    void add(@Param("revision") long revision, @Param("document") long document);

    /**
     * 回读实际文档入口，排序用于一致核对。
     */
    List<Long> requiredDocuments(long revision);

    /**
     * 发布时固定该正式版本采用的已核实依赖。
     */
    void pin(@Param("binding") long binding, @Param("required") long required);

    /**
     * 真实取用只接受同一版本已核对的依赖组合。
     */
    List<Long> requiredBindings(long binding);
}
