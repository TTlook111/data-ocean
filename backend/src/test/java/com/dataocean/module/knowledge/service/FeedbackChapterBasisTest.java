package com.dataocean.module.knowledge.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.datasource.mapper.CatalogMapper.Observation;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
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
import com.dataocean.module.knowledge.entity.dto.KnowledgeDocumentUpdateDTO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Content;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Reference;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Row;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Section;
import com.dataocean.module.knowledge.mapper.KnowledgePlanMapper;
import com.dataocean.module.model.service.ModelRegistry;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import tools.jackson.databind.json.JsonMapper;

/**
 * 治理依据的预览和写入须使用同一章、同一主动范围及当前真实依赖。
 */
class FeedbackChapterBasisTest {

    /**
     * #9 选定的字段是净能耗指标的必要依赖。
     */
    private final GovernanceTarget amount = new GovernanceTarget(2, 7, "COLUMN", 39);

    /**
     * 用于区分指标级依据与原字段级依据的治理目标。
     */
    private final GovernanceTarget metric = new GovernanceTarget(2, 7, "METRIC", 90);

    /**
     * 固定原章节、字段和依据修订，供检测返工范围变化。
     */
    private final Scope scope = new Scope(9, 8, 30, 0, 7L, "COLUMN", 39L, 74L);

    /**
     * 独立保留原正文，以便断言仅更新依据时内容完整不变。
     */
    private final String original = "正负能耗按原符号求和。\n缺测日标记无记录。";

    /**
     * 真实依据解析和 JSON 保证预览指纹绑定所有实际修订。
     */
    private final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 控制当前治理定义是否仍可用于章节返工。
     */
    private final GovernanceKnowledgeService governance = mock(GovernanceKnowledgeService.class);

    /**
     * 除依据解析和章节写入协调外，其他模块替换成明确的输入边界。
     */
    private final GovernanceCatalog catalog = mock(GovernanceCatalog.class);

    /**
     * 按实际引用规则核对草稿与已确认的治理依据，共用同一目录身份。
     */
    private final KnowledgeReferences references = new KnowledgeReferences(governance, json, catalog);

    /**
     * 模拟原章节所属的数据源。
     */
    private final Source source = mock(Source.class);

    /**
     * 模拟原文档、当前草稿及章节修订的读取。
     */
    private final KnowledgeDocuments documents = mock(KnowledgeDocuments.class);

    /**
     * 隔离生成和采纳修订时的命令防重。
     */
    private final MutationService commands = mock(MutationService.class);

    /**
     * 验证章节修订建议与原始依据的一致性。
     */
    private final KnowledgeDraftGenerations drafts = new KnowledgeDraftGenerations(
            mock(KnowledgePlanMapper.class),
            documents,
            references,
            catalog,
            governance,
            mock(ModelRegistry.class),
            null,
            mock(ServiceActorPermission.class),
            mock(PermissionService.class),
            commands,
            mock(AuditService.class),
            json,
            mock(FeedbackChapterAccess.class));

    /**
     * 保留指标加字段组成的原引用，让正常入口读取到已经重新确认的依赖。
     */
    @BeforeEach
    void prepare() {
        SecurityContextHolder.getContext()
                .setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                        new IamPrincipal(1L, 1L, "verifier", "验收办理人"), null, List.of()));
        when(source.id()).thenReturn(2L);
        when(source.configurationId()).thenReturn(8L);
        when(catalog.source(2L, true)).thenReturn(source);
        when(documents.detail(2L, 30L, null)).thenReturn(chapter());
        when(governance.require(source, metric)).thenReturn(fact(metric, "91", "净能耗", List.of(amount)));
        when(governance.require(source, amount)).thenReturn(fact(amount, "74", "能耗记录值", List.of()));
        when(governance.requireAll(eq(source), anyList())).thenAnswer(call -> {
            List<GovernanceTarget> targets = call.getArgument(1);
            var result = new LinkedHashMap<GovernanceTarget, GovernanceFactVO>();
            for (var target : targets) {
                result.put(target, governance.require(source, target));
            }
            return result;
        });
        when(commands.execute(
                        eq("knowledge.edit"),
                        eq("command"),
                        eq("feedback-chapter-manual:9"),
                        any(),
                        isNull(),
                        eq(false),
                        eq(false),
                        any()))
                .thenAnswer(call -> {
                    Supplier<MutationVO> write = call.getArgument(7);
                    return write.get();
                });
        when(documents.saveDraft(eq(2L), eq(30L), eq("command"), any()))
                .thenReturn(new MutationVO("command", "knowledge", "30", 3));
    }

    /**
     * 清除线程中的验收身份。
     */
    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 两章引用同一原对象时只核对一次新增字段推进，列修订仍严格比较。
     */
    @Test
    void reusesVerifiedAdditiveStructureAcrossChapters() {
        var entry = new Entry(7, 1, false, new Observation(10, 11, 7L, 7L, null, null, null, null, null), List.of());
        when(catalog.current(source, 7)).thenReturn(entry);
        when(catalog.additiveRevision(source, entry, 6)).thenReturn(true);
        var first = new KnowledgeReferences.Reference(0, 2, 7, 1, "METRIC", 90, 91, 6, true, "净能耗");
        var second = new KnowledgeReferences.Reference(1, 2, 7, 1, "METRIC", 90, 91, 6, true, "净能耗");
        references.verify(source, List.of(first, second));
        verify(catalog, times(1)).current(source, 7);
        verify(catalog, times(1)).additiveRevision(source, entry, 6);
        var column = new KnowledgeReferences.Reference(1, 2, 7, 1, "COLUMN", 39, 74, 6, true, "能耗记录值");
        assertThatThrownBy(() -> references.verify(source, List.of(first, column)))
                .isInstanceOf(BizIllegalException.class);
        // 同一数值的列修订不能借用已通过的对象修订核对结果。
        verify(catalog, times(2)).additiveRevision(source, entry, 6);
    }

    /**
     * 指标待复核时预览定位到确切条目，不给出可用确认指纹。
     */
    @Test
    void pendingMetricIsIdentifiedBeforeChapterEditing() {
        when(governance.require(source, metric))
                .thenThrow(new BizIllegalException(ErrorCode.DEPENDENCY_STALE, "关联或指标的审核依据需要复核"));

        var preview = references.reviewChapter(source, chapter(), 0);

        assertThat(preview.blocker().target()).isEqualTo(metric.view());
        assertThat(preview.blocker().label()).isEqualTo("净能耗");
        assertThat(preview.fingerprint()).isNull();
        assertThat(preview.changes()).isEmpty();
    }

    /**
     * 按预览仅更新治理修订时保持冻结正文，以当前确认的指标作为引用根。
     */
    @Test
    void appliesReviewedBasisWithoutRewritingBody() {
        var preview = references.reviewChapter(source, chapter(), 0);
        assertThat(preview.changes()).hasSize(2);
        drafts.manualFeedback(2L, scope, "command", reviewed(preview.fingerprint(), null));

        var saved = ArgumentCaptor.forClass(KnowledgeDocumentUpdateDTO.class);
        verify(documents).saveDraft(eq(2L), eq(30L), eq("command"), saved.capture());
        assertThat(saved.getValue().getSections()).singleElement().satisfies(section -> {
            assertThat(section.getBody()).isEqualTo(original);
            assertThat(section.getTitle()).isEqualTo("区域关联和净能耗");
            assertThat(section.getFacts()).singleElement().satisfies(fact -> {
                assertThat(fact.getTargetId()).isEqualTo("90");
                assertThat(fact.getRevisionId()).isEqualTo("91");
            });
        });
    }

    /**
     * 预览过期、冒用依据入口提交不同正文，或正文模式没有变化时均拒绝写入。
     */
    @Test
    void refusesStaleBasisOrBodyEditThroughBasisOnly() {
        var preview = references.reviewChapter(source, chapter(), 0);
        assertThatThrownBy(() -> drafts.manualFeedback(2L, scope, "command", reviewed(preview.fingerprint(), "新正文")))
                .hasMessage("仅更新依据时请保留原正文");
        assertThatThrownBy(() -> drafts.manualFeedback(2L, scope, "command", reviewed(null, original)))
                .hasMessage("请修改正文后再确认章节修订");
        when(governance.require(source, metric)).thenReturn(fact(metric, "92", "净能耗", List.of(amount)));
        assertThatThrownBy(() -> drafts.manualFeedback(2L, scope, "command", reviewed(preview.fingerprint(), null)))
                .hasMessage("章节治理依据已变化，请重新核对");
        verify(documents, never()).saveDraft(anyLong(), anyLong(), any(), any());
    }

    /**
     * 生成和手工读取都应得到当前确认的原章与旧依据。
     */
    private KnowledgeDocumentVO chapter() {
        var row = new Row("30", "工业能耗", 2, "31", "31", "CONFIRMED", "1", null);
        var content = new Content("工业能耗", "", "", List.of(), List.of(new Section("区域关联和净能耗", original)));
        return new KnowledgeDocumentVO(
                row,
                "31",
                content,
                List.of(
                        new Reference(0, metric.view(), "81", 1, "7", true, "净能耗"),
                        new Reference(0, amount.view(), "25", 1, "7", false, "能耗记录值")),
                List.of(),
                List.of());
    }

    /**
     * 保存同源治理确认及该事实的直接依赖。
     */
    private GovernanceFactVO fact(
            GovernanceTarget target, String revision, String label, List<GovernanceTarget> dependencies) {
        return new GovernanceFactVO(
                target.view(),
                revision,
                1,
                "7",
                label,
                null,
                dependencies.stream().map(GovernanceTarget::view).toList());
    }

    /**
     * 请求绑定已查看的原文版本和此次选择的修订方式。
     */
    private FeedbackChapterDraftDTO reviewed(String fingerprint, String body) {
        return new FeedbackChapterDraftDTO(8, "31", body, fingerprint);
    }
}
