package com.dataocean.module.feedback.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.common.PageVO;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.feedback.entity.FeedbackProtocol.IssueRow;
import com.dataocean.module.feedback.entity.vo.FeedbackGovernanceCandidateVO;
import com.dataocean.module.feedback.entity.vo.FeedbackIssueDetailVO;
import com.dataocean.module.governance.entity.vo.GovernanceFactOptionVO;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.service.GovernanceKnowledgeService;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO;
import com.dataocean.module.knowledge.service.KnowledgeDocuments;
import com.dataocean.module.query.entity.vo.FeedbackQuestionVO;
import com.dataocean.module.query.entity.vo.QueryEvidenceVO;
import com.dataocean.module.query.service.QueryService;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import tools.jackson.databind.json.JsonMapper;

/**
 * 核对证据强弱、来源权限和首屏候选边界。
 */
class FeedbackGovernanceCandidatesTest {

    /**
     * 模拟真实来源的治理确认。
     */
    private final GovernanceKnowledgeService governance = mock(GovernanceKnowledgeService.class);

    /**
     * 章节和同源搜索分别返回各自可见依据。
     */
    private final KnowledgeDocuments documents = mock(KnowledgeDocuments.class);

    /**
     * 原问与执行证据统一经问数模块核权。
     */
    private final QueryService queries = mock(QueryService.class);

    /**
     * 测试内各个分支用同一原问替换可见证据。
     */
    private final FeedbackQuestionVO question = new FeedbackQuestionVO();

    /**
     * 同源治理复用已查出的当前来源。
     */
    private final Source source = mock(Source.class);

    /**
     * 每个测试在统一身份下使用正式服务逻辑。
     */
    private FeedbackGovernanceCandidates service;

    /**
     * 在原问授权范围内准备可核查的反馈。
     */
    @BeforeEach
    void setUp() {
        SecurityContextHolder.getContext()
                .setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                        new IamPrincipal(1L, 1L, "review", "核查员"), null, List.of()));
        var issues = mock(FeedbackIssueQueryService.class);
        var access = mock(AccessScopeService.class);
        var catalog = mock(GovernanceCatalog.class);
        var issue = mock(FeedbackIssueDetailVO.class);
        var row = mock(IssueRow.class);
        var scope = mock(AccessScopeVO.class);
        when(issues.detail("7")).thenReturn(issue);
        when(issue.isCanReview()).thenReturn(true);
        when(issue.getIssue()).thenReturn(row);
        when(issue.getQuestion()).thenReturn(question);
        when(row.sourceId()).thenReturn("2");
        when(source.id()).thenReturn(2L);
        when(access.requireSource(1L, 2L)).thenReturn(scope);
        when(catalog.source(2L, false)).thenReturn(source);
        when(queries.feedbackText(eq(scope), any())).thenAnswer(invocation -> invocation.getArgument(1));
        question.setQuestion("这个联验仓的可售库存是多少箱？");
        service = new FeedbackGovernanceCandidates(issues, access, catalog, governance, documents, queries);
    }

    /**
     * 测试之间恢复安全上下文。
     */
    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 只回看章节时推荐指标、计算字段和范围字段，过滤同节无关的陈列字段。
     */
    @Test
    void narrowsCitedChapterToRelevantFacts() {
        var metric = current("METRIC", 11, "可售库存", "41", "SUM(inventory.sellable_qty)");
        var batch = current("COLUMN", 12, "inventory.batch_code", "42", "");
        var quantity = current("COLUMN", 13, "inventory.sellable_qty", "43", "");
        var listing = current("COLUMN", 14, "listing.sku", "44", "");
        var citation = mock(QueryEvidenceVO.class);
        when(citation.getRevisionId()).thenReturn("52");
        question.setEvidence(citation);
        var row = mock(KnowledgeDocumentVO.Row.class);
        when(row.getId()).thenReturn("5");
        when(documents.fromRevision(2L, 52L)).thenReturn(row);
        var document = mock(KnowledgeDocumentVO.class);
        var content = mock(KnowledgeDocumentVO.Content.class);
        when(documents.detail(2L, 5L, 52L)).thenReturn(document);
        when(document.getContent()).thenReturn(content);
        var section = mock(KnowledgeDocumentVO.Section.class);
        when(content.getSections()).thenReturn(List.of(section));
        when(section.getBody())
                .thenReturn("联验仓按 inventory.batch_code 筛选。统计使用 inventory.sellable_qty。陈列编号用 listing.sku。");
        when(document.getReferences())
                .thenReturn(List.of(reference(metric), reference(batch), reference(quantity), reference(listing)));

        assertThat(service.list("7"))
                .extracting(FeedbackGovernanceCandidateVO::label)
                .containsExactly("可售库存", "inventory.sellable_qty", "inventory.batch_code");
    }

    /**
     * 能回看执行记录时按确切对象返回历史修订和当前修订。
     */
    @Test
    void usesActualExecutionInsteadOfInferringUsageFromAnswer() {
        var fact = current("COLUMN", 13, "inventory.sellable_qty", "43", "");
        when(queries.feedbackExecutedFacts(question, 2L))
                .thenReturn(Map.of(new GovernanceTarget(2, 8, "COLUMN", 13), "30"));

        assertThat(service.list("7"))
                .containsExactly(new FeedbackGovernanceCandidateVO(
                        fact.getTarget(), "43", fact.getLabel(), "EXECUTED", null, "30"));
    }

    /**
     * 原答能读但缺少执行和章节时，精确名称只记为文字匹配。
     */
    @Test
    void marksAnswerOnlyCandidateAsKeywordMatch() {
        var fact = current("METRIC", 11, "可售库存", "41", "");
        question.setAnswerText("按「可售库存」口径计算。");
        when(documents.facts(eq(2L), eq(null), eq(null), eq("可售库存"), any()))
                .thenReturn(new PageVO<>(List.of(new GovernanceFactOptionVO(fact.getTarget(), fact, null)), 1, 1, 10));

        assertThat(service.list("7"))
                .extracting(FeedbackGovernanceCandidateVO::basis)
                .containsExactly("ANSWER_MATCH");
    }

    /**
     * 没有支持选择的证据时，不把数据源目录作为默认候选。
     */
    @Test
    void leavesCandidateListEmptyWithoutEvidence() {
        assertThat(service.list("7")).isEmpty();
    }

    /**
     * 准备一个仍可选择的治理事实及其正式计算口径。
     */
    private GovernanceFactVO current(String kind, long target, String label, String revision, String rule) {
        var key = new GovernanceTarget(2, 8, kind, target);
        var body = JsonMapper.builder().build().createObjectNode().put("rule", rule);
        var fact = new GovernanceFactVO(key.view(), revision, 1, "6", label, body, List.of());
        when(governance.require(source, key)).thenReturn(fact);
        return fact;
    }

    /**
     * 将事实挂到实际命中的历史章节。
     */
    private KnowledgeDocumentVO.Reference reference(GovernanceFactVO fact) {
        return new KnowledgeDocumentVO.Reference(
                0, fact.getTarget(), fact.getRevisionId(), 1, "6", true, fact.getLabel());
    }
}
