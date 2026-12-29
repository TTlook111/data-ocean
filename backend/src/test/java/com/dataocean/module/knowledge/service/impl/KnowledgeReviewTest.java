package com.dataocean.module.knowledge.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.governance.entity.dto.MetricFilterDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricRuleDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricValuesDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricValuesDTO.Point;
import com.dataocean.module.knowledge.entity.dto.KnowledgeRevisionConfirmDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeTestDraftDTO.CountRule;
import com.dataocean.module.knowledge.entity.dto.KnowledgeTestUpdateDTO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeTestVO.Content;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.Document;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.Revision;
import com.dataocean.module.knowledge.mapper.KnowledgeTestMapper;
import com.dataocean.module.knowledge.service.KnowledgeMetricExecutor;
import com.dataocean.module.knowledge.service.KnowledgeTests;
import com.dataocean.module.knowledge.service.KnowledgeValidationQuery;

import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/**
 * 从草稿保存到标准题审核，核对修订身份、原始判定依据及审核时实际执行的验证。
 */
class KnowledgeReviewTest extends KnowledgeReleaseFixture {

    /**
     * 题目当前修订、审核人和写入版本。
     */
    private final KnowledgeTestMapper questions = mock(KnowledgeTestMapper.class);

    /**
     * 数值题与指标的编译验证各自沿用独立入口。
     */
    private final KnowledgeValidationQuery counts = mock(KnowledgeValidationQuery.class);

    /**
     * 指标编译入口不能接收用户填写的期望值。
     */
    private final KnowledgeMetricExecutor metrics = mock(KnowledgeMetricExecutor.class);

    /**
     * 命令回调中执行真实的审核服务。
     */
    private final KnowledgeTests tests = new KnowledgeTests(
            questions, documents, catalog, references, counts, metrics, permissions, commands, audit, json);

    /**
     * 以原修订明确冻结审核版本。
     */
    private final KnowledgeRevisionConfirmDTO review = new KnowledgeRevisionConfirmDTO();

    /**
     * 初始文档允许编辑，题目尚未审核。
     */
    @BeforeEach
    void confirmed() {
        review.setRevisionId("90");
        review.setExpectedVersion(2);
        when(documents.get(1, 10)).thenReturn(new Document(10, 1, "档案", 441, 441L, 7L, now, 1));
        when(documents.revision(10, 441)).thenReturn(new Revision(441, 10, 1, "{}", 7, now));
    }

    /**
     * 让代码读取数据库保存的结构，而非直接返回内存对象。
     */
    private void saved(Content content, Long basis, Long approved) {
        when(questions.get(1, 30))
                .thenReturn(new KnowledgeTestMapper.Test(
                        30,
                        10,
                        content.getQuestion(),
                        2,
                        90,
                        approved,
                        1,
                        441,
                        basis,
                        "档案",
                        json.write(content),
                        "DRAFT"));
    }

    /**
     * 题目从数量改成追问后，只保留本题型的预期和凭据。
     */
    @Test
    void preservesReviewedActionWithoutSmugglingCountRules() {
        var input = new KnowledgeTestUpdateDTO();
        input.setExpectedVersion(2);
        input.setDocumentId("10");
        input.setDocumentRevisionId("441");
        input.setQuestion("  登记数量  ");
        input.setMode("EXPLANATION");
        input.setCoverage("BOUNDARY");
        input.setExpectedExplanation(" 补充时间 ");
        input.setEvidence(" 时间不明 ");
        input.setExpectedAction("WAITING");
        input.setExpectedCount(18L);
        input.setCountRule(new CountRule());
        tests.create(1, command, input);
        var stored = ArgumentCaptor.forClass(String.class);
        verify(questions).append(anyLong(), anyLong(), eq(441L), eq(1), stored.capture(), eq(7L));
        var content = json.read(stored.getValue(), Content.class);
        assertThat(content.getExpectedCount()).isNull();
        assertThat(content.getCountRule()).isNull();
        assertThat(content.getExpectedAction()).isEqualTo("WAITING");
        assertThat(content.getQuestion()).isEqualTo("登记数量");
        saved(content, 441L, null);
        assertThat(tests.detail(1, 30).getContent()).isEqualTo(content);
        assertThat(tests.draft(1, 30, command, input).getVersion()).isEqualTo(2);
        input.setExpectedAction("OUT_OF_SCOPE");
        when(questions.advance(eq(1L), eq(30L), eq(2), eq("登记数量"), anyLong())).thenReturn(1);
        assertThat(tests.draft(1, 30, command, input).getVersion()).isEqualTo(3);
        input.setDocumentId("11");
        assertThatThrownBy(() -> tests.draft(1, 30, command, input)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 文档换版、页面过期和缺乏说明依据时不得冻结审核者。
     */
    @Test
    void rejectsStaleOrUnsupportedReviews() {
        var content = new Content(
                "EXPLANATION", "BOUNDARY", "数量", null, "请明确范围", "题干不完整", null, "441", null, null, "WAITING");
        saved(content, 442L, null);
        assertThatThrownBy(() -> tests.review(1, 30, command, review))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("已变化");
        saved(content, 441L, null);
        review.setRevisionId("89");
        assertThatThrownBy(() -> tests.review(1, 30, command, review)).isInstanceOf(BizIllegalException.class);
        review.setRevisionId("90");
        content.setExpectedExplanation("");
        saved(content, 441L, null);
        assertThatThrownBy(() -> tests.review(1, 30, command, review)).hasMessageContaining("判定要点");
        content.setEvidence("");
        saved(content, 441L, null);
        assertThatThrownBy(() -> tests.review(1, 30, command, review)).hasMessageContaining("数据依据");
        verify(questions, never()).recordReview(anyLong(), anyLong(), anyLong());
    }

    /**
     * 经审核的零与没有期望数不同，前导零分类不能被当作数值改写。
     */
    @Test
    void acceptsAnExplicitZeroOnlyWithAnExecutableCount() {
        var rule = new CountRule();
        rule.setCategoryId("5");
        rule.setCategoryValue("01");
        rule.setRelationId("8");
        rule.setMetricId("9");
        var content = new Content("NUMERIC", "CAPABILITY", "本期新增数量", null, "", "登记清单", rule, "441", null, null, null);
        saved(content, 441L, null);
        assertThatThrownBy(() -> tests.review(1, 30, command, review)).hasMessageContaining("期望计数");
        content.setExpectedCount(0L);
        saved(content, 441L, null);
        when(questions.review(1, 30, 2, 90)).thenReturn(1);
        assertThat(tests.review(1, 30, command, review).getVersion()).isEqualTo(3);
        verify(counts).verify(source, List.of(), rule);
        saved(content, 441L, 90L);
        assertThat(tests.review(1, 30, command, review).getVersion()).isEqualTo(2);
        verify(questions).recordReview(30, 90, 7);
        verifyNoInteractions(metrics);
    }

    /**
     * 不完整的逐日业务预期连同重复筛选一起在首次审核前阻断。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "valid",
                "duplicate",
                "reversed",
                "missingDay",
                "badDate",
                "emptyValue",
                "state",
                "singleton",
                "tooLong",
                "badDecimal"
            })
    void validatesMetricBeforeCompiling(String scenario) {
        var first = LocalDate.of(2024, 2, 28);
        var rule = new KnowledgeMetricRuleDTO("12", first, first.plusDays(2), List.of(new MetricFilterDTO("5", "01")));
        var point = new Point(first, "VALUE", "20.00");
        var expected = new KnowledgeMetricValuesDTO(
                "立方米",
                List.of(
                        point,
                        new Point(first.plusDays(1), "NULL", null),
                        new Point(first.plusDays(2), "MISSING", null)));
        switch (scenario) {
            case "duplicate" -> rule.setFilters(
                    List.of(new MetricFilterDTO("5", "01"), new MetricFilterDTO("5", "02")));
            case "reversed" -> rule.setToDate(first.minusDays(1));
            case "missingDay" -> expected.setPoints(List.of(point));
            case "badDate" -> point.setDate(first.plusDays(1));
            case "emptyValue" -> point.setValue(null);
            case "state" -> point.setState("NULL");
            case "badDecimal" -> point.setValue("NaN");
            case "tooLong" -> rule.setToDate(first.plusDays(366));
            case "singleton" -> {
                // 单日结果不得用无记录掩盖整个查询未执行。
                rule.setToDate(first);
                expected.setPoints(List.of(new Point(first, "MISSING", null)));
            }
        }
        saved(
                new Content("METRIC", "CAPABILITY", "逐日读数", null, "", "抄表记录", null, "441", rule, expected, null),
                441L,
                null);
        if ("valid".equals(scenario)) {
            // 闰日有记录但值为空，次日缺行，对应两个不同的明确状态。
            when(questions.review(1, 30, 2, 90)).thenReturn(1);
            tests.review(1, 30, command, review);
            verify(metrics).verify(source, List.of(), rule, List.of());
            verify(questions).recordReview(30, 90, 7);
        } else {
            // 非法期望不能调用编译器或保存审核事实。
            assertThatThrownBy(() -> tests.review(1, 30, command, review)).isInstanceOf(BizIllegalException.class);
            verifyNoInteractions(metrics, audit);
        }
    }
}
