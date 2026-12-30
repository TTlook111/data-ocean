package com.dataocean.module.knowledge.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricRuleDTO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeTestVO;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.Document;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.Revision;
import com.dataocean.module.knowledge.mapper.KnowledgeReleaseCandidateMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeTestMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeTestMapper.ReviewedTest;
import com.dataocean.module.model.service.ModelRegistry;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 校验知识发布前使用的修订、审核证据与回退资格。
 */
class KnowledgeReleasePreflightTest {

    /**
     * 换绑仅允许回退使用目标旧修订的审核证据，缺题、换题或原运行不完整均须拒绝。
     */
    @Test
    void matchesRollbackReviewsWithFrozenAndPassedRevisions() {
        var tests = mock(KnowledgeTestMapper.class);
        var json = mock(JsonCodec.class);
        var preflight = new KnowledgeReleasePreflight(
                mock(GovernanceCatalog.class),
                mock(KnowledgeDocumentMapper.class),
                tests,
                mock(KnowledgeReferences.class),
                mock(ModelRegistry.class),
                json,
                mock(KnowledgeReleaseCandidateMapper.class),
                mock(Fingerprints.class));
        // 原题已有新依据，当前指针不再属于第 19 号修订。
        var numeric = new ReviewedTest(31, "number");
        var boundary = new ReviewedTest(32, "judgment");
        when(tests.reviewed(1, 2, 19)).thenReturn(List.of());
        when(tests.rollbackReviewed(1, 2, 19)).thenReturn(List.of(boundary, numeric));
        when(json.read("number", KnowledgeTestVO.Content.class))
                .thenReturn(new KnowledgeTestVO.Content(
                        "NUMERIC", "CAPABILITY", null, 2L, null, null, null, "19", null, null, null));
        when(json.read("judgment", KnowledgeTestVO.Content.class))
                .thenReturn(new KnowledgeTestVO.Content(
                        "EXPLANATION", "BOUNDARY", null, null, null, null, null, "19", null, null, null));
        var original = List.of(31L, 32L);
        preflight.requireRollbackTests(1, 2, 19, original, original);
        assertThrows(BizIllegalException.class, () -> preflight.requireRelatedTests(1, 2, 19));
        assertThrows(
                BizIllegalException.class, () -> preflight.requireRollbackTests(1, 2, 19, List.of(31L, 33L), original));
        assertThrows(BizIllegalException.class, () -> preflight.requireRollbackTests(1, 2, 19, original, List.of(31L)));

        // 即使两边编号一致，也不得省略覆盖要求。
        when(tests.rollbackReviewed(1, 2, 19)).thenReturn(List.of(numeric));
        assertThrows(
                BizIllegalException.class, () -> preflight.requireRollbackTests(1, 2, 19, List.of(31L), List.of(31L)));
    }

    /**
     * 新草稿保留原确认，发布准备只核对原确认的题单，并披露实际模型阻断。
     */
    @ParameterizedTest
    @ValueSource(strings = {"NUMERIC", "METRIC"})
    void keepsConfirmedRevisionWhenANewerDraftExists(String numericMode) {
        var catalog = mock(GovernanceCatalog.class);
        var documents = mock(KnowledgeDocumentMapper.class);
        var tests = mock(KnowledgeTestMapper.class);
        var references = mock(KnowledgeReferences.class);
        var models = mock(ModelRegistry.class);
        var json = mock(JsonCodec.class);
        var origin = mock(GovernanceCatalog.Source.class);
        when(origin.id()).thenReturn(1L);
        when(origin.lifecycle()).thenReturn("ENABLED");
        when(origin.snapshotId()).thenReturn(10L);
        when(catalog.source(1, false)).thenReturn(origin);
        when(documents.get(1, 2)).thenReturn(new Document(2, 1, "新草稿", 20, 19L, 5L, null, 3));
        when(documents.revision(2, 19)).thenReturn(new Revision(19, 2, 1, "confirmed", 5, null));
        when(json.read("confirmed", KnowledgeDocumentVO.Content.class))
                .thenReturn(new KnowledgeDocumentVO.Content("原确认", "", "", List.of(), List.of()));
        when(documents.references(19)).thenReturn(List.of());
        when(tests.reviewed(1, 2, 19))
                .thenReturn(List.of(new ReviewedTest(31, "number"), new ReviewedTest(32, "judgment")));
        when(json.read("number", KnowledgeTestVO.Content.class))
                .thenReturn(new KnowledgeTestVO.Content(
                        numericMode, "CAPABILITY", null, 2L, null, null, null, "19", null, null, null));
        when(json.read("judgment", KnowledgeTestVO.Content.class))
                .thenReturn(new KnowledgeTestVO.Content(
                        "EXPLANATION", "BOUNDARY", null, null, null, null, null, "19", null, null, null));
        when(models.requireBinding("rag-embedding")).thenThrow(BizIllegalException.state("缺少模型"));

        var result = new KnowledgeReleasePreflight(
                        catalog,
                        documents,
                        tests,
                        references,
                        models,
                        json,
                        mock(KnowledgeReleaseCandidateMapper.class),
                        mock(Fingerprints.class))
                .inspect(1, 2);

        assertEquals("19", result.getDocumentRevisionId());
        assertEquals("原确认", result.getDocumentTitle());
        assertEquals(2, result.getReviewedTests());
        assertNull(result.getEmbeddingRevisionId());
        assertEquals(List.of("知识检索向量化节点未分配可用模型"), result.getIssues());
        verify(documents).references(19);
    }

    /**
     * 有数量题和说明题也可能遗漏指标。只能由同一指标的审核题与明确负例解除缺测。
     */
    @Test
    void requiresEveryMetricAndAnExplicitBoundary() {
        var documents = mock(KnowledgeDocumentMapper.class);
        var tests = mock(KnowledgeTestMapper.class);
        var json = mock(JsonCodec.class);
        var origin = mock(GovernanceCatalog.Source.class);
        when(origin.id()).thenReturn(1L);
        when(origin.lifecycle()).thenReturn("ENABLED");
        when(origin.snapshotId()).thenReturn(10L);
        var doc = new Document(2, 1, "设备", 19, 19L, 5L, null, 3);
        var metric = new KnowledgeMetricRuleDTO();
        metric.setMetricId("2");
        var capability =
                new KnowledgeTestVO.Content("METRIC", "CAPABILITY", "读数", null, "", "", null, "19", metric, null, null);
        var boundary = new KnowledgeTestVO.Content(
                "EXPLANATION", "BOUNDARY", "说明", null, "核实", "", null, "19", null, null, null);
        when(tests.reviewed(1, 2, 19))
                .thenReturn(List.of(new ReviewedTest(31, "number"), new ReviewedTest(32, "boundary")));
        when(json.read("number", KnowledgeTestVO.Content.class)).thenReturn(capability);
        when(json.read("boundary", KnowledgeTestVO.Content.class)).thenReturn(boundary);
        when(documents.references(19))
                .thenReturn(List.of(new KnowledgeReferences.Reference(0, 1, 8, 1, "METRIC", 3, 9, 1, true, "工单数")));
        var fingerprints = mock(Fingerprints.class);
        when(fingerprints.canonical(any(), eq(false))).thenReturn("confirmed");
        var service = new KnowledgeReleasePreflight(
                mock(GovernanceCatalog.class),
                documents,
                tests,
                mock(KnowledgeReferences.class),
                mock(ModelRegistry.class),
                json,
                mock(KnowledgeReleaseCandidateMapper.class),
                fingerprints);
        var missing = service.check(origin, doc).issues();
        // 预检复用同一批解码后的题目，不为每个指标重复读取。
        verify(json).read("number", KnowledgeTestVO.Content.class);
        verify(json).read("boundary", KnowledgeTestVO.Content.class);
        assertTrue(missing.stream().anyMatch(issue -> issue.contains("指标 3")));
        assertTrue(missing.stream().anyMatch(issue -> issue.contains("不得执行 SQL")));
        // 补上对应修订后，两个覆盖条件独立解除。
        metric.setMetricId("3");
        boundary.setExpectedAction("WAITING");
        assertTrue(service.check(origin, doc).issues().isEmpty());
    }

    /**
     * 停用来源且文档尚未确认时也直接披露来源阻断。
     */
    @Test
    void blocksDisabledSourceWithoutAConfirmedDocument() {
        var catalog = mock(GovernanceCatalog.class);
        var documents = mock(KnowledgeDocumentMapper.class);
        var origin = mock(GovernanceCatalog.Source.class);
        var models = mock(ModelRegistry.class);
        when(origin.lifecycle()).thenReturn("DISABLED");
        when(origin.snapshotId()).thenReturn(10L);
        when(catalog.source(1, false)).thenReturn(origin);
        when(documents.get(1, 2)).thenReturn(new Document(2, 1, "新草稿", 20, null, null, null, 1));
        when(models.requireBinding("rag-embedding")).thenReturn(30L);

        var result = new KnowledgeReleasePreflight(
                        catalog,
                        documents,
                        mock(KnowledgeTestMapper.class),
                        mock(KnowledgeReferences.class),
                        models,
                        mock(JsonCodec.class),
                        mock(KnowledgeReleaseCandidateMapper.class),
                        mock(Fingerprints.class))
                .inspect(1, 2);

        assertEquals(List.of("当前数据源未启用或没有适用的成功目录", "请先确认可用于发布的文档修订"), result.getIssues());
    }
}
