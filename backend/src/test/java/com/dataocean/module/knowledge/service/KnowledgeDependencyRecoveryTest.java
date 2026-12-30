package com.dataocean.module.knowledge.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.PageQuery;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.service.GovernanceKnowledgeService;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDocumentDraftDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDocumentDraftDTO.Fact;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDocumentDraftDTO.Section;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.AffectedChapter;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.Document;
import com.dataocean.module.knowledge.mapper.KnowledgePublicationMapper;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/**
 * 以冻结的章节证据和文档归属核实反馈返工范围，不更改共享治理事实。
 */
class KnowledgeDependencyRecoveryTest {
    /**
     * 治理事实的权威版本。
     */
    private final GovernanceKnowledgeService governance = mock(GovernanceKnowledgeService.class);

    /**
     * 确认来源。
     */
    private final GovernanceCatalog catalog = mock(GovernanceCatalog.class);

    /**
     * 当前数据源。
     */
    private final Source source = mock(Source.class);

    /**
     * 当前及历史文档。
     */
    private final KnowledgeDocumentMapper records = mock(KnowledgeDocumentMapper.class);

    /**
     * 实际生效的发布。
     */
    private final KnowledgePublicationMapper published = mock(KnowledgePublicationMapper.class);

    /**
     * 治理事实序列化。
     */
    private final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 实际解析引用及所需依赖。
     */
    private final KnowledgeReferences references = new KnowledgeReferences(governance, json, catalog);

    /**
     * 跨章节共享指标。
     */
    private final GovernanceTarget metric = new GovernanceTarget(1, 3, "METRIC", 7);

    /**
     * 指标依赖字段。
     */
    private final GovernanceTarget field = GovernanceTarget.column(1, 3, 5);

    /**
     * 使用原始资料和绑定回读受影响范围。
     */
    private final KnowledgeDocuments documents = new KnowledgeDocuments(
            records, published, catalog, governance, references, null, null, null, null, null, json);
    /**
     * 主动选择指标时由其治理修订补齐字段引用。
     */
    @BeforeEach
    void prepare() {
        when(source.id()).thenReturn(1L);
        when(catalog.source(eq(1L), anyBoolean())).thenReturn(source);
        when(governance.require(source, metric))
                .thenReturn(new GovernanceFactVO(metric.view(), "8", 1, "6", "观测数", null, List.of(field.view())));
        when(governance.require(source, field))
                .thenReturn(new GovernanceFactVO(field.view(), "4", 1, "5", "读数", null, List.of()));
    }

    /**
     * 每一节独立声明所选指标，避免跨章节错误去重。
     */
    private Section section(String revision) {
        var choice = new Fact();
        choice.setObjectId("3");
        choice.setKind("METRIC");
        choice.setTargetId("7");
        choice.setRevisionId(revision);
        var part = new Section();
        part.setFacts(List.of(choice));
        return part;
    }

    /**
     * 章节共享依据时保留各自顺序与引用性质。
     */
    @Test
    void expandsDependenciesWithinEachChapter() {
        var data = new KnowledgeDocumentDraftDTO();
        data.setSections(List.of(section("8"), section("8")));
        var refs = references.capture(source, data);
        assertThat(refs).extracting(Reference::sectionIndex).containsExactly(0, 0, 1, 1);
        assertThat(refs).extracting(Reference::selected).containsExactly(true, false, true, false);
        assertThat(refs).extracting(Reference::factRevisionId).containsExactly(8L, 4L, 8L, 4L);
    }

    /**
     * 旧修订和循环依赖应在落库前失败。
     */
    @Test
    void refusesStaleOrCyclicDependencyGraph() {
        var draft = new KnowledgeDocumentDraftDTO();
        draft.setSections(List.of(section("7")));
        assertThatThrownBy(() -> references.capture(source, draft)).hasMessageContaining("已变化");
        draft.setSections(List.of(section("8")));
        when(governance.require(source, field))
                .thenReturn(new GovernanceFactVO(field.view(), "4", 1, "5", "读数", null, List.of(metric.view())));
        assertThatThrownBy(() -> references.capture(source, draft)).hasMessageContaining("循环依赖");
        verifyNoInteractions(records);
    }

    /**
     * 通过原修订找回当前草稿，同时保留旧正式绑定的影响范围。
     */
    @Test
    void locatesPreviouslyPublishedChapterWithoutReopeningLiveRevision() {
        var draft = new Document(10, 1, "观测手册", 22, 21L, 7L, null, 3);
        var page = new Page<Document>(1, 10, 1).setRecords(List.of(draft));
        when(records.affected(any(), eq(1L), eq(3L), eq("METRIC"), eq(7L), eq("观测")))
                .thenReturn(page);
        when(records.documentFromRevision(1L, 21L)).thenReturn(draft);
        var prior = new AffectedChapter(10L, 0, 21L);
        when(records.affectedChapters(1L, 3L, "METRIC", 7L)).thenReturn(List.of(prior));
        when(records.stalePublishedFact(1L, 3L, "METRIC", 7L, 8L)).thenReturn(true);
        var results = documents.affected(metric, "观测", new PageQuery());
        assertThat(results.getItems().get(0).getState()).isEqualTo("DRAFT");
        assertThat(documents.fromRevision(1L, 21L).getHeadRevisionId()).isEqualTo("22");
        assertThat(documents.fromRevision(1L, 999L)).isNull();
        assertThat(documents.affectedChapters(metric)).containsExactly(prior);
        assertThat(documents.stalePublishedFact(metric, 8L)).isTrue();
        var current = mock(Binding.class);
        when(current.documentRevisionId()).thenReturn(21L);
        when(published.activeForDocument(1L, 10L)).thenReturn(current);
        documents.requireUnpublishedRevision(1L, 10L, 22L);
        assertThatThrownBy(() -> documents.requireUnpublishedRevision(1L, 10L, 21L))
                .isInstanceOf(BizIllegalException.class);
    }
}
