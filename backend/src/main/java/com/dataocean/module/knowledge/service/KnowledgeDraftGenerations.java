package com.dataocean.module.knowledge.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.dataocean.common.Ids;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.common.security.UserContext;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.audit.entity.dto.AuditWriteDTO;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.feedback.service.FeedbackChapterAccess;
import com.dataocean.module.feedback.service.FeedbackChapterAccess.Scope;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.service.GovernanceKnowledgeService;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.service.MutationService;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.iam.service.ServiceActorPermission;
import com.dataocean.module.knowledge.entity.dto.FeedbackChapterDraftDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDocumentDraftDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDocumentDraftDTO.Fact;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDocumentDraftDTO.Section;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDocumentUpdateDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDraftAdoptionDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDraftGenerationDTO;
import com.dataocean.module.knowledge.entity.po.KnowledgePlanPO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDraftGenerationVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgePlanVO;
import com.dataocean.module.knowledge.mapper.KnowledgePlanMapper;
import com.dataocean.module.knowledge.service.KnowledgeDraftGenerationWire.Basis;
import com.dataocean.module.knowledge.service.KnowledgeDraftGenerationWire.Brief;
import com.dataocean.module.knowledge.service.KnowledgeDraftGenerationWire.Change;
import com.dataocean.module.knowledge.service.KnowledgeDraftGenerationWire.FeedbackChapter;
import com.dataocean.module.knowledge.service.KnowledgeDraftGenerationWire.Original;
import com.dataocean.module.knowledge.service.KnowledgeDraftGenerationWire.Request;
import com.dataocean.module.knowledge.service.KnowledgeDraftGenerationWire.Response;
import com.dataocean.module.knowledge.service.KnowledgeDraftGenerationWire.Snapshot;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;
import com.dataocean.module.model.service.ModelRegistry;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.core.JacksonException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 生成单篇知识正文，回读逐节差异并显式采纳到现有文档修订流程。
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class KnowledgeDraftGenerations {

    /**
     * 正文受理和回看沿用知识生成权限。
     */
    private static final String GENERATE = "knowledge.generate";

    /**
     * 单篇输入总量上限，覆盖正文和已确认治理资料。
     */
    private static final int MAX_INPUT_LENGTH = 100_000;

    /**
     * 文档已有的单份修订章节上限。
     */
    private static final int MAX_SECTIONS = 12;

    /**
     * 正文和规划共用任务队列与命令状态。
     */
    private final KnowledgePlanMapper tasks;

    /**
     * 草稿、历史和并发修订均复用正式文档服务。
     */
    private final KnowledgeDocuments documents;

    /**
     * 展开和固定当前章节的治理依赖。
     */
    private final KnowledgeReferences references;

    /**
     * 读取当前数据源和已确认治理事实。
     */
    private final GovernanceCatalog catalog;

    /**
     * 以权威源内身份复核冻结的治理资料。
     */
    private final GovernanceKnowledgeService governance;

    /**
     * 独立正文节点的模型绑定及密钥接口。
     */
    private final ModelRegistry models;

    /**
     * 判断知识内部服务是否在当前部署启用。
     */
    @Qualifier("knowledgePlanPythonClient")
    private final ObjectProvider<RestClient> worker;

    /**
     * 任务发起者的当前权限及可信业务上下文。
     */
    private final ServiceActorPermission actors;

    /**
     * 在线操作的真实权限检查。
     */
    private final PermissionService permissions;

    /**
     * 跨端命令、防重与文档写入的事务入口。
     */
    private final MutationService commands;

    /**
     * 保存正文生成任务的操作记录。
     */
    private final AuditService audit;

    /**
     * 已固定的正文、事实和结果均保存为强类型快照。
     */
    private final JsonCodec json;

    /**
     * 反馈登记、撤权及换对象时的当前章节资格。
     */
    private final FeedbackChapterAccess feedbackAccess;

    /**
     * 受理用户核对后的建议，冻结确切依据及当前正文模型修订。
     */
    public MutationVO create(long sourceId, long planId, String command, KnowledgeDraftGenerationDTO input) {
        return commands.execute(GENERATE, command, "knowledge-draft:" + planId, input, null, false, false, () -> {
            permissions.require("knowledge.view");
            var plan = owned(tasks.lock(planId), sourceId, "PLAN");
            if (!"SUCCEEDED".equals(plan.getState())) {
                // 只有已经实际形成并核对的建议能进入正文生成。
                throw BizIllegalException.state("请先完成文档规划");
            }
            var suggestions = json.read(plan.getResult(), KnowledgePlanningWire.Response.class)
                    .documents();
            int index = input.getSuggestionIndex();
            if (index >= suggestions.size()) {
                // 建议序号在已保存结果中解析。
                throw BizIllegalException.invalid("请重新选择规划建议");
            }
            var source = eligibleSource(sourceId);
            var snapshot = capture(source, plan, suggestions.get(index), input);
            var last = tasks.latestDraft(planId, index);
            if (last != null
                    && (last.getAppliedDocumentId() != null
                            || (!"FAILED".equals(last.getState()) && Objects.equals(snapshot, snapshot(last))))) {
                // 已采纳或同输入的在途与成功任务沿用原编号，避免重复外发。
                return accepted(command, last.getId(), source.name());
            }
            long revision = models.requireBinding(ModelRegistry.DOCUMENT_WRITE);
            models.verifyActive(revision);
            var actor = UserContext.current();
            long id = IdWorker.getId();
            tasks.insertDraft(
                    id,
                    sourceId,
                    actor.userId(),
                    actor.authenticationVersion(),
                    revision,
                    json.write(snapshot),
                    planId,
                    index);
            return accepted(command, id, source.name());
        });
    }

    /**
     * 只向同源任务的发起人展示可核对的逐节前后内容。
     */
    public KnowledgeDraftGenerationVO detail(long source, long planId, long id) {
        permissions.require("knowledge.view");
        var row = draft(tasks.selectById(id), source, planId);
        return read(row);
    }

    /**
     * 为反馈办理人明确选定的章节受理建议，同一冻结输入沿用任务。
     */
    public MutationVO createFeedback(long sourceId, Scope flow, String command) {
        return commands.execute(
                GENERATE, command, "feedback-chapter:" + flow.issueId(), flow, null, false, false, () -> {
                    permissions.require("knowledge.view");
                    permissions.require("knowledge.edit");
                    var actor = UserContext.current();
                    var source = eligibleSource(sourceId);
                    var snapshot = captureFeedback(source, flow, null);
                    var last = tasks.latestFeedbackDraft(
                            flow.issueId(), flow.documentId(), flow.chapterIndex(), actor.userId());
                    if (last != null && !"FAILED".equals(last.getState()) && Objects.equals(snapshot, snapshot(last))) {
                        // 同一冻结输入的任务仍可回读，无需再次外发。
                        return accepted(command, last.getId(), source.name());
                    }
                    long revision = models.requireBinding(ModelRegistry.FEEDBACK_CHAPTER_REVISION);
                    models.verifyActive(revision);
                    long id = IdWorker.getId();
                    tasks.insertFeedbackDraft(
                            id,
                            sourceId,
                            actor.userId(),
                            actor.authenticationVersion(),
                            revision,
                            json.write(snapshot),
                            flow.issueId(),
                            flow.documentId(),
                            flow.chapterIndex());
                    return accepted(command, id, source.name());
                });
    }

    /**
     * 只向当前有权办理的任务发起者回读反馈章节建议。
     */
    public KnowledgeDraftGenerationVO feedbackDetail(long source, long issue, long id) {
        permissions.require("knowledge.view");
        var row = feedbackDraft(tasks.selectById(id), source, issue);
        verifyFeedback(source, snapshot(row));
        return read(row);
    }

    /**
     * 回读同一队列保存的旧文与候选差异。
     */
    private KnowledgeDraftGenerationVO read(KnowledgePlanPO row) {
        var snapshot = snapshot(row);
        if (snapshot.original() != null) {
            // 更新差异包含原人工正文，回看时继续核对编辑资格。
            permissions.require("knowledge.edit");
        }
        var changes = row.getResult() == null
                ? List.<KnowledgeDraftGenerationVO.Change>of()
                : json.read(row.getResult(), Response.class).changes().stream()
                        .map(change -> view(snapshot, change))
                        .toList();
        return new KnowledgeDraftGenerationVO(
                Ids.text(row.getId()),
                row.getSuggestionIndex(),
                row.getState(),
                row.getFailureCode(),
                snapshot.original() == null ? null : snapshot.original().id(),
                Ids.text(row.getAppliedDocumentId()),
                changes);
    }

    /**
     * 显式采纳才落实际草稿。同一建议的重复提交不会额外创建文档或修订。
     */
    public MutationVO adopt(long sourceId, long planId, long id, String command, KnowledgeDraftAdoptionDTO input) {
        return commands.execute(
                "knowledge.edit", command, "knowledge-draft-adoption:" + id, input, null, false, false, () -> {
                    permissions.require(GENERATE);
                    permissions.require("knowledge.view");
                    owned(tasks.lock(planId), sourceId, "PLAN");
                    var row = draft(tasks.lock(id), sourceId, planId);
                    var latest = tasks.latestDraft(planId, row.getSuggestionIndex());
                    if (!"SUCCEEDED".equals(row.getState())
                            || latest.getId() != id
                            || row.getAppliedDocumentId() != null) {
                        // 已更新或已采纳的建议只能回看，不创建重复草稿。
                        throw BizIllegalException.state("本次正文建议已变更，请刷新后核对");
                    }
                    var snapshot = snapshot(row);
                    // 与正式文档写入共用源锁，防止复核和保存之间改绑治理依据。
                    var origin = catalog.source(sourceId, true);
                    verify(origin, snapshot);
                    var changes = json.read(row.getResult(), Response.class).changes();
                    var chosen = select(changes, input.getChanges(), snapshot.original() == null);
                    var saved = save(origin, command, snapshot, chosen);
                    if (tasks.applied(id, Ids.parse(saved.getTargetId())) != 1) {
                        // 草稿与采纳标记在同一事务回滚。
                        throw BizIllegalException.conflict();
                    }
                    return saved;
                });
    }

    /**
     * 人工编辑后采纳一条反馈建议，确认对象版本及当次治理依据。
     */
    public MutationVO adoptFeedback(long sourceId, long issue, long id, String command, FeedbackChapterDraftDTO input) {
        return commands.execute(
                "knowledge.edit", command, "feedback-chapter-adoption:" + id, input, null, false, false, () -> {
                    if (input.getBasisFingerprint() != null) {
                        throw BizIllegalException.invalid("仅更新依据请使用手工修订入口");
                    }
                    permissions.require(GENERATE);
                    permissions.require("knowledge.view");
                    var row = feedbackDraft(tasks.lock(id), sourceId, issue);
                    var snapshot = snapshot(row);
                    requireDraftBaseline(snapshot, input);
                    var latest = tasks.latestFeedbackDraft(
                            issue,
                            Ids.parse(snapshot.original().id()),
                            snapshot.feedback().chapterIndex(),
                            UserContext.getUser());
                    if (!"SUCCEEDED".equals(row.getState())
                            || row.getAppliedDocumentId() != null
                            || latest == null
                            || latest.getId() != id) {
                        // 旧建议或已办理的建议只能回看。
                        throw BizIllegalException.state("本次正文建议已变更，请刷新后核对");
                    }
                    var origin = catalog.source(sourceId, true);
                    verify(origin, snapshot);
                    var changes = json.read(row.getResult(), Response.class).changes();
                    if (changes.isEmpty()) {
                        // 模型返回无需变更时仍可走独立手工修订。
                        throw BizIllegalException.state("本次未生成可采纳的章节建议");
                    }
                    var change = changes.get(0);
                    var saved = saveFeedbackChapter(origin, command, snapshot, input, change.basis());
                    if (tasks.applied(id, Ids.parse(saved.getTargetId())) != 1) {
                        // 正文写入和采纳标记在同一事务中推进。
                        throw BizIllegalException.conflict();
                    }
                    return saved;
                });
    }

    /**
     * 未配置模型或建议不适用时，仍可对同一确认章节手工保存草稿。
     */
    public MutationVO manualFeedback(long sourceId, Scope flow, String command, FeedbackChapterDraftDTO input) {
        return commands.execute(
                "knowledge.edit",
                command,
                "feedback-chapter-manual:" + flow.issueId(),
                input,
                null,
                false,
                false,
                () -> {
                    permissions.require("knowledge.view");
                    var origin = catalog.source(sourceId, true);
                    var snapshot = captureFeedback(origin, flow, input.getBasisFingerprint());
                    requireDraftBaseline(snapshot, input);
                    var basis = snapshot.brief().facts().stream()
                            .filter(Basis::selected)
                            .map(Basis::number)
                            .toList();
                    return saveFeedbackChapter(origin, command, snapshot, input, basis);
                });
    }

    /**
     * 共用队列领取后独立调用正文模型，续查失败时记录外发未知且不重放。
     */
    void dispatch(KnowledgePlanPO row, RestClient client) {
        long id = row.getId();
        try {
            var snapshot = snapshot(row);
            var rights = snapshot.original() == null
                    ? new String[] {"knowledge.view", GENERATE}
                    : new String[] {"knowledge.view", GENERATE, "knowledge.edit"};
            var model = actors.asActor(
                    row.getRequestedBy(),
                    row.getAuthenticationVersion(),
                    () -> {
                        // 首次外发检查绑定修订、事实和原文档并发版本。
                        verify(eligibleSource(row.getSourceId()), snapshot);
                        return models.invocation(row.getModelRevisionId(), 55);
                    },
                    rights);
            var original = snapshot.original() == null
                    ? List.<KnowledgeDocumentVO.Section>of()
                    : snapshot.original().sections();
            boolean chapter = snapshot.feedback() != null;
            if (chapter) {
                // 反馈只外发正在修订的一节，不发送无关章节。
                original = List.of(original.get(snapshot.feedback().chapterIndex()));
            }
            var bytes = client.post()
                    .uri("/internal/v1/knowledge/document-drafts")
                    .body(new Request(Ids.text(id), model, snapshot.brief(), original, chapter))
                    .retrieve()
                    .body(byte[].class);
            // 引用序号必须来自原始整数，不能在反序列化时截断后指向别的治理依据。
            var result = bytes == null ? null : JsonCodec.readStrict(bytes, Response.class);
            if (chapter) {
                // 模型只知道局部序号，服务端映射回冻结的实际章节编号。
                result = feedbackResponse(result, snapshot.feedback().chapterIndex());
            }
            String problem = validationProblem(result, snapshot);
            if (problem != null) {
                // 限定为任务和本轮序号，不记录正文、模型响应及治理资料。
                log.warn("知识正文校验失败，task={}，原因={}", id, problem);
                tasks.fail(id, "INVALID_DRAFT");
                return;
            }
            actors.asActor(
                    row.getRequestedBy(),
                    row.getAuthenticationVersion(),
                    () -> {
                        // 在结果可读取前复核外发期间可能变化的业务依据及权限。
                        verify(eligibleSource(row.getSourceId()), snapshot);
                        models.verifyActive(row.getModelRevisionId());
                        return null;
                    },
                    rights);
            tasks.complete(id, json.write(result));
        } catch (ResourceAccessException unknown) {
            // 传输超时无法断言未发生模型请求。
            tasks.fail(id, "MODEL_RESULT_UNKNOWN");
        } catch (RestClientException | JacksonException failed) {
            // 业务状态不包含内部模型的 HTTP 响应。
            tasks.fail(id, "MODEL_FAILED");
        } catch (BizIllegalException changed) {
            // 撤权、来源或原文档变化均中止生成或交付。
            tasks.fail(id, "DRAFT_INPUT_UNAVAILABLE");
        } catch (RuntimeException failure) {
            // 日志只记录任务号和异常类型。
            log.warn("知识正文执行失败，task={}，异常类={}", id, failure.getClass().getSimpleName());
            tasks.fail(id, "DRAFT_FAILED");
        }
    }

    /**
     * 对单章节工作拒绝跨节返回和模型自行新增章节。
     */
    private Response feedbackResponse(Response response, int index) {
        if (response == null || response.changes() == null || response.changes().size() > 1) {
            return null;
        }
        if (response.changes().isEmpty()) {
            return response;
        }
        var change = response.changes().get(0);
        if (change == null || !Objects.equals(change.sectionIndex(), 0)) {
            return null;
        }
        return new Response(List.of(new Change(index, change.title(), change.body(), change.basis())));
    }

    /**
     * 固定主动事实、必要依赖、核对后的文档职责及旧正文版本。
     */
    private Snapshot capture(
            Source source,
            KnowledgePlanPO plan,
            KnowledgePlanVO.Suggestion suggestion,
            KnowledgeDraftGenerationDTO input) {
        var prior = json.read(plan.getSnapshot(), KnowledgePlanningWire.Snapshot.class);
        if (!Objects.equals(source.configurationId(), prior.configuration())) {
            // 原规划连接发生变化时，重新规划并核对来源。
            throw new BizIllegalException(ErrorCode.DEPENDENCY_STALE, "来源配置已变化，请重新规划");
        }
        var chosen = new ArrayList<Fact>();
        for (int number : new HashSet<>(input.getBasis()).stream().sorted().toList()) {
            // 用户只能在当前规划已展示的范围内发起生成。
            if (number > prior.facts().size()) {
                throw BizIllegalException.invalid("所选治理依据不在原规划范围内");
            }
            var fact = prior.facts().get(number - 1).fact();
            verifyFact(source, fact);
            chosen.add(factInput(fact));
        }
        var basis = bindBasis(source, chosen);
        Original original = null;
        if (suggestion.existingDocumentId() != null) {
            // 已有文档的更新以当前正文为对照，只有编辑者可同意外发。
            permissions.require("knowledge.edit");
            var current = documents.detail(source.id(), Ids.parse(suggestion.existingDocumentId()), null);
            original = new Original(
                    current.getDocument().getId(),
                    current.getRevisionId(),
                    current.getDocument().getVersion(),
                    current.getContent().getSections());
        }
        return bounded(new Snapshot(
                source.configurationId(),
                new Brief(
                        input.getTitle().strip(),
                        input.getPurpose().strip(),
                        suggestion.questions(),
                        suggestion.exclusions(),
                        suggestion.gaps(),
                        basis),
                original));
    }

    /**
     * 确认章节的主动依据并展开必要依赖，复用文档草稿的证据规则。
     */
    private List<Basis> bindBasis(Source source, List<Fact> chosen) {
        var section = new Section();
        section.setFacts(chosen);
        var scope = new KnowledgeDocumentDraftDTO();
        scope.setSections(List.of(section));
        var basis = new ArrayList<Basis>();
        for (var ref : references.capture(source, scope)) {
            // 扩展自已确认定义的依赖只用于解释其真实业务含义。
            var fact = governance.require(
                    source, new GovernanceTarget(source.id(), ref.objectId(), ref.kind(), ref.targetId()));
            if (ref.factRevisionId() != Ids.parse(fact.getRevisionId())
                    || ref.generation() != fact.getGeneration()
                    || ref.structureRevisionId() != Ids.parse(fact.getStructureRevisionId())) {
                throw new BizIllegalException(ErrorCode.DEPENDENCY_STALE, "治理依据已变化，请重新核对");
            }
            basis.add(new Basis(basis.size() + 1, ref.selected(), fact));
        }
        return basis;
    }

    /**
     * 从当前文档和已确认的反馈范围冻结单一章节，治理依据以有效确认读取。
     */
    private Snapshot captureFeedback(Source source, Scope flow, String reviewedFingerprint) {
        feedbackAccess.require(
                source.id(),
                flow.issueId(),
                flow.scopeVersion(),
                flow.documentId(),
                flow.chapterIndex(),
                UserContext.getUser());
        var current = documents.detail(source.id(), flow.documentId(), null);
        var content = current.getContent();
        if (flow.chapterIndex() >= content.getSections().size()) {
            throw BizIllegalException.state("所选章节已变化，请重新核对");
        }
        var refreshed = references.refreshChapter(source, current, flow.chapterIndex());
        // 确认对象也可能是指标的间接依据，仍需核对其实际冻结版本。
        if (flow.factRevisionId() != null
                && refreshed.stream()
                        .noneMatch(ref -> Objects.equals(flow.objectId(), ref.objectId())
                                && Objects.equals(flow.factKind(), ref.kind())
                                && Objects.equals(flow.factTargetId(), ref.targetId())
                                && Objects.equals(flow.factRevisionId(), ref.factRevisionId()))) {
            throw new BizIllegalException(ErrorCode.DEPENDENCY_STALE, "反馈已确认的治理修订发生变化");
        }
        if (reviewedFingerprint != null && !reviewedFingerprint.equals(references.chapterFingerprint(refreshed))) {
            throw new BizIllegalException(ErrorCode.DEPENDENCY_STALE, "章节治理依据已变化，请重新核对");
        }
        var basis = new ArrayList<Basis>();
        for (var entry : references.readVerified(source, refreshed).entrySet()) {
            // 模型与手工保存沿用同一组主动依据和必要依赖。
            basis.add(new Basis(basis.size() + 1, entry.getKey().selected(), entry.getValue()));
        }
        return bounded(new Snapshot(
                source.configurationId(),
                new Brief(
                        content.getTitle(), content.getPurpose(), content.getQuestions(), List.of(), List.of(), basis),
                new Original(
                        current.getDocument().getId(),
                        current.getRevisionId(),
                        current.getDocument().getVersion(),
                        content.getSections()),
                new FeedbackChapter(flow.issueId(), flow.scopeVersion(), flow.chapterIndex())));
    }

    /**
     * 完整快照控制在现有正文任务容量内。
     */
    private Snapshot bounded(Snapshot snapshot) {
        if (json.write(snapshot).length() > MAX_INPUT_LENGTH) {
            // 拒绝不完整外发，用户可收窄本次主动治理范围。
            throw new BizIllegalException(ErrorCode.CAPACITY_EXCEEDED, "资料超过单次正文生成容量，请收窄所选依据");
        }
        return snapshot;
    }

    /**
     * 重新核对本次实际输入，并拒绝对其他正文版本采纳更新。
     */
    private void verify(Source source, Snapshot snapshot) {
        verifyFeedback(source.id(), snapshot);
        if (!Objects.equals(source.configurationId(), snapshot.configuration())) {
            // 底层连接变更后原输入不再代表当前来源。
            throw new BizIllegalException(ErrorCode.DEPENDENCY_STALE, "来源配置已变化");
        }
        for (var basis : snapshot.brief().facts()) {
            // 已补齐的必要依赖也必须保留实际固定修订。
            verifyFact(source, basis.fact());
        }
        if (snapshot.original() != null) {
            // 就算正文内容一样，原文档的聚合并发版本依然必须相同。
            current(source.id(), snapshot.original());
        }
    }

    /**
     * 始终在发起者上下文复验反馈范围及办理归属。
     */
    private void verifyFeedback(long source, Snapshot snapshot) {
        if (snapshot.feedback() != null) {
            var chapter = snapshot.feedback();
            feedbackAccess.require(
                    source,
                    chapter.issueId(),
                    chapter.scopeVersion(),
                    Ids.parse(snapshot.original().id()),
                    chapter.chapterIndex(),
                    UserContext.getUser());
        }
    }

    /**
     * 只保存选定章节的人工正文，其他章节仍沿用正式文档写入时的治理校验。
     */
    private MutationVO saveFeedbackChapter(
            Source source, String command, Snapshot snapshot, FeedbackChapterDraftDTO input, List<Integer> basis) {
        int index = snapshot.feedback().chapterIndex();
        var old = snapshot.original().sections().get(index);
        if (input.getBasisFingerprint() != null) {
            if (input.getBody() != null) {
                throw BizIllegalException.invalid("仅更新依据时请保留原正文");
            }
            // 依据更新沿用冻结原文，同文同据由文档写入拒绝产生新版本。
            return save(source, command, snapshot, List.of(new Change(index, old.getTitle(), old.getBody(), basis)));
        }
        if (input.getBody() == null
                || input.getBody().isBlank()
                || old.getBody().strip().equals(input.getBody().strip())) {
            throw BizIllegalException.invalid("请修改正文后再确认章节修订");
        }
        return save(
                source,
                command,
                snapshot,
                List.of(new Change(index, old.getTitle(), input.getBody().strip(), basis)));
    }

    /**
     * 浏览器提交的正文来自其确实看到的范围和原文，不能覆盖后来产生的修改。
     */
    private void requireDraftBaseline(Snapshot snapshot, FeedbackChapterDraftDTO input) {
        if (snapshot.feedback().scopeVersion() != input.getScopeVersion()
                || !snapshot.original().revisionId().equals(input.getDocumentRevisionId())) {
            throw BizIllegalException.conflict();
        }
    }

    /**
     * 依据源内稳定身份核查实际确认、对象世代和结构修订。
     */
    private void verifyFact(Source source, GovernanceFactVO expected) {
        var target = expected.getTarget();
        var current = governance.require(
                source,
                new GovernanceTarget(
                        source.id(),
                        Ids.parse(target.getObjectId()),
                        target.getKind(),
                        Ids.parse(target.getTargetId())));
        if (!expected.getRevisionId().equals(current.getRevisionId())
                || expected.getGeneration() != current.getGeneration()
                || !expected.getStructureRevisionId().equals(current.getStructureRevisionId())) {
            // 只接受原先核对的确切依据。
            throw new BizIllegalException(ErrorCode.DEPENDENCY_STALE, "治理依据已变化，请重新核对");
        }
    }

    /**
     * 当前文档必须仍处在生成时冻结的版本。
     */
    private KnowledgeDocumentVO current(long source, Original original) {
        var document = documents.detail(source, Ids.parse(original.id()), null);
        if (!original.revisionId().equals(document.getRevisionId())
                || original.version() != document.getDocument().getVersion()) {
            // 拒绝在他人的后续修订或确认之后覆盖正文。
            throw new BizIllegalException(ErrorCode.DEPENDENCY_STALE, "原文档已变化，请重新生成更新建议");
        }
        return document;
    }

    /**
     * 按来源治理目录和内部模型服务状态检查正文生成资格。
     */
    private Source eligibleSource(long id) {
        var source = catalog.source(id, false);
        if (!"ENABLED".equals(source.lifecycle()) || source.snapshotId() == null || source.scopePending()) {
            // 无可用已采集目录时没有可发给模型的有效事实。
            throw BizIllegalException.state("当前数据源尚无可用的已采集治理目录");
        }
        if (worker.getIfAvailable() == null) {
            // 缺少内部模型服务时无法生成正文。
            throw BizIllegalException.state("知识模型服务暂不可用");
        }
        return source;
    }

    /**
     * 只返回首个校验问题和任务内序号，校验通过时返回空值。
     */
    static String validationProblem(Response response, Snapshot snapshot) {
        if (response == null || response.changes() == null) {
            // 包含反馈修订返回了错误章节的情形。
            return "INVALID_RESPONSE";
        }
        if (response.changes().size() > MAX_SECTIONS
                || (snapshot.original() == null && response.changes().isEmpty())) {
            // 仅已有文档允许明确得到无需修改的结果。
            return "SECTION_COUNT";
        }
        var replaced = new HashSet<Integer>();
        var covered = new HashSet<Integer>();
        var basis = snapshot.brief().facts();
        int originalCount =
                snapshot.original() == null ? 0 : snapshot.original().sections().size();
        for (int i = 0; i < response.changes().size(); i++) {
            // 每个章节都携带可保存的正文与本轮主动事实编号。
            var change = response.changes().get(i);
            if (change == null
                    || change.title() == null
                    || change.title().isBlank()
                    || change.title().length() > 100
                    || change.body() == null
                    || change.body().isBlank()
                    || change.body().length() > 6000) {
                // 跨端长度限制按平台实际可保存的内容检查。
                return "SECTION_TEXT@" + (i + 1);
            }
            if (change.basis() == null
                    || change.basis().isEmpty()
                    || change.basis().size() > 24
                    || new HashSet<>(change.basis()).size() != change.basis().size()
                    || change.basis().stream()
                            .anyMatch(n -> n == null
                                    || n < 1
                                    || n > basis.size()
                                    || !basis.get(n - 1).selected())) {
                // 只定位问题章节，不把不可信的外部编号写入日志。
                return "SECTION_BASIS@" + (i + 1);
            }
            covered.addAll(change.basis());
            Integer index = change.sectionIndex();
            if (index != null && (index < 0 || index >= originalCount || !replaced.add(index))) {
                // 每个现有章节最多有一次待采纳替换。
                return "SECTION_INDEX@" + (i + 1);
            }
        }
        // 新建不能静默漏掉已选依据。更新只返回差异，未改章节仍以原文为准。
        if (snapshot.original() == null) {
            // 只使用任务快照中的可信编号定位缺引。
            for (var item : basis) {
                // 必要依赖不要求作为独立章节依据。
                if (item.selected() && !covered.contains(item.number())) {
                    return "MISSING_BASIS@" + item.number();
                }
            }
        }
        return null;
    }

    /**
     * 新建采纳完整草稿，更新按用户勾选的序号保留原建议次序。
     */
    private List<Change> select(List<Change> changes, List<Integer> choices, boolean create) {
        var indexes = new HashSet<>(choices);
        if (indexes.size() != choices.size()
                || indexes.stream().anyMatch(index -> index >= changes.size())
                || (create && indexes.size() != changes.size())) {
            // 不能采用并未在实际生成结果里展示的内容。
            throw BizIllegalException.invalid("请选择可采纳的正文建议");
        }
        return indexes.stream().sorted().map(changes::get).toList();
    }

    /**
     * 首稿复用正文草稿能力；更新时保留未选择的人工章节和原文档元数据。
     */
    private MutationVO save(Source origin, String command, Snapshot snapshot, List<Change> chosen) {
        long source = origin.id();
        var brief = snapshot.brief();
        if (snapshot.original() == null) {
            // 初稿在作者采纳前没有实际文档与确认状态。
            var body = new KnowledgeDocumentDraftDTO();
            body.setTitle(brief.title());
            body.setPurpose(brief.purpose());
            body.setQuestions(brief.questions());
            body.setExclusions(String.join("\n", brief.exclusions()));
            body.setSections(
                    chosen.stream().map(change -> section(brief, change)).toList());
            return documents.createDraft(source, command, body);
        }
        var original = snapshot.original();
        var current = current(source, original);
        verifyRetainedBasis(origin, current, chosen);
        var content = current.getContent();
        var sections = new ArrayList<Section>();
        for (int i = 0; i < content.getSections().size(); i++) {
            // 未采纳章节仍指向用户保存的原内容及其主动治理修订。
            int index = i;
            var prior = content.getSections().get(index);
            var section = new Section();
            section.setTitle(prior.getTitle());
            section.setBody(prior.getBody());
            section.setEditorNote(prior.getEditorNote());
            section.setFacts(current.getReferences().stream()
                    .filter(ref -> ref.isSelected() && ref.getSectionIndex() == index)
                    .map(ref -> factInput(
                            ref.getTarget().getObjectId(),
                            ref.getTarget().getKind(),
                            ref.getTarget().getTargetId(),
                            ref.getFactRevisionId()))
                    .toList());
            sections.add(section);
        }
        for (var change : chosen) {
            // 选择替换才改写原节，新增内容追加到原章节之后。
            var section = section(brief, change);
            if (change.sectionIndex() == null) {
                sections.add(section);
            } else {
                // 原有人工文字和既有备注均保留；若过长则先由作者整理，不截断。
                var before = sections.get(change.sectionIndex());
                var retained = before.getEditorNote();
                if (!Objects.equals(before.getBody(), section.getBody())
                        || !Objects.equals(before.getTitle(), section.getTitle())) {
                    // 仅换绑依据不复制相同正文，保留原备注和真实版本差异。
                    retained = String.join(
                                    "\n\n", Objects.toString(retained, ""), before.getTitle() + "\n" + before.getBody())
                            .strip();
                    if (retained.length() > 24000) {
                        throw BizIllegalException.invalid("原稿和备注过长，请先整理本节的编辑备注");
                    }
                }
                section.setEditorNote(retained);
                sections.set(change.sectionIndex(), section);
            }
        }
        if (sections.size() > MAX_SECTIONS) {
            // 原文档保持不动，作者可以减少本次采纳的新增章节。
            throw BizIllegalException.invalid("采纳后正文超过十二节，请减少本次新增章节");
        }
        var body = new KnowledgeDocumentUpdateDTO();
        body.setExpectedVersion(original.version());
        body.setTitle(content.getTitle());
        body.setPurpose(content.getPurpose());
        body.setExclusions(content.getExclusions());
        body.setQuestions(content.getQuestions());
        body.setSections(sections);
        var saved = documents.saveDraft(source, Ids.parse(original.id()), command, body);
        if (saved.getVersion() == original.version()) {
            // 同文同据没有产生新的可确认修订。
            throw BizIllegalException.state("所选建议与当前正文及依据一致");
        }
        return saved;
    }

    /**
     * 未选择章节仍保留原治理修订。其必要依赖已变更时先要求人工核对，避免随部分更新静默改绑。
     */
    private void verifyRetainedBasis(Source origin, KnowledgeDocumentVO current, List<Change> chosen) {
        var replaced = new HashSet<Integer>();
        chosen.forEach(change -> replaced.add(change.sectionIndex()));
        var retained = current.getReferences().stream()
                .filter(ref -> !replaced.contains(ref.getSectionIndex()))
                .map(ref -> new Reference(
                        ref.getSectionIndex(),
                        origin.id(),
                        Ids.parse(ref.getTarget().getObjectId()),
                        ref.getGeneration(),
                        ref.getTarget().getKind(),
                        Ids.parse(ref.getTarget().getTargetId()),
                        Ids.parse(ref.getFactRevisionId()),
                        Ids.parse(ref.getStructureRevisionId()),
                        ref.isSelected(),
                        ref.getLabel()))
                .toList();
        references.verify(origin, retained);
    }

    /**
     * 将模型序号映射为经过同源核对的草稿输入。
     */
    private Section section(Brief brief, Change change) {
        var section = new Section();
        section.setTitle(change.title());
        section.setBody(change.body());
        section.setFacts(change.basis().stream()
                .map(n -> factInput(brief.facts().get(n - 1).fact()))
                .toList());
        return section;
    }

    /**
     * 回显建议正文、对应原节和实际确认身份。
     */
    private KnowledgeDraftGenerationVO.Change view(Snapshot snapshot, Change change) {
        var original = change.sectionIndex() == null
                ? null
                : snapshot.original().sections().get(change.sectionIndex());
        var proposed = new KnowledgeDocumentVO.Section(change.title(), change.body());
        var basis = change.basis().stream()
                .map(number -> {
                    var fact = snapshot.brief().facts().get(number - 1).fact();
                    var target = fact.getTarget();
                    return new KnowledgePlanVO.FactReference(
                            number,
                            fact.getLabel(),
                            target.getObjectId(),
                            target.getKind(),
                            target.getTargetId(),
                            fact.getRevisionId());
                })
                .toList();
        return new KnowledgeDraftGenerationVO.Change(original, proposed, basis);
    }

    /**
     * 复用文档草稿已有的引用输入模型。
     */
    private Fact factInput(GovernanceFactVO fact) {
        var target = fact.getTarget();
        return factInput(target.getObjectId(), target.getKind(), target.getTargetId(), fact.getRevisionId());
    }

    /**
     * 在草稿中保存稳定治理身份与确切修订。
     */
    private Fact factInput(String object, String kind, String target, String revision) {
        var result = new Fact();
        result.setObjectId(object);
        result.setKind(kind);
        result.setTargetId(target);
        result.setRevisionId(revision);
        return result;
    }

    /**
     * 读取作者、来源与类别均匹配的任务。
     */
    private KnowledgePlanPO owned(KnowledgePlanPO row, long source, String operation) {
        if (row == null
                || row.getSourceId() != source
                || row.getRequestedBy() != UserContext.getUser()
                || !operation.equals(row.getOperation())) {
            // 隐藏其他用户、数据源和任务类型的存在。
            throw BizIllegalException.missing();
        }
        return row;
    }

    /**
     * 正文任务必须属于确切原规划。
     */
    private KnowledgePlanPO draft(KnowledgePlanPO row, long source, long plan) {
        var result = owned(row, source, "WRITE");
        if (result.getParentPlanId() != plan) {
            // 不能从无关规划地址读取或采纳结果。
            throw BizIllegalException.missing();
        }
        return result;
    }

    /**
     * 独立反馈正文任务不可从其他反馈或规划入口获取。
     */
    private KnowledgePlanPO feedbackDraft(KnowledgePlanPO row, long source, long issue) {
        var result = owned(row, source, "FEEDBACK_WRITE");
        var chapter = snapshot(result).feedback();
        if (chapter == null || chapter.issueId() != issue) {
            throw BizIllegalException.missing();
        }
        return result;
    }

    /**
     * 读取队列中正文专用的冻结快照。
     */
    private Snapshot snapshot(KnowledgePlanPO row) {
        return json.read(row.getSnapshot(), Snapshot.class);
    }

    /**
     * 任务受理与人工操作记录一起提交，引用编号可由命令状态回查。
     */
    private MutationVO accepted(String command, long id, String sourceName) {
        audit.record(AuditWriteDTO.builder()
                .actionCode(GENERATE)
                .targetType("knowledge_draft_generation")
                .targetId(Ids.text(id))
                .targetName(sourceName)
                .securityVersion(commands.auditSecurityVersion(false))
                .commandId(command)
                .build());
        return new MutationVO(command, "knowledge_draft_generation", Ids.text(id), 1);
    }
}
