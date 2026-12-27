package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.knowledge.service.KnowledgeVersionService;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.Request;
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Grouping;
import com.dataocean.module.query.service.QueryProtocol.Memory;
import com.dataocean.module.query.service.QueryProtocol.MemoryTurn;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.Reasoning;
import com.dataocean.module.query.service.QueryProtocol.RunInput;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;

/**
 * 验证多轮上下文的轮数、摘要和当前权限过滤。
 */
class QueryContextTest {

    /**
     * 复验只向模型传递办理人重建的前文，不能带出原用户问题或丢掉原业务范围。
     */
    @Test
    void rebuildsOnlyEquivalentAuthorizedHistoryWithOriginalAnchor() {
        var rows = mock(QueryRequestMapper.class);
        var versions = mock(KnowledgeVersionService.class);
        var json = new JsonCodec(JsonMapper.builder().build());
        var now = LocalDateTime.now(ZoneOffset.UTC);
        var context = new QueryContext(rows, versions, json);
        var target = new Condition(new Field("门店", "名称"), "湖滨店");
        var old = new Plan("READY", null, "1", "SUM", "销售额", "元", List.of(), List.of(target));
        var original = request("origin", "private", "scope", 1, now.minusDays(2), "{}");
        var basis =
                new Memory("2026-11-01T03:00:00Z", List.of(new MemoryTurn("private", "原用户私有前文", null, old)), List.of());
        when(original.runInput())
                .thenReturn(json.write(new RunInput(
                        "scope", basis, List.of(1L), 1L, 1L, null, null, null, null, null, null, null, null)));
        when(original.userId()).thenReturn(8L);
        var refreshed = new Plan("READY", null, "2", "SUM", "销售额", "元", List.of(), List.of(target));
        var rebuilt = request(
                "rebuilt",
                null,
                "scope",
                1,
                now,
                json.write(new Reasoning(null, "", List.of(), List.of(), refreshed, null)));
        when(rows.get("rebuilt")).thenReturn(rebuilt);
        var memory = context.rebuild(original, rebuilt, "scope");
        assertThat(memory.timeAnchor()).isEqualTo(basis.timeAnchor());
        assertThat(memory.recent()).containsExactly(new MemoryTurn("rebuilt", "求合计", null, refreshed));
        verify(rows, never()).get("private");
        assertThat(context.rebuild(original, rebuilt, "changed")).isNull();
        when(rebuilt.executedAt()).thenReturn(now.minusDays(2));
        assertThat(context.rebuild(original, rebuilt, "scope")).isNull();
        when(rebuilt.executedAt()).thenReturn(now);
        var other = new Plan(
                "READY", null, "2", "SUM", "销售额", "元", List.of(), List.of(new Condition(target.field(), "另一店")));
        when(rebuilt.reasoning()).thenReturn(json.write(new Reasoning(null, "", List.of(), List.of(), other, null)));
        assertThat(context.rebuild(original, rebuilt, "scope")).isNull();
    }

    /**
     * 旧轮次移到有来源的结构化摘要，不传原数据表或失效口径。
     */
    @Test
    void keepsFiveRecentTurnsAndSummarizesEarlierAllowedPlans() {
        var rows = mock(QueryRequestMapper.class);
        var versions = mock(KnowledgeVersionService.class);
        var json = new JsonCodec(JsonMapper.builder().build());
        var anchor = LocalDateTime.now(ZoneOffset.UTC);
        var reasoning = json.write(new Reasoning(
                null,
                "",
                List.of(),
                List.of(),
                new Plan("READY", null, "1", "SUM", "合计", null, List.of(), List.of()),
                null));
        var current = request("now", "7", "scope", 1, anchor, reasoning);
        for (int i = 1; i <= 7; i++) {
            // 第四轮的规则已变化，不能参与近期上下文和旧轮摘要。
            var row = request(
                    Integer.toString(i),
                    i == 1 ? null : Integer.toString(i - 1),
                    i == 4 ? "obsolete" : "scope",
                    1,
                    anchor,
                    reasoning);
            when(rows.get(Integer.toString(i))).thenReturn(row);
        }
        var context = new QueryContext(rows, versions, json);
        var memory = context.capture(current, "scope");
        assertThat(memory.recent()).extracting(MemoryTurn::requestId).containsExactly("2", "3", "5", "6", "7");
        assertThat(memory.earlier()).extracting(MemoryTurn::requestId).containsExactly("1");
        assertThat(memory.earlier().get(0).question()).isNull();
        assertThat(memory.earlier().get(0).plan().metric()).isEqualTo("合计");
        // 同一批六个有效轮次只核对一次发布，下次外发必须重新核验。
        verify(versions).requireCurrentEvidenceForQuery(1, 1);
        when(versions.requireCurrentEvidenceForQuery(1, 1)).thenThrow(BizIllegalException.denied());
        assertThatThrownBy(() -> context.verify(current, "scope", memory)).isInstanceOf(QueryFailure.class);
    }

    /**
     * 跨源的链头即使使用相同会话标识也不会被纳入。
     */
    @Test
    void rejectsHistoryOutsideTheExactSource() {
        var rows = mock(QueryRequestMapper.class);
        var versions = mock(KnowledgeVersionService.class);
        var json = new JsonCodec(JsonMapper.builder().build());
        var anchor = LocalDateTime.now(ZoneOffset.UTC);
        var current = request("now", "older", "scope", 1, anchor, "{}");
        var other = request("older", null, "scope", 2, anchor, "{}");
        when(rows.get("older")).thenReturn(other);
        assertThat(new QueryContext(rows, versions, json)
                        .capture(current, "scope")
                        .recent())
                .isEmpty();
    }

    /**
     * 缺少分子核验血缘的历史占比不能成为新问题的上下文或恢复依据。
     */
    @Test
    void requiresVerifiedShareForHistory() {
        var rows = mock(QueryRequestMapper.class);
        var versions = mock(KnowledgeVersionService.class);
        var json = new JsonCodec(JsonMapper.builder().build());
        var anchor = LocalDateTime.now(ZoneOffset.UTC);
        var plan = new Plan("READY", null, "1", "COUNT_SHARE", "占比", "%", List.of(), List.of());
        var reasoning = json.write(new Reasoning(null, "", List.of(), List.of(), plan, null));
        var current = request("now", "prior", "scope", 1, anchor, reasoning);
        var prior = request("prior", null, "scope", 1, anchor, reasoning);
        when(rows.get("prior")).thenReturn(prior);
        var context = new QueryContext(rows, versions, json);
        assertThat(context.capture(current, "scope").recent()).isEmpty();
        var field = new QueryUsage.ColumnRef("3", "4", List.of("FILTER", "SHARE_SUBSET"));
        var object = new QueryUsage.ObjectRef("1", 1, "2", List.of(field));
        when(prior.usageRefs())
                .thenReturn(json.write(new QueryUsage(1, List.of(), List.of(object), List.of(), List.of())));
        var memory = context.capture(current, "scope");
        assertThat(memory.recent()).hasSize(1);
        when(prior.usageRefs()).thenReturn(null);
        assertThatThrownBy(() -> context.verify(current, "scope", memory)).isInstanceOf(QueryFailure.class);
    }

    /**
     * 旧组合血缘没有保留被删掉的筛选，不能作为跨表计数追问的依据。
     */
    @Test
    void refusesLegacyGroupedCountWithoutScopeProof() {
        var rows = mock(QueryRequestMapper.class);
        var versions = mock(KnowledgeVersionService.class);
        var json = new JsonCodec(JsonMapper.builder().build());
        var anchor = LocalDateTime.now(ZoneOffset.UTC);
        var plan = new Plan(
                "READY",
                null,
                "1",
                "COUNT_DISTINCT",
                "任务数",
                "笔",
                List.of(new Field("tasks", "id")),
                List.of(),
                null,
                new Grouping(new Field("devices", "name"), null, null));
        var reasoning = json.write(new Reasoning(null, "", List.of(), List.of(), plan, null));
        var current = request("now", "prior", "scope", 1, anchor, reasoning);
        var prior = request("prior", null, "scope", 1, anchor, reasoning);
        when(rows.get("prior")).thenReturn(prior);
        var context = new QueryContext(rows, versions, json);
        var refs = List.of(new QueryUsage.KnowledgeRef("1", "build", "1", 4, List.of("DIMENSION_BASIS")));
        when(prior.usageRefs()).thenReturn(json.write(new QueryUsage(1, refs, List.of(), List.of(), List.of())));
        assertThat(context.capture(current, "scope").recent()).isEmpty();
        when(prior.usageRefs()).thenReturn(json.write(new QueryUsage(2, refs, List.of(), List.of(), List.of())));
        assertThat(context.capture(current, "scope").recent()).hasSize(1);
    }

    /**
     * 只有仍获准的上轮执行记录才能为日期追问提供物理表血缘。
     */
    @Test
    void verifiesExecutionUsageBeforeReusingTheHistoricalTable() {
        var rows = mock(QueryRequestMapper.class);
        var versions = mock(KnowledgeVersionService.class);
        var json = new JsonCodec(JsonMapper.builder().build());
        var anchor = LocalDateTime.now(ZoneOffset.UTC);
        var plan = new Plan("READY", null, "1", "VALUES", null, null, List.of(), List.of());
        var reasoning = json.write(new Reasoning(null, "", List.of(), List.of(), plan, null));
        var current = request("now", "previous", "scope", 1, anchor, reasoning);
        var previous = request("previous", null, "scope", 1, anchor, reasoning);
        when(rows.get("previous")).thenReturn(previous);
        var context = new QueryContext(rows, versions, json);
        var turn = context.capture(current, "scope").recent().get(0);

        assertThat(context.executionUsage(current, "scope", turn)).isNull();
        var usage = new QueryUsage(
                1, List.of(), List.of(new QueryUsage.ObjectRef("11", 1, "12", List.of())), List.of(), List.of());
        when(previous.usageRefs()).thenReturn(json.write(usage));
        assertThat(context.executionUsage(current, "scope", turn)).isEqualTo(usage);

        when(previous.ruleSignature()).thenReturn("revoked");
        assertThatThrownBy(() -> context.executionUsage(current, "scope", turn)).isInstanceOf(QueryFailure.class);
    }

    /**
     * 换题后仍保留这一轮的对话位置，追问看不到旧主题的已交付口径。
     */
    @ParameterizedTest
    @ValueSource(strings = {"？", "? ", "。", "："})
    void leavesTopicChoiceToPython(String separator) {
        var rows = mock(QueryRequestMapper.class);
        var versions = mock(KnowledgeVersionService.class);
        var json = new JsonCodec(JsonMapper.builder().build());
        var anchor = LocalDateTime.now(ZoneOffset.UTC);
        var context = new QueryContext(rows, versions, json);
        var reasoning = json.write(new Reasoning(
                null,
                "",
                List.of(),
                List.of(),
                new Plan("READY", null, "1", "SUM", "合计", null, List.of(), List.of()),
                null));
        // 旧轮次满足继承条件，避免历史缺失掩盖换题识别失败。
        var old = request("old", null, "scope", 1, anchor, reasoning);
        when(rows.get("old")).thenReturn(old);
        var newTopic = request("new", "old", "scope", 1, anchor, reasoning);
        when(newTopic.question()).thenReturn("换个问题" + separator + "常温饮料有多少种？");
        when(rows.get("new")).thenReturn(newTopic);
        var followup = request("followup", "new", "scope", 1, anchor, "{}");

        // Java 只按授权读取原始轮次，是否换题由 Python 的话题裁剪测试覆盖。
        assertThat(context.capture(newTopic, "scope").recent())
                .extracting(MemoryTurn::requestId)
                .containsExactly("old");
        assertThat(context.capture(followup, "scope").recent())
                .extracting(MemoryTurn::requestId)
                .containsExactly("old", "new");
        // 普通追问仍能回看同一条旧记录。
        var continuation = request("continued", "old", "scope", 1, anchor, "{}");
        assertThat(context.capture(continuation, "scope").recent())
                .extracting(MemoryTurn::requestId)
                .containsExactly("old");
    }

    /**
     * 构造不携带业务明细的权威历史记录模块替身。
     */
    private Request request(
            String id, String previous, String signature, long source, LocalDateTime time, String reasoning) {
        var row = mock(Request.class);
        when(row.id()).thenReturn(id);
        when(row.sourceId()).thenReturn(source);
        when(row.userId()).thenReturn(7L);
        when(row.conversationId()).thenReturn("conversation");
        when(row.previousId()).thenReturn(previous);
        when(row.inheritContext()).thenReturn(true);
        when(row.state()).thenReturn("RESULT_DELIVERED");
        when(row.ruleSignature()).thenReturn(signature);
        when(row.bindingId()).thenReturn(1L);
        when(row.question()).thenReturn("求合计");
        when(row.reasoning()).thenReturn(reasoning);
        when(row.result()).thenReturn("{}");
        when(row.createdAt()).thenReturn(time);
        when(row.executedAt()).thenReturn(time);
        return row;
    }

    /**
     * 冻结后重新核权，任何归属、时效、证据变化都不能继续向模型提供上文。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "deleted",
                "user",
                "conversation",
                "state",
                "result",
                "binding",
                "reasoning",
                "time",
                "expiry",
                "signature"
            })
    void invalidationStopsAllHistoryReads(String change) {
        var rows = mock(QueryRequestMapper.class);
        var json = new JsonCodec(JsonMapper.builder().build());
        var context = new QueryContext(rows, mock(KnowledgeVersionService.class), json);
        var now = LocalDateTime.now(ZoneOffset.UTC);
        var plan = new Plan("READY", null, "1", "SUM", "合计", null, List.of(), List.of());
        var prior = request(
                "prior", null, "scope", 1, now, json.write(new Reasoning(null, "", List.of(), List.of(), plan, null)));
        var current = request("current", "prior", "scope", 1, now, "{}");
        when(rows.get("prior")).thenReturn(prior);
        var frozen = context.capture(current, "scope");
        assertThat(frozen.recent()).hasSize(1);
        switch (change) {
            case "deleted" -> when(rows.get("prior")).thenReturn(null);
            case "user" -> when(prior.userId()).thenReturn(8L);
            case "conversation" -> when(prior.conversationId()).thenReturn("other");
            case "state" -> when(prior.state()).thenReturn("CANCELED");
            case "result" -> when(prior.result()).thenReturn(null);
            case "binding" -> when(prior.bindingId()).thenReturn(null);
            case "reasoning" -> when(prior.reasoning()).thenReturn(null);
            case "time" -> when(prior.executedAt()).thenReturn(null);
            case "expiry" -> when(prior.executedAt()).thenReturn(now.minusDays(2));
            case "signature" -> when(prior.ruleSignature()).thenReturn("new");
        }
        assertThat(context.capture(current, "scope").recent()).isEmpty();
        assertThatThrownBy(() -> context.verify(current, "scope", frozen)).isInstanceOf(QueryFailure.class);
        assertThatThrownBy(() ->
                        context.executionUsage(current, "scope", frozen.recent().get(0)))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 直接引用的请求尚未交付或已经失效时，不得把更早的执行冒充为上一轮。
     */
    @ParameterizedTest
    @ValueSource(strings = {"WAITING", "WAIT_EXPIRED", "TECHNICAL_FAILURE", "USER_CANCELLED", "PERMISSION_DENIED"})
    void doesNotSubstituteAnOlderResultForTheUnavailableParent(String state) {
        var rows = mock(QueryRequestMapper.class);
        var json = new JsonCodec(JsonMapper.builder().build());
        var context = new QueryContext(rows, mock(KnowledgeVersionService.class), json);
        var now = LocalDateTime.now(ZoneOffset.UTC);
        var current = request("current", "parent", "scope", 1, now, "{}");
        var parent = request("parent", "old", "scope", 1, now, "{}");
        when(parent.state()).thenReturn(state);
        when(rows.get("parent")).thenReturn(parent);

        var history = context.capture(current, "scope");
        assertThat(history.recent()).isEmpty();
        assertThat(history.earlier()).isEmpty();
        verify(rows, never()).get("old");
    }

    /**
     * 长会话只保留近期原文及有证据的摘要，遇到断开的继承链即停止。
     */
    @Test
    void boundsHistoryAndHonorsDetachedTurns() {
        var rows = mock(QueryRequestMapper.class);
        var json = new JsonCodec(JsonMapper.builder().build());
        var context = new QueryContext(rows, mock(KnowledgeVersionService.class), json);
        var now = LocalDateTime.now(ZoneOffset.UTC);
        var plan = new Plan("READY", null, "1", "SUM", "合计", null, List.of(), List.of());
        var current = request("current", "1", "scope", 1, now, "{}");
        for (int i = 1; i <= 25; i++) {
            var past = request(
                    "" + i,
                    "" + (i + 1),
                    "scope",
                    1,
                    now,
                    json.write(new Reasoning(null, "", List.of(), List.of(), i == 6 ? null : plan, null)));
            when(rows.get("" + i)).thenReturn(past);
        }
        var history = context.capture(current, "scope");
        assertThat(history.recent()).hasSize(5);
        assertThat(history.earlier()).hasSize(10).allSatisfy(turn -> assertThat(turn.question())
                .isNull());
        verify(rows, never()).get("25");
        var first = rows.get("1");
        when(first.inheritContext()).thenReturn(false);
        assertThat(context.capture(current, "scope").recent()).hasSize(1);
        when(current.inheritContext()).thenReturn(false);
        assertThat(context.capture(current, "scope").recent()).isEmpty();
    }

    /**
     * 反馈复验可更换发布身份，但不能改变原计划投影、期间、倍率或历史轮数。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "missing",
                "input",
                "memory",
                "anchor",
                "empty",
                "source",
                "detached",
                "prior",
                "turns",
                "earlier",
                "plan",
                "operation",
                "metric",
                "unit",
                "field",
                "time",
                "group",
                "factor"
            })
    void rejectsIncompleteOrChangedFeedbackScope(String change) {
        var rows = mock(QueryRequestMapper.class);
        var json = new JsonCodec(JsonMapper.builder().build());
        var context = new QueryContext(rows, mock(KnowledgeVersionService.class), json);
        var now = LocalDateTime.now(ZoneOffset.UTC);
        var source = request("source", "old", "scope", 1, now, "{}");
        var field = new Field("plant", "code");
        var before = new Plan(
                "READY", null, "1", "COUNT_SHARE", "比值", "%", List.of(field), List.of(), null, null, null, 100);
        var changed = new Plan(
                "READY",
                null,
                "2",
                "operation".equals(change) ? "SUM" : before.operation(),
                "metric".equals(change) ? "数量" : before.metric(),
                "unit".equals(change) ? "次" : before.unit(),
                "field".equals(change) ? List.of() : before.fields(),
                List.of(),
                "time".equals(change)
                        ? new TimeSelection(new Field("plant", "day"), "DAY", "2026-01-01", "2026-01-01", false)
                        : null,
                "group".equals(change) ? new Grouping(field, null, null) : null,
                null,
                "factor".equals(change) ? 10 : 100);
        var prior = request(
                "rebuilt",
                null,
                "scope",
                "source".equals(change) ? 2 : 1,
                now,
                json.write(new Reasoning(null, "", List.of(), List.of(), changed, null)));
        var ref = new QueryUsage.ColumnRef("1", "2", List.of("SHARE_SUBSET"));
        var object = new QueryUsage.ObjectRef("1", 1, "2", List.of(ref));
        when(prior.usageRefs())
                .thenReturn(json.write(new QueryUsage(1, List.of(), List.of(object), List.of(), List.of())));
        var turn = new MemoryTurn("old", "旧问题", null, "plan".equals(change) ? null : before);
        var memory = new Memory(
                "anchor".equals(change) ? null : "2026-01-01T00:00:00Z",
                "empty".equals(change) ? List.of() : "turns".equals(change) ? List.of(turn, turn) : List.of(turn),
                "earlier".equals(change) ? List.of(turn) : List.of());
        var frozen = new RunInput(
                "scope",
                "memory".equals(change) ? null : memory,
                List.of(1L),
                1L,
                1L,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
        when(source.runInput()).thenReturn("input".equals(change) ? null : json.write(frozen));
        when(source.inheritContext()).thenReturn(!"detached".equals(change));
        when(rows.get("rebuilt")).thenReturn(prior);
        assertThat(context.rebuild(
                        "missing".equals(change) ? null : source, "prior".equals(change) ? null : prior, "scope"))
                .isNull();
    }

    /**
     * 同一历史轮次若缺少物理血缘或与冻结计划不符，不可复用。
     */
    @Test
    void rejectsChangedPlanAndEmptyUsage() {
        var rows = mock(QueryRequestMapper.class);
        var json = new JsonCodec(JsonMapper.builder().build());
        var context = new QueryContext(rows, mock(KnowledgeVersionService.class), json);
        var now = LocalDateTime.now(ZoneOffset.UTC);
        var plan = new Plan("READY", null, "1", "VALUES", null, null, List.of(), List.of());
        var past = request(
                "past", null, "scope", 1, now, json.write(new Reasoning(null, "", List.of(), List.of(), plan, null)));
        var current = request("current", "past", "scope", 1, now, "{}");
        when(rows.get("past")).thenReturn(past);
        var turn = context.capture(current, "scope").recent().get(0);
        for (String usage : List.of("null", "{\"schemaVersion\":1}", "{\"schemaVersion\":1,\"objects\":[]}")) {
            when(past.usageRefs()).thenReturn(usage);
            assertThat(context.executionUsage(current, "scope", turn)).isNull();
        }
        when(past.reasoning()).thenReturn(json.write(new Reasoning(null, "", List.of(), List.of(), null, null)));
        assertThatThrownBy(() -> context.executionUsage(current, "scope", turn)).isInstanceOf(QueryFailure.class);
    }
}
