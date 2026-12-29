package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricRuleDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricValuesDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeMetricValuesDTO.Point;
import com.dataocean.module.knowledge.entity.dto.KnowledgeTestDraftDTO.CountRule;
import com.dataocean.module.knowledge.entity.vo.KnowledgeTestVO.Content;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.Input;
import com.dataocean.module.query.mapper.QueryRequestMapper.Request;
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.RunInput;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 验收请求隔离、零派发负例，以及独立日期和数值比较。
 */
class QueryTrialTest {

    /**
     * 验收只有题干，没有题单期望、用户会话或承接历史。
     */
    @Test
    void sendsOnlyQuestionToWorker() {
        var requests = mock(QueryRequestMapper.class);
        var engine = new QueryTrial(requests, mock(QueryModels.class), mock(JsonCodec.class), mock(Fingerprints.class));
        var id = engine.enqueue(12, 18, 7, "按站点统计本月检修次数");
        var actual = ArgumentCaptor.forClass(Input.class);
        verify(requests).insert(actual.capture());
        var input = actual.getValue();
        assertThat(input.id()).isEqualTo(id);
        assertThat(input.question()).isEqualTo("按站点统计本月检修次数");
        assertThat(input.conversation()).isEqualTo(QueryRequestMapper.VALIDATION_CONVERSATION);
        assertThat(input.inherit()).isFalse();
        assertThat(input.previous()).isNull();
        assertThat(input.supplement()).isNull();
        assertThat(input.recheckOriginId()).isNull();
    }

    /**
     * 未知、空和真实零不可等价，不能用错误日期或部分结果通过。
     */
    @Test
    void comparesEveryDateAndMeasurement() {
        var first = LocalDate.of(2026, 1, 1);
        var last = first.plusDays(2);
        var metric = new KnowledgeMetricRuleDTO("7", first, last, List.of());
        var expected = new KnowledgeMetricValuesDTO(
                "克",
                List.of(
                        new Point(first, "VALUE", "0.0"),
                        new Point(first.plusDays(1), "NULL", null),
                        new Point(last, "MISSING", null)));
        var test = new Content("METRIC", "CAPABILITY", "逐日读数", null, "", "", null, "11", metric, expected, null);
        var rows = new QueryDataVO();
        rows.setUnit("克");
        rows.setRows(List.of(
                List.of(first.toString(), "0"), Arrays.asList(first.plusDays(1).toString(), null)));
        var time = new TimeSelection(null, "TREND", first.toString(), last.toString(), false);
        assertThat(QueryTrial.matches(test, rows, time)).isTrue();
        assertThat(QueryTrial.matches(test, rows, null)).isFalse();
        rows.setTruncated(true);
        assertThat(QueryTrial.matches(test, rows, time)).isFalse();
        rows.setTruncated(false);
        rows.setUnit("千克");
        assertThat(QueryTrial.matches(test, rows, time)).isFalse();
        rows.setUnit("克");
        rows.setRows(List.of(
                List.of(first.toString(), "0"), List.of(first.plusDays(1).toString(), "0")));
        assertThat(QueryTrial.matches(test, rows, time)).isFalse();
    }

    /**
     * 计数碰巧一致时还要拒绝错列、错值和排除方向相反的查询。
     */
    @Test
    void countRequiresTheApprovedFieldAndValue() {
        var count = new CountRule();
        count.setCategoryId("8");
        count.setCategoryValue("01");
        var test = new Content("NUMERIC", "CAPABILITY", "站点数", 3L, "", "", count, "1", null, null, null);
        var plan = mock(Plan.class);
        var field = new Field("station", "stage");
        when(plan.operation()).thenReturn("COUNT_DISTINCT");
        when(plan.filters()).thenReturn(List.of(new Condition(field, "01")));
        var column = new QueryUsage.ColumnRef("8", "9", List.of("FILTER"));
        var table = new QueryUsage.ObjectRef("5", 1, "7", List.of(column));
        var usage = new QueryUsage(1, List.of(), List.of(table), List.of(), List.of());
        assertThat(QueryTrial.countScope(test, usage, plan)).isTrue();
        count.setCategoryId("10");
        assertThat(QueryTrial.countScope(test, usage, plan)).isFalse();
        count.setCategoryId("8");
        when(plan.filters()).thenReturn(List.of(new Condition(field, "01", true)));
        assertThat(QueryTrial.countScope(test, usage, plan)).isFalse();
        when(plan.filters()).thenReturn(List.of(new Condition(field, "1")));
        assertThat(QueryTrial.countScope(test, usage, plan)).isFalse();
    }

    /**
     * 预期追问时，无真实工作流、动作不符、实际已派发和模型切换都不得通过。
     */
    @Test
    void matchesActionOnlyForUnsubmittedRequestsOnTheFrozenModel() {
        var requests = mock(QueryRequestMapper.class);
        var models = mock(QueryModels.class);
        var json = mock(JsonCodec.class);
        var engine = new QueryTrial(requests, models, json, mock(Fingerprints.class));
        var test = new Content("EXPLANATION", "BOUNDARY", "数量", null, "确认单位", "", null, "1", null, null, "WAITING");
        var row = mock(Request.class);
        when(requests.get("test")).thenReturn(row);
        when(row.validation()).thenReturn(true);
        when(row.question()).thenReturn("数量");
        when(row.sourceId()).thenReturn(5L);
        when(row.state()).thenReturn("WAITING");
        when(row.executionState()).thenReturn("NOT_SUBMITTED");
        assertThat(engine.assess("test", 5, 8, "build", test, null).passed()).isFalse();
        var input = mock(RunInput.class);
        when(row.runInput()).thenReturn("frozen");
        when(json.read("frozen", RunInput.class)).thenReturn(input);
        when(input.bindings()).thenReturn(List.of(8L));
        when(input.workflowVersion()).thenReturn(4);
        when(input.intentRevision()).thenReturn(9L);
        // 本例没有输出限制，真实冻结输入省略该节点。
        when(input.outputRevision()).thenReturn(null);
        when(input.repairRevision()).thenReturn(0L);
        when(input.rerankRevision()).thenReturn(0L);
        when(input.generationRevision()).thenReturn(9L);
        when(input.semanticRevision()).thenReturn(9L);
        when(models.workflowVersion()).thenReturn(4);
        when(models.revision(anyString())).thenReturn(9L);
        assertThat(engine.assess("test", 5, 8, "build", test, null).passed()).isTrue();
        when(row.executionId()).thenReturn("issued");
        assertThat(engine.assess("test", 5, 8, "build", test, null).outcome()).isEqualTo("UNEXPECTED_SQL");
        when(models.revision("intent")).thenReturn(10L);
        assertThat(engine.current("test", 8L)).isFalse();
        when(row.state()).thenReturn("PERMISSION_DENIED");
        assertThat(engine.assess("test", 5, 8, "build", test, null).passed()).isFalse();
        when(row.validation()).thenReturn(false);
        assertThat(engine.assess("test", 5, 8, "build", test, null).outcome()).isEqualTo("TRIAL_MISMATCH");
    }
}
