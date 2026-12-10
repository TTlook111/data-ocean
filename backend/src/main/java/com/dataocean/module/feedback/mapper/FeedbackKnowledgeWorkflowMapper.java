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
     * @param remainingImpact 取消后仍须接续的范围
     */
    record Check(
            long issueId,
            int checkId,
            int scopeVersion,
            long handlerId,
            String handlerName,
            String requiredStep,
            String scopeText,
            String state,
            String resultText,
            String remainingImpact) {}

    /**
     * @param documentId 文档稳定编号
     * @param chapterIndex 所属文档内章节序号
     * @param baselineRevisionId 本轮核对前的文档修订
     * @param confirmedRevisionId 办理人核对并获得文档正式确认的修订
     * @param bindingId 本章已关联的实际生效绑定
     * @param title 反馈清单展示的文档名称
     * @param sectionTitle 冻结修订中的章节名称
     */
    record Chapter(
            long documentId,
            int chapterIndex,
            long baselineRevisionId,
            Long confirmedRevisionId,
            Long bindingId,
            String title,
            String sectionTitle) {}

    /**
     * @param teamName 当前接手团队
     * @param ticketReference 本次移交或接手凭据
     * @param accepted 接手方是否已经确认
     */
    record Handoff(String teamName, String ticketReference, boolean accepted) {}

    /**
     * 回读同一轮的逐章处理、正式确认和生效状态。
     */
    @Select(
            """
            SELECT c.document_id,c.chapter_index,c.baseline_revision_id,c.confirmed_revision_id,c.binding_id,d.title,
                JSON_UNQUOTE(JSON_EXTRACT(r.content,CONCAT('$.sections[',c.chapter_index,'].title'))) AS section_title
            FROM fb_issue_knowledge_chapter c
            JOIN kn_document d ON d.id=c.document_id
            JOIN kn_document_revision r ON r.id=COALESCE(c.confirmed_revision_id,c.baseline_revision_id)
            WHERE c.issue_id=#{issue} AND c.scope_version=#{scope}
            ORDER BY c.document_id,c.chapter_index
            """)
    List<Chapter> chapters(long issue, int scope);

    /**
     * 治理复核产生新依据后重建该轮影响清单，旧的发布结果由结果快照保留。
     */
    @Delete("DELETE FROM fb_issue_knowledge_chapter WHERE issue_id=#{issue} AND scope_version=#{scope}")
    void clearChapters(long issue, int scope);

    /**
     * 记录真实治理引用定位到的章节。
     */
    @Insert(
            """
            INSERT INTO fb_issue_knowledge_chapter(issue_id,scope_version,document_id,chapter_index,baseline_revision_id)
            VALUES(#{issue},#{scope},#{document},#{chapter},#{baseline})
            """)
    void addChapter(long issue, int scope, long document, int chapter, long baseline);

    /**
     * 确认指定章节，未受本次操作影响的章保留原确认。
     */
    @Update(
            """
            UPDATE fb_issue_knowledge_chapter SET confirmed_revision_id=#{revision}
            WHERE issue_id=#{issue} AND scope_version=#{scope} AND document_id=#{document} AND chapter_index=#{chapter}
              AND confirmed_revision_id IS NULL
            """)
    int confirmChapter(long issue, int scope, long document, int chapter, long revision);

    /**
     * 复验仅撤回指定章节的办理确认，同一文档当前生效指针仍可回看。
     */
    @Update(
            """
            UPDATE fb_issue_knowledge_chapter
            SET baseline_revision_id=confirmed_revision_id,confirmed_revision_id=NULL,binding_id=NULL
            WHERE issue_id=#{issue} AND scope_version=#{scope} AND document_id=#{document} AND chapter_index=#{chapter}
              AND confirmed_revision_id IS NOT NULL AND binding_id IS NOT NULL
            """)
    int reopenChapter(long issue, int scope, long document, int chapter);

    /**
     * 发布前按确切版本退回一个章节，变更仅作用于当前轮次的一项确认。
     */
    @Update(
            """
            UPDATE fb_issue_knowledge_chapter
            SET baseline_revision_id=confirmed_revision_id,confirmed_revision_id=NULL
            WHERE issue_id=#{issue} AND scope_version=#{scope} AND document_id=#{document} AND chapter_index=#{chapter}
              AND confirmed_revision_id=#{revision} AND binding_id IS NULL
            """)
    int reopenUnpublishedChapter(long issue, int scope, long document, int chapter, long revision);

    /**
     * 一个实际发布绑定覆盖同一文档内已经核对的章节。
     */
    @Update(
            """
            UPDATE fb_issue_knowledge_chapter SET binding_id=#{binding},confirmed_revision_id=#{revision}
            WHERE issue_id=#{issue} AND scope_version=#{scope} AND document_id=#{document}
              AND confirmed_revision_id IS NOT NULL
            """)
    void bindChapters(long issue, int scope, long document, long revision, long binding);

    /**
     * 本次复验对应的固定发布集合。
     */
    @Select(
            """
            SELECT binding_id FROM fb_issue_result_binding
            WHERE issue_id=#{issue} AND result_version=#{version} ORDER BY binding_id
            """)
    List<Long> resultBindings(long issue, int version);

    /**
     * 随正式处理结果一并登记生效绑定。
     */
    @Insert(
            """
            INSERT INTO fb_issue_result_binding(issue_id,result_version,binding_id)
            VALUES(#{issue},#{version},#{binding})
            """)
    void bindResult(long issue, int version, long binding);

    /**
     * 仅转交反馈责任，保留办理状态和已登记结果。
     */
    @Update(
            """
            UPDATE fb_issue SET assignee_id=#{assignee},version=version+1,updated_at=UTC_TIMESTAMP(3)
            WHERE id=#{issue} AND version=#{version}
            """)
    int transferOwner(long issue, int version, long assignee);

    /**
     * 新增必要修复后，已登记的主线结果仍保留，复验需要重新确认。
     */
    @Update("UPDATE fb_issue SET verification_version=NULL WHERE id=#{issue}")
    void invalidateMainVerification(long issue);

    /**
     * 回读这轮外部接手的实际状态。
     */
    @Select(
            """
            SELECT team_name,ticket_reference,accepted FROM fb_issue_external_handoff
            WHERE issue_id=#{issue} AND scope_version=#{scope}
            """)
    Handoff handoff(long issue, int scope);

    /**
     * 批量定位当前页已移交、仍未接手的事项，只使用当期归因范围。
     */
    @Select(
            """
            <script>
            SELECT h.issue_id FROM fb_issue_external_handoff h
            JOIN fb_issue_knowledge_workflow w ON w.issue_id=h.issue_id AND w.scope_version=h.scope_version
            WHERE w.step_code='HANDOFF' AND h.accepted=FALSE AND h.issue_id IN
            <foreach collection="issues" item="id" open="(" close=")" separator=",">#{id}</foreach>
            </script>
            """)
    List<Long> pendingHandoffs(List<Long> issues);

    /**
     * 保留当前范围的移交和接手信息，历史操作由反馈活动记录。
     */
    @Insert(
            """
            INSERT INTO fb_issue_external_handoff(issue_id,scope_version,team_name,ticket_reference,accepted)
            VALUES(#{issue},#{scope},#{team},#{reference},#{accepted})
            ON DUPLICATE KEY UPDATE team_name=#{team},ticket_reference=#{reference},accepted=#{accepted}
            """)
    void saveHandoff(long issue, int scope, String team, String reference, boolean accepted);

    /**
     * 按事项读取已经确认的办理设置。
     */
    @Select("SELECT * FROM fb_issue_knowledge_workflow WHERE issue_id=#{issue}")
    Workflow find(long issue);

    /**
     * 在事项锁内确认新范围，替换当前办理投影，操作事实写入既有事项记录。
     */
    @Insert(
            """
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
    @Insert(
            """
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
    @Select(
            """
            SELECT a.step_code,a.handler_id,u.display_name AS handler_name
            FROM fb_issue_knowledge_assignment a JOIN iam_user u ON u.id=a.handler_id
            WHERE a.issue_id=#{issue}
            """)
    List<Assignment> assignments(long issue);

    /**
     * 先找出实际已激活且本人具备该环节功能与来源权限的办理事项。
     */
    @Select(
            """
            <script>
            SELECT w.issue_id FROM fb_issue_knowledge_workflow w
            JOIN fb_issue i ON i.id=w.issue_id
            LEFT JOIN fb_issue_knowledge_assignment a ON a.issue_id=w.issue_id AND a.step_code=w.step_code
            WHERE i.status IN ('IN_PROGRESS','PENDING_VERIFICATION') AND COALESCE(a.handler_id,i.assignee_id)=#{actor}
            AND NOT EXISTS(SELECT 1 FROM fb_issue_external_handoff h
                WHERE w.step_code='HANDOFF' AND h.issue_id=w.issue_id AND h.scope_version=w.scope_version
                  AND h.accepted=FALSE)
            AND NOT EXISTS(SELECT 1 FROM fb_issue_knowledge_check c
                WHERE c.issue_id=w.issue_id AND c.scope_version=w.scope_version AND c.required_step=w.step_code
                    AND (c.state='OPEN' OR c.remaining_impact IS NOT NULL))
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
    @Select(
            """
            <script>
            SELECT * FROM fb_issue_knowledge_workflow WHERE issue_id IN
            <foreach collection="issues" item="id" open="(" close=")" separator=",">#{id}</foreach>
            </script>
            """)
    List<Workflow> byIssues(List<Long> issues);

    /**
     * 读取指定环节办理人，允许未显式分派。
     */
    @Select(
            """
            SELECT handler_id FROM fb_issue_knowledge_assignment WHERE issue_id=#{issue} AND step_code=#{step}
            """)
    Long handler(long issue, String step);

    /**
     * 在同一范围只展示当期核查；原范围的结论仍由事项历史和事实表保存。
     */
    @Select(
            """
            SELECT c.*,u.display_name AS handler_name FROM fb_issue_knowledge_check c
            JOIN iam_user u ON u.id=c.handler_id WHERE c.issue_id=#{issue} AND c.scope_version=#{scope}
            ORDER BY c.check_id
            """)
    List<Check> checks(long issue, int scope);

    /**
     * 当期指定环节只受明确必要的在途核查约束。
     */
    @Select(
            """
            SELECT EXISTS(SELECT 1 FROM fb_issue_knowledge_check c
            JOIN fb_issue_knowledge_workflow w ON w.issue_id=c.issue_id AND w.scope_version=c.scope_version
            WHERE w.issue_id=#{issue} AND c.required_step=w.step_code
                AND (c.state='OPEN' OR c.remaining_impact IS NOT NULL))
            """)
    boolean waitingOnCheck(long issue);

    /**
     * 人员待办查询可办理的核查，不依赖主线是否正等待该结论。
     */
    @Select(
            """
            <script>
            SELECT DISTINCT c.issue_id FROM fb_issue_knowledge_check c
            JOIN fb_issue_knowledge_workflow w ON w.issue_id=c.issue_id AND w.scope_version=c.scope_version
            JOIN fb_issue i ON i.id=c.issue_id
            WHERE i.status IN ('IN_PROGRESS','PENDING_VERIFICATION')
            AND ((c.handler_id=#{actor} AND c.state='OPEN') OR (i.assignee_id=#{actor} AND c.remaining_impact IS NOT NULL))
            AND i.source_id IN
            <foreach collection="sources" item="source" open="(" close=")" separator=",">#{source}</foreach>
            </script>
            """)
    List<Long> checkTodos(long actor, List<Long> sources);

    /**
     * 分派补充核查时绑定当前处理范围和指定等待环节。
     */
    @Insert(
            """
            INSERT INTO fb_issue_knowledge_check(issue_id,check_id,scope_version,handler_id,required_step,scope_text)
            VALUES(#{issue},#{check},#{scope},#{actor},#{step},#{text})
            """)
    int addCheck(long issue, int check, int scope, long actor, String step, String text);

    /**
     * 实际提交的核查结论与状态变化同时写入。
     */
    @Update(
            """
            UPDATE fb_issue_knowledge_check SET state='SUBMITTED',result_text=#{text}
            WHERE issue_id=#{issue} AND check_id=#{check} AND scope_version=#{scope}
                AND handler_id=#{actor} AND state='OPEN'
            """)
    int submitCheck(long issue, int check, int scope, long actor, String text);

    /** 取消当前核查并保留核实后仍须接续的范围。 */
    @Update(
            """
            UPDATE fb_issue_knowledge_check SET state='CANCELLED',remaining_impact=#{impact}
            WHERE issue_id=#{issue} AND check_id=#{check} AND scope_version=#{scope} AND state='OPEN'
            """)
    int cancelCheck(long issue, int check, int scope, String impact);

    /** 新核查创建后，当前范围内该影响只由接续任务负责。 */
    @Update(
            """
            UPDATE fb_issue_knowledge_check SET remaining_impact=NULL
            WHERE issue_id=#{issue} AND check_id=#{check} AND scope_version=#{scope} AND remaining_impact IS NOT NULL
            """)
    int settleCheck(long issue, int check, int scope);

    /**
     * 经明确核对仍适用的核查接续到新范围。
     */
    @Update(
            """
            UPDATE fb_issue_knowledge_check SET scope_version=#{next},required_step=#{step}
            WHERE issue_id=#{issue} AND check_id=#{check} AND scope_version=#{previous}
                AND (state!='CANCELLED' OR remaining_impact IS NOT NULL)
            """)
    int carryCheck(long issue, int check, int previous, int next, String step);

    /**
     * 既有复验命令接续知识主线，避免第二份处理结果。
     */
    @Update(
            """
            UPDATE fb_issue_knowledge_workflow SET step_code=#{step} WHERE issue_id=#{issue}
            """)
    int step(long issue, String step);

    /**
     * 已通过的主线复验失效后，从待结案回到该归因的复验阶段。
     */
    @Update(
            """
            UPDATE fb_issue_knowledge_workflow
            SET step_code=CASE WHEN route IN ('TECHNICAL','SOURCE_DATA') THEN 'EXTERNAL_VERIFY' ELSE 'VERIFY' END
            WHERE issue_id=#{issue} AND step_code='CLOSE'
            """)
    int resumeVerification(long issue);

    /**
     * 确认新处理范围后，原结果和复验仍保留在历史表，本轮不再引用。
     */
    @Update(
            """
            UPDATE fb_issue SET direction=#{direction},status='IN_PROGRESS',
                result_version=NULL,verification_version=NULL,version=version+1,updated_at=UTC_TIMESTAMP(3)
            WHERE id=#{issue} AND version=#{version} AND status IN ('IN_PROGRESS','PENDING_VERIFICATION')
            """)
    int reconfirm(long issue, int version, String direction);
}
