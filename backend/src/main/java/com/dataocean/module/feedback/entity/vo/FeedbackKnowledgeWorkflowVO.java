package com.dataocean.module.feedback.entity.vo;

import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;

import java.util.List;

/**
 * 当前已确认的知识事项范围，以及后端计算的阶段、对象和操作资格。
 */
public record FeedbackKnowledgeWorkflowVO(
        /** 当前主流程归因。 */
        String route,
        /** 本轮确认范围的版本。 */
        int scopeVersion,
        /** 真正可开始的阶段，已结案时为完成。 */
        String currentStep,
        /** 治理方向对应的稳定事实。 */
        GovernanceTargetVO fact,
        /** 当前确认的治理修订编号。 */
        String factRevisionId,
        /** 当前选择办理的文档编号。 */
        String documentId,
        /** 后端指定的目标章节位置。 */
        Integer chapterIndex,
        /** 所有阶段及已安排的工作人员。 */
        List<Step> steps,
        /** 当前登录人有权办理该阶段。 */
        boolean canWork,
        /** 当前登录人有权安排既有阶段。 */
        boolean canAssign,
        /** 反馈负责人可复核待验证事项的归因与已确认范围。 */
        boolean canReview,
        /** 当前范围内的补充核查记录。 */
        List<Check> checks) {

    /**
     * @param code 阶段标识
     * @param handlerId 实际办理人
     * @param handlerName 当前办理人名称
     * @param delegated 是否单独指定了办理人
     */
    public record Step(String code, String handlerId, String handlerName, boolean delegated) {}

    /**
     * @param id 事项内核查编号
     * @param handlerName 当前可显示的办理人
     * @param requiredStep 要等待的阶段，为空时仅参考
     * @param scope 按权可读取的核查范围
     * @param state 当前办理状态
     * @param result 按权可回读的核查结论
     * @param canSubmit 当前账号可提交本项核查
     */
    public record Check(
            int id, String handlerName, String requiredStep, String scope, String state, String result, boolean canSubmit) {}
}
