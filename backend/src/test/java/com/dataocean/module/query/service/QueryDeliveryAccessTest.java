package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.module.access.entity.vo.AccessSourceOptionVO;
import com.dataocean.module.access.entity.vo.OutputRuleVO;
import com.dataocean.module.knowledge.service.KnowledgeQueryIndex;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;
import com.dataocean.module.query.entity.dto.AskQueryDTO;
import com.dataocean.module.query.entity.po.QueryConversationPO;
import com.dataocean.module.query.entity.vo.QueryEvidenceVO;
import com.dataocean.module.query.service.QueryProtocol.Memory;
import com.dataocean.module.query.service.QueryProtocol.MemoryTurn;
import com.dataocean.module.query.service.QueryProtocol.Reasoning;
import com.dataocean.module.query.service.QueryProtocol.RunInput;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 核实工作台、原问题复验和结果回看的权限与交付身份。
 */
class QueryDeliveryAccessTest extends QueryServiceFixture {
    /**
     * 发布复验和来源复验都只接受原问题对应的真实交付，前者还要更换发布。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "success",
                "missing",
                "absent",
                "scope",
                "owner",
                "source",
                "origin",
                "early",
                "state",
                "execution",
                "date",
                "binding",
                "answer",
                "originalBinding"
            })
    void checksReplayIdentityBeforeAcceptingDelivery(String change) {
        delivered(row);
        String origin = UUID.randomUUID().toString();
        String signature = row.ruleSignature();
        var original = record("RESULT_DELIVERED");
        when(original.bindingId()).thenReturn(BINDING + 1);
        when(requests.get(origin)).thenReturn(original);
        when(row.recheckOriginId()).thenReturn(origin);
        switch (change) {
            case "missing" -> when(requests.get(id)).thenReturn(null);
            case "absent" -> when(requests.get(origin)).thenReturn(null);
            case "scope" -> when(row.ruleSignature()).thenReturn("changed");
            case "owner" -> when(row.userId()).thenReturn(USER + 1);
            case "source" -> when(row.sourceId()).thenReturn(SOURCE + 1);
            case "origin" -> when(row.recheckOriginId()).thenReturn(null);
            case "early" -> when(row.createdAt()).thenReturn(time.minusSeconds(1));
            case "state" -> when(row.state()).thenReturn("FINALIZING");
            case "execution" -> when(row.executionState()).thenReturn("UNKNOWN");
            case "date" -> when(row.executedAt()).thenReturn(null);
            case "binding" -> when(row.bindingId()).thenReturn(null);
            case "answer" -> when(original.supplement()).thenReturn("不同的补充");
            case "originalBinding" -> when(original.bindingId()).thenReturn(BINDING);
        }
        assertThat(service.feedbackReplayMatches(id, origin, USER, SOURCE, BINDING, time, signature, true))
                .isEqualTo("success".equals(change));
        assertThat(service.sourceFeedbackReplayMatches(id, origin, USER, SOURCE, time, signature, true))
                .isEqualTo(Set.of("success", "originalBinding").contains(change));
        assertThat(service.feedbackReplayMatches(id, origin, USER, SOURCE, BINDING, time, null, true))
                .isFalse();
    }

    /**
     * 无权读取原 SQL 时不交付关联事实，执行状态和源身份必须在读取时仍有效。
     */
    @Test
    void limitsFeedbackFactsToSuccessfulSql() {
        delivered(row);
        grant.setSource(new AccessSourceOptionVO("72", "物流"));
        var fact = new QueryUsage.FactRef("COLUMN", "11", "13", "42");
        var usage = new QueryUsage(1, List.of(), List.of(), List.of(fact), List.of());
        when(row.usageRefs()).thenReturn(json.write(usage));
        var hidden = service.feedbackQuestion(id, grant);
        assertThat(service.feedbackExecutedFacts(hidden, SOURCE)).isEmpty();
        when(permissions.has("query.sql")).thenReturn(true);
        var visible = service.feedbackQuestion(id, grant, time.minusDays(1));
        assertThat(visible.getAnswerData()).isNull();
        assertThat(service.feedbackExecutedFacts(visible, SOURCE)).hasSize(1).containsValue("42");
        assertThat(service.feedbackExecutedFacts(visible, SOURCE + 1)).isEmpty();
        when(row.executionState()).thenReturn("UNKNOWN");
        assertThat(service.feedbackExecutedFacts(visible, SOURCE)).isEmpty();
        when(row.executionState()).thenReturn("SUCCEEDED");
        when(row.usageRefs()).thenReturn(null, "{\"schemaVersion\":1}");
        assertThat(service.feedbackExecutedFacts(visible, SOURCE)).isEmpty();
        assertThat(service.feedbackExecutedFacts(visible, SOURCE)).isEmpty();
        when(requests.get(id)).thenReturn(null);
        assertThat(service.feedbackExecutedFacts(visible, SOURCE)).isEmpty();
        assertThat(service.feedbackQuestion(id, grant)).isNull();
        assertThat(service.canOpenFeedbackAnswer(id, USER, grant)).isFalse();
    }

    /**
     * 原答复当前失权时，复验、查阅及回告入口均不可泄露内容。
     */
    @ParameterizedTest
    @ValueSource(strings = {"missing", "source", "rules", "question", "supplement"})
    void blocksFeedbackWithChangedDisclosure(String change) {
        delivered(row);
        grant.setSource(new AccessSourceOptionVO("72", "物流"));
        switch (change) {
            case "missing" -> when(requests.get(id)).thenReturn(null);
            case "source" -> when(row.sourceId()).thenReturn(SOURCE + 1);
            case "rules" -> when(row.ruleSignature()).thenReturn("obsolete");
            case "question" -> when(row.question()).thenReturn(null);
            case "supplement" -> {
                var rules = List.of(new OutputRuleVO("1", "采购限制", "不得返回商品采购成本或采购单价", 1, null));
                grant.setRules(rules);
                when(row.ruleSignature()).thenReturn(new QueryOutput().signature(rules));
                when(row.supplement()).thenReturn("采购单价为120元");
            }
        }
        assertThat(service.canReplayFeedback(id, grant)).isFalse();
        assertThat(service.canRebuildFeedback(id, grant)).isFalse();
        assertThatThrownBy(() -> service.replayFeedback(id, grant, command, null))
                .isInstanceOf(BizIllegalException.class);
        if (!"supplement".equals(change)) {
            assertThat(service.canOpenFeedbackAnswer(id, USER, grant)).isFalse();
        }
    }

    /**
     * 补充作答不能绕过原前文权限，只有冻结时确实独立的轮次可以直接重放。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "direct",
                "detached",
                "noParent",
                "empty",
                "blank",
                "prior",
                "earlier",
                "anchor",
                "signature",
                "revoked",
                "noMemory",
                "missing"
            })
    void isolatesStandaloneFromDependentReplays(String kind) {
        delivered(row);
        grant.setSource(new AccessSourceOptionVO("72", "物流"));
        when(row.previousId()).thenReturn("noParent".equals(kind) ? null : command);
        when(row.inheritContext()).thenReturn(!"detached".equals(kind));
        when(row.supplement()).thenReturn("empty".equals(kind) ? null : "blank".equals(kind) ? " " : "完整补答");
        when(access.findSource(USER, SOURCE))
                .thenReturn("revoked".equals(kind) ? Optional.empty() : Optional.of(grant));
        var turn = new MemoryTurn(command, "上一问", null, plan);
        var memory = new Memory(
                "anchor".equals(kind) ? null : "2026-11-01T00:00:00Z",
                "prior".equals(kind) ? List.of(turn) : List.of(),
                "earlier".equals(kind) ? List.of(turn) : List.of());
        var frozen = new RunInput(
                "signature".equals(kind) ? "changed" : row.ruleSignature(),
                "noMemory".equals(kind) ? null : memory,
                List.of(BINDING),
                30L,
                31L,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                0,
                List.of(),
                3);
        when(row.runInput()).thenReturn("missing".equals(kind) ? null : json.write(frozen));
        assertThat(service.canReplayFeedback(id, grant))
                .isEqualTo(Set.of("direct", "detached", "noParent").contains(kind));
        assertThat(service.canRebuildFeedback(id, grant)).isEqualTo("prior".equals(kind));
    }

    /**
     * 旧收据无指纹时逐项核对请求身份，不能用同一命令跨父轮或跨会话。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "same",
                "source",
                "question",
                "inherit",
                "parent",
                "conversation",
                "implicit",
                "root",
                "independent"
            })
    void preventsLegacyReceiptReuseAcrossConversations(String kind) {
        String previous = UUID.randomUUID().toString();
        String conversation = row.conversationId();
        when(requests.byCommand(USER, command)).thenReturn(row);
        when(row.previousId()).thenReturn("root".equals(kind) ? null : previous);
        var input = new AskQueryDTO(
                "source".equals(kind) ? "73" : "72",
                "question".equals(kind) ? "不同问题" : "物流状态",
                Set.of("implicit", "root", "independent").contains(kind) ? null : "parent".equals(kind) ? id : previous,
                Set.of("implicit", "root").contains(kind) ? null : "conversation".equals(kind) ? command : conversation,
                "inherit".equals(kind));
        if (Set.of("same", "root", "independent").contains(kind)) {
            assertThat(service.ask(input, command).getId()).isEqualTo(id);
        } else {
            assertThatThrownBy(() -> service.ask(input, command)).isInstanceOf(BizIllegalException.class);
        }
    }

    /**
     * 入口校验拒绝错误标识、超大窗口和缺失正文，不能启动后台执行。
     */
    @Test
    void refusesInvalidWorkbenchRequests() {
        for (var ids : Arrays.asList(null, List.<String>of(), List.of(id, command), Collections.nCopies(41, id))) {
            assertThatThrownBy(() -> service.refresh(SOURCE, null, ids, null)).isInstanceOf(BizIllegalException.class);
        }
        assertThatThrownBy(() -> service.refresh(SOURCE, id, List.of(id), Collections.nCopies(41, "x")))
                .isInstanceOf(BizIllegalException.class);
        for (var bad : Arrays.asList(null, "bad", "x".repeat(36))) {
            assertThatThrownBy(() -> service.receipt(SOURCE, null, bad)).isInstanceOf(BizIllegalException.class);
        }
        for (var bad : Arrays.asList(null, " ", "问".repeat(601))) {
            assertThatThrownBy(() -> service.ask(new AskQueryDTO("72", bad, null, null, null), command))
                    .isInstanceOf(BizIllegalException.class);
        }
        when(requests.byCommand(USER, command)).thenReturn(row);
        when(row.recheckOriginId()).thenReturn(id);
        assertThatThrownBy(() -> service.receipt(SOURCE, row.conversationId(), command))
                .isInstanceOf(BizIllegalException.class);
    }

    /**
     * 技术故障只暴露对应阶段与可操作的说明，未知码不得回显内部原文。
     */
    @ParameterizedTest
    @CsvSource({
        "EXECUTING,SOURCE_CONNECTION_UNAVAILABLE,未发出",
        "EXECUTING,SOURCE_EXECUTION_UNCERTAIN,无法确认",
        "EXECUTING,SOURCE_RESULT_NOT_RECOVERED,未取回",
        "FINALIZING,QUERY_RESULT_EXPIRED,保留期限",
        "RETRIEVING,QUERY_STEP_TIMEOUT,超时",
        "CHECKING,QUERY_STEP_UNCONFIRMED,恢复记录",
        "CHECKING,QUERY_STEP_UNRECOVERABLE,原步骤",
        "GENERATING,QUERY_STEP_INPUT_CHANGED,不一致",
        "RETRIEVING,MODEL_CONFIGURATION_UNAVAILABLE,不可用",
        "GENERATING,QUERY_BINDING_CONFLICT,补充",
        "RETRIEVING,QUERY_PROTOCOL_INVALID,格式核验",
        "CHECKING,QUERY_SEMANTIC_MISMATCH,已停止",
        "CHECKING,MODEL_QUOTA,额度不足",
        "GENERATING,QUERY_PLAN_INVALID,依据之外",
        "FINALIZING,MODEL_RECORD_UNAVAILABLE,记录",
        "FINALIZING,QUERY_LEASE_EXPIRED,执行中断",
        "unknown,private,无法继续"
    })
    void explainsFailureWithoutExposingInternalCode(String phase, String code, String detail) {
        when(row.state()).thenReturn("TECHNICAL_FAILURE");
        when(row.failurePhase()).thenReturn(phase);
        when(row.failureCode()).thenReturn(code);
        assertThat(service.read(id).getFailureDetail()).contains(detail).doesNotContain(code, phase);
    }

    /**
     * 服务端展示 Python 已经确认的缺口，避免让用户重述已明确的要求。
     */
    @ParameterizedTest
    @CsvSource({
        "MISSING_SHARE_EXCLUSION,排除",
        "UNSUPPORTED_TIME_WINDOWS,多个独立时间范围",
        "MISSING_SHARE_UNION,合并",
        "MISSING_SHARE_BASE,总体",
        "MISSING_ROW_GRAIN,明细行",
        "MISSING_WEIGHT_BASIS,权重",
        "MISSING_UNIT_SCALE,单位换算",
        "MISSING_SUM_GRAIN,唯一键",
        "QUERY_DOCUMENT_GAP,发布内容",
        "QUERY_RETRIEVAL_MISS,检索",
        "NO_PUBLISHED_KNOWLEDGE,发布知识"
    })
    void explainsKnownGapsWithoutNewClarification(String code, String detail) {
        when(row.state()).thenReturn("KNOWLEDGE_INSUFFICIENT");
        when(row.failureCode()).thenReturn(code);
        assertThat(service.read(id).getFailureDetail()).contains(detail).doesNotContain(code);
    }

    /**
     * 混合答复回看必须核实原修订，并严格定位原片段；纯知识答复同样不能跳过规则核对。
     */
    @Test
    void readsOnlyTheRecordedDefinition() {
        delivered(row);
        var evidence = new QueryEvidenceVO("运输规则", 1, "4", 1);
        when(row.reasoning())
                .thenReturn(
                        json.write(new Reasoning(evidence, "SELECT route", List.of(label), List.of(), plan, 4L, true)));
        var binding = mock(Binding.class);
        when(binding.documentRevisionId()).thenReturn(4L);
        when(versions.requirePinnedForQuery(SOURCE, BINDING)).thenReturn(binding);
        var wrong = new KnowledgeQueryIndex.Chunk(0, "无关章节", "[]", "x");
        var exact = new KnowledgeQueryIndex.Chunk(1, "运输说明", "[]", "y");
        when(publishedIndex.verifiedChunks(binding)).thenReturn(List.of(wrong, exact));
        assertThat(service.read(id).getKnowledge()).isEqualTo("运输说明");
        when(publishedIndex.verifiedChunks(binding)).thenReturn(List.of(wrong));
        assertThatThrownBy(() -> service.read(id)).isInstanceOf(BizIllegalException.class);
        when(binding.documentRevisionId()).thenReturn(5L);
        assertThatThrownBy(() -> service.read(id)).isInstanceOf(BizIllegalException.class);
        when(row.state()).thenReturn("KNOWLEDGE_DELIVERED");
        when(row.ruleSignature()).thenReturn("old");
        assertThatThrownBy(() -> service.read(id)).isInstanceOf(BizIllegalException.class);
        when(row.bindingId()).thenReturn(null);
        assertThatThrownBy(() -> service.read(id)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 任何父轮或会话归属不匹配，均不能创建新请求或更新会话指针。
     */
    @ParameterizedTest
    @ValueSource(strings = {"unknown", "missing", "parent", "source", "user", "conversation", "owner", "deleted"})
    void refusesForeignConversationBeforeSubmission(String change) {
        var conversation = row.conversationId();
        var parent = "parent".equals(change) ? command : id;
        if ("unknown".equals(change)) {
            when(row.executionState()).thenReturn("UNKNOWN");
        }
        if ("source".equals(change)) {
            when(row.sourceId()).thenReturn(SOURCE + 1);
        }
        if ("owner".equals(change)) {
            when(row.userId()).thenReturn(USER + 1);
        }
        if ("deleted".equals(change)) {
            when(requests.get(id)).thenReturn(null);
        }
        if (Set.of("user", "conversation").contains(change)) {
            when(conversations.lock(conversation))
                    .thenReturn(new QueryConversationPO(
                            conversation,
                            "user".equals(change) ? USER + 1 : USER,
                            "conversation".equals(change) ? SOURCE + 1 : SOURCE,
                            "对话",
                            id,
                            time,
                            time));
        }
        var input = new AskQueryDTO(
                "72",
                "继续",
                parent,
                "missing".equals(change) ? null : "parent".equals(change) ? id : conversation,
                true);
        assertThatThrownBy(() -> service.ask(input, command)).isInstanceOf(BizIllegalException.class);
        verify(requests, never()).insert(any());
        verify(conversations, never()).use(anyString(), anyString());
    }

    /**
     * 单轮轻量刷新依据当前授权和实际快照。缺失或过期结果不可获得数据读取资格。
     */
    @ParameterizedTest
    @ValueSource(strings = {"denied", "old", "missing", "knowledge", "empty", "gone", "pending", "revoked", "failure"})
    void refreshValidatesTheCurrentBinding(String kind) {
        delivered(row);
        grant.setSource(new AccessSourceOptionVO("72", "物流"));
        when(access.current(USER)).thenReturn(List.of(grant));
        when(catalog.source(SOURCE, false)).thenReturn(source);
        when(permissions.has("query.ask")).thenReturn(!"denied".equals(kind));
        when(models.readiness(false)).thenReturn(new QueryModels.Readiness(null, null));
        switch (kind) {
            case "old" -> when(row.ruleSignature()).thenReturn("changed");
            case "missing" -> when(row.bindingId()).thenReturn(null);
            case "knowledge" -> when(row.state()).thenReturn("KNOWLEDGE_DELIVERED");
            case "empty" -> when(row.result()).thenReturn(null);
            case "gone" -> when(row.executedAt()).thenReturn(null);
            case "pending" -> when(row.state()).thenReturn("GENERATING");
            case "revoked" -> when(versions.requirePinnedForQuery(SOURCE, BINDING))
                    .thenThrow(BizIllegalException.denied());
            case "failure" -> when(versions.requirePinnedForQuery(SOURCE, BINDING))
                    .thenThrow(new BizIllegalException(ErrorCode.INTERNAL_ERROR, "内部故障"));
        }
        var head = QueryService.readHead(row, null);
        when(requests.readHeads(USER, SOURCE, null, List.of(id))).thenReturn(List.of(head));
        if ("failure".equals(kind)) {
            assertThatThrownBy(() -> service.refresh(SOURCE, null, List.of(id), null))
                    .isInstanceOf(BizIllegalException.class);
        } else {
            var turns = service.refresh(SOURCE, null, List.of(id), null).getTurns();
            assertThat(turns)
                    .hasSize(Set.of("old", "missing", "revoked", "denied").contains(kind) ? 0 : 1);
        }
    }
}
