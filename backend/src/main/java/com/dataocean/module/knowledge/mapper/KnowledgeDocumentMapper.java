package com.dataocean.module.knowledge.mapper;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 维持文档指针、不可变正文及分节引用。
 */
public interface KnowledgeDocumentMapper {

    /**
     * 文档聚合的持久化读视图。
     */
    record Document(
            long id,
            long sourceId,
            String title,
            long headRevisionId,
            Long confirmedRevisionId,
            Long confirmedBy,
            LocalDateTime confirmedAt,
            int version) {}

    /**
     * 不可变正文修订的读视图。
     */
    record Revision(long id, long documentId, int revision, String content, long createdBy, LocalDateTime createdAt) {}

    /**
     * 用实际来源及关键词稳定分页。
     */
    Page<Document> list(Page<Document> page, @Param("source") long source, @Param("keyword") String keyword);

    /**
     * 以实际章节引用反查有待核对的同源文档。
     */
    Page<Document> affected(Page<Document> page, long source, long object, String kind, long target, String keyword);

    /**
     * @param documentId 文档稳定身份
     * @param chapterIndex 当前正文中的章节位置
     * @param revisionId 反查时使用的文档修订
     */
    record AffectedChapter(long documentId, int chapterIndex, long revisionId) {}

    /**
     * 反馈办理一次需要完整的反查范围，同时包含仍生效的旧引用。
     */
    List<AffectedChapter> affectedChapters(long source, long object, String kind, long target);

    /**
     * 从原问确切使用过的历史修订定位同源当前文档。
     */
    Document documentFromRevision(long source, long revision);

    /**
     * 仍有正式绑定使用旧口径时，反馈不能把一篇已修订文档当作完整修复。
     */
    boolean stalePublishedFact(long source, long object, String kind, long target, long factRevision);

    /**
     * 标准题维护者只需要同源已确认文档作为选项。
     */
    Page<Document> confirmed(Page<Document> page, @Param("source") long source);

    /**
     * 发布选择器查找确认标题，按来源及稳定编号分页。
     */
    Page<ReleaseOption> releaseOptions(
            Page<ReleaseOption> page, @Param("source") long source, @Param("keyword") String keyword);

    /**
     * 发布准备只读取已确认文档的编号、修订及名称。
     */
    record ReleaseOption(long documentId, long revisionId, String title) {}

    /**
     * 同源边界同时约束文档身份。
     */
    Document get(@Param("source") long source, @Param("id") long id);

    /**
     * 取明示正文，禁止拼接其他文档的历史修订。
     */
    Revision revision(@Param("document") long document, @Param("revision") long revision);

    /**
     * 修订列表只读取显示所需字段。
     */
    List<Revision> history(long document);

    /**
     * 完整读取本次正文的固定引用。
     */
    List<Reference> references(long revision);

    /**
     * 在同一事务准备文档稳定身份和首份正文。
     */
    void create(
            @Param("id") long id,
            @Param("source") long source,
            @Param("title") String title,
            @Param("revision") long revision);

    /**
     * 追加实际正文，历史修订保持可读。
     */
    void append(
            @Param("id") long id,
            @Param("document") long document,
            @Param("revision") int revision,
            @Param("content") String content,
            @Param("actor") long actor);

    /**
     * 固定章节及当前已读的精确修订。
     */
    void reference(@Param("revision") long revision, @Param("ref") Reference ref);

    /**
     * 用并发版本推进草稿指针，保留原确认。
     */
    int advance(
            @Param("source") long source,
            @Param("id") long id,
            @Param("expected") int expected,
            @Param("title") String title,
            @Param("revision") long revision);

    /**
     * 只在版本与用户实际阅读的正文一致时确认。
     */
    int confirm(
            @Param("source") long source,
            @Param("id") long id,
            @Param("expected") int expected,
            @Param("revision") long revision,
            @Param("actor") long actor);

    /**
     * 保存确切审核事实，后续确认不覆盖前一份确认。
     */
    void recordConfirmation(
            @Param("document") long document, @Param("revision") long revision, @Param("actor") long actor);
}
