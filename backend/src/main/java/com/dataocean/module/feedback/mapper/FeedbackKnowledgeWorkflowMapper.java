package com.dataocean.module.feedback.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataocean.module.feedback.entity.po.FeedbackWorkflowPO;

import java.util.List;


/**
 * 保存已经确认的知识办理对象及当前环节，阶段办理人独立于反馈负责人。
 */
public interface FeedbackKnowledgeWorkflowMapper extends BaseMapper<FeedbackWorkflowPO> {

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
    List<Chapter> chapters(long issue, int scope);

    /**
     * 治理复核产生新依据后重建该轮影响清单，旧的发布结果由结果快照保留。
     */
    void clearChapters(long issue, int scope);

    /**
     * 记录真实治理引用定位到的章节。
     */
    void addChapter(long issue, int scope, long document, int chapter, long baseline);

    /**
     * 确认指定章节，未受本次操作影响的章保留原确认。
     */
    int confirmChapter(long issue, int scope, long document, int chapter, long revision);

    /**
     * 复验仅撤回指定章节的办理确认，同一文档当前生效指针仍可回看。
     */
    int reopenChapter(long issue, int scope, long document, int chapter);

    /**
     * 发布前按确切版本退回一个章节，变更仅作用于当前轮次的一项确认。
     */
    int reopenUnpublishedChapter(long issue, int scope, long document, int chapter, long revision);

    /**
     * 一个实际发布绑定覆盖同一文档内已经核对的章节。
     */
    void bindChapters(long issue, int scope, long document, long revision, long binding);

    /**
     * 本次复验对应的固定发布集合。
     */
    List<Long> resultBindings(long issue, int version);

    /**
     * 随正式处理结果一并登记生效绑定。
     */
    void bindResult(long issue, int version, long binding);

    /**
     * 仅转交反馈责任，保留办理状态和已登记结果。
     */
    int transferOwner(long issue, int version, long assignee);

    /**
     * 新增必要修复后，已登记的主线结果仍保留，复验需要重新确认。
     */
    void invalidateMainVerification(long issue);

    /**
     * 回读这轮外部接手的实际状态。
     */
    Handoff handoff(long issue, int scope);

    /**
     * 批量定位当前页已移交、仍未接手的事项，只使用当期归因范围。
     */
    List<Long> pendingHandoffs(List<Long> issues);

    /**
     * 保留当前范围的移交和接手信息，历史操作由反馈活动记录。
     */
    void saveHandoff(long issue, int scope, String team, String reference, boolean accepted);

    /**
     * 在事项锁内确认新范围，替换当前办理投影，操作事实写入既有事项记录。
     */
    int save(FeedbackWorkflowPO workflow);

    /**
     * 记录各环节的独立办理归属。
     */
    int assign(long issue, String step, long handler);

    /**
     * 新归因确认后撤下旧环节的分派关系。
     */
    int clearAssignments(long issue);

    /**
     * 回读阶段归属，未分派的环节由调用者使用事项负责人。
     */
    List<Assignment> assignments(long issue);

    /**
     * 先找出实际已激活且本人具备该环节功能与来源权限的办理事项。
     */
    List<Long> todos(long actor, List<String> steps, List<Long> sources);

    /**
     * 读取指定环节办理人，允许未显式分派。
     */
    Long handler(long issue, String step);

    /**
     * 在同一范围只展示当期核查；原范围的结论仍由事项历史和事实表保存。
     */
    List<Check> checks(long issue, int scope);

    /**
     * 当期指定环节只受明确必要的在途核查约束。
     */
    boolean waitingOnCheck(long issue);

    /**
     * 人员待办查询可办理的核查，不依赖主线是否正等待该结论。
     */
    List<Long> checkTodos(long actor, List<Long> sources);

    /**
     * 分派补充核查时绑定当前处理范围和指定等待环节。
     */
    int addCheck(long issue, int check, int scope, long actor, String step, String text);

    /**
     * 实际提交的核查结论与状态变化同时写入。
     */
    int submitCheck(long issue, int check, int scope, long actor, String text);

    /**
     * 取消当前核查并保留核实后仍须接续的范围。
     */
    int cancelCheck(long issue, int check, int scope, String impact);

    /**
     * 新核查创建后，当前范围内该影响只由接续任务负责。
     */
    int settleCheck(long issue, int check, int scope);

    /**
     * 经明确核对仍适用的核查接续到新范围。
     */
    int carryCheck(long issue, int check, int previous, int next, String step);

    /**
     * 既有复验命令接续知识主线，避免第二份处理结果。
     */
    int step(long issue, String step);

    /**
     * 已通过的主线复验失效后，从待结案回到该归因的复验阶段。
     */
    int resumeVerification(long issue);

    /**
     * 确认新处理范围后，原结果和复验仍保留在历史表，本轮不再引用。
     */
    int reconfirm(long issue, int version, String direction);
}
