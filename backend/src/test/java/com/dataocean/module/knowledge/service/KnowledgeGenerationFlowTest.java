package com.dataocean.module.knowledge.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.JsonCodec;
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
import com.dataocean.module.knowledge.entity.dto.KnowledgeDocumentDraftDTO.Fact;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDocumentUpdateDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDraftAdoptionDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDraftGenerationDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgePlanDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeTestDraftDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeTestSuggestionAdoptionDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeTestSuggestionDTO;
import com.dataocean.module.knowledge.entity.po.KnowledgePlanPO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Content;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Section;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.Document;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.Revision;
import com.dataocean.module.knowledge.mapper.KnowledgePlanMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeTestMapper;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;
import com.dataocean.module.model.service.ModelRegistry;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.json.JsonMapper;

/**
 * 规划、正文与题单建议通过真实序列化边界核对，只隔离来源存取、身份和远端服务。
 */
class KnowledgeGenerationFlowTest {

    /**
     * 冻结任务和申请人。
     */
    final KnowledgePlanMapper jobs = mock(KnowledgePlanMapper.class);

    /**
     * 已确认正文的固定修订。
     */
    final KnowledgeDocumentMapper revisions = mock(KnowledgeDocumentMapper.class);

    /**
     * 同篇已保存的标准题。
     */
    final KnowledgeTestMapper existing = mock(KnowledgeTestMapper.class);

    /**
     * 标准题采纳只能创建草稿。
     */
    final KnowledgeTests questions = mock(KnowledgeTests.class);

    /**
     * 正文采纳只能更新原稿。
     */
    final KnowledgeDocuments documents = mock(KnowledgeDocuments.class);

    /**
     * 同源已确认依据。
     */
    final KnowledgeReferences references = mock(KnowledgeReferences.class);

    /**
     * 当前来源状态。
     */
    final GovernanceCatalog catalog = mock(GovernanceCatalog.class);

    /**
     * 当前有效的治理事实。
     */
    final GovernanceKnowledgeService governance = mock(GovernanceKnowledgeService.class);

    /**
     * 绑定到当前调用的模型修订。
     */
    final ModelRegistry models = mock(ModelRegistry.class);

    /**
     * 执行前后复核原发起人。
     */
    final ServiceActorPermission actors = mock(ServiceActorPermission.class);

    /**
     * 真实操作所需页面权限。
     */
    final PermissionService permissions = mock(PermissionService.class);

    /**
     * 以隔离身份执行原业务命令。
     */
    final MutationService commands = mock(MutationService.class);

    /**
     * 记录受理的原命令。
     */
    final AuditService audit = mock(AuditService.class);

    /**
     * 还原固定任务内容。
     */
    final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 修订中有未获治理确认的旧稿，仅作者在后台回看。
     */
    private final Section old = new Section("测点", "按采集时刻记录", "作者私有备注");

    /**
     * 真实文档可以有多节。
     */
    private final Content body = new Content("观测", "记录水位", "", List.of("测量时间"), List.of(old));

    /**
     * 使用同一来源核验目标和修订。
     */
    private final Source source = new Source(1, "观测库", "ENABLED", 2L, 3L, 1, false, null, null, null, null);

    /**
     * 模拟已通过外层幂等校验的操作编号。
     */
    private final String command = UUID.randomUUID().toString();

    /**
     * 原规划任务保存的单项依据。
     */
    private final GovernanceTarget target = GovernanceTarget.table(1, 3);

    /**
     * 当前待派发的规划、正文或标准题。
     */
    private final KnowledgePlanPO job = new KnowledgePlanPO();

    /**
     * 按场景回送结构化决定。
     */
    private String reply;

    /**
     * 拦截实际出站体以核对范围。
     */
    private String sent;

    /**
     * 后台按任务类型派发。
     */
    private KnowledgePlans plans;

    /**
     * 文档草稿及其采纳。
     */
    private KnowledgeDraftGenerations drafts;

    /**
     * 标准题生成与人工采纳。
     */
    private KnowledgeTestSuggestions suggestions;

    /**
     * 以同一审批身份提供可用来源及固定事实，不使用真实凭据或模型。
     */
    @BeforeEach
    void setup() {
        var principal = new IamPrincipal(7L, 8L, "editor", "编辑人");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal, null));
        var worker = RestClient.builder()
                .baseUrl("http://127.0.0.1")
                .requestInterceptor((request, bytes, execution) -> {
                    // 只检查合成材料，保留 HTTP 客户端实际的编码及解析过程。
                    sent = new String(bytes, StandardCharsets.UTF_8);
                    var response = new MockClientHttpResponse(reply.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
                    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    return response;
                })
                .build();
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("worker", worker);
        var provider = beans.getBeanProvider(RestClient.class);
        drafts = new KnowledgeDraftGenerations(
                jobs,
                documents,
                references,
                catalog,
                governance,
                models,
                provider,
                actors,
                permissions,
                commands,
                audit,
                json,
                mock(FeedbackChapterAccess.class));
        suggestions = new KnowledgeTestSuggestions(
                jobs,
                revisions,
                existing,
                questions,
                catalog,
                references,
                models,
                provider,
                actors,
                permissions,
                commands,
                audit,
                json);
        plans = new KnowledgePlans(
                jobs,
                revisions,
                catalog,
                governance,
                models,
                provider,
                actors,
                permissions,
                commands,
                audit,
                json,
                drafts,
                suggestions);
        when(commands.execute(anyString(), eq(command), anyString(), any(), isNull(), eq(false), eq(false), any()))
                .thenAnswer(call -> call.<Supplier<MutationVO>>getArgument(7).get());
        when(actors.asActor(eq(7L), eq(8L), any(), any(String[].class)))
                .thenAnswer(call -> call.<Supplier<?>>getArgument(2).get());
        when(catalog.source(eq(1L), anyBoolean())).thenReturn(source);
        when(models.requireBinding(anyString())).thenReturn(15L);
        var definition = json.mapper().readTree("{\"purpose\":\"水位采集\",\"rowGrain\":\"单条观测\"}");
        var fact = new GovernanceFactVO(target.view(), "4", 1, "6", "观测", definition, List.of());
        when(governance.require(source, target)).thenReturn(fact);
        when(references.capture(eq(source), any()))
                .thenReturn(List.of(new Reference(0, 1, 3, 1, "TABLE", 3, 4, 6, true, "观测")));
        var document = new Document(10, 1, "观测", 20, 20L, 7L, null, 2);
        when(revisions.get(1, 10)).thenReturn(document);
        when(revisions.list(any(), eq(1L), isNull()))
                .thenReturn(new Page<Document>(1, 100, false).setRecords(List.of(document)));
        when(revisions.revision(10, 20)).thenReturn(new Revision(20, 10, 2, json.write(body), 7, LocalDateTime.now()));
        var row = new KnowledgeDocumentVO.Row("10", "观测", 2, "20", "20", "CONFIRMED", "7", null);
        when(documents.detail(1, 10, null))
                .thenReturn(new KnowledgeDocumentVO(row, "20", body, List.of(), List.of(), List.of()));

        // 派发只取得已领取的这一条任务。
        job.setId(100L);
        job.setSourceId(1L);
        job.setRequestedBy(7L);
        job.setAuthenticationVersion(8L);
        job.setModelRevisionId(15L);
        job.setState("RUNNING");
        when(jobs.next()).thenReturn(100L);
        when(jobs.claim(100L)).thenReturn(1);
        when(jobs.selectById(100L)).thenReturn(job);
        when(jobs.lock(100)).thenReturn(job);
        doAnswer(call -> {
                    // 只模拟落库，业务结果必须完全由实际服务写出。
                    job.setState("SUCCEEDED");
                    job.setResult(call.getArgument(1));
                    return null;
                })
                .when(jobs)
                .complete(eq(100L), anyString());
    }

    /**
     * 测试身份不跨场景保留。
     */
    @AfterEach
    void clearIdentity() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 从实际创建入口取得已核实的规划快照。
     */
    private String planningInput() {
        var fact = new Fact();
        fact.setKind("TABLE");
        fact.setObjectId("3");
        fact.setTargetId("3");
        fact.setRevisionId("4");
        var input = new KnowledgePlanDTO();
        input.setFacts(List.of(fact));
        input.setGoal("核对读数");
        plans.create(1, command, input);
        var snapshot = ArgumentCaptor.forClass(String.class);
        verify(jobs).insert(anyLong(), eq(1L), eq(7L), eq(8L), eq(15L), snapshot.capture());
        return snapshot.getValue();
    }

    /**
     * 只允许引用原治理集合和同源既有文档，拒绝重复、越界和非整数编号。
     */
    @ParameterizedTest
    @ValueSource(strings = {"valid", "unknown", "range", "repeated", "coercion", "emptyTitle", "extra"})
    void acceptsOnlyCompleteBoundPlan(String variant) {
        job.setOperation("PLAN");
        job.setSnapshot(planningInput());
        reply =
                """
            {"documents":[{"title":"观测","purpose":"记录","questions":[],"exclusions":[],"gaps":[],"basis":[1],"existingDocumentId":"10"}]}
            """;
        reply = switch (variant) {
            case "unknown" -> reply.replace("\"10\"", "\"999\"");
            case "range" -> reply.replace("[1]", "[2]");
            case "repeated" -> reply.replace("[1]", "[1,1]");
            case "coercion" -> reply.replace("[1]", "[1.8]");
            case "emptyTitle" -> reply.replace("观测", " ");
            case "extra" -> reply.replace("\"purpose\"", "\"passwordHint\":true,\"purpose\"");
            default -> reply;
        };
        plans.dispatch();
        if ("valid".equals(variant)) {
            // 采纳者应能追溯真实规划目标及已有文档。
            var view = plans.detail(1, 100);
            assertThat(view.documents()).hasSize(1);
            assertThat(view.facts().get(0).revisionId()).isEqualTo("4");
            assertThat(view.existingDocuments().get(0).id()).isEqualTo("10");
            job.setRequestedBy(9L);
            assertThatThrownBy(() -> plans.detail(1, 100)).isInstanceOf(BizIllegalException.class);
        } else {
            // 不能把错误编号截断或把缺项作为可采纳建议展示。
            verify(jobs, never()).complete(anyLong(), anyString());
            verify(jobs).fail(eq(100L), anyString());
        }
    }

    /**
     * 原稿与建议使用同一修订。采纳只写草稿，原始正文与人工备注均保留。
     */
    @Test
    void preservesLocalNotesWithoutSendingThemToTheWriter() {
        var plan = new KnowledgePlanPO();
        plan.setId(90L);
        plan.setOperation("PLAN");
        plan.setSourceId(1);
        plan.setRequestedBy(7);
        plan.setState("SUCCEEDED");
        plan.setSnapshot(planningInput());
        plan.setResult(
                """
            {"documents":[{"title":"观测","purpose":"记录","questions":[],"exclusions":[],"gaps":[],"basis":[1],"existingDocumentId":"10"}]}
            """);
        when(jobs.lock(90)).thenReturn(plan);
        var input = new KnowledgeDraftGenerationDTO();
        input.setTitle("观测");
        input.setPurpose("记录");
        input.setBasis(List.of(1));
        input.setSuggestionIndex(0);
        drafts.create(1, 90, command, input);
        var snapshot = ArgumentCaptor.forClass(String.class);
        verify(jobs).insertDraft(anyLong(), eq(1L), eq(7L), eq(8L), eq(15L), snapshot.capture(), eq(90L), eq(0));
        job.setSnapshot(snapshot.getValue());
        job.setOperation("WRITE");
        job.setParentPlanId(90L);
        job.setSuggestionIndex(0);
        when(jobs.latestDraft(90, 0)).thenReturn(job);
        reply = """
            {"changes":[{"sectionIndex":0,"title":"测点","body":"观测时刻","basis":[1]}]}
            """;
        plans.dispatch();
        assertThat(sent).contains("按采集时刻记录").doesNotContain("作者私有备注", "editorNote");
        assertThat(snapshot.getValue()).doesNotContain("作者私有备注");
        assertThat(drafts.detail(1, 90, 100).changes()).hasSize(1);
        when(documents.saveDraft(eq(1L), eq(10L), eq(command), any()))
                .thenReturn(new MutationVO(command, "knowledge_document", "10", 3));
        when(jobs.applied(100, 10)).thenReturn(1);
        var selection = new KnowledgeDraftAdoptionDTO();
        selection.setChanges(List.of(0));
        drafts.adopt(1, 90, 100, command, selection);
        var draft = ArgumentCaptor.forClass(KnowledgeDocumentUpdateDTO.class);
        verify(documents).saveDraft(eq(1L), eq(10L), eq(command), draft.capture());
        var revised = draft.getValue().getSections().get(0);
        assertThat(revised.getBody()).isEqualTo("观测时刻");
        assertThat(revised.getEditorNote()).isEqualTo("作者私有备注\n\n测点\n按采集时刻记录");
        assertThat(old.getEditorNote()).isEqualTo("作者私有备注");
        verify(documents, never()).confirm(anyLong(), anyLong(), anyString(), any());
    }

    /**
     * 题目建议只取已确认正文。相同题目、同一结果重复采纳及转交他人均被拒绝。
     */
    @Test
    void generatesOnlyNewQuestionsWithoutPrivateNotes() {
        when(existing.recentQuestions(1, 10)).thenReturn(List.of("如何采集"));
        var input = new KnowledgeTestSuggestionDTO();
        input.setDocumentId("10");
        input.setDocumentRevisionId("20");
        suggestions.create(1, command, input);
        var snapshot = ArgumentCaptor.forClass(String.class);
        verify(jobs).insertQuestions(anyLong(), eq(1L), eq(7L), eq(8L), eq(15L), snapshot.capture(), eq(10L), eq(20L));
        job.setSnapshot(snapshot.getValue());
        job.setOperation("QUESTION");
        job.setQuestionDocumentId(10L);
        job.setQuestionRevisionId(20L);
        reply =
                """
            {"candidates":[
              {"question":"如何采集","coverage":"BOUNDARY","mode":"EXPLANATION","validationHint":"采样时刻","sections":[0]},
              {"question":"何时记录","coverage":"BOUNDARY","mode":"EXPLANATION","validationHint":"观测时间","sections":[0]},
              {"question":" 何时记录 ","coverage":"BOUNDARY","mode":"EXPLANATION","validationHint":"重复建议","sections":[0]}]}
            """;
        plans.dispatch();
        assertThat(sent).contains("按采集时刻记录").doesNotContain("作者私有备注", "editorNote");
        assertThat(snapshot.getValue()).doesNotContain("作者私有备注");
        var result = suggestions.detail(1, 100);
        assertThat(result.candidates()).hasSize(1);
        assertThat(result.candidates().get(0).sectionTitles()).containsExactly("测点");
        var choice = new KnowledgeTestSuggestionAdoptionDTO();
        choice.setIndex(0);
        // MyBatis 未命中时返回 null，已有题目则返回真实编号。
        when(existing.sameQuestion(1, 10, "何时记录")).thenReturn(null);
        when(questions.createDraft(eq(1L), eq(command), any()))
                .thenReturn(new MutationVO(command, "knowledge_test", "50", 1));
        when(jobs.recordQuestionAdoption(eq(100L), anyString())).thenAnswer(call -> {
            // 以服务实际保存的题号重新回读，防止按位置重复采纳。
            job.setResult(call.getArgument(1));
            return 1;
        });
        suggestions.adopt(1, 100, command, choice);
        var accepted = ArgumentCaptor.forClass(KnowledgeTestDraftDTO.class);
        verify(questions).createDraft(eq(1L), eq(command), accepted.capture());
        assertThat(accepted.getValue().getExpectedExplanation()).isEqualTo("观测时间");
        assertThat(accepted.getValue().getEvidence()).isNull();
        assertThatThrownBy(() -> suggestions.adopt(1, 100, command, choice)).isInstanceOf(BizIllegalException.class);
        job.setRequestedBy(99);
        assertThatThrownBy(() -> suggestions.detail(1, 100)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 反馈只向生成端交付所选章节，响应的局部序号映射回原位置。
     */
    private void prepareFeedbackDraft(String response) {
        var document = documents.detail(1, 10, null);
        var untouched = new Section("测量误差", "按仪器精度披露", "原仪器备注");
        document.getContent().setSections(List.of(untouched, old));
        var first = new KnowledgeDocumentVO.Reference(0, target.view(), "4", 1, "6", true, "观测");
        var second = new KnowledgeDocumentVO.Reference(1, target.view(), "4", 1, "6", true, "观测");
        document.setReferences(List.of(first, second));
        var ref = new Reference(1, 1, 3, 1, "TABLE", 3, 4, 6, true, "观测");
        when(references.refreshChapter(source, document, 1)).thenReturn(List.of(ref));
        var fact = governance.require(source, target);
        when(references.readVerified(source, List.of(ref))).thenReturn(Map.of(ref, fact));
        var scope = new Scope(31L, 4, 10L, 1, null, null, null, null);
        drafts.createFeedback(1L, scope, command);
        var snapshot = ArgumentCaptor.forClass(String.class);
        verify(jobs)
                .insertFeedbackDraft(
                        anyLong(), eq(1L), eq(7L), eq(8L), eq(15L), snapshot.capture(), eq(31L), eq(10L), eq(1));
        job.setSnapshot(snapshot.getValue());
        job.setOperation("FEEDBACK_WRITE");
        // 正式插入语句把原章节序号同时存入任务行，用于详情回读。
        job.setSuggestionIndex(1);
        when(jobs.latestFeedbackDraft(31L, 10L, 1, 7L)).thenReturn(job);
        reply = response;
        plans.dispatch();
        assertThat(sent).contains("按采集时刻记录").doesNotContain("按仪器精度披露", "原仪器备注", "作者私有备注", "editorNote");
    }

    /**
     * 旧范围、跨事项和已采纳任务都不能再次修改草稿。
     */
    @ParameterizedTest
    @ValueSource(strings = {"有效建议", "过期修订", "范围变化", "跨事项", "已采纳", "更新依据", "草稿竞争"})
    void adoptsOnlyCurrentFeedbackChapter(String mode) {
        prepareFeedbackDraft(
                """
            {"changes":[{"sectionIndex":0,"title":"测点","body":"以采集时刻为准","basis":[1]}]}
            """);
        assertThat(drafts.feedbackDetail(1L, 31L, 100L)
                        .changes()
                        .get(0)
                        .original()
                        .getTitle())
                .isEqualTo("测点");
        var input = new FeedbackChapterDraftDTO(4, "20", "以采集时刻为准", null, "10", 1);
        if ("过期修订".equals(mode)) input.setDocumentRevisionId("19");
        if ("范围变化".equals(mode)) input.setScopeVersion(3);
        if ("已采纳".equals(mode)) job.setAppliedDocumentId(10L);
        if ("更新依据".equals(mode)) input.setBasisFingerprint("0".repeat(64));
        when(documents.saveDraft(eq(1L), eq(10L), eq(command), any()))
                .thenReturn(new MutationVO(command, "knowledge_document", "10", 3));
        when(jobs.applied(100, 10)).thenReturn("草稿竞争".equals(mode) ? 0 : 1);
        if (!"有效建议".equals(mode)) {
            assertThatThrownBy(() -> drafts.adoptFeedback(1L, "跨事项".equals(mode) ? 32L : 31L, 100L, command, input))
                    .isInstanceOf(BizIllegalException.class);
            if (!"草稿竞争".equals(mode)) {
                verify(documents, never()).saveDraft(anyLong(), anyLong(), anyString(), any());
            }
            return;
        }
        drafts.adoptFeedback(1L, 31L, 100L, command, input);
        var draft = ArgumentCaptor.forClass(KnowledgeDocumentUpdateDTO.class);
        verify(documents).saveDraft(eq(1L), eq(10L), eq(command), draft.capture());
        var sections = draft.getValue().getSections();
        assertThat(sections.get(0).getBody()).isEqualTo("按仪器精度披露");
        assertThat(sections.get(0).getEditorNote()).isEqualTo("原仪器备注");
        assertThat(sections.get(1).getBody()).isEqualTo("以采集时刻为准");
        assertThat(sections.get(1).getEditorNote()).contains("作者私有备注", "按采集时刻记录");
        verify(documents, never()).confirm(anyLong(), anyLong(), anyString(), any());
    }

    /**
     * 反馈请求范围只有一个章节，多个响应、错位响应和未知字段均不得部分落库。
     */
    @ParameterizedTest
    @ValueSource(strings = {"重复", "越界", "异常格式", "空建议"})
    void neverAppliesUnusableFeedbackResponse(String mode) {
        var change =
                """
            {"sectionIndex":0,"title":"测点","body":"以采集时刻为准","basis":[1]}
            """.strip();
        var data =
                switch (mode) {
                    case "越界" -> change.replace(":0,", ":1,");
                    case "重复" -> change + "," + change;
                    case "空建议" -> "";
                    default -> change.replace("sectionIndex", "unsupported");
                };
        prepareFeedbackDraft("{\"changes\":[" + data + "]}");
        if ("空建议".equals(mode)) {
            var input = new FeedbackChapterDraftDTO(4, "20", "以采集时刻为准", null, "10", 1);
            assertThatThrownBy(() -> drafts.adoptFeedback(1L, 31L, 100L, command, input))
                    .hasMessageContaining("未生成");
        } else {
            verify(jobs).fail(100L, "异常格式".equals(mode) ? "MODEL_FAILED" : "INVALID_DRAFT");
        }
        verify(documents, never()).saveDraft(anyLong(), anyLong(), anyString(), any());
    }
}
