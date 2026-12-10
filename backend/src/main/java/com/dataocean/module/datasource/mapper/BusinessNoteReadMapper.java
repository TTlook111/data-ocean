package com.dataocean.module.datasource.mapper;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.module.datasource.entity.po.BusinessNotePO;
import com.dataocean.module.datasource.entity.po.NoteAttachmentPO;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 按资料、修订与管理员当前查询范围访问说明和原文件。
 */
public interface BusinessNoteReadMapper {

    /**
     * 同一关联查询使用提交人、源和标题的组合筛选。
     */
    Page<BusinessNotePO> page(
            Page<BusinessNotePO> page,
            @Param("source") Long source,
            @Param("state") String state,
            @Param("title") String title,
            @Param("author") String author);

    /**
     * 普通修订查询只读取展示和内容比对所需的附件元数据。
     */
    List<NoteAttachmentPO> attachments(long revision);

    /**
     * 只读取所选资料的确切修订所引用的附件，杜绝猜附件编号下载。
     */
    NoteAttachmentPO download(
            @Param("note") long note, @Param("revision") int revision, @Param("attachment") long attachment);

    /**
     * 关联新修订所保留或新增的文件，原文件与同源历史保留。
     */
    void link(@Param("note") long note, @Param("revision") long revision, @Param("attachment") long attachment);

    /**
     * 检查资料任意修订的全部实际引用数量。
     */
    int references(long note);

    /**
     * 在源写锁下保存实际取用或定义引用，防止历史修订被误删。
     */
    int reference(
            @Param("note") long note,
            @Param("revision") long revision,
            @Param("kind") String kind,
            @Param("target") String target);

    /**
     * 资料变更时间采用平台库的 UTC 时钟。
     */
    LocalDateTime now();
}
