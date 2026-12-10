package com.dataocean.module.knowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataocean.module.knowledge.entity.po.KnowledgePlanPO;

import java.util.List;


/**
 * 保存知识规划、正文生成与标准题建议的固定输入、单次领取和终态。
 */
public interface KnowledgePlanMapper extends BaseMapper<KnowledgePlanPO> {

    /**
     * 公共命令受理事务创建任务，初始队列状态由平台库提供。
     */
    default void insert(long id, long source, long actor, long authentication, long revision, String snapshot) {
        var row = new KnowledgePlanPO();
        row.setId(id);
        row.setSourceId(source);
        row.setRequestedBy(actor);
        row.setAuthenticationVersion(authentication);
        row.setModelRevisionId(revision);
        row.setSnapshot(snapshot);
        insert(row);
    }

    /**
     * @param suggestionIndex 原规划中的建议序号
     * @param id 最近可办理的正文任务编号
     */
    record DraftTask(int suggestionIndex, long id) {}

    /**
     * 同一规划的生成和采纳操作先锁定原规划，避免并发采纳重复创建文档。
     */
    KnowledgePlanPO lock(long id);

    /**
     * 优先返回已经采纳的文档，否则回看当前建议最近的正文任务。
     */
    KnowledgePlanPO latestDraft(long plan, int suggestion);

    /**
     * 回看规划时一次定位全部已提交的正文任务。
     */
    List<DraftTask> draftTasks(long plan);

    /**
     * 正文任务冻结原规划建议和实际文档修订。
     */
    void insertDraft(
            long id,
            long source,
            long actor,
            long authentication,
            long revision,
            String snapshot,
            long plan,
            int suggestion);

    /**
     * 按反馈、文档、章节和操作者查找最近的建议，避免同一输入重复外发。
     */
    KnowledgePlanPO latestFeedbackDraft(long issue, long document, int chapter, long actor);

    /**
     * 将反馈任务放入同一知识队列，绑定已确认的目标章节。
     */
    int insertFeedbackDraft(
            long id,
            long source,
            long actor,
            long authentication,
            long model,
            String snapshot,
            long issue,
            long document,
            int chapter);

    /**
     * 采纳与实际文档写入在同一事务完成。
     */
    int applied(long id, long document);

    /**
     * 记录标准题生成固定的确切文档确认与节点配置。
     */
    void insertQuestions(
            long id,
            long source,
            long actor,
            long authentication,
            long model,
            String snapshot,
            long document,
            long revision);

    /**
     * 读回本人在当前确认版本的原任务，受理时在源锁内读取最新提交。
     */
    KnowledgePlanPO latestQuestions(long source, long actor, long document, long revision, boolean lock);

    /**
     * 采纳状态随已保存的建议结果一并写入同一事务。
     */
    int recordQuestionAdoption(long id, String result);

    /**
     * 按入队顺序选择待处理任务，领取后再按发起人和固定输入核验。
     */
    Long next();

    /**
     * 并行实例只能有一个成功领取，领取后的外发不自动重放。
     */
    int claim(long id);

    /**
     * 先校验模型回包，再记录规划建议，超期结果不能覆盖终态。
     */
    void complete(long id, String result);

    /**
     * 只存受控的诊断分类。
     */
    void fail(long id, String code);

    /**
     * 进程中断后保留执行未知；排队过期时需用户重新发起。
     */
    void expire();
}
