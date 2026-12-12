package com.dataocean.module.feedback.service;

import com.dataocean.module.feedback.entity.dto.ChangeFeedbackTaskDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackChapterRevisionDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackHandoffDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackIssueReasonDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackKnowledgeCheckDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackKnowledgeReviewDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackKnowledgeStepDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackStepAssignmentDTO;
import com.dataocean.module.feedback.entity.vo.FeedbackKnowledgeWorkflowVO;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.knowledge.entity.dto.FeedbackChapterDraftDTO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeChapterBasisVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDraftGenerationVO;

/**
 * 反馈的治理和知识修订环节引用真实业务对象，发布与验收继续复用原有服务。
 */
public interface FeedbackKnowledgeWorkflowService {

    /**
     * 读取当前流程及办理资格。
     */
    FeedbackKnowledgeWorkflowVO detail(String issue);

    /**
     * 确认归因及修订对象，或者按审核后的提案换范围。
     */
    MutationVO confirm(String issue, String command, FeedbackKnowledgeReviewDTO input);

    /**
     * 安排当前及其后可分派的阶段。
     */
    MutationVO assign(String issue, String command, FeedbackStepAssignmentDTO input);

    /**
     * 按实际治理确认或已确认章节进入下一个环节。
     */
    MutationVO advance(String issue, String command, FeedbackKnowledgeStepDTO input);

    /**
     * 安排独立补充核查，可指定需要等待结论的环节。
     */
    MutationVO addCheck(String issue, String command, FeedbackKnowledgeCheckDTO input);

    /**
     * 由受派者提交实际核查结论。
     */
    MutationVO submitCheck(String issue, int check, String command, FeedbackIssueReasonDTO input);

    /**
     * 取消负责人的补充核查并保留待接续的范围。
     */
    MutationVO cancelCheck(String issue, int check, String command, ChangeFeedbackTaskDTO input);

    /**
     * 回读当前环节所选章节的实际正文和版本。
     */
    KnowledgeDocumentVO document(String issue, String documentId, Integer chapterIndex);

    /**
     * 核对待进入或正在办理的章节及其当前治理依据。
     */
    KnowledgeChapterBasisVO chapterBasis(String issue, String documentId, int chapterIndex);

    /**
     * 为已经核对的章节受理一轮生成。
     */
    MutationVO generate(
            String issue, int scopeVersion, String revision, String command, String documentId, Integer chapterIndex);

    /**
     * 确认实际修订并更新一项受影响章节的核对状态。
     */
    MutationVO confirmChapter(String issue, String command, FeedbackChapterRevisionDTO input);

    /**
     * 仅撤回本轮尚未发布的一个章节确认，并恢复章节修订阶段。
     */
    MutationVO reopenChapter(String issue, String command, FeedbackChapterRevisionDTO input);

    /**
     * 登记移交，接手方确认后进入等待实际修复。
     */
    MutationVO handoff(String issue, String command, FeedbackHandoffDTO input);

    /**
     * 回读本人的反馈章节建议任务。
     */
    KnowledgeDraftGenerationVO generation(String issue, String task);

    /**
     * 人工核对后采纳建议保存草稿。
     */
    MutationVO adopt(String issue, String task, String command, FeedbackChapterDraftDTO input);

    /**
     * 对同一确切章节直接保存手工修订。
     */
    MutationVO manual(String issue, String command, FeedbackChapterDraftDTO input);
}
