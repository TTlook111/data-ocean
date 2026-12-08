package com.dataocean.module.feedback.service.impl;

import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.ASSIGN;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.PROCESS;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.VIEW;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.assignable;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.optionalText;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.requireIssue;
import static com.dataocean.module.feedback.service.impl.FeedbackIssueRules.requiredText;

import com.dataocean.common.Ids;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.UserContext;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.feedback.entity.dto.FeedbackIssueReasonDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackKnowledgeCheckDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackKnowledgeReviewDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackKnowledgeStepDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackStepAssignmentDTO;
import com.dataocean.module.feedback.entity.vo.FeedbackKnowledgeWorkflowVO;
import com.dataocean.module.feedback.entity.vo.FeedbackKnowledgeWorkflowVO.Check;
import com.dataocean.module.feedback.entity.vo.FeedbackKnowledgeWorkflowVO.Step;
import com.dataocean.module.feedback.mapper.FeedbackKnowledgeWorkflowMapper;
import com.dataocean.module.feedback.mapper.FeedbackKnowledgeWorkflowMapper.Workflow;
import com.dataocean.module.feedback.mapper.FeedbackMapper;
import com.dataocean.module.feedback.mapper.FeedbackMapper.Activity;
import com.dataocean.module.feedback.mapper.FeedbackMapper.Issue;
import com.dataocean.module.feedback.service.FeedbackChapterAccess;
import com.dataocean.module.feedback.service.FeedbackChapterAccess.Scope;
import com.dataocean.module.feedback.service.FeedbackKnowledgeWorkflowService;
import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;
import com.dataocean.module.governance.service.GovernanceKnowledgeService;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.iam.entity.vo.ChangeVO;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.knowledge.entity.dto.FeedbackChapterDraftDTO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeChapterBasisVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDraftGenerationVO;
import com.dataocean.module.knowledge.service.KnowledgeDocuments;
import com.dataocean.module.knowledge.service.KnowledgeDraftGenerations;
import com.dataocean.module.knowledge.service.KnowledgeReferences;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/**
 * 以现有反馈事项版本协调知识主线，修订、发布及只读复验仍由所属模块提供。
 */
@Service
@RequiredArgsConstructor
public class FeedbackKnowledgeWorkflowServiceImpl implements FeedbackKnowledgeWorkflowService {

    /**
     * 权威反馈事项及操作记录。
     */
    private final FeedbackMapper feedback;

    /**
     * 唯一当前知识修订范围和阶段分派。
     */
    private final FeedbackKnowledgeWorkflowMapper workflows;

    /**
     * 既有幂等命令、版本及审计边界。
     */
    private final FeedbackIssueCommands commands;

    /**
     * 分派候选必须通过既有资格校验。
     */
    private final FeedbackVerificationPolicy verification;

    /**
     * 实时反馈、治理和发布功能权限。
     */
    private final PermissionService permissions;

    /**
     * 当前账号可读取的源数据业务范围。
     */
    private final AccessScopeService access;

    /**
     * 为已确认治理事实定位实际同源目录。
     */
    private final GovernanceCatalog catalog;

    /**
     * 治理事实必须由其原作者域确认。
     */
    private final GovernanceKnowledgeService governance;

    /**
     * 章节、草稿与人工作出的确认由知识模块拥有。
     */
    private final KnowledgeDocuments documents;

    /**
     * 推进之前按与章节写入相同的规则核对当前治理依据。
     */
    private final KnowledgeReferences references;

    /**
     * 已确认范围和阶段办理人的共用校验。
     */
    private final FeedbackChapterAccess chapters;

    /**
     * 复用正式持久化生成队列和草稿写入。
     */
    private final KnowledgeDraftGenerations suggestions;

    /**
     * 展示当前环节和权限，只在实际来源有权时显示对象身份。
     */
    @Override
    @Transactional(readOnly = true)
    public FeedbackKnowledgeWorkflowVO detail(String id) {
        permissions.require(VIEW);
        var row = requireIssue(feedback.issue(Ids.parse(id)));
        var flow = workflows.find(row.id());
        if (flow == null || row.mergedInto() != null) {
            return null;
        }
        var selected = workflows.assignments(row.id()).stream()
                .collect(Collectors.toMap(FeedbackKnowledgeWorkflowMapper.Assignment::stepCode, value -> value));
        var steps = steps(flow).stream()
                .map(code -> {
                    var assignment = selected.get(code);
                    return assignment == null
                            ? new Step(code, Ids.text(row.assigneeId()), row.assigneeName(), false)
                            : new Step(code, Ids.text(assignment.handlerId()), assignment.handlerName(), true);
                })
                .toList();
        long actor = UserContext.getUser();
        boolean visible = canRead(row, actor);
        boolean open = assignable(row);
        return new FeedbackKnowledgeWorkflowVO(
                flow.route(),
                flow.scopeVersion(),
                open ? flow.stepCode() : "DONE",
                visible && flow.objectId() != null
                        ? new GovernanceTargetVO(
                                Ids.text(flow.objectId()), flow.factKind(), Ids.text(flow.factTargetId()))
                        : null,
                visible ? Ids.text(flow.factRevisionId()) : null,
                visible ? Ids.text(flow.documentId()) : null,
                visible ? flow.chapterIndex() : null,
                steps,
                visible
                        && open
                        && !row.pendingSupplement()
                        && !workflows.waitingOnCheck(row.id())
                        && canWork(row, flow, actor),
                visible && open && permissions.has(ASSIGN),
                visible
                        && open
                        && !row.pendingSupplement()
                        && Objects.equals(row.assigneeId(), actor)
                        && permissions.has(PROCESS),
                workflows.checks(row.id(), flow.scopeVersion()).stream()
                        .map(check -> new Check(
                                check.checkId(),
                                check.handlerName(),
                                check.requiredStep(),
                                visible ? check.scopeText() : null,
                                check.state(),
                                visible ? check.resultText() : null,
                                visible
                                        && open
                                        && permissions.has(PROCESS)
                                        && "OPEN".equals(check.state())
                                        && check.handlerId() == actor))
                        .toList());
    }

    /**
     * 人工确认归因后冻结目标。换范围时历史留存，旧待办和旧复验退出当前范围。
     */
    @Override
    @Transactional
    public MutationVO confirm(String id, String command, FeedbackKnowledgeReviewDTO input) {
        return commands.change(
                id,
                command,
                PROCESS,
                "feedback.knowledge.review",
                input.review().getExpectedVersion(),
                input,
                row -> {
                    long actor = UserContext.getUser();
                    if (!assignable(row) || !Objects.equals(row.assigneeId(), actor) || row.pendingSupplement()) {
                        throw BizIllegalException.denied();
                    }
                    requireSource(row);
                    var existing = workflows.find(row.id());
                    var proposed = reviewTarget(row, input);
                    boolean changed = !sameTarget(existing, proposed);
                    if (changed) {
                        workflows.clearAssignments(row.id());
                        if (proposed == null) {
                            workflows.clear(row.id());
                        } else {
                            workflows.save(proposed);
                            carryChecks(existing, proposed, input.carryCheckIds());
                        }
                        if (workflows.reconfirm(
                                        row.id(), row.version(), proposed == null ? "UNDETERMINED" : "KNOWLEDGE")
                                != 1) {
                            throw BizIllegalException.conflict();
                        }
                    } else {
                        // 补充核查依据保留当前章、正在办理的环节和已核实结果。
                        feedback.touchIssue(row.id());
                    }
                    feedback.appendActivity(new Activity(
                            row.id(),
                            row.version() + 1,
                            actor,
                            "REVIEWED",
                            null,
                            proposed == null ? null : "KNOWLEDGE",
                            requiredText(input.review().getBasis(), "请填写核查依据"),
                            optionalText(input.review().getRootCause()),
                            null));
                    return List.of(new ChangeVO("review", "核查与确认对象", null, input.route()));
                });
    }

    /**
     * 阶段在激活前可提前安排，结案保留原有事项级授权。
     */
    @Override
    @Transactional
    public MutationVO assign(String id, String command, FeedbackStepAssignmentDTO input) {
        return commands.change(
                id, command, ASSIGN, "feedback.knowledge.assign-step", input.expectedVersion(), input, row -> {
                    var flow = requireWorkflow(row);
                    requireSource(row);
                    var path = steps(flow);
                    int position = path.indexOf(input.step());
                    if (position < path.indexOf(flow.stepCode()) || "CLOSE".equals(input.step())) {
                        throw BizIllegalException.state("请为当前或后续办理环节分派人员");
                    }
                    long handler = Ids.parse(input.handlerId());
                    verification.requireCandidate(handler);
                    if (!canUseStep(input.step(), handler)
                            || access.findSource(handler, row.sourceId()).isEmpty()) {
                        throw BizIllegalException.state("所选人员尚不具备该环节的权限或数据源授权");
                    }
                    var previous = workflows.handler(row.id(), input.step());
                    workflows.assign(row.id(), input.step(), handler);
                    feedback.touchIssue(row.id());
                    feedback.appendActivity(new Activity(
                            row.id(),
                            row.version() + 1,
                            UserContext.getUser(),
                            "STEP_ASSIGNED",
                            handler,
                            input.step(),
                            "已分派该办理环节",
                            null,
                            null));
                    return List.of(new ChangeVO("handlerId", "环节办理人", Ids.text(previous), Ids.text(handler)));
                });
    }

    /**
     * 治理已确认且章节引用属实，或当前章节有新确认版本时，才推进主线。
     */
    @Override
    @Transactional
    public MutationVO advance(String id, String command, FeedbackKnowledgeStepDTO input) {
        return commands.change(
                id, command, PROCESS, "feedback.knowledge.advance", input.expectedVersion(), input, row -> {
                    var flow = requireWorkflow(row);
                    requireCurrentHandler(row, flow);
                    var source = requireSource(row);
                    Workflow next;
                    switch (flow.stepCode()) {
                        case "GOVERNANCE" -> {
                            var fact = governance.require(source, factTarget(row, flow));
                            long revision = Ids.parse(fact.getRevisionId());
                            if (Objects.equals(flow.factRevisionId(), revision) || input.chapterIndex() == null) {
                                throw BizIllegalException.state("请先确认新的治理依据并选择受影响的章节");
                            }
                            int index = input.chapterIndex();
                            var document = affectedChapter(row, flow, Ids.parse(input.documentId()), index);
                            references.refreshChapter(source, document, index);
                            next = new Workflow(
                                    row.id(),
                                    flow.scopeVersion(),
                                    flow.route(),
                                    "DOCUMENT",
                                    flow.objectId(),
                                    flow.factKind(),
                                    flow.factTargetId(),
                                    revision,
                                    Ids.parse(document.getDocument().getId()),
                                    Ids.parse(document.getRevisionId()),
                                    index);
                        }
                        case "DOCUMENT" -> {
                            var document = documents.detail(row.sourceId(), flow.documentId(), null);
                            long head = Ids.parse(document.getRevisionId());
                            if (Objects.equals(flow.documentRevisionId(), head)
                                    || !Objects.equals(
                                            document.getRevisionId(),
                                            document.getDocument().getConfirmedRevisionId())
                                    || ("GOVERNANCE".equals(flow.route())
                                            && document.getReferences().stream()
                                                    .noneMatch(ref -> ref.getSectionIndex() == flow.chapterIndex()
                                                            && sameFact(ref.getTarget(), flow)
                                                            && Objects.equals(
                                                                    Ids.parse(ref.getFactRevisionId()),
                                                                    flow.factRevisionId())))) {
                                throw BizIllegalException.state("请先确认已修订且采用当前治理依据的章节版本");
                            }
                            next = new Workflow(
                                    row.id(),
                                    flow.scopeVersion(),
                                    flow.route(),
                                    "RELEASE",
                                    flow.objectId(),
                                    flow.factKind(),
                                    flow.factTargetId(),
                                    flow.factRevisionId(),
                                    flow.documentId(),
                                    head,
                                    flow.chapterIndex());
                        }
                        default -> throw BizIllegalException.state("当前环节请通过发布结果或复验入口办理");
                    }
                    workflows.save(next);
                    feedback.touchIssue(row.id());
                    feedback.appendActivity(new Activity(
                            row.id(),
                            row.version() + 1,
                            UserContext.getUser(),
                            "STEP_COMPLETED",
                            null,
                            flow.stepCode(),
                            "已核对该环节的修正结果",
                            null,
                            null));
                    return List.of(new ChangeVO("step", "办理环节", flow.stepCode(), next.stepCode()));
                });
    }

    /**
     * 反馈负责人安排实际补充核查，在指定阶段等待必要证据。
     */
    @Override
    @Transactional
    public MutationVO addCheck(String id, String command, FeedbackKnowledgeCheckDTO input) {
        return commands.change(
                id, command, PROCESS, "feedback.knowledge.check.assign", input.expectedVersion(), input, row -> {
                    var flow = requireWorkflow(row);
                    requireSource(row);
                    long actor = UserContext.getUser();
                    if (!Objects.equals(row.assigneeId(), actor) || row.pendingSupplement()) {
                        throw BizIllegalException.denied();
                    }
                    String step = optionalText(input.requiredStep());
                    var route = steps(flow);
                    if (step != null && route.indexOf(step) < route.indexOf(flow.stepCode())) {
                        throw BizIllegalException.state("请为当前或后续环节安排必要核查");
                    }
                    long handler = Ids.parse(input.handlerId());
                    verification.requireCandidate(handler);
                    if (!permissions.effective(handler).containsAll(Set.of("feedback.evidence", "query.view"))
                            || access.findSource(handler, row.sourceId()).isEmpty()) {
                        throw BizIllegalException.state("所选办理人尚无当前来源的核查权限");
                    }
                    var text = requiredText(input.scope(), "请填写核查范围");
                    workflows.addCheck(row.id(), row.version() + 1, flow.scopeVersion(), handler, step, text);
                    feedback.touchIssue(row.id());
                    feedback.appendActivity(new Activity(
                            row.id(), row.version() + 1, actor, "CHECK_ASSIGNED", handler, step, text, null, null));
                    return List.of(new ChangeVO("check", "补充核查", null, "已分派"));
                });
    }

    /**
     * 关联核查直接提交依据，作为依赖环节的推进事实。
     */
    @Override
    @Transactional
    public MutationVO submitCheck(String id, int check, String command, FeedbackIssueReasonDTO input) {
        return commands.change(
                id,
                command,
                PROCESS,
                "feedback.knowledge.check.submit",
                input.getExpectedVersion(),
                List.of(check, input),
                row -> {
                    var flow = requireWorkflow(row);
                    requireSource(row);
                    long actor = UserContext.getUser();
                    var text = requiredText(input.getReason(), "请填写核查结论");
                    if (workflows.submitCheck(row.id(), check, flow.scopeVersion(), actor, text) != 1) {
                        throw BizIllegalException.state("当前核查范围或办理人已变化");
                    }
                    feedback.touchIssue(row.id());
                    feedback.appendActivity(new Activity(
                            row.id(), row.version() + 1, actor, "CHECK_SUBMITTED", null, null, text, null, null));
                    return List.of(new ChangeVO("check", "补充核查", null, "已提交"));
                });
    }

    /**
     * 回读本次选定的文档，由知识模块裁剪实际正文权限。
     */
    @Override
    @Transactional(readOnly = true)
    public KnowledgeDocumentVO document(String id) {
        var row = requireIssue(feedback.issue(Ids.parse(id)));
        var flow = requireWorkflow(row);
        requireSource(row);
        if (flow.documentId() == null) {
            throw BizIllegalException.state("请先确认治理修订及受影响章节");
        }
        return documents.detail(row.sourceId(), flow.documentId(), null);
    }

    /**
     * 保留阶段办理权限及同源章节范围，再提供可确认的修订差异。
     */
    @Override
    @Transactional(readOnly = true)
    public KnowledgeChapterBasisVO chapterBasis(String id, String documentId, int index) {
        var row = requireIssue(feedback.issue(Ids.parse(id)));
        var flow = requireWorkflow(row);
        var source = requireSource(row);
        requireCurrentHandler(row, flow);
        permissions.require("knowledge.view");
        long document = Ids.parse(documentId);
        if ("GOVERNANCE".equals(flow.stepCode())) {
            return references.reviewChapter(source, affectedChapter(row, flow, document, index), index);
        }
        var scope = chapter(row, flow.scopeVersion());
        if (scope.documentId() != document || scope.chapterIndex() != index) {
            throw BizIllegalException.invalid("请选择反馈已确认的修订章节");
        }
        return references.reviewChapter(source, documents.detail(row.sourceId(), document, null), index);
    }

    /**
     * 锁定事项和办理范围后交由知识任务受理生成。
     */
    @Override
    @Transactional
    public MutationVO generate(String id, int scopeVersion, String revision, String command) {
        var row = requireIssue(feedback.lockIssue(Ids.parse(id)));
        var flow = chapter(row, scopeVersion);
        if (!Objects.equals(
                documents.detail(row.sourceId(), flow.documentId(), null).getRevisionId(), revision)) {
            throw BizIllegalException.conflict();
        }
        return suggestions.createFeedback(row.sourceId(), flow, command);
    }

    /**
     * 返回当前事项中有权办理的本人生成结果。
     */
    @Override
    @Transactional(readOnly = true)
    public KnowledgeDraftGenerationVO generation(String id, String task) {
        var row = requireIssue(feedback.issue(Ids.parse(id)));
        requireSource(row);
        return suggestions.feedbackDetail(row.sourceId(), row.id(), Ids.parse(task));
    }

    /**
     * 确认生成建议后，只向当前章节保存一份草稿修订。
     */
    @Override
    @Transactional
    public MutationVO adopt(String id, String task, String command, FeedbackChapterDraftDTO input) {
        var row = requireIssue(feedback.lockIssue(Ids.parse(id)));
        chapter(row, input.scopeVersion());
        return suggestions.adoptFeedback(row.sourceId(), row.id(), Ids.parse(task), command, input);
    }

    /**
     * 手工编辑同样执行冻结范围和原文版本校验。
     */
    @Override
    @Transactional
    public MutationVO manual(String id, String command, FeedbackChapterDraftDTO input) {
        var row = requireIssue(feedback.lockIssue(Ids.parse(id)));
        return suggestions.manualFeedback(row.sourceId(), chapter(row, input.scopeVersion()), command, input);
    }

    /**
     * 按归因解析当前有效治理事实或指定知识章节。
     */
    private Workflow reviewTarget(Issue row, FeedbackKnowledgeReviewDTO input) {
        var source = catalog.source(row.sourceId(), false);
        return switch (input.route()) {
            case "UNLOCATED" -> null;
            case "GOVERNANCE" -> {
                var target = input.fact();
                if (target == null) {
                    throw BizIllegalException.invalid("请选择治理对象");
                }
                var address = new GovernanceTarget(
                        row.sourceId(),
                        Ids.parse(target.getObjectId()),
                        target.getKind(),
                        Ids.parse(target.getTargetId()));
                var fact = governance.require(source, address);
                if (!Objects.equals(input.factRevisionId(), fact.getRevisionId())) {
                    throw BizIllegalException.conflict();
                }
                yield new Workflow(
                        row.id(),
                        row.version() + 1,
                        "GOVERNANCE",
                        "GOVERNANCE",
                        address.object(),
                        address.kind(),
                        address.target(),
                        Ids.parse(fact.getRevisionId()),
                        null,
                        null,
                        null);
            }
            case "KNOWLEDGE" -> {
                var current = documents.detail(row.sourceId(), Ids.parse(input.documentId()), null);
                if (!Objects.equals(input.documentRevisionId(), current.getRevisionId())
                        || input.chapterIndex() == null
                        || input.chapterIndex()
                                >= current.getContent().getSections().size()) {
                    throw BizIllegalException.state("所选文档或章节已变化，请重新核对");
                }
                yield new Workflow(
                        row.id(),
                        row.version() + 1,
                        "KNOWLEDGE",
                        "DOCUMENT",
                        null,
                        null,
                        null,
                        null,
                        Ids.parse(input.documentId()),
                        Ids.parse(input.documentRevisionId()),
                        input.chapterIndex());
            }
            default -> throw BizIllegalException.invalid("请选择有效的知识问题归因");
        };
    }

    /**
     * 同一稳定对象补记依据时保留已完成步骤，重新选对象才更换流程范围。
     */
    private boolean sameTarget(Workflow current, Workflow proposed) {
        if (current == null || proposed == null) {
            return current == null && proposed == null;
        }
        return current.route().equals(proposed.route())
                && ("GOVERNANCE".equals(proposed.route())
                        ? Objects.equals(current.objectId(), proposed.objectId())
                                && Objects.equals(current.factKind(), proposed.factKind())
                                && Objects.equals(current.factTargetId(), proposed.factTargetId())
                        : Objects.equals(current.documentId(), proposed.documentId())
                                && Objects.equals(current.chapterIndex(), proposed.chapterIndex()));
    }

    /**
     * 已认可的独立核查可以接续。原依赖环节消失时保守地改为复验前核齐。
     */
    private void carryChecks(Workflow previous, Workflow next, List<Integer> selected) {
        if (previous == null || selected == null || selected.isEmpty()) {
            return;
        }
        var checks = workflows.checks(previous.issueId(), previous.scopeVersion()).stream()
                .filter(check -> !"CANCELLED".equals(check.state()))
                .collect(Collectors.toMap(FeedbackKnowledgeWorkflowMapper.Check::checkId, value -> value));
        for (int id : Set.copyOf(selected)) {
            var check = checks.get(id);
            if (check == null) {
                throw BizIllegalException.conflict();
            }
            var step = check.requiredStep();
            if (step != null && !steps(next).contains(step)) {
                step = "VERIFY";
            }
            workflows.carryCheck(next.issueId(), id, previous.scopeVersion(), next.scopeVersion(), step);
        }
    }

    /**
     * 归因决定已确认的阶段序列。
     */
    private List<String> steps(Workflow flow) {
        return "GOVERNANCE".equals(flow.route())
                ? List.of("GOVERNANCE", "DOCUMENT", "RELEASE", "VERIFY", "CLOSE")
                : List.of("DOCUMENT", "RELEASE", "VERIFY", "CLOSE");
    }

    /**
     * 治理身份归属当前事项的源。
     */
    private GovernanceTarget factTarget(Issue row, Workflow flow) {
        return new GovernanceTarget(row.sourceId(), flow.objectId(), flow.factKind(), flow.factTargetId());
    }

    /**
     * 章节实际引用必须来自已确认的稳定对象。
     */
    private boolean sameFact(GovernanceTargetVO target, Workflow flow) {
        return Objects.equals(Ids.parse(target.getObjectId()), flow.objectId())
                && Objects.equals(target.getKind(), flow.factKind())
                && Objects.equals(Ids.parse(target.getTargetId()), flow.factTargetId());
    }

    /**
     * 只允许核对实际引用本轮治理对象的同源章节。
     */
    private KnowledgeDocumentVO affectedChapter(Issue row, Workflow flow, long document, int index) {
        var current = documents.detail(row.sourceId(), document, null);
        if (index < 0
                || index >= current.getContent().getSections().size()
                || current.getReferences().stream()
                        .noneMatch(ref -> ref.getSectionIndex() == index && sameFact(ref.getTarget(), flow))) {
            throw BizIllegalException.invalid("所选章节未引用已确认的治理对象");
        }
        return current;
    }

    /**
     * 只有仍可办理的未结事项具有当前工作流。
     */
    private Workflow requireWorkflow(Issue row) {
        var flow = workflows.find(row.id());
        if (flow == null || !assignable(row)) {
            throw BizIllegalException.state("当前事项尚未进入知识办理流程");
        }
        return flow;
    }

    /**
     * 修订入口实际复核当前章节与反馈办理身份。
     */
    private Scope chapter(Issue row, int version) {
        requireSource(row);
        var flow = requireWorkflow(row);
        if (flow.documentId() == null || flow.chapterIndex() == null) {
            throw BizIllegalException.state("请先确认修订章节");
        }
        chapters.require(
                row.sourceId(), row.id(), version, flow.documentId(), flow.chapterIndex(), UserContext.getUser());
        return new Scope(
                flow.issueId(),
                flow.scopeVersion(),
                flow.documentId(),
                flow.chapterIndex(),
                flow.objectId(),
                flow.factKind(),
                flow.factTargetId(),
                flow.factRevisionId());
    }

    /**
     * 阶段操作必须发生在前置环节已经完成且补充齐全的范围内。
     */
    private void requireCurrentHandler(Issue row, Workflow flow) {
        if (row.pendingSupplement()
                || workflows.waitingOnCheck(row.id())
                || !canWork(row, flow, UserContext.getUser())) {
            throw BizIllegalException.denied();
        }
    }

    /**
     * 实际办理身份与阶段动作权限同时有效。
     */
    private boolean canWork(Issue row, Workflow flow, long actor) {
        var handler = workflows.handler(row.id(), flow.stepCode());
        return Objects.equals(handler == null ? row.assigneeId() : handler, actor)
                && canUseStep(flow.stepCode(), actor);
    }

    /**
     * 候选分配不增加领域模块权限。
     */
    private boolean canUseStep(String step, long actor) {
        Set<String> codes = permissions.effective(actor);
        return switch (step) {
            case "GOVERNANCE" -> codes.containsAll(Set.of(PROCESS, "governance.view", "governance.confirm"));
            case "DOCUMENT" -> codes.containsAll(Set.of(PROCESS, "knowledge.view", "knowledge.edit"));
            case "RELEASE" -> codes.containsAll(Set.of(PROCESS, "releases.view", "releases.publish"));
            case "VERIFY" -> codes.containsAll(Set.of("feedback.verify", "query.view"));
            case "CLOSE" -> codes.contains("feedback.close");
            default -> false;
        };
    }

    /**
     * 反馈分派不扩大证据和来源可见性。
     */
    private boolean canRead(Issue row, long actor) {
        return permissions.has("feedback.evidence")
                && permissions.has("query.view")
                && access.findSource(actor, row.sourceId()).isPresent();
    }

    /**
     * 只按原问所属且当前仍授权的来源读取修订对象。
     */
    private GovernanceCatalog.Source requireSource(Issue row) {
        permissions.require(VIEW);
        if (!canRead(row, UserContext.getUser())) {
            throw BizIllegalException.denied();
        }
        return catalog.source(row.sourceId(), false);
    }
}
