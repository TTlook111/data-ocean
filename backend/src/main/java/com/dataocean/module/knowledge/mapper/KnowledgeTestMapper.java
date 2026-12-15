package com.dataocean.module.knowledge.mapper;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.module.knowledge.entity.query.KnowledgeTestQuery;

import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 维护稳定题目、已保存修订及审核记录。
 */
public interface KnowledgeTestMapper {

    /**
     * 当前题目、内容和文档确认定位。
     */
    record Test(
            long id,
            long documentId,
            String question,
            int version,
            long headRevisionId,
            Long reviewedRevisionId,
            int number,
            long documentRevisionId,
            Long confirmedRevisionId,
            // 同源当前确认修订的标题，独立于筛选选项所在页。
            String confirmedTitle,
            String content,
            // 由题目审核指针和当前确认文档修订共同判定的展示状态。
            String state) {}

    /**
     * 当前审核题的不可变修订和判定正文，供预检及候选共用。
     */
    record ReviewedTest(long revisionId, String content) {}

    /**
     * 同源内分页，另一来源的数据不可混入。
     */
    Page<Test> list(
            Page<Test> page,
            @Param("source") long source,
            @Param("document") Long document,
            @Param("testId") Long testId,
            @Param("q") KnowledgeTestQuery query);

    /**
     * 发布准备只使用同一文档确认下本题的当前审核内容。
     */
    List<ReviewedTest> reviewed(
            @Param("source") long source, @Param("document") long document, @Param("revision") long revision);

    /**
     * 仅供整批回退核对目标文档修订上仍有效的最后一版审核证据。
     */
    List<ReviewedTest> rollbackReviewed(
            @Param("source") long source, @Param("document") long document, @Param("revision") long revision);

    /**
     * 获取当前实际待审修订。
     */
    Test get(@Param("source") long source, @Param("id") long id);

    /**
     * 提供近期题干用于减少重复建议，期望、执行条件和样例不外发。
     */
    List<String> recentQuestions(long source, long document);

    /**
     * 检查同一文档的题干，锁定读取可见同源刚刚提交的采纳结果。
     */
    Long sameQuestion(long source, long document, String question);

    /**
     * 保存稳定身份和首份题目。
     */
    void create(
            @Param("id") long id,
            @Param("source") long source,
            @Param("document") long document,
            @Param("question") String question,
            @Param("revision") long revision);

    /**
     * 保存不可变题单修订。
     */
    void append(
            @Param("revision") long revision,
            @Param("id") long id,
            @Param("basis") long basis,
            @Param("number") int number,
            @Param("content") String content,
            @Param("actor") long actor);

    /**
     * 编辑以实际读到的版本推进。
     */
    int advance(
            @Param("source") long source,
            @Param("id") long id,
            @Param("version") int version,
            @Param("question") String question,
            @Param("revision") long revision);

    /**
     * 审核固定实际已保存的正文。
     */
    int review(
            @Param("source") long source,
            @Param("id") long id,
            @Param("version") int version,
            @Param("revision") long revision);

    /**
     * 实际验证身份固定，任务接收时还要复核当前源权限。
     */
    void recordReview(@Param("id") long id, @Param("revision") long revision, @Param("actor") long actor);
}
