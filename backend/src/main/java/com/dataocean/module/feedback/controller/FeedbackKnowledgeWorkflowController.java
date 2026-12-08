package com.dataocean.module.feedback.controller;

import com.dataocean.common.result.Result;
import com.dataocean.module.feedback.entity.dto.FeedbackIssueReasonDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackKnowledgeCheckDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackKnowledgeReviewDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackKnowledgeStepDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackStepAssignmentDTO;
import com.dataocean.module.feedback.entity.vo.FeedbackKnowledgeWorkflowVO;
import com.dataocean.module.feedback.service.FeedbackKnowledgeWorkflowService;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.security.RequirePermission;
import com.dataocean.module.knowledge.entity.dto.FeedbackChapterDraftDTO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeChapterBasisVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDraftGenerationVO;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import lombok.RequiredArgsConstructor;

/**
 * 反馈知识办理统一入口，候选读取与正式审核仍复用治理和知识接口。
 */
@RestController
@RequestMapping("/api/v1/feedback/issues/{id}/knowledge-workflow")
@RequiredArgsConstructor
public class FeedbackKnowledgeWorkflowController {

    /**
     * 协调确认范围、步骤和建议任务。
     */
    private final FeedbackKnowledgeWorkflowService workflow;

    /**
     * 同一事项下回看当前知识办理范围。
     */
    @GetMapping
    @RequirePermission("feedback.view")
    public Result<FeedbackKnowledgeWorkflowVO> detail(@PathVariable String id) {
        return Result.success(workflow.detail(id));
    }

    /**
     * 在核查完成后确认实际对象，或撤下原范围继续核查。
     */
    @PostMapping("/reviews")
    @RequirePermission("feedback.process")
    public Result<MutationVO> confirm(
            @PathVariable String id,
            @RequestHeader("Idempotency-Key") String command,
            @Valid @RequestBody FeedbackKnowledgeReviewDTO input) {
        return Result.success(workflow.confirm(id, command, input));
    }

    /**
     * 将当前或后续环节分给具备权限的账号。
     */
    @PostMapping("/assignments")
    @RequirePermission("feedback.assign")
    public Result<MutationVO> assign(
            @PathVariable String id,
            @RequestHeader("Idempotency-Key") String command,
            @Valid @RequestBody FeedbackStepAssignmentDTO input) {
        return Result.success(workflow.assign(id, command, input));
    }

    /**
     * 用正式治理或章节确认记录推进流程。
     */
    @PostMapping("/advancements")
    @RequirePermission("feedback.process")
    public Result<MutationVO> advance(
            @PathVariable String id,
            @RequestHeader("Idempotency-Key") String command,
            @Valid @RequestBody FeedbackKnowledgeStepDTO input) {
        return Result.success(workflow.advance(id, command, input));
    }

    /**
     * 安排与现有办理环节使用不同职责的独立补充核查。
     */
    @PostMapping("/checks")
    @RequirePermission("feedback.process")
    public Result<MutationVO> addCheck(
            @PathVariable String id,
            @RequestHeader("Idempotency-Key") String command,
            @Valid @RequestBody FeedbackKnowledgeCheckDTO input) {
        return Result.success(workflow.addCheck(id, command, input));
    }

    /**
     * 受派人提交该补充核查的实际结论。
     */
    @PostMapping("/checks/{check}/results")
    @RequirePermission("feedback.process")
    public Result<MutationVO> submitCheck(
            @PathVariable String id,
            @PathVariable @Positive int check,
            @RequestHeader("Idempotency-Key") String command,
            @Valid @RequestBody FeedbackIssueReasonDTO input) {
        return Result.success(workflow.submitCheck(id, check, command, input));
    }

    /**
     * 读取已选章节的真实文档，由知识模块核对正文权限。
     */
    @GetMapping("/document")
    @RequirePermission("feedback.view")
    public Result<KnowledgeDocumentVO> document(@PathVariable String id) {
        return Result.success(workflow.document(id));
    }

    /**
     * 提前定位待复核的治理条目，并回读即将采用的新依据版本。
     */
    @GetMapping("/chapter-basis")
    @RequirePermission("feedback.process")
    public Result<KnowledgeChapterBasisVO> chapterBasis(
            @PathVariable String id, @RequestParam String documentId, @RequestParam @PositiveOrZero int chapterIndex) {
        return Result.success(workflow.chapterBasis(id, documentId, chapterIndex));
    }

    /**
     * 受理章节建议并返回可回读的任务编号。
     */
    @PostMapping("/suggestions")
    @RequirePermission("knowledge.generate")
    public ResponseEntity<Result<MutationVO>> generate(
            @PathVariable String id,
            @RequestHeader("Idempotency-Key") String command,
            @RequestParam @Positive int scopeVersion,
            @RequestParam String revision) {
        return ResponseEntity.accepted().body(Result.success(workflow.generate(id, scopeVersion, revision, command)));
    }

    /**
     * 回读原生成命令保存的实际结果。
     */
    @GetMapping("/suggestions/{task}")
    @RequirePermission("knowledge.view")
    public Result<KnowledgeDraftGenerationVO> suggestion(@PathVariable String id, @PathVariable String task) {
        return Result.success(workflow.generation(id, task));
    }

    /**
     * 显式采纳建议，只为本次选中的章节保存草稿修订。
     */
    @PostMapping("/suggestions/{task}/adoptions")
    @RequirePermission("knowledge.edit")
    public Result<MutationVO> adopt(
            @PathVariable String id,
            @PathVariable String task,
            @RequestHeader("Idempotency-Key") String command,
            @Valid @RequestBody FeedbackChapterDraftDTO input) {
        return Result.success(workflow.adopt(id, task, command, input));
    }

    /**
     * 无模型或需要人工修改时，按相同章节范围保存草稿。
     */
    @PostMapping("/chapter-drafts")
    @RequirePermission("knowledge.edit")
    public Result<MutationVO> manual(
            @PathVariable String id,
            @RequestHeader("Idempotency-Key") String command,
            @Valid @RequestBody FeedbackChapterDraftDTO input) {
        return Result.success(workflow.manual(id, command, input));
    }
}
