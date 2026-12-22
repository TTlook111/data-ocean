package com.dataocean.module.datasource.mapper;

import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Fact;

import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 提供治理办理所需的稳定字段身份与来源变化事实。
 */
public interface GovernanceCatalogMapper {

    /**
     * 用不可变对象修订查出该版的实际字段身份。
     */
    List<Column> columns(long revision);

    /**
     * 返回同源待核实总数，排除已有后继事实的记录。
     */
    int pending(@Param("source") long source, @Param("object") long object);

    /**
     * 保存本次发布已确定的事实集合，人工核实时使用指定 ID 精确读取。
     */
    List<Fact> facts(@Param("source") long source, @Param("task") String task, @Param("change") Long change);

    /**
     * 最后一次确认对象或字段的成功观察仅用于历史和办理移除。
     */
    Long lastObservation(@Param("source") long source, @Param("object") long object, @Param("column") Long column);

    /**
     * 只从同源、同一稳定对象的成功快照定位指定的不可变结构修订。
     */
    Long revisionObservation(
            @Param("source") long source, @Param("object") long object, @Param("revision") long revision);

    /**
     * 写入所属模块可回读的稳定影响编号。
     */
    int addImpact(@Param("change") long change, @Param("kind") String kind, @Param("ref") long ref);

    /**
     * 内容办理阶段独立于事实核实结论和核实版本。
     */
    int stage(@Param("source") long source, @Param("change") long change, @Param("stage") String stage);
}
