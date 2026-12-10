package com.dataocean.module.knowledge.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 保存知识规划、正文生成与标准题建议的固定输入、单次领取和终态。
 */
public interface KnowledgePlanMapper {

    /**
     * 本轮计划只记录实际发起身份、节点修订及已冻结确认资料。
     *
     * @param id 平台任务编号
     * @param sourceId 当前数据源编号
     * @param requestedBy 实际发起人
     * @param authenticationVersion 发起时的认证版本
     * @param modelRevisionId 节点冻结的模型修订
     * @param snapshot 规划输入快照
     * @param state 当前任务状态
     * @param result 成功建议
     * @param failureCode 可披露失败分类
     * @param operation 规划与正文分别使用自身输入和结果契约
     * @param parentPlanId 正文所采纳的原规划编号
     * @param suggestionIndex 本次采纳的规划建议序号，从零开始
     * @param appliedDocumentId 明确采纳后保存的文档编号
     * @param questionDocumentId 标准题建议所依据的文档
     * @param questionRevisionId 标准题建议固定的文档确认修订
     */
    record Row(
            long id,
            long sourceId,
            long requestedBy,
            long authenticationVersion,
            long modelRevisionId,
            String snapshot,
            String state,
            String result,
            String failureCode,
            String operation,
            Long parentPlanId,
            Integer suggestionIndex,
            Long appliedDocumentId,
            Long questionDocumentId,
            Long questionRevisionId) {}

    /**
     * @param suggestionIndex 原规划中的建议序号
     * @param id 最近可办理的正文任务编号
     */
    record DraftTask(int suggestionIndex, long id) {}

    /**
     * 公共命令受理事务只创建一次任务。
     */
    @Insert(
            """
            INSERT INTO kn_document_plan(id,source_id,requested_by,authentication_version,model_revision_id,snapshot)
            VALUES(#{id},#{source},#{actor},#{authentication},#{revision},#{snapshot})
            """)
    void insert(long id, long source, long actor, long authentication, long revision, String snapshot);

    /**
     * 按稳定编号读取真实规划及其归属。
     */
    @Select("SELECT * FROM kn_document_plan WHERE id=#{id}")
    Row get(long id);

    /**
     * 同一规划的生成和采纳操作先锁定原规划，避免并发采纳重复创建文档。
     */
    @Select("SELECT * FROM kn_document_plan WHERE id=#{id} FOR UPDATE")
    Row lock(long id);

    /**
     * 优先返回已经采纳的文档，否则回看当前建议最近的正文任务。
     */
    @Select(
            """
            SELECT * FROM kn_document_plan WHERE parent_plan_id=#{plan} AND suggestion_index=#{suggestion}
            ORDER BY (applied_document_id IS NOT NULL) DESC,id DESC LIMIT 1 FOR UPDATE
            """)
    Row latestDraft(long plan, int suggestion);

    /**
     * 回看规划时一次定位全部已提交的正文任务。
     */
    @Select(
            """
            SELECT suggestion_index, id FROM (
                SELECT suggestion_index, id, ROW_NUMBER() OVER (
                    PARTITION BY suggestion_index ORDER BY (applied_document_id IS NOT NULL) DESC, id DESC
                ) AS task_rank
                FROM kn_document_plan WHERE parent_plan_id=#{plan}
            ) ranked WHERE task_rank=1
            """)
    List<DraftTask> draftTasks(long plan);

    /**
     * 正文任务冻结原规划建议和实际文档修订。
     */
    @Insert(
            """
            INSERT INTO kn_document_plan(id,source_id,requested_by,authentication_version,model_revision_id,
                snapshot,operation,parent_plan_id,suggestion_index)
            VALUES(#{id},#{source},#{actor},#{authentication},#{revision},#{snapshot},'WRITE',#{plan},#{suggestion})
            """)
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
    @Select(
            """
            SELECT * FROM kn_document_plan
            WHERE feedback_issue_id=#{issue} AND feedback_document_id=#{document}
                AND suggestion_index=#{chapter} AND requested_by=#{actor}
            ORDER BY id DESC LIMIT 1 FOR UPDATE
            """)
    Row latestFeedbackDraft(long issue, long document, int chapter, long actor);

    /**
     * 将反馈任务放入同一知识队列，绑定已确认的目标章节。
     */
    @Insert(
            """
            INSERT INTO kn_document_plan(id,source_id,requested_by,authentication_version,model_revision_id,
                snapshot,operation,feedback_issue_id,feedback_document_id,suggestion_index)
            VALUES(#{id},#{source},#{actor},#{authentication},#{model},#{snapshot},
                'FEEDBACK_WRITE',#{issue},#{document},#{chapter})
            """)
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
    @Update(
            """
            UPDATE kn_document_plan SET applied_document_id=#{document}
            WHERE id=#{id} AND operation IN ('WRITE','FEEDBACK_WRITE') AND state='SUCCEEDED'
                AND applied_document_id IS NULL
            """)
    int applied(long id, long document);

    /**
     * 记录标准题生成固定的确切文档确认与节点配置。
     */
    @Insert(
            """
            INSERT INTO kn_document_plan(id,source_id,requested_by,authentication_version,model_revision_id,
                snapshot,operation,question_document_id,question_revision_id)
            VALUES(#{id},#{source},#{actor},#{authentication},#{model},#{snapshot},'QUESTION',#{document},#{revision})
            """)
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
    @Select(
            """
            <script>
            SELECT * FROM kn_document_plan WHERE source_id=#{source} AND requested_by=#{actor}
                AND question_document_id=#{document} AND question_revision_id=#{revision}
            ORDER BY id DESC LIMIT 1
            <if test='lock'>FOR UPDATE</if>
            </script>
            """)
    Row latestQuestions(long source, long actor, long document, long revision, boolean lock);

    /**
     * 采纳状态随已保存的建议结果一并写入同一事务。
     */
    @Update(
            """
            UPDATE kn_document_plan SET result=#{result}
            WHERE id=#{id} AND operation='QUESTION' AND state='SUCCEEDED'
            """)
    int recordQuestionAdoption(long id, String result);

    /**
     * 按入队顺序选择待处理任务，领取后再按发起人和固定输入核验。
     */
    @Select("SELECT id FROM kn_document_plan WHERE state='QUEUED' ORDER BY id LIMIT 1")
    Long next();

    /**
     * 并行实例只能有一个成功领取，领取后的外发不自动重放。
     */
    @Update(
            """
            UPDATE kn_document_plan SET state='RUNNING',started_at=UTC_TIMESTAMP(3)
            WHERE id=#{id} AND state='QUEUED'
            """)
    int claim(long id);

    /**
     * 先校验模型回包，再记录规划建议，超期结果不能覆盖终态。
     */
    @Update(
            """
            UPDATE kn_document_plan SET state='SUCCEEDED',result=#{result},ended_at=UTC_TIMESTAMP(3)
            WHERE id=#{id} AND state='RUNNING'
            """)
    void complete(long id, String result);

    /**
     * 只存受控的诊断分类。
     */
    @Update(
            """
            UPDATE kn_document_plan SET state='FAILED',failure_code=#{code},ended_at=UTC_TIMESTAMP(3)
            WHERE id=#{id} AND state='RUNNING'
            """)
    void fail(long id, String code);

    /**
     * 进程中断后保留执行未知；排队过期时需用户重新发起。
     */
    @Update(
            """
            UPDATE kn_document_plan SET failure_code=IF(state='RUNNING','MODEL_RESULT_UNKNOWN','QUEUE_EXPIRED'),
                state='FAILED',ended_at=UTC_TIMESTAMP(3)
            WHERE (state='RUNNING' AND started_at<=UTC_TIMESTAMP(3)-INTERVAL 120 SECOND)
               OR (state='QUEUED' AND created_at<=UTC_TIMESTAMP(3)-INTERVAL 300 SECOND)
            """)
    void expire();
}
