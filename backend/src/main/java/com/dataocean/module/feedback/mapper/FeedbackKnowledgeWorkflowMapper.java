package com.dataocean.module.feedback.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 保存已经确认的知识办理对象及当前环节，阶段办理人独立于反馈负责人。
 */
public interface FeedbackKnowledgeWorkflowMapper {

    /**
     * @param issueId 所属反馈事项
     * @param scopeVersion 本轮已确认范围的版本
     * @param route 治理或知识修订方向
     * @param stepCode 当前可办理的环节
     * @param objectId 治理对象的稳定身份
     * @param factKind 治理条目类型
     * @param factTargetId 治理条目的稳定身份
     * @param factRevisionId 当前办理依据的治理修订
     * @param documentId 已确认的修订文档
     * @param documentRevisionId 主流程记录的文档修订
     * @param chapterIndex 从零开始的目标章节序号
     */
    record Workflow(
            long issueId,
            int scopeVersion,
            String route,
            String stepCode,
            Long objectId,
            String factKind,
            Long factTargetId,
            Long factRevisionId,
            Long documentId,
            Long documentRevisionId,
            Integer chapterIndex) {}

    /**
     * @param stepCode 已安排的环节
     * @param handlerId 受派人编号
     * @param handlerName 当前可显示名称
     */
    record Assignment(String stepCode, long handlerId, String handlerName) {}

    /**
     * @param issueId 所属反馈
     * @param checkId 事项内稳定编号
     * @param scopeVersion 已确认的反馈阶段范围
     * @param handlerId 核查办理人
     * @param handlerName 当前可显示名称
     * @param requiredStep 使用结论的环节
     * @param scopeText 核查范围
     * @param state 当前状态
     * @param resultText 实际核查结论
     */
    record Check(long issueId, int checkId, int scopeVersion, long handlerId, String handlerName,
            String requiredStep, String scopeText, String state, String resultText) {}

    /**
     * 按事项读取已经确认的办理设置。
     */
    @Select("SELECT * FROM fb_issue_knowledge_workflow WHERE issue_id=#{issue}")
    Workflow find(long issue);

    /**
     * 在事项锁内确认新范围，替换当前办理投影，操作事实写入既有事项记录。
     */
    @Insert("""
            INSERT INTO fb_issue_knowledge_workflow(issue_id,scope_version,route,step_code,
                object_id,fact_kind,fact_target_id,fact_revision_id,document_id,document_revision_id,chapter_index)
            VALUES(#{issueId},#{scopeVersion},#{route},#{stepCode},#{objectId},#{factKind},#{factTargetId},
                #{factRevisionId},#{documentId},#{documentRevisionId},#{chapterIndex})
            ON DUPLICATE KEY UPDATE
                scope_version=#{scopeVersion},route=#{route},step_code=#{stepCode},object_id=#{objectId},
                fact_kind=#{factKind},fact_target_id=#{factTargetId},fact_revision_id=#{factRevisionId},
                document_id=#{documentId},document_revision_id=#{documentRevisionId},chapter_index=#{chapterIndex}
            """)
    int save(Workflow workflow);

    /**
     * 记录各环节的独立办理归属。
     */
    @Insert("""
            INSERT INTO fb_issue_knowledge_assignment(issue_id,step_code,handler_id)
            VALUES(#{issue},#{step},#{handler})
            ON DUPLICATE KEY UPDATE handler_id=#{handler}
            """)
    int assign(long issue, String step, long handler);

    /**
     * 新归因确认后撤下旧环节的分派关系。
     */
    @Delete("DELETE FROM fb_issue_knowledge_assignment WHERE issue_id=#{issue}")
    int clearAssignments(long issue);

    /**
     * 确认暂未定位或重新办理时停止原知识主线。
     */
    @Delete("DELETE FROM fb_issue_knowledge_workflow WHERE issue_id=#{issue}")
    int clear(long issue);

    /**
     * 回读阶段归属，未分派的环节由调用者使用事项负责人。
     */
    @Select("""
            SELECT a.step_code,a.handler_id,u.display_name AS handler_name
            FROM fb_issue_knowledge_assignment a JOIN iam_user u ON u.id=a.handler_id
            WHERE a.issue_id=#{issue}
            """)
    List<Assignment> assignments(long issue);

    /**
     * 先找出实际已激活且本人具备该环节功能与来源权限的办理事项。
     */
    @Select("""
            <script>
            SELECT w.issue_id FROM fb_issue_knowledge_workflow w
            JOIN fb_issue i ON i.id=w.issue_id
            LEFT JOIN fb_issue_knowledge_assignment a ON a.issue_id=w.issue_id AND a.step_code=w.step_code
            WHERE i.status IN ('IN_PROGRESS','PENDING_VERIFICATION') AND COALESCE(a.handler_id,i.assignee_id)=#{actor}
            AND NOT EXISTS(SELECT 1 FROM fb_issue_knowledge_check c
                WHERE c.issue_id=w.issue_id AND c.scope_version=w.scope_version AND c.required_step=w.step_code AND c.state='OPEN')
            AND w.step_code IN
            <foreach collection="steps" item="step" open="(" close=")" separator=",">#{step}</foreach>
            AND i.source_id IN
            <foreach collection="sources" item="source" open="(" close=")" separator=",">#{source}</foreach>
            </script>
            """)
    List<Long> todos(long actor, List<String> steps, List<Long> sources);

    /**
     * 本页一次回读知识办理阶段，避免逐行请求。
     */
    @Select("""
            <script>
            SELECT * FROM fb_issue_knowledge_workflow WHERE issue_id IN
            <foreach collection="issues" item="id" open="(" close=")" separator=",">#{id}</foreach>
            </script>
            """)
    List<Workflow> byIssues(List<Long> issues);

    /**
     * 读取指定环节办理人，允许未显式分派。
     */
    @Select("""
            SELECT handler_id FROM fb_issue_knowledge_assignment WHERE issue_id=#{issue} AND step_code=#{step}
            """)
    Long handler(long issue, String step);

    /**
     * 在同一范围只展示当期核查；原范围的结论仍由事项历史和事实表保存。
     */
    @Select("""
            SELECT c.*,u.display_name AS handler_name FROM fb_issue_knowledge_check c
            JOIN iam_user u ON u.id=c.handler_id WHERE c.issue_id=#{issue} AND c.scope_version=#{scope}
            ORDER BY c.check_id
            """)
    List<Check> checks(long issue, int scope);

    /**
     * 当期指定环节只受明确必要的在途核查约束。
     */
    @Select("""
            SELECT EXISTS(SELECT 1 FROM fb_issue_knowledge_check c
            JOIN fb_issue_knowledge_workflow w ON w.issue_id=c.issue_id AND w.scope_version=c.scope_version
            WHERE w.issue_id=#{issue} AND c.required_step=w.step_code AND c.state='OPEN')
            """)
    boolean waitingOnCheck(long issue);

    /**
     * 人员待办查询可办理的核查，不依赖主线是否正等待该结论。
     */
    @Select("""
            <script>
            SELECT DISTINCT c.issue_id FROM fb_issue_knowledge_check c
            JOIN fb_issue_knowledge_workflow w ON w.issue_id=c.issue_id AND w.scope_version=c.scope_version
            JOIN fb_issue i ON i.id=c.issue_id
            WHERE i.status IN ('IN_PROGRESS','PENDING_VERIFICATION') AND c.handler_id=#{actor} AND c.state='OPEN'
            AND i.source_id IN
            <foreach collection="sources" item="source" open="(" close=")" separator=",">#{source}</foreach>
            </script>
            """)
    List<Long> checkTodos(long actor, List<Long> sources);

    /**
     * 分派补充核查时绑定当前处理范围和指定等待环节。
     */
    @Insert("""
            INSERT INTO fb_issue_knowledge_check(issue_id,check_id,scope_version,handler_id,required_step,scope_text)
            VALUES(#{issue},#{check},#{scope},#{actor},#{step},#{text})
            """)
    int addCheck(long issue, int check, int scope, long actor, String step, String text);

    /**
     * 实际提交的核查结论与状态变化同时写入。
     */
    @Update("""
            UPDATE fb_issue_knowledge_check SET state='SUBMITTED',result_text=#{text}
            WHERE issue_id=#{issue} AND check_id=#{check} AND scope_version=#{scope}
                AND handler_id=#{actor} AND state='OPEN'
            """)
    int submitCheck(long issue, int check, int scope, long actor, String text);

    /**
     * 经明确核对仍适用的核查接续到新范围。
     */
    @Update("""
            UPDATE fb_issue_knowledge_check SET scope_version=#{next},required_step=#{step}
            WHERE issue_id=#{issue} AND check_id=#{check} AND scope_version=#{previous} AND state!='CANCELLED'
            """)
    int carryCheck(long issue, int check, int previous, int next, String step);

    /**
     * 既有复验命令接续知识主线，避免第二份处理结果。
     */
    @Update("""
            UPDATE fb_issue_knowledge_workflow SET step_code=#{step} WHERE issue_id=#{issue}
            """)
    int step(long issue, String step);

    /**
     * 确认新处理范围后，原结果和复验仍保留在历史表，本轮不再引用。
     */
    @Update("""
            UPDATE fb_issue SET direction=#{direction},status='IN_PROGRESS',
                result_version=NULL,verification_version=NULL,version=version+1,updated_at=UTC_TIMESTAMP(3)
            WHERE id=#{issue} AND version=#{version} AND status IN ('IN_PROGRESS','PENDING_VERIFICATION')
            """)
    int reconfirm(long issue, int version, String direction);
}
