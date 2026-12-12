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
import com.dataocean.module.feedback.entity.dto.ChangeFeedbackTaskDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackChapterRevisionDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackHandoffDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackIssueReasonDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackKnowledgeCheckDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackKnowledgeReviewDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackKnowledgeStepDTO;
import com.dataocean.module.feedback.entity.dto.FeedbackStepAssignmentDTO;
import com.dataocean.module.feedback.entity.po.FeedbackWorkflowPO;
import com.dataocean.module.feedback.entity.vo.FeedbackKnowledgeWorkflowVO;
import com.dataocean.module.feedback.entity.vo.FeedbackKnowledgeWorkflowVO.Check;
import com.dataocean.module.feedback.entity.vo.FeedbackKnowledgeWorkflowVO.Step;
import com.dataocean.module.feedback.mapper.FeedbackKnowledgeWorkflowMapper;
import com.dataocean.module.feedback.mapper.FeedbackMapper;
import com.dataocean.module.feedback.mapper.FeedbackMapper.Activity;
import com.dataocean.module.feedback.mapper.FeedbackMapper.Issue;
import com.dataocean.module.feedback.mapper.FeedbackTaskMapper;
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
import com.dataocean.module.knowledge.entity.dto.KnowledgeRevisionConfirmDTO;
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
import org.springframework.transaction.annotation.Isolation;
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
     * 归因变更时只保留负责人核对后仍适用的独立修复。
     */
    private final FeedbackTaskMapper tasks;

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
        var flow = workflows.selectById(row.id());
        if (row.mergedInto() != null) {
            return null;
        }
        if (flow == null) {
            if (!assignable(row)) {
                return null;
            }
            var paused = workflows.checks(row.id(), 0);
            if (paused.isEmpty() && tasks.list(row.id(), false).isEmpty()) {
                return null;
            }
            long actor = UserContext.getUser();
            boolean visible = canRead(row, actor);
            return new FeedbackKnowledgeWorkflowVO(
                    "UNLOCATED",
                    0,
                    "LOCATE",
                    null,
                    null,
                    false,
                    null,
                    null,
                    List.of(),
                    false,
                    false,
                    visible
                            && assignable(row)
                            && !row.pendingSupplement()
                            && Objects.equals(row.assigneeId(), actor)
                            && permissions.has(PROCESS),
                    paused.stream()
                            .map(check -> new Check(
                                    check.checkId(),
                                    check.handlerName(),
                                    check.requiredStep(),
                                    visible ? check.scopeText() : null,
                                    "PAUSED",
                                    visible ? check.resultText() : null,
                                    false,
                                    false,
                                    check.remainingImpact() != null))
                            .toList(),
                    false,
                    List.of(),
                    false,
                    null);
        }
        var selected = workflows.assignments(row.id()).stream()
                .collect(Collectors.toMap(FeedbackKnowledgeWorkflowMapper.Assignment::stepCode, value -> value));
        var handoff = workflows.handoff(row.id(), flow.getScopeVersion());
        var steps = steps(flow).stream()
                .map(code -> {
                    // 页面和办理校验从同一个环节取当前经办人。
                    var assignment = selected.get(assignmentStep(code));
                    return assignment == null
                            ? new Step(code, Ids.text(row.assigneeId()), row.assigneeName(), false)
                            : new Step(code, Ids.text(assignment.handlerId()), assignment.handlerName(), true);
                })
                .toList();
        long actor = UserContext.getUser();
        boolean visible = canRead(row, actor);
        boolean open = assignable(row);
        return new FeedbackKnowledgeWorkflowVO(
                flow.getRoute(),
                flow.getScopeVersion(),
                open ? flow.getStepCode() : "DONE",
                visible && flow.getObjectId() != null
                        ? new GovernanceTargetVO(
                                Ids.text(flow.getObjectId()), flow.getFactKind(), Ids.text(flow.getFactTargetId()))
                        : null,
                visible ? Ids.text(flow.getFactRevisionId()) : null,
                visible && open && "GOVERNANCE".equals(flow.getStepCode()) && revisedGovernance(row, flow),
                visible ? Ids.text(flow.getDocumentId()) : null,
                visible ? flow.getChapterIndex() : null,
                steps,
                visible
                        && open
                        && !row.pendingSupplement()
                        && !workflows.waitingOnCheck(row.id())
                        && canWork(row, flow, actor),
                visible && open && !row.pendingSupplement() && permissions.has(ASSIGN),
                visible
                        && open
                        && !row.pendingSupplement()
                        && Objects.equals(row.assigneeId(), actor)
                        && permissions.has(PROCESS),
                workflows.checks(row.id(), flow.getScopeVersion()).stream()
                        .map(check -> new Check(
                                check.checkId(),
                                check.handlerName(),
                                check.requiredStep(),
                                visible ? Objects.requireNonNullElse(check.remainingImpact(), check.scopeText()) : null,
                                check.state(),
                                visible ? check.resultText() : null,
                                visible
                                        && open
                                        && !row.pendingSupplement()
                                        && permissions.has(PROCESS)
                                        && "OPEN".equals(check.state())
                                        && check.handlerId() == actor,
                                visible
                                        && open
                                        && !row.pendingSupplement()
                                        && "OPEN".equals(check.state())
                                        && Objects.equals(row.assigneeId(), actor)
                                        && permissions.has(PROCESS),
                                check.remainingImpact() != null))
                        .toList(),
                visible && open && canReopenChapter(row, flow, actor),
                visible
                        ? workflows.chapters(row.id(), flow.getScopeVersion()).stream()
                                .map(item -> new FeedbackKnowledgeWorkflowVO.Chapter(
                                        Ids.text(item.documentId()),
                                        item.chapterIndex(),
                                        item.title(),
                                        item.sectionTitle(),
                                        Ids.text(item.baselineRevisionId()),
                                        Ids.text(item.confirmedRevisionId()),
                                        Ids.text(item.bindingId())))
                                .toList()
                        : List.of(),
                "HANDOFF".equals(flow.getStepCode()) && handoff != null && !handoff.accepted(),
                visible && handoff != null
                        ? new FeedbackKnowledgeWorkflowVO.Handoff(
                                handoff.teamName(), handoff.ticketReference(), handoff.accepted())
                        : null);
    }

    /**
     * 只有实际可采用的治理修订变化才显示核对影响的动作。
     */
    private boolean revisedGovernance(Issue row, FeedbackWorkflowPO flow) {
        try {
            var fact = governance.require(requireSource(row), factTarget(row, flow));
            return !Objects.equals(flow.getFactRevisionId(), Ids.parse(fact.getRevisionId()));
        } catch (BizIllegalException unavailable) {
            return false;
        }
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
                input.getReview().getExpectedVersion(),
                input,
                row -> {
                    long actor = UserContext.getUser();
                    if (!assignable(row) || !Objects.equals(row.assigneeId(), actor) || row.pendingSupplement()) {
                        throw BizIllegalException.denied();
                    }
                    requireSource(row);
                    var existing = workflows.selectById(row.id());
                    var proposed = reviewTarget(row, input);
                    // 旧事项有初步方向但没有主线时，保存待定位也应撤下原方向并暂停旧任务。
                    boolean changed = !sameTarget(existing, proposed)
                            || proposed == null && !"UNDETERMINED".equals(row.direction());
                    if (changed) {
                        workflows.clearAssignments(row.id());
                        carryChecks(row.id(), existing, proposed, input.getCarryCheckIds());
                        if (input.getCarryTaskIds() != null) {
                            retainTasks(row.id(), input.getCarryTaskIds());
                        }
                        if (proposed == null) {
                            workflows.deleteById(row.id());
                        } else {
                            workflows.save(proposed);
                            if ("KNOWLEDGE".equals(proposed.getRoute())) {
                                workflows.addChapter(
                                        row.id(),
                                        proposed.getScopeVersion(),
                                        proposed.getDocumentId(),
                                        proposed.getChapterIndex(),
                                        proposed.getDocumentRevisionId());
                            }
                        }
                        if (workflows.reconfirm(row.id(), row.version(), direction(proposed)) != 1) {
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
                            proposed == null ? null : direction(proposed),
                            requiredText(input.getReview().getBasis(), "请填写核查依据"),
                            optionalText(input.getReview().getRootCause()),
                            null));
                    return List.of(new ChangeVO("review", "核查与确认对象", null, input.getRoute()));
                });
    }

    /**
     * 阶段在激活前可提前安排，结案保留原有事项级授权。
     */
    @Override
    @Transactional
    public MutationVO assign(String id, String command, FeedbackStepAssignmentDTO input) {
        return commands.change(
                id, command, ASSIGN, "feedback.knowledge.assign-step", input.getExpectedVersion(), input, row -> {
                    var flow = requireWorkflow(row);
                    requireSource(row);
                    if (row.pendingSupplement()) {
                        // 保留已经安排的环节，补充齐备后才能调整。
                        throw BizIllegalException.state("请先核齐必要补充");
                    }
                    var path = steps(flow);
                    int position = path.indexOf(input.getStep());
                    if (position < path.indexOf(flow.getStepCode())
                            || Set.of("CLOSE", "EXPLAIN", "EXTERNAL_WAIT").contains(input.getStep())) {
                        throw BizIllegalException.state("请为当前或后续办理环节分派人员");
                    }
                    long handler = Ids.parse(input.getHandlerId());
                    verification.requireCandidate(handler);
                    if (!canUseStep(input.getStep(), handler)
                            || access.findSource(handler, row.sourceId()).isEmpty()) {
                        throw BizIllegalException.state("所选人员尚不具备该环节的权限或数据源授权");
                    }
                    var previous = workflows.handler(row.id(), input.getStep());
                    workflows.assign(row.id(), input.getStep(), handler);
                    feedback.touchIssue(row.id());
                    feedback.appendActivity(new Activity(
                            row.id(),
                            row.version() + 1,
                            UserContext.getUser(),
                            "STEP_ASSIGNED",
                            handler,
                            input.getStep(),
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
                id, command, PROCESS, "feedback.knowledge.advance", input.getExpectedVersion(), input, row -> {
                    var flow = requireWorkflow(row);
                    requireCurrentHandler(row, flow);
                    var source = requireSource(row);
                    // 影响清单由治理修订进入，文档阶段由逐项确认自动推进。
                    if (!"GOVERNANCE".equals(flow.getStepCode())) {
                        throw BizIllegalException.state("当前环节请通过对应办理入口操作");
                    }
                    var fact = governance.require(source, factTarget(row, flow));
                    long revision = Ids.parse(fact.getRevisionId());
                    if (Objects.equals(flow.getFactRevisionId(), revision)) {
                        throw BizIllegalException.state("请先确认新的治理依据");
                    }
                    var next = beginAffectedChapters(row, flow, revision);
                    workflows.save(next);
                    feedback.touchIssue(row.id());
                    feedback.appendActivity(new Activity(
                            row.id(),
                            row.version() + 1,
                            UserContext.getUser(),
                            "STEP_COMPLETED",
                            null,
                            flow.getStepCode(),
                            "已核对该环节的修正结果",
                            null,
                            null));
                    return List.of(new ChangeVO("step", "办理环节", flow.getStepCode(), next.getStepCode()));
                });
    }

    /**
     * 治理修订进入独立工作区时，固定这一轮完整反向引用。
     */
    private FeedbackWorkflowPO beginAffectedChapters(Issue row, FeedbackWorkflowPO flow, long revision) {
        var affected = documents.affectedChapters(factTarget(row, flow));
        if (affected.isEmpty()) {
            throw BizIllegalException.state("尚未找到引用该治理条目的知识章节，请重新核对处理对象");
        }
        workflows.clearChapters(row.id(), flow.getScopeVersion());
        for (var chapter : affected) {
            workflows.addChapter(
                    row.id(),
                    flow.getScopeVersion(),
                    chapter.documentId(),
                    chapter.chapterIndex(),
                    chapter.revisionId());
        }
        return new FeedbackWorkflowPO(
                row.id(),
                flow.getScopeVersion(),
                flow.getRoute(),
                "DOCUMENT",
                flow.getObjectId(),
                flow.getFactKind(),
                flow.getFactTargetId(),
                revision,
                null,
                null,
                null);
    }

    /**
     * 核对期望的当前修订并调用知识模块的正式确认，逐章记录结果。
     */
    @Override
    @Transactional
    public MutationVO confirmChapter(String id, String command, FeedbackChapterRevisionDTO input) {
        return commands.change(
                id, command, PROCESS, "feedback.knowledge.confirm-chapter", input.getExpectedVersion(), input, row -> {
                    var flow = requireWorkflow(row);
                    long documentId = Ids.parse(input.getDocumentId());
                    chapter(row, flow.getScopeVersion(), input.getDocumentId(), input.getChapterIndex());
                    var affected = workflows.chapters(row.id(), flow.getScopeVersion());
                    var item = affected.stream()
                            .filter(ref ->
                                    ref.documentId() == documentId && ref.chapterIndex() == input.getChapterIndex())
                            .findFirst()
                            .orElseThrow(BizIllegalException::missing);
                    var current = documents.detail(row.sourceId(), documentId, null);
                    var baseline = documents.detail(row.sourceId(), documentId, item.baselineRevisionId());
                    int index = input.getChapterIndex();
                    if (!Objects.equals(input.getRevisionId(), current.getRevisionId())
                            || index >= current.getContent().getSections().size()
                            || index >= baseline.getContent().getSections().size()
                            || sameChapter(baseline, current, index)) {
                        throw BizIllegalException.state("请先实际更新本章节的正文或治理依据");
                    }
                    if ("GOVERNANCE".equals(flow.getRoute())
                            && current.getReferences().stream()
                                    .noneMatch(ref -> ref.getSectionIndex() == index
                                            && sameFact(ref.getTarget(), flow)
                                            && Objects.equals(
                                                    Ids.parse(ref.getFactRevisionId()), flow.getFactRevisionId()))) {
                        throw BizIllegalException.state("当前章节尚未采用本次确认的治理依据");
                    }
                    for (var reviewed : affected) {
                        // 同文档的其他已确认章节可随新修订发布，但其内容及引用须保持一致。
                        if (reviewed.documentId() == documentId
                                && reviewed.confirmedRevisionId() != null
                                && !sameChapter(
                                        documents.detail(row.sourceId(), documentId, reviewed.confirmedRevisionId()),
                                        current,
                                        reviewed.chapterIndex())) {
                            throw BizIllegalException.state("本次修订同时改变了另一已确认章节，请先恢复该章节");
                        }
                    }
                    if (!Objects.equals(current.getDocument().getConfirmedRevisionId(), input.getRevisionId())) {
                        var confirmation = new KnowledgeRevisionConfirmDTO();
                        confirmation.setExpectedVersion(current.getDocument().getVersion());
                        confirmation.setRevisionId(input.getRevisionId());
                        documents.confirm(row.sourceId(), documentId, command, confirmation);
                    }
                    if (workflows.confirmChapter(
                                    row.id(),
                                    flow.getScopeVersion(),
                                    documentId,
                                    index,
                                    Ids.parse(input.getRevisionId()))
                            != 1) {
                        throw BizIllegalException.conflict();
                    }
                    if (affected.stream()
                                    .filter(ref -> ref.confirmedRevisionId() == null)
                                    .count()
                            == 1) {
                        // 逐项确认齐备后，反馈工作区开放同一批次的发布。
                        workflows.step(row.id(), "RELEASE");
                    }
                    feedback.touchIssue(row.id());
                    feedback.appendActivity(new Activity(
                            row.id(),
                            row.version() + 1,
                            UserContext.getUser(),
                            "STEP_COMPLETED",
                            null,
                            "DOCUMENT",
                            current.getDocument().getTitle() + " · "
                                    + current.getContent()
                                            .getSections()
                                            .get(index)
                                            .getTitle(),
                            null,
                            null));
                    return List.of(new ChangeVO("chapter", "已核对章节", null, input.getRevisionId()));
                });
    }

    /**
     * 章节办理人仅撤回本轮未发布的确切章节，再从正文或依据修订继续。
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public MutationVO reopenChapter(String id, String command, FeedbackChapterRevisionDTO input) {
        return commands.change(
                id, command, PROCESS, "feedback.knowledge.reopen-chapter", input.getExpectedVersion(), input, row -> {
                    var flow = requireWorkflow(row);
                    requireSource(row);
                    long actor = UserContext.getUser();
                    if (!canReopenChapter(row, flow, actor)) {
                        // 发布办理人或已被转派的旧办理人不能撤回章节确认。
                        throw BizIllegalException.denied();
                    }
                    long document = Ids.parse(input.getDocumentId());
                    long revision = Ids.parse(input.getRevisionId());
                    var item = workflows.chapters(row.id(), flow.getScopeVersion()).stream()
                            .filter(chapter -> chapter.documentId() == document
                                    && chapter.chapterIndex() == input.getChapterIndex())
                            .findFirst()
                            .orElseThrow(BizIllegalException::missing);
                    if (!Objects.equals(item.confirmedRevisionId(), revision) || item.bindingId() != null) {
                        // 只处理用户实际看到的待发布确认，旧版本需要重新读取。
                        throw BizIllegalException.conflict();
                    }
                    documents.requireUnpublishedRevision(row.sourceId(), document, revision);
                    if (workflows.reopenUnpublishedChapter(
                                    row.id(), flow.getScopeVersion(), document, input.getChapterIndex(), revision)
                            != 1) {
                        throw BizIllegalException.conflict();
                    }
                    workflows.step(row.id(), "DOCUMENT");
                    feedback.touchIssue(row.id());
                    feedback.appendActivity(new Activity(
                            row.id(),
                            row.version() + 1,
                            actor,
                            "STEP_REOPENED",
                            null,
                            "DOCUMENT",
                            item.title() + " · " + item.sectionTitle(),
                            null,
                            null));
                    return List.of(new ChangeVO("chapter", "待重新核对章节", input.getRevisionId(), null));
                });
    }

    /**
     * 发布前保留原章节分派人修改自己的确认，其他人员继续按当前发布权限办理。
     */
    private boolean canReopenChapter(Issue row, FeedbackWorkflowPO flow, long actor) {
        if (row.pendingSupplement() || !Set.of("DOCUMENT", "RELEASE").contains(flow.getStepCode())) {
            // 未到章节环节或结果已经生效时没有撤回入口。
            return false;
        }
        var handler = workflows.handler(row.id(), "DOCUMENT");
        return Objects.equals(handler == null ? row.assigneeId() : handler, actor) && canUseStep("DOCUMENT", actor);
    }

    /**
     * 按章对照正文与治理引用，其他章节修改不能充作本章修订。
     */
    private boolean sameChapter(KnowledgeDocumentVO before, KnowledgeDocumentVO after, int index) {
        return index < before.getContent().getSections().size()
                && index < after.getContent().getSections().size()
                && before.getContent()
                        .getSections()
                        .get(index)
                        .equals(after.getContent().getSections().get(index))
                && Set.copyOf(before.getReferences().stream()
                                .filter(ref -> ref.getSectionIndex() == index)
                                .toList())
                        .equals(Set.copyOf(after.getReferences().stream()
                                .filter(ref -> ref.getSectionIndex() == index)
                                .toList()));
    }

    /**
     * 接手确认和实际修复生效是两个独立判断。
     */
    @Override
    @Transactional
    public MutationVO handoff(String id, String command, FeedbackHandoffDTO input) {
        return commands.change(
                id, command, PROCESS, "feedback.issue.handoff", input.getExpectedVersion(), input, row -> {
                    var flow = requireWorkflow(row);
                    requireSource(row);
                    requireCurrentHandler(row, flow);
                    if (!"HANDOFF".equals(flow.getStepCode())) {
                        throw BizIllegalException.state("当前事项不在移交环节");
                    }
                    String team = requiredText(input.getTeam(), "请填写接手团队");
                    String reference = requiredText(input.getReference(), "请填写交接依据");
                    workflows.saveHandoff(row.id(), flow.getScopeVersion(), team, reference, input.isAccepted());
                    if (input.isAccepted()) {
                        workflows.step(row.id(), "EXTERNAL_WAIT");
                    }
                    feedback.touchIssue(row.id());
                    String activity = input.isAccepted()
                            ? "STEP_COMPLETED"
                            : "SOURCE_DATA".equals(flow.getRoute()) ? "SOURCE_FOLLOW_UP" : "TECHNICAL_FOLLOW_UP";
                    // 未确认接手时记录跟进，接手后才登记完成移交环节。
                    feedback.appendActivity(new Activity(
                            row.id(),
                            row.version() + 1,
                            UserContext.getUser(),
                            activity,
                            null,
                            input.isAccepted() ? "HANDOFF" : row.direction(),
                            team + " · " + reference,
                            input.isAccepted() ? null : "等待接手团队确认",
                            null));
                    return List.of(new ChangeVO("handoff", "接手确认", null, input.isAccepted() ? "已确认" : "待确认"));
                });
    }

    /**
     * 反馈负责人安排实际补充核查，在指定阶段等待必要证据。
     */
    @Override
    @Transactional
    public MutationVO addCheck(String id, String command, FeedbackKnowledgeCheckDTO input) {
        return commands.change(
                id, command, PROCESS, "feedback.knowledge.check.assign", input.getExpectedVersion(), input, row -> {
                    var flow = requireWorkflow(row);
                    requireSource(row);
                    long actor = UserContext.getUser();
                    if (!Objects.equals(row.assigneeId(), actor) || row.pendingSupplement()) {
                        throw BizIllegalException.denied();
                    }
                    if ("EXPECTED".equals(flow.getRoute()) && input.getReplacesCheckId() == null) {
                        // 已纳入本轮的必要核查可以接续，说明结案不再新增核查。
                        throw BizIllegalException.state("已核实为预期行为，请继续说明结案");
                    }
                    var pending = input.getReplacesCheckId() == null
                            ? null
                            : workflows.checks(row.id(), flow.getScopeVersion()).stream()
                                    .filter(check -> check.checkId() == input.getReplacesCheckId()
                                            && check.remainingImpact() != null)
                                    .findFirst()
                                    .orElseThrow(() -> BizIllegalException.state("该核查没有待接续的影响"));
                    String step = pending == null ? optionalText(input.getRequiredStep()) : pending.requiredStep();
                    var route = steps(flow);
                    if (step != null && route.indexOf(step) < route.indexOf(flow.getStepCode())) {
                        throw BizIllegalException.state("请为当前或后续环节安排必要核查");
                    }
                    long handler = Ids.parse(input.getHandlerId());
                    if (handler == actor) {
                        throw BizIllegalException.state("请选择其他人员办理关联核查");
                    }
                    verification.requireCandidate(handler);
                    if (!permissions.effective(handler).containsAll(Set.of("feedback.evidence", "query.view"))
                            || access.findSource(handler, row.sourceId()).isEmpty()) {
                        throw BizIllegalException.state("所选办理人尚无当前来源的核查权限");
                    }
                    var text = pending == null ? requiredText(input.getScope(), "请填写核查范围") : pending.remainingImpact();
                    workflows.addCheck(row.id(), row.version() + 1, flow.getScopeVersion(), handler, step, text);
                    if (pending != null
                            && workflows.settleCheck(row.id(), pending.checkId(), flow.getScopeVersion()) != 1) {
                        throw BizIllegalException.conflict();
                    }
                    feedback.touchIssue(row.id());
                    feedback.appendActivity(new Activity(
                            row.id(), row.version() + 1, actor, "CHECK_ASSIGNED", handler, step, text, null, null));
                    return List.of(new ChangeVO("check", "补充核查", null, "已分派"));
                });
    }

    /**
     * 取消必要核查时登记未覆盖影响，原依赖在安排接续前继续生效。
     */
    @Override
    @Transactional
    public MutationVO cancelCheck(String id, int checkId, String command, ChangeFeedbackTaskDTO input) {
        return commands.change(
                id,
                command,
                PROCESS,
                "feedback.knowledge.check.cancel",
                input.getExpectedVersion(),
                List.of(checkId, input),
                row -> {
                    var flow = requireWorkflow(row);
                    var actor = UserContext.getUser();
                    requireSource(row);
                    if (row.pendingSupplement() || !Objects.equals(row.assigneeId(), actor)) {
                        // 等待提问人补充期间保留核查和原依赖。
                        throw BizIllegalException.denied();
                    }
                    var check = workflows.checks(row.id(), flow.getScopeVersion()).stream()
                            .filter(entry -> entry.checkId() == checkId && "OPEN".equals(entry.state()))
                            .findFirst()
                            .orElseThrow(() -> BizIllegalException.state("当前核查状态已变化"));
                    var reason = requiredText(input.getReason(), "请填写取消原因");
                    var pending = check.requiredStep() != null && !input.isRemainingImpactCovered()
                            ? requiredText(input.getRemainingImpact(), "请说明需要接续的影响")
                            : null;
                    if (pending != null && pending.length() > 600) {
                        throw BizIllegalException.invalid("待接续的核查范围不能超过 600 字");
                    }
                    if (workflows.cancelCheck(row.id(), check.checkId(), flow.getScopeVersion(), pending) != 1) {
                        throw BizIllegalException.conflict();
                    }
                    feedback.touchIssue(row.id());
                    feedback.appendActivity(new Activity(
                            row.id(),
                            row.version() + 1,
                            actor,
                            "CHECK_CANCELLED",
                            check.handlerId(),
                            check.requiredStep(),
                            reason,
                            null,
                            null));
                    return List.of(new ChangeVO("check", "补充核查", "在办", "已取消"));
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
                    if (row.pendingSupplement()) {
                        // 暂停期间旧表单不能提交已保留的核查。
                        throw BizIllegalException.state("请先核齐必要补充");
                    }
                    long actor = UserContext.getUser();
                    var text = requiredText(input.getReason(), "请填写核查结论");
                    if (workflows.submitCheck(row.id(), check, flow.getScopeVersion(), actor, text) != 1) {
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
    public KnowledgeDocumentVO document(String id, String documentId, Integer index) {
        var row = requireIssue(feedback.issue(Ids.parse(id)));
        var flow = requireWorkflow(row);
        requireSource(row);
        if (documentId != null) {
            var scope = chapter(row, flow.getScopeVersion(), documentId, index);
            return documents.detail(row.sourceId(), scope.documentId(), null);
        }
        if (flow.getDocumentId() == null) {
            throw BizIllegalException.state("请先确认治理修订及受影响章节");
        }
        return documents.detail(row.sourceId(), flow.getDocumentId(), null);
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
        if ("GOVERNANCE".equals(flow.getStepCode())) {
            return references.reviewChapter(source, affectedChapter(row, flow, document, index), index);
        }
        var scope = chapter(row, flow.getScopeVersion(), documentId, index);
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
    public MutationVO generate(
            String id, int scopeVersion, String revision, String command, String documentId, Integer index) {
        var row = requireIssue(feedback.lockIssue(Ids.parse(id)));
        var flow = chapter(row, scopeVersion, documentId, index);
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
        chapter(row, input.getScopeVersion(), input.getDocumentId(), input.getChapterIndex());
        return suggestions.adoptFeedback(row.sourceId(), row.id(), Ids.parse(task), command, input);
    }

    /**
     * 手工编辑同样执行冻结范围和原文版本校验。
     */
    @Override
    @Transactional
    public MutationVO manual(String id, String command, FeedbackChapterDraftDTO input) {
        var row = requireIssue(feedback.lockIssue(Ids.parse(id)));
        return suggestions.manualFeedback(
                row.sourceId(),
                chapter(row, input.getScopeVersion(), input.getDocumentId(), input.getChapterIndex()),
                command,
                input);
    }

    /**
     * 按归因解析当前有效治理事实或指定知识章节。
     */
    private FeedbackWorkflowPO reviewTarget(Issue row, FeedbackKnowledgeReviewDTO input) {
        var source = catalog.source(row.sourceId(), false);
        return switch (input.getRoute()) {
            case "UNLOCATED" -> null;
            case "GOVERNANCE" -> {
                var target = input.getFact();
                if (target == null) {
                    throw BizIllegalException.invalid("请选择治理对象");
                }
                var address = new GovernanceTarget(
                        row.sourceId(),
                        Ids.parse(target.getObjectId()),
                        target.getKind(),
                        Ids.parse(target.getTargetId()));
                var fact = governance.require(source, address);
                if (!Objects.equals(input.getFactRevisionId(), fact.getRevisionId())) {
                    throw BizIllegalException.conflict();
                }
                yield new FeedbackWorkflowPO(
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
                var current = documents.detail(row.sourceId(), Ids.parse(input.getDocumentId()), null);
                if (!Objects.equals(input.getDocumentRevisionId(), current.getRevisionId())
                        || input.getChapterIndex() == null
                        || input.getChapterIndex()
                                >= current.getContent().getSections().size()) {
                    throw BizIllegalException.state("所选文档或章节已变化，请重新核对");
                }
                yield new FeedbackWorkflowPO(
                        row.id(),
                        row.version() + 1,
                        "KNOWLEDGE",
                        "DOCUMENT",
                        null,
                        null,
                        null,
                        null,
                        Ids.parse(input.getDocumentId()),
                        Ids.parse(input.getDocumentRevisionId()),
                        input.getChapterIndex());
            }
            case "EXISTING", "SOURCE_DATA", "TECHNICAL", "EXPECTED" -> new FeedbackWorkflowPO(
                    row.id(),
                    row.version() + 1,
                    input.getRoute(),
                    switch (input.getRoute()) {
                        case "EXISTING" -> "EXISTING";
                        case "EXPECTED" -> "EXPLAIN";
                        default -> "HANDOFF";
                    },
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
            default -> throw BizIllegalException.invalid("请选择有效的问题归因");
        };
    }

    /**
     * 初步方向维持既有处理结果协议，具体路线由独立流程列保存。
     */
    private String direction(FeedbackWorkflowPO flow) {
        if (flow == null) {
            return "UNDETERMINED";
        }
        return switch (flow.getRoute()) {
            case "TECHNICAL", "SOURCE_DATA" -> flow.getRoute();
            case "EXPECTED" -> "DEFINITION";
            default -> "KNOWLEDGE";
        };
    }

    /**
     * 同一稳定对象补记依据时保留已完成步骤，重新选对象才更换流程范围。
     */
    private boolean sameTarget(FeedbackWorkflowPO current, FeedbackWorkflowPO proposed) {
        if (current == null || proposed == null) {
            return current == null && proposed == null;
        }
        return current.getRoute().equals(proposed.getRoute())
                && ("GOVERNANCE".equals(proposed.getRoute())
                        ? Objects.equals(current.getObjectId(), proposed.getObjectId())
                                && Objects.equals(current.getFactKind(), proposed.getFactKind())
                                && Objects.equals(current.getFactTargetId(), proposed.getFactTargetId())
                        : Objects.equals(current.getDocumentId(), proposed.getDocumentId())
                                && Objects.equals(current.getChapterIndex(), proposed.getChapterIndex()));
    }

    /**
     * 已认可的独立核查可以接续。原依赖环节消失时保守地改为复验前核齐。
     */
    private void carryChecks(long issue, FeedbackWorkflowPO previous, FeedbackWorkflowPO next, List<Integer> selected) {
        int from = previous == null ? 0 : previous.getScopeVersion();
        int to = next == null ? 0 : next.getScopeVersion();
        var checks = workflows.checks(issue, from).stream()
                .filter(check -> !"CANCELLED".equals(check.state()) || check.remainingImpact() != null)
                .collect(Collectors.toMap(FeedbackKnowledgeWorkflowMapper.Check::checkId, value -> value));
        var keep = selected == null ? checks.keySet() : Set.copyOf(selected);
        for (int id : keep) {
            var check = checks.get(id);
            if (check == null) {
                throw BizIllegalException.conflict();
            }
            var step = check.requiredStep();
            if (step != null && next != null && !steps(next).contains(step)) {
                step = steps(next).stream()
                        .filter(code ->
                                Set.of("VERIFY", "EXTERNAL_VERIFY", "EXPLAIN").contains(code))
                        .findFirst()
                        .orElse(null);
            }
            workflows.carryCheck(issue, id, from, to, step);
        }
    }

    /**
     * 归因改变时停用不再适用的任务，保留的修复和以前的记录继续可追溯。
     */
    private void retainTasks(long issue, List<Integer> selected) {
        var keep = Set.copyOf(selected);
        for (var task : tasks.list(issue, true)) {
            if (!keep.contains(task.taskId())) {
                tasks.update(
                        task,
                        task.assigneeId(),
                        "CANCELLED",
                        task.reviewed(),
                        task.resultVersion(),
                        task.verificationVersion(),
                        false);
                tasks.setRemainingImpact(issue, task.taskId(), null);
            }
        }
    }

    /**
     * 归因决定已确认的阶段序列。
     */
    private List<String> steps(FeedbackWorkflowPO flow) {
        return switch (flow.getRoute()) {
            case "GOVERNANCE" -> List.of("GOVERNANCE", "DOCUMENT", "RELEASE", "VERIFY", "CLOSE");
            case "EXISTING" -> List.of("EXISTING", "VERIFY", "CLOSE");
            case "TECHNICAL", "SOURCE_DATA" -> List.of("HANDOFF", "EXTERNAL_WAIT", "EXTERNAL_VERIFY", "CLOSE");
            case "EXPECTED" -> List.of("EXPLAIN");
            default -> List.of("DOCUMENT", "RELEASE", "VERIFY", "CLOSE");
        };
    }

    /**
     * 治理身份归属当前事项的源。
     */
    private GovernanceTarget factTarget(Issue row, FeedbackWorkflowPO flow) {
        return new GovernanceTarget(row.sourceId(), flow.getObjectId(), flow.getFactKind(), flow.getFactTargetId());
    }

    /**
     * 章节实际引用必须来自已确认的稳定对象。
     */
    private boolean sameFact(GovernanceTargetVO target, FeedbackWorkflowPO flow) {
        return Objects.equals(Ids.parse(target.getObjectId()), flow.getObjectId())
                && Objects.equals(target.getKind(), flow.getFactKind())
                && Objects.equals(Ids.parse(target.getTargetId()), flow.getFactTargetId());
    }

    /**
     * 只允许核对实际引用本轮治理对象的同源章节。
     */
    private KnowledgeDocumentVO affectedChapter(Issue row, FeedbackWorkflowPO flow, long document, int index) {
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
    private FeedbackWorkflowPO requireWorkflow(Issue row) {
        var flow = workflows.selectById(row.id());
        if (flow == null || !assignable(row)) {
            throw BizIllegalException.state("当前事项尚未进入知识办理流程");
        }
        return flow;
    }

    /**
     * 修订入口实际复核当前章节与反馈办理身份。
     */
    private Scope chapter(Issue row, int version, String documentId, Integer chapterIndex) {
        requireSource(row);
        var flow = requireWorkflow(row);
        Long document = documentId == null ? flow.getDocumentId() : Ids.parse(documentId);
        Integer index = chapterIndex == null ? flow.getChapterIndex() : chapterIndex;
        if (document == null || index == null || (documentId == null) != (chapterIndex == null)) {
            throw BizIllegalException.state("请先确认修订章节");
        }
        chapters.require(row.sourceId(), row.id(), version, document, index, UserContext.getUser());
        return new Scope(
                flow.getIssueId(),
                flow.getScopeVersion(),
                document,
                index,
                flow.getObjectId(),
                flow.getFactKind(),
                flow.getFactTargetId(),
                flow.getFactRevisionId());
    }

    /**
     * 阶段操作必须发生在前置环节已经完成且补充齐全的范围内。
     */
    private void requireCurrentHandler(Issue row, FeedbackWorkflowPO flow) {
        if (row.pendingSupplement()
                || workflows.waitingOnCheck(row.id())
                || !canWork(row, flow, UserContext.getUser())) {
            throw BizIllegalException.denied();
        }
    }

    /**
     * 实际办理身份与阶段动作权限同时有效。
     */
    private boolean canWork(Issue row, FeedbackWorkflowPO flow, long actor) {
        var handler = workflows.handler(row.id(), assignmentStep(flow.getStepCode()));
        return Objects.equals(handler == null ? row.assigneeId() : handler, actor)
                && canUseStep(flow.getStepCode(), actor);
    }

    /**
     * 外部修复生效前沿用移交环节的分派，复验仍使用自己的分派。
     */
    private String assignmentStep(String step) {
        return "EXTERNAL_WAIT".equals(step) ? "HANDOFF" : step;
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
            case "EXISTING" -> codes.containsAll(Set.of(PROCESS, "releases.view"));
            case "HANDOFF", "EXTERNAL_WAIT" -> codes.contains(PROCESS);
            case "EXTERNAL_VERIFY" -> codes.containsAll(Set.of("feedback.verify", "query.view"));
            case "CLOSE", "EXPLAIN" -> codes.contains("feedback.close");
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
