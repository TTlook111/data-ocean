package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.PageQuery;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.CredentialProtection.FailureCode;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.entity.vo.AccessSourceOptionVO;
import com.dataocean.module.access.entity.vo.OutputRuleVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.datasource.mapper.CatalogMapper.Observation;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.source.SourceConnectionProperties;
import com.dataocean.module.datasource.source.SourceJdbc.TextPair;
import com.dataocean.module.datasource.source.SourceMetadata.ObjectRef;
import com.dataocean.module.datasource.source.SourceMetadata.Session;
import com.dataocean.module.datasource.source.SourceMetadata.Structure;
import com.dataocean.module.datasource.source.SourceSecretCodec;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.IdentityDirectory;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.iam.service.ServiceActorPermission;
import com.dataocean.module.knowledge.service.KnowledgeQueryIndex;
import com.dataocean.module.knowledge.service.KnowledgeVersionService;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;
import com.dataocean.module.query.entity.dto.AskQueryDTO;
import com.dataocean.module.query.entity.dto.QueryEvidenceSnippetDTO;
import com.dataocean.module.query.entity.po.QueryConversationPO;
import com.dataocean.module.query.entity.vo.QueryColumnVO;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.entity.vo.QueryEvidenceVO;
import com.dataocean.module.query.entity.vo.QueryExplanationVO;
import com.dataocean.module.query.mapper.QueryConversationMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.EquivalentExecution;
import com.dataocean.module.query.mapper.QueryRequestMapper.History;
import com.dataocean.module.query.mapper.QueryRequestMapper.ReadHead;
import com.dataocean.module.query.mapper.QueryRequestMapper.Request;
import com.dataocean.module.query.mapper.QueryRequestMapper.SavedResult;
import com.dataocean.module.query.service.QueryProtocol.Clarification;
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Grouping;
import com.dataocean.module.query.service.QueryProtocol.HistorySummary;
import com.dataocean.module.query.service.QueryProtocol.Hit;
import com.dataocean.module.query.service.QueryProtocol.Index;
import com.dataocean.module.query.service.QueryProtocol.Intent;
import com.dataocean.module.query.service.QueryProtocol.Memory;
import com.dataocean.module.query.service.QueryProtocol.MemoryTurn;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.QueryGoal;
import com.dataocean.module.query.service.QueryProtocol.Ranking;
import com.dataocean.module.query.service.QueryProtocol.Reasoning;
import com.dataocean.module.query.service.QueryProtocol.RequestedTerm;
import com.dataocean.module.query.service.QueryProtocol.RerankDecision;
import com.dataocean.module.query.service.QueryProtocol.RerankOrder;
import com.dataocean.module.query.service.QueryProtocol.RunInput;
import com.dataocean.module.query.service.QueryProtocol.SelectionReview;
import com.dataocean.module.query.service.QueryProtocol.SummaryDecision;
import com.dataocean.module.query.service.QueryProtocol.TimeSelection;
import com.dataocean.module.query.service.QuerySql.Compiled;
import com.dataocean.module.query.service.QueryTableSelection.Scope;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

/**
 * 模拟未必容易从实库复现的失败时序，按真实业务入口核验阶段、权限及请求归属。
 */
class QueryServiceTest {
    /**
     * 固定为业务测试身份，并使测试后续可模拟重试及连接改绑。
     */
    private static final long USER = 7L;

    /**
     * 物流业务源的固定编号，限定会话和知识范围。
     */
    private static final long SOURCE = 72L;

    /**
     * 查询计划所引用的发布绑定编号。
     */
    private static final long BINDING = 6L;

    /**
     * 当前问数轮次的唯一标识。
     */
    private final String id = UUID.randomUUID().toString();

    /**
     * 本次提问的幂等键，供核实原提交。
     */
    private final String command = UUID.randomUUID().toString();

    /**
     * 固定同一用例内问数记录的 UTC 时间。
     */
    private final LocalDateTime time = LocalDateTime.now(ZoneOffset.UTC);

    /**
     * 选择物流线路字段核对计划与返回列。
     */
    private final Field label = new Field("deliveries", "route");

    /**
     * 模拟只读库交付的一行线路明细。
     */
    private final QueryDataVO data = new QueryDataVO(
            List.of(new QueryColumnVO("route", "线路")), List.of(List.of("三号线")), false, "", "", null, null);

    /**
     * 按固定发布绑定读取线路字段的明细计划。
     */
    private final Plan plan = new Plan("READY", null, "6", "VALUES", null, null, List.of(label), List.of());

    /**
     * 用已启用的物流来源模拟连接和快照状态。
     */
    private final Source source = new Source(SOURCE, "物流", "ENABLED", 4L, 3L, 1, false, null, null, null, null);

    /**
     * 保留真实控制逻辑，替换平台数据库及外部系统输入。
     */
    private final QueryRequestMapper requests = mock(QueryRequestMapper.class);

    /**
     * 控制会话归属及历史轮次的查找结果。
     */
    private final QueryConversationMapper conversations = mock(QueryConversationMapper.class);

    /**
     * 隔离追问历史及前文条件的组装。
     */
    private final QueryContext context = mock(QueryContext.class);

    /**
     * 控制已交付结果对应的说明修订。
     */
    private final QueryExplanations explanations = mock(QueryExplanations.class);

    /**
     * 模拟用户当前的数据源授权和输出范围。
     */
    private final AccessScopeService access = mock(AccessScopeService.class);

    /**
     * 模拟后台执行时对原提问人身份的复核。
     */
    private final ServiceActorPermission actors = mock(ServiceActorPermission.class);

    /**
     * 控制当前操作者拥有的问数功能。
     */
    private final PermissionService permissions = mock(PermissionService.class);

    /**
     * 为查询提供当前来源及其元数据版本。
     */
    private final GovernanceCatalog catalog = mock(GovernanceCatalog.class);

    /**
     * 控制问数所依赖的知识版本是否仍然可用。
     */
    private final KnowledgeVersionService versions = mock(KnowledgeVersionService.class);

    /**
     * 提供当前来源可参与问数的知识片段。
     */
    private final QueryCorpus corpus = mock(QueryCorpus.class);

    /**
     * 替代外部模型调用并控制各步骤回执。
     */
    private final QueryModels models = mock(QueryModels.class);

    /**
     * 模拟只读 SQL 的派发、执行和停止情况。
     */
    private final QueryJdbc jdbc = mock(QueryJdbc.class);

    /**
     * 按真实序列化规则构造和读取测试快照。
     */
    private final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 控制原请求和重试内容是否一致。
     */
    private final Fingerprints fingerprints = mock(Fingerprints.class);

    /**
     * 用于无额外输出限制场景的授权范围。
     */
    private final AccessScopeVO grant = new AccessScopeVO(null, List.of(), List.of());
    /**
     * 提问和结果读取使用正式接口服务。
     */
    private QueryService service;

    /**
     * 队列执行和过期处理使用独立工作者。
     */
    private QueryWorker worker;

    /**
     * 问答回看只读取同版知识原文。
     */
    private final KnowledgeQueryIndex publishedIndex = mock(KnowledgeQueryIndex.class);

    /**
     * 各用例按执行阶段设置的请求记录。
     */
    private Request row;

    /**
     * 输入来自 Python 回执，测试不在 Java 中按原话构造任何业务规则。
     */
    private void frameDecision(
            QueryDispatch.Action action,
            String prompt,
            String search,
            boolean restated,
            List<QueryTableSelection.Name> targets) {
        org.mockito.Mockito.doAnswer(call -> {
                    var input = call.<QueryModels.FrameInput>getArgument(1);
                    var memory = input.memory();
                    var prior = memory.recent().isEmpty()
                            ? null
                            : memory.recent().get(memory.recent().size() - 1);
                    var calendar = new QueryCalendar(
                            java.time.Instant.parse(memory.timeAnchor())
                                    .atZone(ZoneId.of("Asia/Shanghai"))
                                    .toLocalDate(),
                            QueryCalendar.Kind.NONE,
                            null,
                            null,
                            false,
                            false,
                            false,
                            restated);
                    return new QueryModels.Frame(
                            calendar,
                            new QueryHistory(
                                    prior == null ? null : prior.requestId(),
                                    QueryHistory.Kind.NEW,
                                    null,
                                    null,
                                    null,
                                    null,
                                    false,
                                    search == null ? input.question() : search),
                            targets,
                            null,
                            memory.earlier().stream().map(MemoryTurn::requestId).toList(),
                            action,
                            prompt);
                })
                .when(models)
                .frame(any(), any());
    }

    /** 目标是 Python 确认的物理表，Java 仍须核对实际目录和编译血缘。 */
    private void targetTable(String schema, String name) {
        frameDecision(
                QueryDispatch.Action.UNDERSTAND,
                null,
                null,
                false,
                List.of(new QueryTableSelection.Name(schema, name)));
    }

    /** 原轮次只读复用，执行许可检查仍基于真实原始血缘。 */
    private void reuse(Plan bound) {
        frameDecision(QueryDispatch.Action.RECALL, null, null, false, List.of());
        decision(
                "route",
                new QueryModels.Resolution(
                        QueryModels.Next.READY, bound, null, "old-with-typed-date", true, bound.filters()));
    }

    /** 提供一次确定阶段回执，不允许伪造 JDBC 的执行结果。 */
    private void decision(String step, QueryModels.Resolution value) {
        org.mockito.Mockito.doReturn(value)
                .when(models)
                .resolve(any(), eq(step), any(), any(), anyList(), anyList(), any(), any());
    }

    /**
     * 测试使用真实服务安全上下文和事务回调。
     */
    @BeforeEach
    void setup() {
        // 已有场景覆盖迁移前的冻结请求，版本三通过独立的调度用例核对。
        when(models.workflowVersion()).thenReturn(2);
        // 默认协议样本不解析任何提问。日期、回指和约束测试提供各自的结构化决定。
        frameDecision(QueryDispatch.Action.UNDERSTAND, null, null, false, List.of());
        when(models.resolve(any(), anyString(), any(), any(), anyList(), anyList(), any(), any()))
                .thenAnswer(call -> {
                    var draft = call.<Plan>getArgument(7);
                    return new QueryModels.Resolution(
                            draft == null ? QueryModels.Next.PLAN : QueryModels.Next.READY,
                            draft,
                            null,
                            null,
                            false,
                            draft == null ? List.of() : draft.filters());
                });
        SecurityContextHolder.getContext()
                .setAuthentication(
                        new UsernamePasswordAuthenticationToken(new IamPrincipal(USER, 1L, "fixture", "物流操作员"), null));
        var transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(actors.asActor(anyLong(), anyLong(), any(), anyString(), anyString()))
                .thenAnswer(call -> call.<Supplier<?>>getArgument(2).get());
        when(access.requireSource(USER, SOURCE)).thenReturn(grant);
        when(catalog.lockConnectionRevisionForRead(SOURCE)).thenReturn(source.configurationId());
        when(corpus.bases(eq(SOURCE), anyList())).thenAnswer(call -> {
            // 按真实顺序将整批片段交给各场景的模拟治理结果。
            return call.<List<Hit>>getArgument(1).stream()
                    .map(hit -> corpus.basis(SOURCE, hit))
                    .toList();
        });
        when(fingerprints.command(anyString(), anyString(), any())).thenReturn(new byte[] {1});
        row = record("RETRIEVING");
        when(requests.get(id)).thenReturn(row);
        when(requests.lock(id)).thenReturn(row);
        var guard = mock(AuthorizationGuard.class);
        var users = mock(IdentityDirectory.class);
        var tx = new TransactionTemplate(transactions);
        var runAccess = new QueryRunAccess(requests, actors, access, catalog, versions);
        service = new QueryService(
                guard,
                requests,
                conversations,
                context,
                users,
                runAccess,
                models,
                explanations,
                access,
                actors,
                permissions,
                catalog,
                versions,
                publishedIndex,
                tx,
                json,
                fingerprints);
        worker = new QueryWorker(
                guard,
                requests,
                users,
                context,
                explanations,
                runAccess,
                corpus,
                models,
                new QueryReviews(Runnable::run),
                jdbc,
                tx,
                json,
                fingerprints,
                new QueryEvidenceRetrieval(runAccess, corpus, context, models, requests, json));
    }

    /**
     * 验收身份不泄漏到同一线程的其他测试。
     */
    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 入队锁定原问，回告只回查归属。原问缺失时两个入口均不给出可用归属。
     */
    @Test
    void feedbackReadsOnlyOriginAndLocksOnlyForIntake() {
        when(requests.lock(id)).thenReturn(row);
        when(requests.get(id)).thenReturn(row);
        when(row.userId()).thenReturn(USER);
        when(row.sourceId()).thenReturn(SOURCE);

        var origin = new QueryProtocol.FeedbackOrigin(USER, SOURCE);
        assertThat(service.lockFeedbackOrigin(id)).isEqualTo(origin);
        assertThat(service.feedbackOrigin(id)).isEqualTo(origin);
        verify(requests).lock(id);

        var missing = UUID.randomUUID().toString();
        assertThat(service.lockFeedbackOrigin(missing)).isNull();
        assertThat(service.feedbackOrigin(missing)).isNull();
    }

    /**
     * 工作台只保留可选来源和同一源本人历史，撤权或跨用户时不返回轮次。
     */
    @Test
    void restoresOnlyAuthorizedHistoryAndConversationTurns() {
        var conversationId = row.conversationId();
        var own = new QueryConversationPO(conversationId, USER, SOURCE, "物流对话", id, time, time);
        var other = new QueryConversationPO(conversationId, USER + 1, SOURCE, "他人对话", id, time, time);
        var history = List.of(new History(id, "物流状态", "RESULT_DELIVERED", time));
        var enabled = new AccessScopeVO(new AccessSourceOptionVO("72", "物流"), List.of(), List.of());
        var inactive = new AccessScopeVO(new AccessSourceOptionVO("73", "归档"), List.of(), List.of());
        when(access.current(USER)).thenReturn(List.of(enabled, inactive));
        when(catalog.source(SOURCE, false)).thenReturn(source);
        when(catalog.source(73L, false))
                .thenReturn(new Source(73L, "归档", "DISABLED", 4L, 3L, 1, false, null, null, null, null));
        when(requests.history(USER, SOURCE)).thenReturn(history);
        when(conversations.history(USER, SOURCE)).thenReturn(List.of(own));
        when(conversations.selectById(conversationId)).thenReturn(own, other, own);
        when(conversations.turns(conversationId)).thenReturn(history);

        assertThat(service.sources()).extracting(item -> item.getId()).containsExactly("72");
        assertThat(service.history(SOURCE)).extracting(item -> item.getId()).containsExactly(id);
        assertThat(service.conversations(SOURCE))
                .extracting(item -> item.getLatestRequestId())
                .containsExactly(id);
        assertThat(service.turns(conversationId))
                .extracting(item -> item.getQuestion())
                .containsExactly("物流状态");

        assertThatThrownBy(() -> service.turns(conversationId)).isInstanceOf(BizIllegalException.class);
        when(access.requireSource(USER, SOURCE)).thenThrow(BizIllegalException.denied());
        assertThatThrownBy(() -> service.history(SOURCE)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.conversations(SOURCE)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.searchConversations(SOURCE, "物流", new PageQuery()))
                .isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.turns(conversationId)).isInstanceOf(BizIllegalException.class);
        verify(conversations).turns(conversationId);
    }

    /**
     * 多个已授权来源直接使用节点配置，功能权限和模型状态仍可限制提交。
     */
    @Test
    void distinguishesHistoryAccessFromPermissionToAsk() {
        var logistics = new AccessScopeVO(new AccessSourceOptionVO("72", "物流"), List.of(), List.of());
        var stock = new AccessScopeVO(new AccessSourceOptionVO("73", "库存"), List.of(), List.of());
        when(access.current(USER)).thenReturn(List.of(logistics, stock));
        when(catalog.source(SOURCE, false)).thenReturn(source);
        when(catalog.source(73L, false))
                .thenReturn(new Source(73L, "库存", "ENABLED", 4L, 3L, 1, false, null, null, null, null));
        when(permissions.has("query.ask")).thenReturn(true);
        when(models.readiness(false))
                .thenReturn(
                        new QueryModels.Readiness(null, null),
                        new QueryModels.Readiness(
                                new QueryModels.SubmissionBlock(ErrorCode.QUERY_INTENT_UNAVAILABLE, "问题理解节点暂无可用模型"),
                                null));

        var sources = service.sources();
        assertThat(sources).extracting(item -> item.getId()).containsExactly("72", "73");
        assertThat(sources).extracting(item -> item.getAskBlockedCode()).containsExactly(0, 0);
        assertThat(service.sources())
                .extracting(item -> item.getAskBlockedCode())
                .containsExactly(
                        ErrorCode.QUERY_INTENT_UNAVAILABLE.getCode(), ErrorCode.QUERY_INTENT_UNAVAILABLE.getCode());

        when(permissions.has("query.ask")).thenReturn(false);
        assertThat(service.sources())
                .extracting(item -> item.getAskBlockedCode())
                .containsOnly(ErrorCode.PERMISSION_DENIED.getCode());
    }

    /**
     * 同一工作台里只有带规则的来源被缺少输出模型阻断。
     */
    @Test
    void reportsOutputMeaningBlockOnlyOnRestrictedSources() {
        var rules = List.of(new OutputRuleVO("1", "采购限制", "不得返回采购成本", 1, null));
        var ordinary = new AccessScopeVO(new AccessSourceOptionVO("72", "物流"), List.of(), List.of());
        var restricted = new AccessScopeVO(new AccessSourceOptionVO("73", "库存"), rules, List.of());
        when(access.current(USER)).thenReturn(List.of(ordinary, restricted));
        when(catalog.source(SOURCE, false)).thenReturn(source);
        when(catalog.source(73L, false))
                .thenReturn(new Source(73L, "库存", "ENABLED", 4L, 3L, 1, false, null, null, null, null));
        when(permissions.has("query.ask")).thenReturn(true);
        var block = new QueryModels.SubmissionBlock(ErrorCode.QUERY_REQUIRED_NODE_UNAVAILABLE, "输出含义识别节点暂无可用模型");
        when(models.readiness(true)).thenReturn(new QueryModels.Readiness(null, block));

        var sources = service.sources();
        assertThat(sources)
                .extracting(item -> item.getAskBlockedCode())
                .containsExactly(0, ErrorCode.QUERY_REQUIRED_NODE_UNAVAILABLE.getCode());
        assertThat(sources.get(1).getAskBlockedReason()).contains("输出含义识别");
        verify(models).readiness(true);

        // 提交入口使用当前授权实际包含的规则，复用与来源列表一致的场景判断。
        when(access.requireSource(USER, SOURCE)).thenReturn(restricted);
        doThrow(new BizIllegalException(block.code(), block.reason()))
                .when(models)
                .requireReady(true);
        assertThatThrownBy(() -> service.ask(new AskQueryDTO("72", "物流状态", null, null, null), command))
                .hasMessageContaining("输出含义识别");
        verify(requests, never()).insert(any());
    }

    /**
     * 源端按参与行返回的单位与用户要求不一致时，禁止把数据写进结果快照。
     */
    @Test
    void rejectsAnIncompatibleMeasuredUnitBeforeCapture() throws SQLException {
        ready();
        when(row.question()).thenReturn("查看线路运费，单位美元");
        // 单位来自 Python 计划，执行端只比较实际返回值。
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(new Plan("READY", null, "6", "VALUES", null, "美元", List.of(label), List.of()));
        data.setUnit("元");
        var compiled = new Compiled(
                "SELECT fee",
                List.of(),
                data.getColumns(),
                List.of(label),
                "",
                "",
                true,
                null,
                new QueryUsage(1, List.of(), List.of(), List.of(), List.of()),
                Set.of());
        when(jdbc.compile(any(), any())).thenReturn(compiled);
        doAnswer(call -> {
                    // 模拟 JDBC 已完成单位列一致性核验，进入工作者的交付检查。
                    when(row.executionId()).thenReturn(call.getArgument(1, String.class));
                    call.<Predicate<QueryDataVO>>getArgument(4).test(data);
                    return null;
                })
                .when(jdbc)
                .execute(eq(source), anyString(), eq(compiled), any(), any());

        worker.work();

        verify(jdbc).execute(eq(source), anyString(), eq(compiled), any(), any());
        verify(requests)
                .stop(eq(id), eq(2), eq("KNOWLEDGE_INSUFFICIENT"), eq("SUCCEEDED"), anyString(), anyString(), any());
        verify(requests, never()).capture(anyString(), anyString(), anyString());
    }

    /**
     * 问数详情显示有效失败类别，旧的通用失败码仍可回看。
     */
    @Test
    void displaysSafeModelFailureDetails() {
        when(row.state()).thenReturn("TECHNICAL_FAILURE");
        when(row.failurePhase()).thenReturn("GENERATING");
        when(row.failureCode())
                .thenReturn(
                        "MODEL_RATE_LIMIT", "MODEL_AUTH", "MODEL_FORMAT", "QUERY_STEP_FAILED", "MODEL_RESULT_UNKNOWN");

        assertThat(service.read(id).getFailureDetail()).contains("确定查询条件", "调用限额");
        assertThat(service.read(id).getFailureDetail()).contains("检查模型配置");
        assertThat(service.read(id).getFailureDetail()).contains("格式不符合要求");
        assertThat(service.read(id).getFailureDetail()).contains("未返回可用结果");
        assertThat(service.read(id).getFailureDetail()).contains("确定查询条件", "核对模型连接和调用记录");
    }

    /**
     * 有效回答使用当前授权和实际执行身份进行评价，过期或未知修订不能回用。
     */
    @Test
    void bindsRatingsToTheReadableAnswerAndCurrentAuthorization() {
        delivered(row);
        when(row.executionId()).thenReturn("source-execution");
        when(requests.lockOwned(id, USER)).thenReturn(row);

        var answer = service.ratingAnswer(id, 1, true);
        assertThat(answer.executionId()).isEqualTo("source-execution");
        assertThat(answer.bindingId()).isEqualTo(BINDING);
        assertThat(answer.evidence().getTitle()).isEqualTo("物流口径");
        assertThatThrownBy(() -> service.ratingAnswer(id, 2, false)).isInstanceOf(BizIllegalException.class);

        when(row.executedAt()).thenReturn(time.minusDays(2));
        assertThatThrownBy(() -> service.ratingAnswer(id, 1, false))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("超过保留期");
    }

    /**
     * 反馈只回看当前允许披露的原问、依据和口径，发布失效时仍保留原问。
     */
    @Test
    void restrictsFeedbackEvidenceToTheCurrentSourceAndRules() {
        delivered(row);
        grant.setSource(new AccessSourceOptionVO("72", "物流"));
        when(row.supplement()).thenReturn("查三号线");
        data.setScope("妥投口径");
        when(row.result()).thenReturn(json.write(data));
        when(permissions.has("query.sql")).thenReturn(true);

        var visible = service.feedbackQuestion(id, grant);
        assertThat(visible.getQuestion()).isEqualTo("物流状态");
        assertThat(visible.getScope()).isEqualTo("妥投口径");
        assertThat(visible.getSql()).isEqualTo("SELECT route");
        assertThat(service.canOpenFeedbackAnswer(id, USER, grant)).isTrue();
        assertThat(service.canOpenFeedbackAnswer(id, USER + 1, grant)).isFalse();
        assertThat(service.canReplayFeedback(id, grant)).isTrue();

        when(row.previousId()).thenReturn(UUID.randomUUID().toString());
        when(row.inheritContext()).thenReturn(true);
        assertThat(service.canReplayFeedback(id, grant)).isFalse();
        assertThatThrownBy(() -> service.replayFeedback(id, grant, command, null))
                .isInstanceOf(BizIllegalException.class);

        when(versions.requirePinnedForQuery(SOURCE, BINDING)).thenThrow(BizIllegalException.denied());
        var unavailable = service.feedbackQuestion(id, grant);
        assertThat(unavailable.getQuestion()).isEqualTo("物流状态");
        assertThat(unavailable.getSql()).isNull();

        var changed = List.of(new OutputRuleVO("1", "采购限制", "不得返回商品采购成本或采购单价", 1, null));
        grant.setRules(changed);
        assertThat(service.feedbackQuestion(id, grant)).isNull();
        assertThat(service.feedbackText(grant, "商品采购单价")).isNull();
        assertThat(service.feedbackText(grant, "妥投口径")).isEqualTo("妥投口径");
    }

    /**
     * 文字答复固定到点踩发生时，结果预览继承留存和当期授权校验。
     */
    @Test
    void feedbackAnswerUsesReportedTimeAndLimitsResultPreview() {
        delivered(row);
        grant.setSource(new AccessSourceOptionVO("72", "物流"));
        data.setRows(List.of(List.of("一线"), List.of("二线"), List.of("三线"), List.of("四线"), List.of("五线"), List.of("六线")));
        when(row.result()).thenReturn(json.write(data));
        var reported = time.plusSeconds(1);
        when(explanations.completedTextAt(id, reported)).thenReturn("当时汇总了六条线路。");

        var visible = service.feedbackQuestion(id, grant, reported);
        assertThat(visible.getAnswerText()).isEqualTo("当时汇总了六条线路。");
        assertThat(visible.getAnswerData().getRows()).hasSize(5);
        assertThat(visible.getAnswerData().isTruncated()).isTrue();

        when(versions.requirePinnedForQuery(SOURCE, BINDING)).thenThrow(BizIllegalException.denied());
        var restricted = service.feedbackQuestion(id, grant, reported);
        assertThat(restricted.getAnswerText()).isNull();
        assertThat(restricted.getAnswerData()).isNull();
    }

    /**
     * 外部召回即使返回有效格式，也不得引用本轮未冻结的发布。
     */
    @Test
    void stopsBeforeReadingAHitsUnfrozenBinding() throws SQLException {
        ready();
        var unrelated = new Hit("7", 0, "another-release");
        when(models.retrieve(any(), anyString(), anyList(), anyInt())).thenReturn(List.of(unrelated));

        worker.work();

        verify(corpus, never()).basis(SOURCE, unrelated);
        verify(requests, never()).permit(any());
    }

    /**
     * 业务查询在途撤权时尝试取消源端语句，租约仍由当前代次维护。
     */
    @Test
    void cancelsTheInFlightStatementWhenTheSourceGrantChanges() throws SQLException {
        ready();
        when(requests.permit(any())).thenReturn(1);
        doAnswer(call -> {
                    // 许可后先核对仍有效的运行，再模拟查询返回之前撤权。
                    call.<Consumer<Session>>getArgument(3).accept(new Session("fixture", 9, null, "do-query-fixture"));
                    worker.observe();
                    verify(jdbc, never()).cancel(call.getArgument(1));
                    when(access.requireSource(USER, SOURCE)).thenThrow(BizIllegalException.denied());
                    worker.observe();
                    throw new SQLException("source cancelled");
                })
                .when(jdbc)
                .execute(eq(source), anyString(), any(), any(), any());

        worker.work();

        verify(jdbc).cancel(anyString());
        verify(requests, never()).capture(eq(id), anyString(), anyString());
        worker.observe();
        verify(jdbc).cancel(anyString());
    }

    /**
     * 数据同步修正可沿用原发布，但复验必须是本次修正后、同一授权下真正交付的轮次。
     */
    @Test
    void sourceReplayAcceptsActualDeliveryOnTheOriginalBinding() {
        delivered(row);
        var originId = UUID.randomUUID().toString();
        var original = record("RESULT_DELIVERED");
        when(original.bindingId()).thenReturn(BINDING);
        when(row.recheckOriginId()).thenReturn(originId);
        when(requests.get(originId)).thenReturn(original);
        String rules = row.ruleSignature();

        assertThat(service.sourceFeedbackReplayMatches(id, originId, USER, SOURCE, time.minusSeconds(1), rules, true))
                .isTrue();
        verify(versions).requireForFeedbackReplay(USER, SOURCE, BINDING);
        assertThat(service.sourceFeedbackReplayMatches(id, originId, USER, SOURCE, time.plusSeconds(1), rules, true))
                .isFalse();
        assertThat(service.sourceFeedbackReplayMatches(id, originId, USER + 1, SOURCE, time, rules, true))
                .isFalse();
        assertThat(service.sourceFeedbackReplayMatches(id, originId, USER, SOURCE, time, "不同输出规则", true))
                .isFalse();
        assertThat(service.feedbackReplayMatches(id, originId, USER, SOURCE, BINDING, time, rules, true))
                .isFalse();
    }

    /**
     * 已进入澄清的复验可据实登记未通过，须核对运行范围、归属和处理起点。
     */
    @ParameterizedTest
    @ValueSource(strings = {"WAITING", "WAIT_EXPIRED"})
    void clarificationOnlyQualifiesAsFailedFeedbackReplay(String state) {
        var originId = UUID.randomUUID().toString();
        String rules = new QueryOutput().signature(List.of());
        when(row.recheckOriginId()).thenReturn(originId);
        when(row.state()).thenReturn(state);
        when(row.runInput())
                .thenReturn(json.write(new RunInput(
                        rules, null, List.of(BINDING), 30L, 31L, null, null, 32L, null, null, null, null, null)));

        assertThat(service.feedbackReplayMatches(id, originId, USER, SOURCE, BINDING, time, rules, false))
                .isTrue();
        assertThat(service.sourceFeedbackReplayMatches(id, originId, USER, SOURCE, time, rules, false))
                .isTrue();
        assertThat(service.feedbackReplayMatches(id, originId, USER, SOURCE, BINDING, time, rules, true))
                .isFalse();
        assertThat(service.sourceFeedbackReplayMatches(id, originId, USER, SOURCE, time, rules, true))
                .isFalse();
        assertThat(service.feedbackReplayMatches(id, originId, USER, SOURCE, BINDING, time, "旧规则", false))
                .isFalse();
        assertThat(service.feedbackReplayMatches(id, originId, USER + 1, SOURCE, BINDING, time, rules, false))
                .isFalse();
        assertThat(service.feedbackReplayMatches(
                        id, originId, USER, SOURCE, BINDING, time.plusSeconds(1), rules, false))
                .isFalse();

        // 没有固化输出规则的旧请求不能借澄清状态登记复验。
        when(row.runInput()).thenReturn(null);
        assertThat(service.feedbackReplayMatches(id, originId, USER, SOURCE, BINDING, time, rules, false))
                .isFalse();
    }

    /**
     * 在途和结束的原问只返回收据。串源、串会话、串账号或撤权不能借核实读取请求。
     */
    @Test
    void checksOriginalSubmissionWithoutStartingAnotherRun() {
        assertThat(service.receipt(SOURCE, null, command)).isNull();
        when(requests.byCommand(USER, command)).thenReturn(row);
        String conversation = row.conversationId();
        assertThat(service.receipt(SOURCE, conversation, command).getId()).isEqualTo(id);
        assertThatThrownBy(() -> service.receipt(SOURCE, null, command)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.receipt(SOURCE + 1, conversation, command))
                .isInstanceOf(BizIllegalException.class);
        when(row.state()).thenReturn("RESULT_DELIVERED");
        when(row.conversationId()).thenReturn(id);
        assertThat(service.receipt(SOURCE, null, command).getId()).isEqualTo(id);
        when(row.userId()).thenReturn(USER + 1);
        assertThatThrownBy(() -> service.receipt(SOURCE, null, command)).isInstanceOf(BizIllegalException.class);
        when(row.userId()).thenReturn(USER);
        when(access.requireSource(USER, SOURCE)).thenThrow(BizIllegalException.denied());
        assertThatThrownBy(() -> service.receipt(SOURCE, null, command)).isInstanceOf(BizIllegalException.class);
        verify(requests, never()).insert(any());
    }

    /**
     * 新命令开启会话，重放只返回原回执，未知执行不能再派发。
     */
    @Test
    void commandsHonorRequestIdentityAndSource() {
        var first = service.ask(new AskQueryDTO("72", "  物流状态  ", null, null, null), command);
        verify(conversations).create(first.getId(), USER, SOURCE, "物流状态", first.getId());
        when(requests.byCommand(USER, command)).thenReturn(row);
        when(row.commandFingerprint()).thenReturn(new byte[] {1});
        assertThat(service.ask(new AskQueryDTO("72", "物流状态", null, null, null), command)
                        .getId())
                .isEqualTo(id);
        when(row.commandFingerprint()).thenReturn(new byte[] {2});
        assertThatThrownBy(() -> service.ask(new AskQueryDTO("72", "新问题", null, null, null), command))
                .isInstanceOf(BizIllegalException.class);
        when(requests.hasUnresolved(USER, SOURCE, "物流状态")).thenReturn(true);
        assertThatThrownBy(() -> service.ask(
                        new AskQueryDTO("72", "物流状态", null, null, null),
                        UUID.randomUUID().toString()))
                .isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.read("xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx"))
                .isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.ask(new AskQueryDTO("72", "  ", null, null, null), command))
                .isInstanceOf(BizIllegalException.class);
    }

    /**
     * 必备模型不可用时拒绝入队，原命令的回执仍可以读取。
     */
    @Test
    void checksRequiredModelsOnlyForNewCommands() {
        var input = new AskQueryDTO("72", "物流状态", null, null, null);
        doThrow(new BizIllegalException(ErrorCode.QUERY_REQUIRED_NODE_UNAVAILABLE, "SQL 生成节点暂无可用模型"))
                .when(models)
                .requireReady(false);

        assertThatThrownBy(() -> service.ask(input, command))
                .isInstanceOfSatisfying(BizIllegalException.class, error -> {
                    // 原命令未接收时返回具体配置原因。
                    assertThat(error.getCode()).isEqualTo(ErrorCode.QUERY_REQUIRED_NODE_UNAVAILABLE.getCode());
                    assertThat(error.getMessage()).contains("SQL 生成");
                });
        verify(requests, never()).insert(any());
        verify(conversations, never()).create(anyString(), anyLong(), anyLong(), anyString(), anyString());

        when(requests.byCommand(USER, command)).thenReturn(row);
        when(row.commandFingerprint()).thenReturn(new byte[] {1});
        assertThat(service.ask(input, command).getId()).isEqualTo(id);
    }

    /**
     * 追问复验必须绑定本人的实际前轮和原反馈，撤权、错配前文都不能开新轮次。
     */
    @Test
    void replaysFollowupOnlyInVerifiersOwnCheckedConversation() {
        grant.setSource(new AccessSourceOptionVO("72", "物流"));
        String signature = service.feedbackRuleSignature(grant);
        String previous = UUID.randomUUID().toString();
        String originalParent = UUID.randomUUID().toString();
        var parent = record("RESULT_DELIVERED");
        when(parent.id()).thenReturn(previous);
        delivered(parent);
        when(requests.get(previous)).thenReturn(parent);
        var memory = new Memory(
                "2026-11-01T00:00:00Z", List.of(new MemoryTurn(originalParent, "原问前文", null, plan)), List.of());
        when(row.runInput())
                .thenReturn(json.write(new RunInput(
                        signature,
                        memory,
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
                        null)));
        when(row.userId()).thenReturn(USER + 1);
        when(row.ruleSignature()).thenReturn(signature);
        when(row.previousId()).thenReturn(originalParent);
        when(row.inheritContext()).thenReturn(true);
        when(row.supplement()).thenReturn("只看签收");
        assertThat(service.canRebuildFeedback(id, grant)).isFalse();
        when(access.findSource(USER + 1, SOURCE)).thenReturn(Optional.of(grant));
        assertThat(service.canRebuildFeedback(id, grant)).isTrue();
        assertThat(service.canReplayFeedback(id, grant)).isFalse();
        assertThatThrownBy(() -> service.replayFeedback(id, grant, command, null))
                .isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.replayFeedback(id, grant, command, id))
                .isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.replayFeedback(id, grant, command, previous))
                .isInstanceOf(BizIllegalException.class);
        verify(requests, never()).insert(any());
        // 只有同一会话且已核验范围一致的输入能实际入队。
        String conversation = parent.conversationId();
        when(context.rebuild(row, parent, signature)).thenReturn(memory);
        when(conversations.lock(conversation))
                .thenReturn(new QueryConversationPO(conversation, USER, SOURCE, "重建", previous, time, time));
        var accepted = service.replayFeedback(id, grant, command, previous);
        verify(conversations).use(conversation, accepted.getId());
        verify(requests)
                .insert(argThat(input -> previous.equals(input.previous())
                        && conversation.equals(input.conversation())
                        && input.user() == USER
                        && id.equals(input.recheckOriginId())
                        && input.inherit()
                        && "只看签收".equals(input.supplement())));
    }

    /**
     * 请求带前轮编号但未实际使用历史时，只允许按完整的原问及原补充重新核验。
     */
    @Test
    void replaysClarifiedMonthWithVerifiedEmptyMemory() {
        grant.setSource(new AccessSourceOptionVO("72", "物流"));
        String signature = service.feedbackRuleSignature(grant);
        when(row.failureRuleSignature()).thenReturn(signature);
        when(row.state()).thenReturn("KNOWLEDGE_INSUFFICIENT");
        when(row.previousId()).thenReturn(UUID.randomUUID().toString());
        when(row.inheritContext()).thenReturn(true);
        when(row.question()).thenReturn("那 10 月呢？");
        when(row.supplement()).thenReturn("2026 年 10 月的全部线路运费合计");
        when(access.findSource(USER, SOURCE)).thenReturn(Optional.of(grant));
        assertThat(service.canReplayFeedback(id, grant)).isFalse();
        var empty = new Memory("2026-11-01T00:00:00Z", List.of(), List.of());
        // 不能把历史缺失、缺少锚点、签名变化或仍含任何一轮历史的快照当作空上下文。
        var turn = new MemoryTurn(UUID.randomUUID().toString(), "前文", null, plan);
        for (var memory : new Memory[] {
            null,
            new Memory(null, List.of(), List.of()),
            new Memory(empty.timeAnchor(), List.of(turn), List.of()),
            new Memory(empty.timeAnchor(), List.of(), List.of(turn)),
            empty
        }) {
            // 最后一项只改变冻结时的规则版本。
            when(row.runInput())
                    .thenReturn(json.write(new RunInput(
                            memory == empty ? "other" : signature,
                            memory,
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
                            null)));
            assertThat(service.canReplayFeedback(id, grant)).isFalse();
        }
        when(row.runInput())
                .thenReturn(json.write(new RunInput(
                        signature,
                        empty,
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
                        3)));
        assertThat(service.canReplayFeedback(id, grant)).isTrue();
        assertThat(service.canRebuildFeedback(id, grant)).isFalse();
        var accepted = service.replayFeedback(id, grant, command, null);
        verify(requests)
                .insert(argThat(input -> !input.inherit()
                        && input.previous() == null
                        && accepted.getId().equals(input.conversation())
                        && id.equals(input.recheckOriginId())
                        && "2026 年 10 月的全部线路运费合计".equals(input.supplement())));
        // 原账号失去授权后，即使历史为空也不能再复验。
        when(access.findSource(USER, SOURCE)).thenReturn(Optional.empty());
        assertThat(service.canReplayFeedback(id, grant)).isFalse();
    }

    /**
     * 单轮复验不允许借重建入口注入额外的会话，且须保留原问的补充和关联编号。
     */
    @Test
    void standaloneFeedbackReplayRejectsInjectedHistoryAndKeepsEvidence() {
        delivered(row);
        grant.setSource(new AccessSourceOptionVO("72", "物流"));
        when(row.supplement()).thenReturn("只看签收");
        assertThatThrownBy(() -> service.replayFeedback(
                        id, grant, command, UUID.randomUUID().toString()))
                .isInstanceOf(BizIllegalException.class);
        verify(requests, never()).insert(any());

        // 正常提交仍在新的独立会话中生成可追溯的复验请求。
        var accepted = service.replayFeedback(id, grant, command, null);
        verify(requests)
                .insert(argThat(input -> input.previous() == null
                        && accepted.getId().equals(input.conversation())
                        && !input.inherit()
                        && id.equals(input.recheckOriginId())
                        && "只看签收".equals(input.supplement())));
    }

    /**
     * 复验从受理到工作者派发之间再次核对历史和权限。失效时禁止退化为独立问题。
     */
    @ParameterizedTest
    @ValueSource(strings = {"rebuilt", "standalone", "revoked", "unavailable", "different-conversation", "expired"})
    void validatesRebuiltHistoryAtDispatch(String scenario) throws SQLException {
        ready();
        grant.setSource(new AccessSourceOptionVO("72", "物流"));
        String signature = service.feedbackRuleSignature(grant);
        String originId = UUID.randomUUID().toString();
        String previousId = UUID.randomUUID().toString();
        var original = record("KNOWLEDGE_INSUFFICIENT");
        var previous = record("RESULT_DELIVERED");
        var anchor = time.minusDays(3);
        when(original.id()).thenReturn(originId);
        when(original.userId()).thenReturn(USER + 1);
        when(original.createdAt()).thenReturn(anchor);
        when(original.failureRuleSignature()).thenReturn(signature);
        when(requests.get(originId)).thenReturn(original);
        when(row.recheckOriginId()).thenReturn(originId);
        when(previous.id()).thenReturn(previousId);
        when(requests.get(previousId)).thenReturn(previous);

        // 单轮原问只冻结原日期，追问则必须带复验人自己的有效前轮。
        boolean standalone = "standalone".equals(scenario);
        var memory = new Memory(
                anchor.toInstant(ZoneOffset.UTC).toString(),
                standalone ? List.of() : List.of(new MemoryTurn(previousId, "本人重建的前轮", null, plan)),
                List.of());
        if (!standalone) {
            // 在工作者侧模拟实际重新取得的当前授权和同一会话的历史。
            when(row.previousId()).thenReturn(previousId);
            when(row.inheritContext()).thenReturn(true);
            String conversation = row.conversationId();
            if (!"different-conversation".equals(scenario)) {
                // 错配场景保留夹具默认的其他会话。
                when(previous.conversationId()).thenReturn(conversation);
            }
            when(access.findSource(USER + 1, SOURCE)).thenReturn(Optional.of(grant));
            if ("revoked".equals(scenario)) {
                // 原账号在队列等待期间失权。
                when(actors.require(USER + 1, 1L, "query.view")).thenThrow(BizIllegalException.denied());
            } else if ("unavailable".equals(scenario)) {
                // 已删除的原请求不能提供复验依据。
                when(requests.get(originId)).thenReturn(null);
            } else if (!"expired".equals(scenario)) {
                // 过期前轮不能给出可用的复验记忆。
                when(context.rebuild(original, previous, signature)).thenReturn(memory);
            }
        }
        worker.work();
        if (standalone || "rebuilt".equals(scenario)) {
            // 问题理解只能收到原日期锚点和已按当前权限验证的本人前文。
            verify(models).understand(any(), eq(31L), anyInt(), anyString(), eq(memory));
        } else {
            // 失权或历史不完整时模型和业务 SQL 都不能外发。
            verify(models, never()).understand(any(), anyLong(), anyInt(), anyString(), any());
            verify(requests, never()).permit(any());
            verify(requests)
                    .stop(
                            eq(id),
                            eq(2),
                            eq("expired".equals(scenario) ? "KNOWLEDGE_INSUFFICIENT" : "PERMISSION_DENIED"),
                            eq("NOT_SUBMITTED"),
                            any(),
                            any(),
                            any());
        }
    }

    /**
     * 后一轮可沿用当前会话或明确父轮次，错配来源即使同一用户也拒绝。
     */
    @Test
    void continuationRejectsWrongSourceAndKeepsOwnParent() {
        String conversation = row.conversationId();
        var entry = new QueryConversationPO(conversation, USER, SOURCE, "原对话", id, time, time);
        when(conversations.lock(conversation)).thenReturn(entry);
        var accepted = service.ask(new AskQueryDTO("72", "改看妥投状态", null, conversation, true), command);
        verify(conversations).use(conversation, accepted.getId());
        verify(requests)
                .insert(argThat(input -> id.equals(input.previous()) && conversation.equals(input.conversation())));
        assertThatThrownBy(() -> service.ask(new AskQueryDTO("73", "改看妥投状态", id, conversation, true), command))
                .isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.turns(conversation)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 每条答复单独防重，合并文本仅用于核对原文与现有历史展示。
     */
    @Test
    void remembersEachClarificationEvenAfterAnotherAnswer() {
        var next = UUID.randomUUID().toString();
        var history = List.of(new Clarification(command, "哪些线路？", "甲、乙", null, null));
        var base = new RunInput(
                "rules",
                null,
                List.of(BINDING),
                1L,
                2L,
                null,
                null,
                31L,
                null,
                null,
                null,
                null,
                null,
                null,
                history,
                null);
        when(row.runInput()).thenReturn(json.write(base));
        when(row.supplement()).thenReturn("甲、乙");
        when(row.clarification()).thenReturn("还差一个");
        when(requests.answer(eq(id), eq(next), eq("甲、乙；丙"), anyString())).thenReturn(1);
        assertThat(service.answer(id, next, "丙").getId()).isEqualTo(id);
        verify(requests)
                .answer(
                        eq(id),
                        eq(next),
                        eq("甲、乙；丙"),
                        eq(json.write(List.of(history.get(0), new Clarification(next, "还差一个", "丙", null, null)))));
        // 回到第一次命令时不得错误对比累计文本，也不能重复入队。
        assertThat(service.answer(id, command, "甲、乙").getId()).isEqualTo(id);
        assertThatThrownBy(() -> service.answer(id, command, "丁")).isInstanceOf(BizIllegalException.class);
        verify(requests, never()).answer(eq(id), eq(command), anyString(), anyString());
        assertThatThrownBy(() -> service.answer(id, next, "丙".repeat(600))).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 初次补充、重放及取消都保持原请求编号，交付后停止动作只影响解释。
     */
    @Test
    void clarificationAndCancellationStayOnOriginalRequest() {
        when(requests.answer(eq(id), eq(command), eq("三号线"), anyString())).thenReturn(1, 0);
        assertThat(service.answer(id, command, "三号线").getId()).isEqualTo(id);
        assertThatThrownBy(() -> service.answer(id, command, "三号线")).isInstanceOf(BizIllegalException.class);
        when(row.clarificationCommand()).thenReturn(command);
        when(row.supplement()).thenReturn("三号线");
        assertThat(service.answer(id, command, "三号线").getId()).isEqualTo(id);
        assertThatThrownBy(() -> service.answer(id, command, "四号线")).isInstanceOf(BizIllegalException.class);
        service.cancel(id);
        verify(requests).cancel(id);
        when(row.state()).thenReturn("RESULT_DELIVERED");
        service.cancel(id);
        verify(explanations).stop(id);
    }

    /**
     * 回读始终核对新授权和结果龄期，SQL 查看权独立于业务数据。
     */
    @Test
    void readsOnlyStillAuthorizedSnapshot() {
        delivered(row);
        stubStreamHead();
        when(permissions.effective(USER)).thenReturn(Set.of("query.view"), Set.of("query.view", "query.sql"));
        when(explanations.view(any(ReadHead.class))).thenReturn(new QueryExplanationVO(1, "QUEUED", null, null));
        assertThat(service.read(id).getSql()).isNull();
        assertThat(service.read(id).getSql()).isEqualTo("SELECT route");
        assertThat(service.progress(id, USER).terminal()).isFalse();
        assertThat(service.progress(id, USER).explanationText()).isNull();
        assertThatThrownBy(() -> service.progress(id, USER + 1)).isInstanceOf(BizIllegalException.class);
        when(explanations.view(any(ReadHead.class)))
                .thenReturn(new QueryExplanationVO(1, "COMPLETED", "妥投线路为三号线。", null));
        assertThat(service.progress(id, USER).explanationText()).isEqualTo("妥投线路为三号线。");
        when(row.ruleSignature()).thenReturn("revoked");
        assertThatThrownBy(() -> service.read(id)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.progress(id, USER)).isInstanceOf(BizIllegalException.class);
        when(row.executedAt()).thenReturn(time.minusDays(2));
        assertThat(service.read(id).getResult()).isNull();
        assertThat(service.progress(id, USER).explanationText()).isNull();
    }

    /**
     * 历史快照含受限信息时，详情与已生成说明的订阅都不能再交付正文。
     */
    @Test
    void refusesRestrictedLegacyResultsOnReadAndStream() {
        String signature = restrictedResult("{\"采购单价\":12.00,\"币种\":\"CNY\"}");
        delivered(row);
        stubStreamHead();
        when(row.ruleSignature()).thenReturn(signature);
        when(explanations.view(any(ReadHead.class))).thenReturn(new QueryExplanationVO(1, "COMPLETED", "已结束", null));

        assertThatThrownBy(() -> service.read(id)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.progress(id, USER)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 已核验的不可变快照免读正文，相邻轮次的版本不能让受限历史通过；撤权仍须立即生效。
     */
    @Test
    void validatesUnseenContentsBeforeIssuingAReadVersion() {
        String signature = restrictedResult("普通货物");
        delivered(row);
        when(row.ruleSignature()).thenReturn(signature);
        grant.setSource(new AccessSourceOptionVO(Long.toString(SOURCE), "物流"));
        when(access.current(USER)).thenReturn(List.of(grant));
        when(catalog.source(SOURCE, false)).thenReturn(source);
        when(permissions.has("query.ask")).thenReturn(true);
        when(models.readiness(true)).thenReturn(new QueryModels.Readiness(null, null));
        when(fingerprints.command(eq("query.read-version"), anyString(), any()))
                .thenAnswer(call -> call.<String>getArgument(1).getBytes(StandardCharsets.UTF_8));
        var allowed = QueryService.readHead(row, null);
        var safeContents = new SavedResult(id, row.result());
        var known = List.of(service.read(id).getReadVersion());
        var other = UUID.randomUUID().toString();
        when(row.id()).thenReturn(other);
        var restricted = QueryService.readHead(row, null);
        data.setRows(List.of(List.of("商品采购单价为 12.00 元")));
        var restrictedContents = new SavedResult(other, json.write(data));
        var selected = List.of(id, other);
        when(requests.readHeads(USER, SOURCE, id, selected)).thenReturn(List.of(allowed, restricted));
        when(requests.readResultContents(USER, SOURCE, signature, selected))
                .thenReturn(List.of(safeContents, restrictedContents));
        when(requests.readResultContents(USER, SOURCE, signature, List.of(other)))
                .thenReturn(List.of(restrictedContents));
        assertThat(service.refresh(SOURCE, id, selected, null).getTurns())
                .extracting(turn -> turn.getId())
                .containsExactly(id);
        assertThat(service.refresh(SOURCE, id, selected, known).getTurns())
                .extracting(turn -> turn.getId())
                .containsExactly(id);
        verify(requests).readResultContents(USER, SOURCE, signature, List.of(other));
        when(versions.requirePinnedForQuery(SOURCE, BINDING)).thenThrow(BizIllegalException.denied());
        assertThat(service.refresh(SOURCE, id, selected, known).getTurns()).isEmpty();
    }

    /**
     * 进度投影与用于生成快照的模拟请求共享状态，其他账号的读数始终为空。
     */
    private void stubStreamHead() {
        when(requests.readHeads(USER, null, null, List.of(id)))
                .thenAnswer(call -> List.of(new ReadHead(
                        id,
                        SOURCE,
                        row.state(),
                        row.executionState(),
                        row.cancelRequested(),
                        row.runVersion(),
                        row.updatedAt(),
                        row.executedAt(),
                        row.executionId(),
                        row.result() != null,
                        row.bindingId(),
                        row.ruleSignature(),
                        row.remainingMillis(),
                        1,
                        "QUEUED",
                        time,
                        null,
                        null,
                        null)));
    }

    /**
     * 详情与批量响应版本相同。共享绑定每次只核实一次，下一次必须能看到暂停和规则变化。
     */
    @Test
    void rechecksOnlyAuthorizedVisibleVersionsWithinOnePass() {
        delivered(row);
        var scope = new AccessScopeVO(new AccessSourceOptionVO(Long.toString(SOURCE), "物流"), List.of(), List.of());
        when(permissions.has("query.ask")).thenReturn(true);
        when(models.readiness(false)).thenReturn(new QueryModels.Readiness(null, null));
        when(access.current(USER)).thenReturn(List.of(scope));
        when(catalog.source(SOURCE, false)).thenReturn(source);
        when(permissions.effective(USER)).thenReturn(Set.of("query.view", "query.ask", "query.sql"));
        var detail = service.read(id);
        var second = UUID.randomUUID().toString();
        var foreign = UUID.randomUUID().toString();
        var selected = List.of(id, second, foreign);
        var first = new ReadHead(
                id,
                SOURCE,
                row.state(),
                row.executionState(),
                row.cancelRequested(),
                row.runVersion(),
                row.updatedAt(),
                row.executedAt(),
                row.executionId(),
                true,
                BINDING,
                row.ruleSignature(),
                row.remainingMillis(),
                null,
                null,
                null,
                null,
                null,
                null);
        var sibling = new ReadHead(
                second,
                SOURCE,
                row.state(),
                row.executionState(),
                false,
                1,
                time,
                time,
                null,
                true,
                BINDING,
                row.ruleSignature(),
                row.remainingMillis(),
                null,
                null,
                null,
                null,
                null,
                null);
        when(requests.readHeads(USER, SOURCE, id, selected)).thenReturn(List.of(first, sibling));
        var check = service.refresh(SOURCE, id, selected, null);
        assertThat(check.getTurns()).extracting(turn -> turn.getId()).containsExactly(id, second);
        assertThat(check.getTurns().get(0).getReadVersion()).isEqualTo(detail.getReadVersion());
        assertThat(check.getTurns().get(0).isSqlVisible()).isTrue();
        verify(versions, times(2)).requirePinnedForQuery(SOURCE, BINDING);
        when(versions.requirePinnedForQuery(SOURCE, BINDING)).thenThrow(BizIllegalException.denied());
        assertThat(service.refresh(SOURCE, id, selected, List.of(detail.getReadVersion()))
                        .getTurns())
                .isEmpty();
        verify(versions, times(3)).requirePinnedForQuery(SOURCE, BINDING);
        when(access.current(USER)).thenReturn(List.of());
        assertThat(service.refresh(SOURCE, id, selected, null).getTurns()).isEmpty();
        verify(requests, times(2)).readHeads(USER, SOURCE, id, selected);
    }

    /**
     * 新结果在入库前拦截，旧队列捕获的结果也不能从恢复分支交付。
     */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "false|商品采购单价为 12.00 元", "true|商品采购单价为 12.00 元",
                "false|{\"采购单价\":12.00,\"币种\":\"CNY\"}", "true|{\"采购单价\":12.00,\"币种\":\"CNY\"}"
            })
    void rejectsRestrictedResultsBeforeCaptureOrRecoveryDelivery(boolean previouslyCaptured, String cell)
            throws SQLException {
        String signature = restrictedResult(cell);
        ready();
        when(requests.permit(any())).thenReturn(1);
        when(row.executionId()).thenReturn("fixture-execution");
        if (previouslyCaptured) {
            // 模拟应用更新前已经捕获但尚未交付的结果。
            delivered(row);
            when(row.state()).thenReturn("FINALIZING");
            when(row.ruleSignature()).thenReturn(signature);
        }

        worker.work();

        verify(requests)
                .stop(id, 2, "PERMISSION_DENIED", "SUCCEEDED", null, previouslyCaptured ? null : signature, null);
        verify(requests, never()).capture(anyString(), anyString(), anyString());
        verify(requests, never()).deliver(anyString(), anyInt());
        verify(explanations, never()).initial(any(), any());
    }

    /**
     * 等价 SQL 已正常运行时等待，之后允许原轮次重新竞争许可。
     */
    @Test
    void defersWhileEquivalentExecutionIsRunningAndResumesSameRequest() throws SQLException {
        ready();
        when(requests.unresolvedEquivalentExecution(
                        eq(USER), eq(SOURCE), any(), eq(id), eq(QueryJdbc.MAX_QUERY_SECONDS)))
                .thenReturn(new EquivalentExecution("already-running", true))
                .thenReturn(null);

        worker.work();

        verify(requests).deferReceipt(id, 2);
        verify(requests, never()).permit(any());
        verify(requests, never()).stop(anyString(), anyInt(), anyString(), anyString(), any(), any(), any());

        // 原执行结算后，模拟原请求以新的租约代次被再次领取。
        when(row.runVersion()).thenReturn(3);
        when(requests.claim(id, 3)).thenReturn(1);
        when(requests.freeze(eq(id), eq(3), anyString())).thenReturn(1);
        when(requests.stage(eq(id), eq(3), anyString())).thenReturn(1);
        when(requests.permit(any())).thenReturn(1);
        worker.work();

        verify(requests).permit(argThat(permit -> id.equals(permit.id()) && permit.run() == 3));
    }

    /**
     * 等价执行结果仍待核实时保留防重，并标明实际中断点。
     */
    @Test
    void keepsUnresolvedEquivalentExecutionBlockedWithSpecificDiagnostic() throws SQLException {
        ready();
        when(requests.unresolvedEquivalentExecution(
                        eq(USER), eq(SOURCE), any(), eq(id), eq(QueryJdbc.MAX_QUERY_SECONDS)))
                .thenReturn(new EquivalentExecution("unresolved-execution", false));

        worker.work();

        verify(requests, never()).deferReceipt(anyString(), anyInt());
        verify(requests, never()).permit(any());
        verify(requests)
                .stopAtPhase(
                        eq(id),
                        eq(2),
                        eq("TECHNICAL_FAILURE"),
                        eq("NOT_SUBMITTED"),
                        eq("QUERY_EQUIVALENT_EXECUTION_UNRESOLVED"),
                        anyString(),
                        isNull(),
                        eq("EXECUTING"));
    }

    /**
     * 已捕获的结果只再核验一次交付资格。没有快照或交付竞争时禁止追加说明。
     */
    @ParameterizedTest
    @CsvSource({"true,1", "true,0", "false,0"})
    void finalizationUsesOnlyTheCapturedResult(boolean present, int deliveredRows) throws SQLException {
        ready();
        delivered(row);
        when(row.state()).thenReturn("FINALIZING");
        if (!present) {
            // 模拟过期清理与恢复交错。
            when(row.result()).thenReturn(null);
        }
        var input = new QueryModels.SeriesInput("date", "2026-10-01", "2026-10-02", "件数", "件", List.of());
        when(explanations.series(row)).thenReturn(present ? input : null);
        when(explanations.compute(id, input)).thenReturn("已有说明");
        when(requests.deliver(id, 2)).thenReturn(deliveredRows);
        worker.work();
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
        verify(requests, never()).permit(any());
        if (deliveredRows == 1) {
            verify(explanations).initial(row, "已有说明");
        } else {
            verify(explanations, never()).initial(any(), any());
        }
    }

    /**
     * 物理参数错误可以在有绑定时修正一次，没有额度或修正后仍无效时不能申请派发。
     */
    @ParameterizedTest
    @CsvSource({"0,false", "43,false", "43,true"})
    void rebindsOneInvalidParameterBeforeExecution(long revision, boolean valid) throws SQLException {
        ready();
        var basis = corpus.basis(SOURCE, new Hit("6", 0, "digest"));
        var compiled = jdbc.compile(basis, plan);
        // 从夹具取回第一次编译的模拟结果，计数只包含正式工作流。
        clearInvocations(jdbc);
        when(jdbc.compile(eq(basis), any()))
                .thenThrow(QueryFailure.invalidParameter())
                .thenReturn(compiled);
        when(models.repairRevision()).thenReturn(revision);
        var corrected = valid ? plan : new Plan("NO_KNOWLEDGE", null, null, null, null, null, List.of(), List.of());
        when(models.repairParameter(
                        any(), eq(revision), anyInt(), anyString(), anyList(), anyList(), eq(plan), any(), isNull()))
                .thenReturn(corrected);
        worker.work();
        verify(models, times(revision == 0 ? 0 : 1))
                .repairParameter(
                        any(), eq(revision), anyInt(), anyString(), anyList(), anyList(), eq(plan), any(), isNull());
        verify(jdbc, times(valid ? 2 : 1)).compile(eq(basis), any());
        verify(requests, times(valid ? 1 : 0)).permit(any());
    }

    /**
     * 路由不能跳过编译前的引用核验，其他轮次的请求标识不能被当作授权。
     */
    @Test
    void rejectsUnrelatedContextBeforeCompiling() throws SQLException {
        ready();
        decision("route", new QueryModels.Resolution(QueryModels.Next.READY, plan, null, "unrelated", true, List.of()));
        worker.work();
        verify(requests, never()).permit(any());
        verify(jdbc, never()).compile(any(), any());
        verify(requests)
                .stop(
                        eq(id),
                        eq(2),
                        eq("KNOWLEDGE_INSUFFICIENT"),
                        eq("NOT_SUBMITTED"),
                        anyString(),
                        anyString(),
                        any());
    }

    /**
     * 局部知识问答仍须执行独立输出复核，拒绝结果不会留下数据或知识交付。
     */
    @ParameterizedTest
    @ValueSource(strings = {"ALLOW", "DENY"})
    void checksOutputForPublishedChapter(String decision) throws SQLException {
        ready();
        restrictedResult("普通说明");
        var basis = corpus.basis(SOURCE, new Hit("6", 0, "digest"));
        when(basis.text()).thenReturn("已确认的章节");
        when(basis.snippet()).thenReturn(new QueryEvidenceSnippetDTO("6", "已确认的章节", Map.of(), List.of()));
        when(models.revision("output-meaning")).thenReturn(71L);
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(new Plan("KNOWLEDGE", null, "6", null, null, null, List.of(), List.of(), null, null, 0));
        when(models.check(any(), eq("output"), eq(71L), anyInt(), any(), isNull(), isNull()))
                .thenReturn(decision);
        worker.work();
        verify(models).check(any(), eq("output"), eq(71L), anyInt(), any(), isNull(), isNull());
        verify(requests, times("ALLOW".equals(decision) ? 1 : 0))
                .deliverKnowledge(eq(id), eq(2), eq(BINDING), anyString(), anyString());
        verify(requests, never()).permit(any());
    }

    /**
     * 实际 SQL 只在领取代次和授权有效时执行，捕获之后才允许交付。
     */
    @Test
    void workRegistersOneExecutionBeforeCaptureAndDelivery() throws SQLException {
        ready();
        // 第一个候选已被其他消费者锁住，继续争取下一个候选。
        var locked = UUID.randomUUID().toString();
        when(requests.candidates()).thenReturn(List.of(locked, id));
        when(requests.next(locked)).thenReturn(null);
        // 即使旧数据已耗完累计时限，当前节点仍应完成原查询。
        when(row.remainingMillis()).thenReturn(0);
        when(row.processingStartedAt()).thenReturn(time.minusMinutes(3));
        var captured = record("FINALIZING");
        delivered(captured);
        when(captured.state()).thenReturn("FINALIZING");
        when(requests.permit(any())).thenReturn(1);
        when(requests.capture(eq(id), anyString(), anyString())).thenAnswer(call -> {
            // 模拟 JDBC 返回后写入的实际快照和可交付状态。
            when(requests.get(id)).thenReturn(captured);
            return 1;
        });
        var deliveredRequest = record("RESULT_DELIVERED");
        when(requests.deliver(id, 2)).thenAnswer(call -> {
            // 交付后读到的是已结算预算的请求，而非交付前快照。
            when(requests.get(id)).thenReturn(deliveredRequest);
            return 1;
        });
        worker.work();
        verify(requests, never()).claim(eq(locked), anyInt());
        verify(requests)
                .permit(argThat(permit ->
                        BINDING == permit.binding() && permit.reasoning().contains("SELECT route")));
        verify(requests).deliver(id, 2);
        verify(explanations).initial(deliveredRequest, null);
        worker.expire();
        verify(requests).expireResults();
        verify(explanations).expire();
    }

    /**
     * 共享锁读取的当前修订发生变化时，原计划不能取得执行许可。
     */
    @Test
    void rejectsChangedConnectionRevisionBeforeAllowingSourceExecution() throws SQLException {
        ready();
        when(catalog.lockConnectionRevisionForRead(SOURCE)).thenReturn(source.configurationId() + 1);

        worker.work();

        verify(catalog).lockConnectionRevisionForRead(SOURCE);
        verify(requests, never()).permit(any());
        verify(requests, never()).capture(anyString(), anyString(), anyString());
    }

    /**
     * 已得到格式错误的复核可重跑一次，复核结论继续决定是否派发。
     */
    @ParameterizedTest
    @CsvSource({"ALLOW, true", "DENY, false", "INSUFFICIENT, false"})
    void retriesKnownSemanticFormatOnceWithoutAssumingApproval(String verdict, boolean allowed) throws SQLException {
        ready();
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                .thenThrow(QueryFailure.step("CHECKING", "MODEL_SEMANTIC_RESPONSE_INVALID"));
        when(models.check(any(), eq("semantic-retry"), anyLong(), eq(12), any(), any(), any()))
                .thenReturn(verdict);
        when(requests.permit(any())).thenReturn(1);
        worker.work();
        verify(models).check(any(), eq("semantic-retry"), anyLong(), eq(12), any(), any(), any());
        verify(requests, times(allowed ? 1 : 0)).permit(any());
    }

    /**
     * 外发结果未知或供应商拒绝时维持原诊断，不提出新的复核请求。
     */
    @ParameterizedTest
    @ValueSource(strings = {"MODEL_RESULT_UNKNOWN", "MODEL_AUTH", "MODEL_FORMAT"})
    void doesNotRetryUnconfirmedOrRejectedSemanticCalls(String diagnostic) throws SQLException {
        ready();
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                .thenThrow(QueryFailure.step("CHECKING", diagnostic));
        worker.work();

        verify(models, never()).check(any(), eq("semantic-retry"), anyLong(), anyInt(), any(), any(), any());
        verify(requests, never()).permit(any());
    }

    /**
     * 等待首次复核时用户停止，回包格式错误也不能再次外发。
     */
    @Test
    void doesNotRetrySemanticCallAfterUserStops() throws SQLException {
        ready();
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                .thenAnswer(call -> {
                    // 模拟首个回复到达时原轮已登记停止请求。
                    when(row.cancelRequested()).thenReturn(true);
                    throw QueryFailure.step("CHECKING", "MODEL_SEMANTIC_RESPONSE_INVALID");
                });
        worker.work();

        verify(models, never()).check(any(), eq("semantic-retry"), anyLong(), anyInt(), any(), any(), any());
        verify(requests, never()).permit(any());
    }

    /**
     * 任一必需节点未通过时，另一节点的允许不能发放源端许可。
     */
    @ParameterizedTest
    @CsvSource({"ALLOW, DENY, PERMISSION_DENIED", "INSUFFICIENT, ALLOW, KNOWLEDGE_INSUFFICIENT"})
    void requiresBothReviewVerdictsBeforeSourceExecution(String semantic, String output, String expected)
            throws SQLException {
        ready();
        grant.setRules(List.of(new OutputRuleVO("1", "采购限制", "不得返回商品采购成本或采购单价", 1, null)));
        when(models.revision("output-meaning")).thenReturn(35L);
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                .thenReturn(semantic);
        when(models.check(any(), eq("output"), eq(35L), anyInt(), any(), isNull(), isNull()))
                .thenReturn(output);

        // 两项各自进入节点调用，最终仍保持原错误分类。
        worker.work();

        verify(models).check(any(), eq("output"), eq(35L), anyInt(), any(), isNull(), isNull());
        verify(requests).stop(eq(id), eq(2), eq(expected), eq("NOT_SUBMITTED"), any(), anyString(), any());
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
    }

    /**
     * 新轮次固定问题理解的独立修订，并把理解结果用在第一次知识召回。
     */
    @Test
    void understandsQuestionBeforeRetrievalUsingItsOwnRevision() throws SQLException {
        ready();

        worker.work();

        var calls = inOrder(models);
        calls.verify(models).revision("intent");
        calls.verify(models).understand(any(), eq(31L), anyInt(), eq("物流状态"), any());
        calls.verify(models).retrieve(any(), eq("物流状态\n按已确认线路统计物流状态"), anyList(), anyInt());
        verify(requests)
                .freeze(
                        eq(id),
                        eq(2),
                        argThat(input -> json.read(input, RunInput.class).intentRevision() == 31L));
    }

    /**
     * 只有月份且无可用前文时，明确补充的原文直接参与理解，条件仍绑定到真实补充。
     */
    @Test
    void understandsRestatedMonthAsCompleteInput() throws SQLException {
        ready();
        var text = "2026年10月北站的运费合计";
        when(row.question()).thenReturn("那10月呢？");
        when(row.supplement()).thenReturn(text);
        var term = new RequestedTerm(text, "北站", null, "INCLUDE");
        when(models.understand(any(), eq(31L), anyInt(), eq(text), any()))
                .thenReturn(new Intent(text, List.of(term), false, null, null));
        var conditions = List.of(new RequestedTerm(text, "北站", null, "INCLUDE", "SUPPLEMENT", "APPEND"));
        when(models.plan(
                        any(),
                        anyLong(),
                        anyInt(),
                        anyString(),
                        anyList(),
                        anyList(),
                        any(),
                        eq(new Intent(text, conditions, false))))
                .thenReturn(plan);

        frameDecision(QueryDispatch.Action.UNDERSTAND, null, null, true, List.of());
        worker.work();

        verify(models).understand(any(), eq(31L), anyInt(), eq(text), any());
        verify(models)
                .plan(
                        any(),
                        anyLong(),
                        anyInt(),
                        anyString(),
                        anyList(),
                        anyList(),
                        any(),
                        eq(new Intent(text, conditions, false)));
    }

    /**
     * 模型原样返回短追问时，仍用上轮原问和已确认指标参与检索。
     */
    @Test
    void keepsPriorRetrievalContextWhenIntentLeavesFollowUpUnchanged() throws SQLException {
        ready();
        var prior = new Plan("READY", null, "6", "VALUES", "妥投量", null, List.of(label), List.of());
        var memory = new Memory(
                time.toInstant(ZoneOffset.UTC).toString(),
                List.of(new MemoryTurn(UUID.randomUUID().toString(), "妥投量是多少？", null, prior)),
                List.of());
        when(row.question()).thenReturn("按线路呢？");
        when(context.capture(eq(row), anyString())).thenReturn(memory);
        when(models.understand(any(), eq(31L), anyInt(), eq("按线路呢？"), eq(memory)))
                .thenReturn(new Intent("按线路呢？"));

        frameDecision(QueryDispatch.Action.UNDERSTAND, null, "按线路呢？\n同源上轮：妥投量是多少？\n已确认指标：妥投量", false, List.of());
        worker.work();

        verify(models).retrieve(any(), eq("按线路呢？\n同源上轮：妥投量是多少？\n已确认指标：妥投量"), anyList(), anyInt());
    }

    /**
     * 旧轮次恢复时沿用原始召回输入，以便继续读取之前的步骤回执。
     */
    @Test
    void resumesLegacyRetrievalWithOriginalInput() throws SQLException {
        ready();
        var memory = new Memory(time.toInstant(ZoneOffset.UTC).toString(), List.of(), List.of());
        when(row.runInput())
                .thenReturn(json.write(Map.of(
                        "signature",
                        new QueryOutput().signature(List.of()),
                        "memory",
                        memory,
                        "bindings",
                        List.of(BINDING),
                        "generationRevision",
                        1,
                        "semanticRevision",
                        2)));

        worker.work();

        verify(models, never()).understand(any(), anyLong(), anyInt(), anyString(), any());
        verify(models).retrieve(any(), eq("物流状态"), anyList(), anyInt());
    }

    /**
     * 独立的上周追问只询问缺少的对象和指标，保留已经明确的日期。
     */
    @Test
    void asksOnlyForMissingScopeOnStandalonePreviousWeek() throws SQLException {
        ready();
        when(row.question()).thenReturn("上周？");
        String prompt = "上周你想查什么指标？请说明要统计的范围。";
        when(requests.waitForAnswer(id, 2, prompt)).thenReturn(1);

        frameDecision(QueryDispatch.Action.WAIT, prompt, null, false, List.of());
        worker.work();

        verify(requests).waitForAnswer(id, 2, prompt);
        verify(models, never()).understand(any(), anyLong(), anyInt(), anyString(), any());
        verify(requests, never()).permit(any());
    }

    /**
     * 可选摘要成功和不可用都在理解之前固定，不因后续恢复更换上下文。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void freezesSelectedHistoryAndReusesItAfterClaim(boolean succeeded) throws SQLException {
        ready();
        var older = new MemoryTurn("old", null, null, plan);
        var raw = new Memory(time.toInstant(ZoneOffset.UTC).toString(), List.of(), List.of(older));
        when(context.capture(eq(row), anyString())).thenReturn(raw);
        when(models.historySummaryRevision()).thenReturn(35L);
        when(requests.freezeSummary(eq(id), eq(2), anyString())).thenReturn(1);
        if (succeeded) {
            // 本轮实际选用旧计划。
            when(models.summarize(any(), eq(35L), anyInt(), anyString(), any()))
                    .thenReturn(new HistorySummary(List.of("old")));
        } else {
            // 确认无可恢复回执后，将确定性回退固定在原轮次。
            when(models.summarize(any(), eq(35L), anyInt(), anyString(), any()))
                    .thenThrow(QueryFailure.technical("QUERY_STEP_UNCONFIRMED"));
        }

        worker.work();

        var ordered = inOrder(requests, models);
        ordered.verify(models).summarize(any(), eq(35L), anyInt(), eq("物流状态"), eq(raw));
        ordered.verify(requests).freezeSummary(eq(id), eq(2), argThat(value -> json.read(value, SummaryDecision.class)
                .equals(new SummaryDecision(List.of("old"), succeeded))));
        ordered.verify(models).understand(any(), eq(31L), anyInt(), eq("物流状态"), eq(raw));

        when(row.runInput())
                .thenReturn(json.write(new RunInput(
                        new QueryOutput().signature(List.of()),
                        raw,
                        List.of(BINDING),
                        1,
                        2,
                        null,
                        null,
                        31L,
                        35L,
                        new SummaryDecision(List.of("old"), succeeded),
                        null,
                        null,
                        null)));
        worker.work();
        verify(models).summarize(any(), eq(35L), anyInt(), anyString(), any());
    }

    /**
     * 摘要在途撤权禁止回填或继续发出任何后续模型输入。
     */
    @Test
    void stopsWhenHistoryPermissionIsRevokedBeforeDelivery() throws SQLException {
        ready();
        var memory = new Memory(
                time.toInstant(ZoneOffset.UTC).toString(), List.of(), List.of(new MemoryTurn("old", null, null, plan)));
        when(context.capture(eq(row), anyString())).thenReturn(memory);
        when(models.historySummaryRevision()).thenReturn(35L);
        when(models.summarize(any(), eq(35L), anyInt(), anyString(), any())).thenAnswer(call -> {
            // 模拟模型等待期间，实际发起人的数据源授权被撤销。
            when(access.requireSource(USER, SOURCE)).thenThrow(BizIllegalException.denied());
            return new HistorySummary(List.of("old"));
        });

        worker.work();

        verify(requests, never()).freezeSummary(anyString(), anyInt(), anyString());
        verify(models, never()).understand(any(), anyLong(), anyInt(), anyString(), any());
        verify(requests).stop(eq(id), eq(2), eq("PERMISSION_DENIED"), eq("NOT_SUBMITTED"), any(), any(), isNull());
    }

    /**
     * 召回越过数量或授权边界时，在读取正文和调用重排前拒绝整批。
     */
    @ParameterizedTest
    @ValueSource(strings = {"tooMany", "duplicate", "unbound", "missing"})
    void rejectsInvalidRecallBeforeReranking(String kind) throws SQLException {
        ready();
        var hits = new ArrayList<>(rerankCandidates());
        switch (kind) {
            case "tooMany" -> {
                // 每个位置都合法的不同片段也不能超过跨发布的总量上限。
                for (int i = 2; i < 13; i++) {
                    hits.add(new Hit("6", i, "digest-" + i));
                }
            }
            case "duplicate" -> hits.add(hits.get(0));
            case "unbound" -> hits.add(new Hit("7", 1, "new-release"));
            default -> hits.add(null);
        }
        when(models.retrieve(any(), anyString(), anyList(), anyInt())).thenReturn(hits);
        worker.work();
        verify(corpus, never()).bases(anyLong(), anyList());
        verify(models, never()).rerank(any(), anyLong(), anyInt(), anyString(), anyList());
        verify(requests, never()).permit(any());
    }

    /**
     * 指定对象的全部匹配片段都需要核验，不能只取一部分造成选择偏差。
     */
    @Test
    void refusesPartialEvidenceForAnExplicitTable() {
        var matches = new ArrayList<QueryCorpus.Basis>();
        for (int i = 0; i < 9; i++) {
            // 九条目标依据超过一次可比较的规划范围。
            matches.add(mock(QueryCorpus.Basis.class));
        }
        assertThatThrownBy(() -> new Scope(matches, Set.of("11")))
                .isInstanceOfSatisfying(QueryFailure.class, failure -> assertThat(failure.state())
                        .isEqualTo("RESOURCE_EXCEEDED"));
    }

    /**
     * 同源第十条在重排后可进入规划。异常回退与正常排序都保留全量回执且只外发一次。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "promoted",
                "timeout",
                "missing",
                "duplicate",
                "disabled",
                "target",
                "unit-disabled",
                "unit-timeout"
            })
    void reranksBeyondThePlanningWindowWithoutLosingPinnedIdentity(String scenario) throws SQLException {
        ready();
        var hits = new ArrayList<Hit>();
        var snippets = new ArrayList<QueryEvidenceSnippetDTO>();
        var documents = new ArrayList<String>();
        boolean target = "target".equals(scenario);
        boolean applied = "promoted".equals(scenario);
        boolean quantity = scenario.startsWith("unit-");
        boolean disabled = scenario.endsWith("disabled");
        var usable = corpus.basis(SOURCE, new Hit("6", 0, "digest"));
        var binding = usable.binding();
        for (int i = 0; i < 12; i++) {
            // 第十条是唯一含指定物理表的候选，其他候选只有同名异表。
            var hit = new Hit("6", i, "digest-" + i);
            var basis = i == 9 ? usable : mock(QueryCorpus.Basis.class);
            String text = "同源统计口径 " + i;
            var snippet = new QueryEvidenceSnippetDTO("6", text, Map.of(), List.of());
            when(basis.binding()).thenReturn(binding);
            when(basis.ordinal()).thenReturn(i);
            when(basis.text()).thenReturn(text);
            when(basis.snippet()).thenReturn(snippet);
            when(basis.tables()).thenReturn(deliveryTable(i == 9 ? "north" : "west", 11 + i));
            when(corpus.basis(SOURCE, hit)).thenReturn(basis);
            snippets.add(snippet);
            documents.add(text);
            hits.add(hit);
        }
        if (target) {
            // 先核对指定表，再限定规划窗口，不要求二次查询。
            when(row.question()).thenReturn("查询 north.deliveries 的线路");
        } else if (quantity) {
            // 不提供目标名称，原话中的单位只能帮助选片，不能改变已冻结的检索顺序。
            when(row.question()).thenReturn("本月共完成多少趟运输？");
            var fact = new GovernanceFactVO(
                    new GovernanceTargetVO("11", "METRIC", "20"),
                    "21",
                    1,
                    "1",
                    "运输次数",
                    json.mapper()
                            .readTree(
                                    """
                            {"metricRules":{"dateMode":"NONE","unitMode":"FIXED","unit":"趟","fixedFilters":[]}}
                            """),
                    List.of());
            when(usable.facts()).thenReturn(Map.of("20", fact));
        }
        when(models.retrieve(any(), anyString(), anyList(), anyInt())).thenReturn(hits);
        // 回包模拟 Python 只调整窗口，Java 必须保留获准的确切片段。
        when(models.prioritize(any(), any(), anyList()))
                .thenReturn(new RerankOrder(
                        quantity
                                ? List.of(0, 1, 2, 3, 4, 5, 6, 9, 7, 8, 10, 11)
                                : List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11)));
        when(models.rerankRevision()).thenReturn(disabled ? 0L : 51L);
        var order = new ArrayList<>(List.of(9, 0, 1, 2, 3, 4, 5, 6, 7, 8, 10, 11));
        var ranker = when(models.rerank(any(), eq(51L), anyInt(), anyString(), eq(documents)));
        switch (scenario) {
            case "timeout", "unit-timeout" -> ranker.thenThrow(QueryFailure.technical("TIMEOUT"));
            case "missing" -> ranker.thenReturn(new RerankOrder(order.subList(0, 11)));
            case "duplicate" -> {
                // 重复第十个编号，不能因返回项数相同而接受。
                order.set(11, 9);
                ranker.thenReturn(new RerankOrder(order));
            }
            case "target" -> ranker.thenThrow(QueryFailure.technical("MODEL_RATE_LIMIT"));
            default -> ranker.thenReturn(new RerankOrder(order));
        }
        when(requests.freezeDecision(eq(id), eq(2), eq("$.rerank"), anyString()))
                .thenReturn(1);
        if (applied) {
            // 只有被提到首位的第十条包含实际投影。独立语义复核仍可阻止源端执行。
            when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                    .thenReturn("DENY");
        } else {
            // 其他场景只检查模型输入，不用缺少投影的片段构造答案。
            when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                    .thenThrow(QueryFailure.knowledge());
        }
        if (target) {
            targetTable("north", "deliveries");
        }
        worker.work();
        // 回退只改变实际送入规划的集合，恢复后必须得到完全相同的输入。
        var expected =
                switch (scenario) {
                    case "target" -> List.of(snippets.get(9));
                    case "promoted" -> order.stream()
                            .limit(8)
                            .map(snippets::get)
                            .toList();
                    case "unit-disabled", "unit-timeout" -> {
                        // 同单位的第十条只替换原窗口最后一条。
                        var retained = new ArrayList<>(snippets.subList(0, 7));
                        retained.add(snippets.get(9));
                        yield retained;
                    }
                    default -> snippets.subList(0, 8);
                };
        verify(models).plan(any(), anyLong(), anyInt(), anyString(), eq(expected), anyList(), any(), isNull());
        if (applied) {
            // 完整核对最终送审的依据，不能只检查候选次序。
            verify(models)
                    .check(
                            any(),
                            eq("semantic"),
                            anyLong(),
                            anyInt(),
                            argThat(input -> input.evidence().equals(List.of(snippets.get(9)))
                                    && input.plan().equals(plan)),
                            isNull(),
                            isNull());
            verify(requests, never()).permit(any());
        }
        if (disabled) {
            // 未配置重排时不外发候选正文。
            verify(models, never()).rerank(any(), anyLong(), anyInt(), anyString(), anyList());
            return;
        }
        var decision =
                new RerankDecision(applied ? order.stream().map(hits::get).toList() : hits, applied);
        verify(requests)
                .freezeDecision(eq(id), eq(2), eq("$.rerank"), argThat(value -> json.read(value, RerankDecision.class)
                        .equals(decision)));
        // 恢复时只回读已保存的次序，避免重新发送排序请求。
        var input = new RunInput(
                new QueryOutput().signature(List.of()),
                new Memory(time.toInstant(ZoneOffset.UTC).toString(), List.of(), List.of()),
                List.of(BINDING),
                1L,
                2L,
                null,
                null,
                31L,
                0L,
                null,
                51L,
                decision,
                null);
        when(row.runInput()).thenReturn(json.write(input));
        worker.work();
        verify(models, times(2))
                .plan(any(), anyLong(), anyInt(), anyString(), eq(expected), anyList(), any(), isNull());
        verify(models).rerank(any(), eq(51L), anyInt(), anyString(), eq(documents));
    }

    /**
     * 重排只读取已获权正文，原阶段的排序或回退在规划前固定。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void freezesRerankOrFallbackBeforePlanningAndReusesItsOrder(boolean applied) throws SQLException {
        ready();
        var hits = rerankCandidates();
        var first = corpus.basis(SOURCE, hits.get(0)).snippet();
        var second = corpus.basis(SOURCE, hits.get(1)).snippet();
        var ranking = when(models.rerank(any(), eq(51L), anyInt(), anyString(), eq(List.of("第一段", "第二段"))));
        if (applied) {
            // 模型仅交换原候选位置。
            ranking.thenReturn(new RerankOrder(List.of(1, 0)));
        } else {
            // 确认无可恢复回执后采用原始候选，后续恢复不重新计算排序。
            ranking.thenThrow(QueryFailure.technical("QUERY_STEP_UNCONFIRMED"));
        }
        var hitsInOrder = applied ? List.of(hits.get(1), hits.get(0)) : hits;
        var snippets = applied ? List.of(second, first) : List.of(first, second);
        var decision = new RerankDecision(hitsInOrder, applied);
        when(requests.freezeDecision(eq(id), eq(2), eq("$.rerank"), anyString()))
                .thenReturn(1);
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenThrow(QueryFailure.knowledge());

        worker.work();

        var ordered = inOrder(requests, models);
        ordered.verify(models).rerank(any(), eq(51L), anyInt(), anyString(), eq(List.of("第一段", "第二段")));
        ordered.verify(requests)
                .freezeDecision(eq(id), eq(2), eq("$.rerank"), argThat(value -> json.read(value, RerankDecision.class)
                        .equals(decision)));
        ordered.verify(models).plan(any(), anyLong(), anyInt(), anyString(), eq(snippets), anyList(), any(), isNull());
        var input = new RunInput(
                new QueryOutput().signature(List.of()),
                new Memory(time.toInstant(ZoneOffset.UTC).toString(), List.of(), List.of()),
                List.of(BINDING),
                1L,
                2L,
                null,
                null,
                31L,
                0L,
                null,
                51L,
                decision,
                null);
        when(row.runInput()).thenReturn(json.write(input));
        worker.work();
        verify(models).rerank(any(), eq(51L), anyInt(), anyString(), anyList());
    }

    /**
     * 旧版片段校验失败不能送到重排，模型等待期间撤权也不能继续规划。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsUnusableRerankEvidenceBeforeAndAfterItsCall(boolean beforeCall) throws SQLException {
        ready();
        var hits = rerankCandidates();
        if (beforeCall) {
            // 当前绑定已失效的片段不得作为外发资料。
            when(corpus.basis(SOURCE, hits.get(1))).thenThrow(BizIllegalException.denied());
        } else {
            // 外发期间撤销来源访问，收到排序也不得交付。
            when(models.rerank(any(), eq(51L), anyInt(), anyString(), anyList()))
                    .thenAnswer(call -> {
                        when(access.requireSource(USER, SOURCE)).thenThrow(BizIllegalException.denied());
                        return new RerankOrder(List.of(1, 0));
                    });
        }

        worker.work();

        if (beforeCall) {
            // 失效候选未触达模型客户端。
            verify(models, never()).rerank(any(), anyLong(), anyInt(), anyString(), anyList());
        }
        verify(requests, never()).freezeDecision(anyString(), anyInt(), anyString(), anyString());
        verify(models, never()).plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull());
    }

    /**
     * 无须再次调用模型解释前四项。新答复只提供最后一项，仍按原始意图确定总数。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void completesMemberListOnTheSameRequest(boolean duplicate) throws SQLException {
        ready();
        var question = "五条线路的运费合计";
        var first = "甲、乙、丙、丁";
        var last = duplicate ? "丁" : "戊";
        var terms = List.of("甲", "乙", "丙", "丁").stream()
                .map(value -> new RequestedTerm(
                        first, value, null, "INCLUDE", null, "APPEND", first.substring(0, first.indexOf(value) + 1)))
                .toList();
        var partial = new Intent(first, terms, true, "MEMBERS", null, false);
        var goal = new QueryGoal("运费", null, null, null, null, new Ranking("NONE", null), 5);
        var original = new Intent(question, List.of(), true, "MEMBERS", null, null, goal);
        var frozen = new RunInput(
                new QueryOutput().signature(List.of()),
                new Memory(time.toInstant(ZoneOffset.UTC).toString(), List.of(), List.of()),
                List.of(BINDING),
                1L,
                2L,
                null,
                null,
                31L,
                0L,
                null,
                0L,
                null,
                null,
                null,
                List.of(
                        new Clarification(command, "列出线路", first, partial, null),
                        new Clarification("second", "还差一个", last, null, null)),
                null);
        when(row.runInput()).thenReturn(json.write(frozen));
        when(row.question()).thenReturn(question);
        when(row.supplement()).thenReturn(first + "；" + last);
        when(row.clarification()).thenReturn("还差一个");
        when(row.clarificationCommand()).thenReturn("second");
        when(models.understand(any(), eq(31L), anyInt(), eq(question), any())).thenReturn(original);
        when(models.understandSupplement(
                        argThat(run -> run.round() == 2),
                        eq(31L),
                        anyInt(),
                        eq(last),
                        any(),
                        eq("还差一个"),
                        eq(question),
                        isNull(),
                        argThat(input -> input.snapshot().equals(partial)
                                && input.answers().equals(List.of(first)))))
                .thenReturn(new Intent(
                        last,
                        java.util.stream.Stream.concat(
                                        terms.stream().map(term -> term.from("SUPPLEMENT")),
                                        java.util.stream.Stream.of(new RequestedTerm(
                                                last,
                                                last,
                                                null,
                                                "INCLUDE",
                                                "SUPPLEMENT",
                                                "APPEND",
                                                first + "；" + last)))
                                .toList(),
                        duplicate,
                        duplicate ? "MEMBERS" : null,
                        null,
                        !duplicate,
                        goal,
                        duplicate ? "还差 1 个，请补充剩余的名称或编号。" : null));
        when(requests.freezeDecision(eq(id), eq(2), eq("$.clarifications[1].intent"), anyString()))
                .thenReturn(1);
        when(requests.waitForAnswer(eq(id), eq(2), anyString())).thenReturn(1);
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), any(Intent.class)))
                .thenThrow(QueryFailure.knowledge());
        worker.work();
        if (duplicate) {
            // 同一值重复补充时继续追问，不为不完整名单调用索引或 SQL。
            verify(requests).waitForAnswer(id, 2, "还差 1 个，请补充剩余的名称或编号。");
            verify(models, never()).retrieve(any(), anyString(), anyList(), anyInt());
        } else {
            // 规划得到五项和正确的原话偏移，并使用独立的可回放步骤。
            var captured = ArgumentCaptor.forClass(Intent.class);
            verify(models)
                    .plan(
                            argThat(run -> "plan-clarified-2".equals(run.key("plan"))),
                            anyLong(),
                            anyInt(),
                            anyString(),
                            anyList(),
                            anyList(),
                            any(),
                            captured.capture());
            var result = captured.getValue();
            assertThat(result.goal()).isEqualTo(goal);
            assertThat(result.conditions()).extracting(RequestedTerm::value).containsExactly("甲", "乙", "丙", "丁", "戊");
            assertThat(result.conditions().get(4).through()).isEqualTo(first + "；" + last);
        }
    }

    /**
     * 补充后固定新一批召回顺序，不借用补充前的排序。
     */
    @Test
    void usesSeparateRerankDecisionAfterClarification() throws SQLException {
        ready();
        var hits = rerankCandidates();
        when(row.supplement()).thenReturn("只看已妥投线路");
        when(row.clarificationCommand()).thenReturn("clarified-command");
        var original = new RerankDecision(List.of(hits.get(1), hits.get(0)), true);
        var input = new RunInput(
                new QueryOutput().signature(List.of()),
                new Memory(time.toInstant(ZoneOffset.UTC).toString(), List.of(), List.of()),
                List.of(BINDING),
                1L,
                2L,
                null,
                null,
                31L,
                0L,
                null,
                51L,
                original,
                null);
        when(row.runInput()).thenReturn(json.write(input));
        when(models.understand(any(), eq(31L), anyInt(), anyString(), any())).thenReturn(new Intent("妥投线路"));
        when(models.rerank(any(), eq(51L), anyInt(), anyString(), anyList()))
                .thenReturn(new RerankOrder(List.of(0, 1)));
        when(requests.freezeDecision(eq(id), eq(2), eq("$.clarifiedRerank"), anyString()))
                .thenReturn(1);
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenThrow(QueryFailure.knowledge());

        worker.work();

        verify(models).rerank(argThat(QueryModels.Run::clarified), eq(51L), anyInt(), anyString(), anyList());
        verify(requests).freezeDecision(eq(id), eq(2), eq("$.clarifiedRerank"), argThat(value -> json.read(
                        value, RerankDecision.class)
                .equals(new RerankDecision(hits, true))));
    }

    /**
     * 同一发布的首片段缺少依据或引用不支持的对象时，下一片段仍可支持完整计划。
     */
    @ParameterizedTest
    @ValueSource(strings = {"KNOWLEDGE_INSUFFICIENT", "OUT_OF_SCOPE"})
    void selectsCompleteEvidenceEvenWhenRerankPlacesAnUnusableFragmentFirst(String state) throws SQLException {
        ready();
        // 候选计划中的等值条件必须与本轮原话一致。
        when(row.question()).thenReturn("只看已妥投线路");
        var hits = rerankCandidates();
        var complete = corpus.basis(SOURCE, hits.get(0));
        var incomplete = corpus.basis(SOURCE, hits.get(1));
        var filter = new Field("deliveries", "status");
        var filtered = new Plan(
                "READY", null, "6", "VALUES", null, null, List.of(label), List.of(new Condition(filter, "已妥投")));
        when(complete.labels()).thenReturn(Map.of(label, "线路", filter, "妥投状态"));
        var binding = complete.binding();
        when(incomplete.binding()).thenReturn(binding);
        when(incomplete.labels()).thenReturn(Map.of(label, "线路"));
        when(jdbc.compile(eq(incomplete), eq(filtered))).thenThrow(new QueryFailure(state));
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(filtered);
        when(models.rerank(any(), eq(51L), anyInt(), anyString(), anyList()))
                .thenReturn(new RerankOrder(List.of(1, 0)));
        when(requests.freezeDecision(eq(id), eq(2), eq("$.rerank"), anyString()))
                .thenReturn(1);
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                .thenReturn("DENY");

        worker.work();

        var compiled = inOrder(jdbc);
        compiled.verify(jdbc).compile(incomplete, filtered);
        compiled.verify(jdbc).compile(complete, filtered);
        var snippet = complete.snippet();
        verify(models)
                .check(
                        any(),
                        eq("semantic"),
                        anyLong(),
                        anyInt(),
                        argThat(input -> input.evidence().equals(List.of(snippet))
                                && input.plan().equals(filtered)),
                        isNull(),
                        isNull());
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
    }

    /**
     * 两条同版完整证据指向不同物理表时，任何候选顺序都要先澄清。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void asksWhichPhysicalTableRegardlessOfRerankOrder(boolean reverse) throws SQLException {
        ready();
        rerankPhysicalTables("biz_b", 21, reverse, false);
        var clarification = "有多个符合条件的同名表。请用模式名.表名指定要查询的表。";
        when(requests.waitForAnswer(id, 2, clarification)).thenReturn(1);

        worker.work();

        verify(requests).waitForAnswer(id, 2, clarification);
        verify(models, never()).check(any(), anyString(), anyLong(), anyInt(), any(), isNull(), isNull());
        verify(requests, never()).permit(any());
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
    }

    /**
     * 历史追问沿用实际执行的物理表与日期字段，重排名次不会更改基准。
     */
    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void keepsTheExecutedTableWhenUsingHistoricalDates(boolean reverse, boolean adjacent) throws SQLException {
        ready();
        var bases = rerankPhysicalTables("biz_b", 21, reverse, false);
        var previous = historicalDeliveryDates(bases);
        var question = adjacent ? "那前一天呢？" : "其他条件不变，查线路";
        when(row.question()).thenReturn(question);
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(previous);
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                .thenReturn("DENY");

        var day = adjacent ? "2026-11-19" : "2026-11-20";
        var expected = new Plan(
                "READY",
                null,
                "6",
                "VALUES",
                null,
                null,
                List.of(label),
                List.of(previous.filters().get(1)),
                new TimeSelection(previous.filters().get(0).field(), "DAY", day, day, false));
        reuse(expected);
        worker.work();

        if (adjacent) {
            // 日期偏移已经确定，不能让模型再次解释历史列名或覆盖原筛选。
            verify(models, never()).understand(any(), anyLong(), anyInt(), anyString(), any());
            verify(models, never()).plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), any());
        }
        var snippet = bases.get(0).snippet();

        verify(models)
                .check(
                        any(),
                        eq("semantic"),
                        anyLong(),
                        anyInt(),
                        argThat(input -> input.evidence().equals(List.of(snippet))
                                && input.plan().equals(expected)),
                        isNull(),
                        isNull());
        verify(jdbc, never()).compile(eq(bases.get(1)), any());
        verify(requests, never()).waitForAnswer(anyString(), anyInt(), anyString());
    }

    /**
     * 省略指标的切月追问不进入通用范围澄清，沿用原片段、原字段和非日期筛选。
     */
    @Test
    void onlyMonthFollowupKeepsTheExecutedScope() throws SQLException {
        ready();
        var bases = rerankPhysicalTables("biz_b", 21, false, false);
        var dated = historicalDeliveryDates(bases);
        var field = dated.filters().get(0).field();
        var conditions = List.of(dated.filters().get(1));
        var old = new Plan(
                "READY",
                null,
                "6",
                "VALUES",
                null,
                null,
                List.of(label),
                conditions,
                new TimeSelection(field, "RANGE", "2026-10-01", "2026-10-31", false));
        historicalExecution(bases.get(0), old);
        when(row.question()).thenReturn("那11月呢？");
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                .thenReturn("DENY");

        var expected = new Plan(
                "READY",
                null,
                "6",
                "VALUES",
                null,
                null,
                List.of(label),
                conditions,
                new TimeSelection(field, "RANGE", "2026-11-01", "2026-11-30", false));
        reuse(expected);
        worker.work();

        var snippet = bases.get(0).snippet();
        verify(models)
                .check(
                        any(),
                        eq("semantic"),
                        anyLong(),
                        anyInt(),
                        argThat(input -> input.evidence().equals(List.of(snippet))
                                && input.plan().equals(expected)),
                        isNull(),
                        isNull());
        verify(models, never()).plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull());
        verify(requests, never()).waitForAnswer(anyString(), anyInt(), anyString());
    }

    /**
     * 原物理表缺失时，沿用原日期和明确修改日期都停止派发。
     */
    @ParameterizedTest
    @ValueSource(strings = {"adjacent", "clarified", "new-date"})
    void refusesToReplaceTheHistoricalTable(String mode) throws SQLException {
        ready();
        boolean clarified = "clarified".equals(mode);
        var bases = rerankPhysicalTables("biz_b", 21, false, clarified);
        var previous = historicalDeliveryDates(bases);
        var question = "new-date".equals(mode) ? "改查昨天，其他条件不变" : "那前一天呢？";
        when(row.question()).thenReturn(question);
        when(models.retrieve(any(), anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new Hit("6", 1, "another-digest")));
        if (clarified) {
            // 明确日期后仍需沿用原物理表。
            when(row.clarificationCommand()).thenReturn("clarified-command");
            when(row.clarification()).thenReturn("上一轮无法确定唯一的日期基准。请说明要调整哪个日期条件，或直接给出查询日期。");
            when(row.supplement()).thenReturn("按 2026-11-19 查");
        }
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(previous);

        reuse(previous);
        worker.work();

        verify(requests)
                .stop(
                        id,
                        2,
                        "KNOWLEDGE_INSUFFICIENT",
                        "NOT_SUBMITTED",
                        "INSUFFICIENT_KNOWLEDGE",
                        new QueryOutput().signature(List.of()),
                        null);
        verify(jdbc, never()).compile(any(), any());
        verify(requests, never()).permit(any());
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
    }

    /**
     * 核对派发阶段的 SQL 和绑定值，覆盖保留、修改及澄清后的完整历史计划。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "keep-two",
                "keep-mixed",
                "change-time",
                "change-filter",
                "clarified",
                "change-mixed",
                "change-second",
                "change-wrong",
                "change-wrong-field",
                "change-supplement",
                "change-partial"
            })
    void dispatchesTheCompleteHistoricalConditions(String mode) throws SQLException {
        ready();
        boolean clarified = "clarified".equals(mode) || "change-supplement".equals(mode);
        boolean changesDate = mode.startsWith("change") || clarified;
        boolean mixed = "keep-mixed".equals(mode) || "change-mixed".equals(mode);
        var bases = rerankPhysicalTables("biz_b", 21, true, clarified);
        var previous = historicalDeliveryDates(bases);
        var original = bases.get(0);
        var business = previous.filters().get(0).field();
        var arrival = previous.filters().get(1).field();
        if (!mixed) {
            // 两个日期列均来自上轮真实目录。
            var withTwoDates = deliveryTable(
                    "biz_a",
                    11,
                    new Column(13, 13, business.column(), "date", false, "", 2),
                    new Column(14, 14, arrival.column(), "date", false, "", 3));
            when(original.tables()).thenReturn(withTwoDates);
            historicalExecution(original, previous);
        }
        var newDay = "2026-11-19";
        var question = changesDate ? "业务日改为 " + newDay + "，其他条件不变，查线路" : "其他条件不变，查线路";
        var filters = List.<Condition>of();
        TimeSelection time = null;
        switch (mode) {
            case "keep-mixed" -> {
                // 模型建议的无依据文本值不能覆盖真实筛选。
                filters = List.of(new Condition(arrival, "错误批次"));
            }
            case "change-filter" -> {
                // 日期也可以由规划节点以等值条件给出。
                filters = List.of(new Condition(business, newDay));
            }
            case "clarified" -> {
                // 用户仅选择日期字段，原追问的偏移仍由服务端计算。
                question = "那前一天呢？";
                when(row.clarificationCommand()).thenReturn("clarified-command");
                when(row.clarification()).thenReturn("上一轮无法确定要调整的日期条件。请说明要调整哪一列，如有新日期请一并给出。");
                when(row.supplement()).thenReturn("按业务日");
            }
            case "change-second" -> {
                // 原业务日以结构化时间保存，修改不同的日期列仍应保留它。
                var oldBusiness = new TimeSelection(business, "DAY", "2026-11-20", "2026-11-20", false);
                var historical = new Plan(
                        "READY",
                        null,
                        "6",
                        "VALUES",
                        null,
                        null,
                        List.of(label),
                        List.of(previous.filters().get(1)),
                        oldBusiness);
                historicalExecution(original, historical);
                question = "入库日改为 " + newDay + "，其他条件不变";
                time = new TimeSelection(arrival, "DAY", newDay, newDay, false);
            }
            case "change-time", "change-mixed" -> {
                // 本轮明确的日期变更可以和已说明的新文本筛选一起应用。
                time = new TimeSelection(business, "DAY", newDay, newDay, false);
                if (mixed) {
                    // 用户确切提供的新值允许替换原值。
                    question = "业务日改为 " + newDay + "，入库批次改为第二批，其他条件不变";
                    filters = List.of(new Condition(arrival, "第二批"));
                }
            }
            case "change-wrong", "change-wrong-field", "change-supplement", "change-partial" -> {
                // 完整的用户日期覆盖错误草案。无法独立确认的日期只交语义节点核对。
                String draft = "change-partial".equals(mode) ? newDay : "2026-11-18";
                var draftField = "change-wrong-field".equals(mode) ? arrival : business;
                time = new TimeSelection(draftField, "DAY", draft, draft, false);
                if ("change-supplement".equals(mode)) {
                    // 后来的明确补充优先于原问题和草案日期。
                    question = "业务日改为 2026-11-18，其他条件不变";
                    when(row.clarificationCommand()).thenReturn("clarified-command");
                    when(row.supplement()).thenReturn("改为 " + newDay);
                } else if ("change-partial".equals(mode)) {
                    // 缺年份的表达继续交独立语义节点复核，不添加已确认日期。
                    question = "业务日改为11月19日，其他条件不变";
                }
            }
            default -> {
                // 保留原条件时模拟规划没有重述任何筛选。
            }
        }
        when(row.question()).thenReturn(question);
        var proposed = new Plan("READY", null, "6", "VALUES", null, null, List.of(label), filters, time);
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(proposed);
        var captured = record("FINALIZING");
        delivered(captured);
        when(captured.state()).thenReturn("FINALIZING");
        when(requests.permit(any())).thenReturn(1);
        doAnswer(call -> {
                    // 通过实际执行许可回调后返回合成行。
                    call.<Consumer<Session>>getArgument(3).accept(new Session("fixture", 9, null, "do-query-fixture"));
                    call.<Predicate<QueryDataVO>>getArgument(4).test(data);
                    return null;
                })
                .when(jdbc)
                .execute(eq(source), anyString(), any(), any(), any());
        when(requests.capture(eq(id), anyString(), anyString())).thenAnswer(call -> {
            // 用已捕获状态完成工作者的交付路径。
            when(requests.get(id)).thenReturn(captured);
            return 1;
        });
        when(requests.deliver(id, 2)).thenReturn(1);

        // 重放已绑定的计划，明确验证 Java 不再从旧提议重建日期或条件。
        var chosenDay = changesDate ? newDay : "2026-11-20";
        var bound = !changesDate && !mixed
                ? previous
                : new Plan(
                        "READY",
                        null,
                        "6",
                        "VALUES",
                        null,
                        null,
                        List.of(label),
                        List.of(
                                "change-second".equals(mode)
                                        ? previous.filters().get(0)
                                        : "change-mixed".equals(mode)
                                                ? new Condition(arrival, "第二批")
                                                : previous.filters().get(1)),
                        new TimeSelection(
                                "change-second".equals(mode) ? arrival : business, "DAY", chosenDay, chosenDay, false));
        reuse(bound);
        worker.work();

        var execution = ArgumentCaptor.forClass(Compiled.class);
        verify(jdbc).execute(eq(source), anyString(), execution.capture(), any(), any());
        assertThat(execution.getValue().sql())
                .contains("FROM \"biz_a\".\"deliveries\"", "t0.\"business_date\" = ?", "t0.\"arrival_date\" = ?");
        var oldArrival = mixed ? "2026-11-21" : LocalDate.parse("2026-11-21");
        var day = LocalDate.parse(changesDate ? newDay : "2026-11-20");
        if (!changesDate && !mixed) {
            // 普通等值条件按列名排序。
            assertThat(execution.getValue().parameters()).containsExactly(oldArrival, day);
        } else {
            // 业务日以结构化时间传递时，日期参数排在其他筛选前。
            var retained =
                    switch (mode) {
                        case "change-second" -> LocalDate.parse("2026-11-20");
                        case "change-mixed" -> "第二批";
                        default -> oldArrival;
                    };
            assertThat(execution.getValue().parameters()).containsExactly(day, retained);
        }
        verify(requests).permit(any());
        verify(requests).deliver(id, 2);
        var semanticQuestion = ArgumentCaptor.forClass(QueryModels.Review.class);
        verify(models)
                .check(any(), eq("semantic"), anyLong(), anyInt(), semanticQuestion.capture(), isNull(), isNull());
        assertThat(semanticQuestion.getValue().plan()).isEqualTo(bound);
    }

    /**
     * 有多个原日期列且用户未说明修改哪列时，模型不能自行选择。
     */
    @Test
    void clarifiesAnExplicitDateThatDoesNotIdentifyTheHistoricalField() throws SQLException {
        ready();
        var bases = rerankPhysicalTables("biz_b", 21, true, false);
        var previous = historicalDeliveryDates(bases);
        var original = bases.get(0);
        var business = previous.filters().get(0).field();
        var arrival = previous.filters().get(1).field();
        var withTwoDates = deliveryTable(
                "biz_a",
                11,
                new Column(13, 13, business.column(), "date", false, "", 2),
                new Column(14, 14, arrival.column(), "date", false, "", 3));
        when(original.tables()).thenReturn(withTwoDates);
        historicalExecution(original, previous);
        when(row.question()).thenReturn("改成 2026-11-19，其他条件不变");
        var time = new TimeSelection(business, "DAY", "2026-11-19", "2026-11-19", false);
        var proposed = new Plan("READY", null, "6", "VALUES", null, null, List.of(label), List.of(), time);
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(proposed);
        var clarification = "上一轮无法确定要调整的日期条件。请说明要调整哪一列，如有新日期请一并给出。";
        when(requests.waitForAnswer(id, 2, clarification)).thenReturn(1);

        decision(
                "route",
                new QueryModels.Resolution(QueryModels.Next.WAIT, null, clarification, null, false, List.of()));
        worker.work();

        verify(requests).waitForAnswer(id, 2, clarification);
        verify(jdbc, never()).compile(any(), any());
        verify(requests, never()).permit(any());
    }

    /**
     * 原问题和澄清中都可明确指定模式，澄清中的限定名优先。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void usesTheExplicitPhysicalTableEvenWhenItRanksSecond(boolean clarified) throws SQLException {
        ready();
        var bases = rerankPhysicalTables("biz_b", 21, true, clarified);
        if (clarified) {
            // 补充带双引号的限定名，替换原问题指向的模式。
            when(row.question()).thenReturn("查询 biz_b.deliveries 的线路");
            when(row.clarificationCommand()).thenReturn("clarified-command");
            when(row.supplement()).thenReturn("查\"biz_a\".\"deliveries\"的线路");
        } else {
            // 原问题已经给出明确的模式。
            when(row.question()).thenReturn("查biz_a.deliveries的线路");
        }
        // 让真实工作者走完选片，只核对复核收到的实际证据。
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                .thenReturn("DENY");

        targetTable("biz_a", "deliveries");
        worker.work();

        var snippet = bases.get(0).snippet();
        verify(models).plan(any(), anyLong(), anyInt(), anyString(), eq(List.of(snippet)), anyList(), any(), isNull());
        verify(corpus, never()).targetedScope(anyLong(), anyList(), anyList(), any());
        verify(models)
                .check(
                        any(),
                        eq("semantic"),
                        anyLong(),
                        anyInt(),
                        argThat(input -> input.evidence().equals(List.of(snippet))
                                && input.plan().equals(plan)),
                        isNull(),
                        isNull());
        verify(requests, never()).waitForAnswer(anyString(), anyInt(), anyString());
    }

    /**
     * 两条完整证据实际使用同一个物理表时保留重排名次。
     */
    @Test
    void keepsTheRerankOrderForTheSamePhysicalTable() throws SQLException {
        ready();
        var bases = rerankPhysicalTables("biz_a", 11, true, false);
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                .thenReturn("DENY");

        worker.work();

        var snippet = bases.get(1).snippet();
        verify(models)
                .check(
                        any(),
                        eq("semantic"),
                        anyLong(),
                        anyInt(),
                        argThat(input -> input.evidence().equals(List.of(snippet))
                                && input.plan().equals(plan)),
                        isNull(),
                        isNull());
        verify(requests, never()).waitForAnswer(anyString(), anyInt(), anyString());
    }

    /**
     * 两个有效发布用同一输入但连接或计量口径冲突时，选择哪个发布都不能取得执行许可。
     */
    @ParameterizedTest
    @CsvSource({"6,keys", "7,keys", "6,bridge", "7,bridge", "6,unit", "7,unit", "6,unit-with-guessed-day"})
    void rejectsConflictingResultsAcrossActiveBindings(String selectedBinding, String conflict) throws SQLException {
        ready();
        var candidates = crossBindingCandidates();
        var chosen = candidates.get(0);
        var sibling = candidates.get(1);
        QueryProtocol.TimeSelection time = null;
        if ("unit-with-guessed-day".equals(conflict)) {
            // 只有首选发布有该日期列，实际问题未要求日期。
            var day = new Field("deliveries", "business_date");
            when(chosen.labels()).thenReturn(Map.of(label, "线路", day, "业务日期"));
            when(chosen.tables())
                    .thenReturn(deliveryTable("biz_a", 11, new Column(13, 13, day.column(), "date", false, "", 2)));
            time = new QueryProtocol.TimeSelection(day, "DAY", null, null, null);
        }
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(new Plan(
                        "READY", null, selectedBinding, "VALUES", null, null, List.of(label), List.of(), time));

        var roots = List.of(
                new QueryUsage.ObjectRef("11", 1, "1", List.of()), new QueryUsage.ObjectRef("12", 1, "2", List.of()));
        var left = new ArrayList<>(roots);
        var right = new ArrayList<>(roots);
        if ("bridge".equals(conflict)) {
            // 指标表和筛选表不变，两段连接各自经过不同的中间表。
            left.add(new QueryUsage.ObjectRef("13", 1, "3", List.of()));
            right.add(new QueryUsage.ObjectRef("14", 1, "4", List.of()));
        }
        var region = new Field("region", "id");
        var current = Set.of(Set.of(new Field("deliveries", "region_id"), region));
        var historical = Set.of(Set.of(new Field("deliveries", "historical_region_id"), region));
        // 物理冲突判定不依赖重排，也不在 Java 替用户挑选第二份发布。
        var one = new QueryCandidate(plan, chosen, crossBindingCompiled(left, current, "元"), null, null);
        var two = new QueryCandidate(
                plan,
                sibling,
                crossBindingCompiled(
                        right,
                        "keys".equals(conflict) ? historical : current,
                        conflict.startsWith("unit") ? "万元" : "元"),
                null,
                null);
        assertThat(one.sameOutcome(two, (basis, field, a, b) -> a.equals(b))).isFalse();
        assertThat(two.sameOutcome(one, (basis, field, a, b) -> a.equals(b))).isFalse();
        decision("route", new QueryModels.Resolution(QueryModels.Next.GAP, null, null, null, false, List.of()));
        worker.work();
        verify(jdbc, never()).compile(any(), any());
        verify(requests, never()).permit(any());
    }

    /**
     * 首选发布不适用时，只允许输入物理列一致的唯一可执行发布进入语义核验。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void permitsFallbackOnlyWithIdenticalPhysicalInputs(boolean sameInput) throws SQLException {
        ready();
        var candidates = crossBindingCandidates();
        var first = candidates.get(0);
        var other = candidates.get(1);
        if (!sameInput) {
            // 同名表的物理身份不同，不能因为首选编译失败就换表。
            when(other.tables()).thenReturn(deliveryTable("biz_b", 21));
        }
        when(jdbc.compile(eq(first), any())).thenThrow(QueryFailure.knowledge());
        when(jdbc.compile(eq(other), any()))
                .thenReturn(
                        crossBindingCompiled(List.of(new QueryUsage.ObjectRef("11", 1, "1", List.of())), Set.of(), ""));
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                .thenReturn("DENY");

        if (sameInput) {
            // Python 选定另一获准发布，平台只能按该引用编译。
            decision(
                    "bind",
                    new QueryModels.Resolution(
                            QueryModels.Next.READY,
                            new Plan("READY", null, "7", "VALUES", null, null, List.of(label), List.of()),
                            null,
                            null,
                            false,
                            List.of()));
        }
        worker.work();

        if (sameInput) {
            // 真正使用后备发布的绑定及片段继续当前轮次的独立语义检查。
            verify(jdbc).compile(eq(other), argThat(candidate -> "7".equals(candidate.binding())));
            var evidence = List.of(other.snippet());
            verify(models)
                    .check(
                            any(),
                            eq("semantic"),
                            anyLong(),
                            anyInt(),
                            argThat(input -> input.evidence().equals(evidence)
                                    && "7".equals(input.plan().binding())),
                            isNull(),
                            isNull());
        } else {
            // 物理输入冲突在编译备用发布前就被挡住。
            verify(jdbc, never()).compile(eq(other), any());
            verify(requests)
                    .stop(
                            id,
                            2,
                            "KNOWLEDGE_INSUFFICIENT",
                            "NOT_SUBMITTED",
                            "INSUFFICIENT_KNOWLEDGE",
                            new QueryOutput().signature(List.of()),
                            null);
        }
        verify(requests, never()).permit(any());
    }

    /**
     * 聚合回执未携带字段时，首次执行使用已确认的公式与日期，并仍须进独立复核。
     */
    @Test
    void compilesBoundMonthlyAggregationFieldsWithinOriginalRequest() throws SQLException {
        ready();
        var basis = corpus.basis(SOURCE, new Hit("6", 0, "digest"));
        var amount = new Field("deliveries", "amount");
        var businessDate = new Field("deliveries", "business_date");
        var posted = new Field("deliveries", "state");
        when(basis.tables())
                .thenReturn(deliveryTable(
                        "biz_a",
                        11,
                        new Column(13, 13, amount.column(), "decimal(12,2)", false, "", 2),
                        new Column(14, 14, businessDate.column(), "date", false, "", 3),
                        new Column(15, 15, posted.column(), "varchar(12)", false, "", 4)));
        when(basis.fields()).thenReturn(Map.of("13", amount, "14", businessDate, "15", posted));
        when(basis.labels()).thenReturn(Map.of(amount, "配送金额", businessDate, "业务日期", posted, "入账状态"));
        var fact = new GovernanceFactVO(
                new GovernanceTargetVO("11", "METRIC", "20"),
                "30",
                1,
                "11",
                "配送金额",
                JsonMapper.builder()
                        .build()
                        .readTree(
                                """
                        {"rule":"SUM(biz_a.deliveries.amount)",
                         "metricRules":{"dateMode":"BUSINESS_DAY","dateFieldId":"14",
                         "fixedFilters":[{"fieldId":"15","value":"POSTED"}],"unitMode":"FIXED","unit":"元"}}
                        """),
                List.of(
                        new GovernanceTargetVO("11", "COLUMN", "13"),
                        new GovernanceTargetVO("11", "COLUMN", "14"),
                        new GovernanceTargetVO("11", "COLUMN", "15")));
        when(basis.facts()).thenReturn(Map.of("METRIC:20", fact));
        when(row.question()).thenReturn("2026 年 10 月和 11 月的配送金额分别是多少？以 10 月为基准。");
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(new Plan(
                        "READY",
                        null,
                        "6",
                        "SUM",
                        "配送金额",
                        "元",
                        List.of(amount),
                        List.of(new Condition(posted, "POSTED")),
                        new TimeSelection(businessDate, "MONTH_COMPARE", "2026-10-01", "2026-11-30", false)));
        when(jdbc.compile(eq(basis), any())).thenAnswer(call -> {
            // 直接检查双月 SQL 及固定状态参数，避免只校验补全后的计划对象。
            var compiled = new QuerySql().compile(basis, call.getArgument(1), false, "logistics");
            assertThat(compiled.sql()).contains("SUM(t0.\"amount\")", "CASE WHEN", "GROUP BY");
            assertThat(compiled.parameters()).contains(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 11, 30), "POSTED");
            return compiled;
        });
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                .thenReturn("DENY");

        worker.work();

        verify(models).plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull());
        verify(jdbc).compile(eq(basis), argThat(p -> p.fields().equals(List.of(amount))));
        verify(models)
                .check(
                        any(),
                        eq("semantic"),
                        anyLong(),
                        anyInt(),
                        argThat(input -> input.plan().fields().equals(List.of(amount))),
                        isNull(),
                        isNull());
        verify(requests, never()).permit(any());
    }

    /**
     * 首选缺少日期依赖时，后备发布的指标按自己的已确认业务日规则绑定当天。
     */
    @Test
    void resolvesFallbackBusinessDateFromItsOwnPublishedMetric() throws SQLException {
        ready();
        var candidates = crossBindingCandidates();
        var first = candidates.get(0);
        var other = candidates.get(1);
        var amount = new Field("deliveries", "amount");
        var businessDate = new Field("deliveries", "business_date");
        var tables = deliveryTable(
                "biz_a",
                11,
                new Column(13, 13, amount.column(), "int", false, "", 2),
                new Column(14, 14, businessDate.column(), "date", false, "", 3));
        var labels = Map.of(amount, "订单金额", businessDate, "业务日期");
        when(first.tables()).thenReturn(tables);
        when(other.tables()).thenReturn(tables);
        when(first.labels()).thenReturn(labels);
        when(other.labels()).thenReturn(labels);
        when(other.fields()).thenReturn(Map.of("14", businessDate));
        var mapper = JsonMapper.builder().build();
        var incomplete = new GovernanceFactVO(
                new GovernanceTargetVO("11", "METRIC", "20"),
                "30",
                1,
                "11",
                "订单金额",
                mapper.readTree(
                        """
                        {"rule":"SUM(deliveries.amount)",
                         "metricRules":{"dateMode":"BUSINESS_DAY","dateFieldId":"14","fixedFilters":[],"unitMode":"NONE"}}
                        """),
                List.of());
        var daily = new GovernanceFactVO(
                new GovernanceTargetVO("11", "METRIC", "21"),
                "31",
                1,
                "11",
                "订单金额",
                mapper.readTree(
                        """
                        {"rule":"SUM(deliveries.amount)","usage":"按业务日期汇总",
                         "metricRules":{"dateMode":"BUSINESS_DAY","dateFieldId":"14","fixedFilters":[],"unitMode":"NONE"}}
                        """),
                List.of(new GovernanceTargetVO("11", "COLUMN", "14")));
        when(first.facts()).thenReturn(Map.of("METRIC:20", incomplete));
        when(other.facts()).thenReturn(Map.of("METRIC:21", daily));
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(new Plan("READY", null, "6", "SUM", "订单金额", null, List.of(amount), List.of()));
        var today = time.toInstant(ZoneOffset.UTC)
                .atZone(ZoneId.of("Asia/Shanghai"))
                .toLocalDate();
        when(jdbc.compile(eq(other), any())).thenAnswer(call -> {
            // 读取实际 SQL 编译产物，避免只验证日期参数是否出现在模型计划中。
            var compiled = new QuerySql().compile(other, call.getArgument(1), false, "logistics");
            assertThat(compiled.sql()).contains("t0.\"business_date\" = ?");
            assertThat(compiled.parameters()).containsExactly(today);
            return compiled;
        });
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                .thenReturn("DENY");

        var selectedPlan = new Plan(
                "READY",
                null,
                "7",
                "SUM",
                "订单金额",
                null,
                List.of(amount),
                List.of(),
                new TimeSelection(businessDate, "DAY", today.toString(), today.toString(), true));
        decision(
                "bind", new QueryModels.Resolution(QueryModels.Next.READY, selectedPlan, null, null, false, List.of()));
        worker.work();

        verify(jdbc)
                .compile(
                        eq(other),
                        argThat(candidate -> "7".equals(candidate.binding())
                                && candidate.time() != null
                                && candidate.time().field().equals(businessDate)));
        verify(models)
                .check(
                        any(),
                        eq("semantic"),
                        anyLong(),
                        anyInt(),
                        argThat(input -> input.plan().time() != null
                                && today.toString().equals(input.plan().time().start())),
                        isNull(),
                        isNull());
    }

    /**
     * 相同升序目标不再触发旧正则。目标与提议冲突时须在编译、语义审核与派发前停下。
     */
    @ParameterizedTest
    @CsvSource({"ASC,5,true", "DESC,5,false", "ASC,4,false"})
    void usesTheOriginalRankBeforeCompiling(String order, int count, boolean valid) throws SQLException {
        ready();
        var question = "按实收运费由少到多取前五条线路";
        var goal = new QueryGoal("实收运费", "线路", null, null, null, new Ranking("ASC", 5), null);
        var intent = new Intent("线路实收运费", List.of(), false, null, null, null, goal);
        when(row.question()).thenReturn(question);
        when(models.understand(any(), eq(31L), anyInt(), eq(question), any())).thenReturn(intent);
        var basis = corpus.basis(SOURCE, new Hit("6", 0, "digest"));
        var fee = new Field("deliveries", "fee");
        when(basis.tables()).thenReturn(deliveryTable("biz_a", 11, new Column(13, 13, "fee", "int", false, "", 2)));
        when(basis.labels()).thenReturn(Map.of(fee, "实收运费", label, "线路名称"));
        when(basis.facts()).thenReturn(Map.of("METRIC:20", freightMetric("20", "实收运费", "fee")));
        var group = new Grouping(label, order, count);
        var proposal = new Plan("READY", null, "6", "SUM", "实收运费", "元", List.of(fee), List.of(), null, group);
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), eq(intent)))
                .thenReturn(
                        valid
                                ? proposal
                                : new Plan(
                                        "CLARIFY",
                                        "请确认按哪个维度排名、排序方向和要取的组数。",
                                        null,
                                        null,
                                        null,
                                        null,
                                        List.of(),
                                        List.of()));
        when(jdbc.compile(eq(basis), any())).thenAnswer(call -> {
            // 执行真实 SQL 编译，后面的语义复核拒绝后不得访问真实业务库。
            return new QuerySql().compile(basis, call.getArgument(1), false, "logistics");
        });
        when(requests.waitForAnswer(eq(id), eq(2), anyString())).thenReturn(1);
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), any(), eq(intent)))
                .thenReturn("DENY");
        worker.work();
        if (valid) {
            // 同一份结构化目标和分组进入独立复核，不能按旧正则改成降序。
            verify(models)
                    .check(
                            any(),
                            eq("semantic"),
                            anyLong(),
                            anyInt(),
                            argThat(input -> group.equals(input.plan().grouping())),
                            any(),
                            eq(intent));
        } else {
            // 错误方向和组数同样走原轮次追问。
            verify(requests).waitForAnswer(id, 2, "请确认按哪个维度排名、排序方向和要取的组数。");
            verify(jdbc, never()).compile(any(), any());
        }
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
    }

    /**
     * 同为元的两个指标来自不同计算列，不能因首个候选可执行就忽略用户的指标和分组。
     */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "按线路汇总实收运费，取前三名|实收运费|线路|true",
                "实收运费排在最前面的三条线路|实收运费|城市|false",
                "实收运费最高的三条线路|实收运费|线路|true",
                "实收运费排在最前面的三条线路|实收运费|无|true",
                "实收运费最低的三条线路|实收运费|线路|false",
                "实收运费排名前五的线路|实收运费|线路|false",
                "按实际结算规则统计实收运费，按线路分组|实收运费|线路|true",
                "实收运费排名前三的线路|实收运费|线路|true",
                "按线路汇总运输优惠，取前三名|实收运费|线路|false",
                "按城市汇总实收运费，取前三名|实收运费|线路|false",
                "所有线路的实收运费合计|实收运费|线路|false",
                "所有线路的实收运费合计|实收运费|城市|false",
                "按承运线路所在城市汇总实收运费|实收运费|城市|true",
                "各线路已结算的运输优惠是多少|运输优惠|城市|false",
                "各线路已结算的运输优惠是多少|运输优惠|线路|true",
                "北线每天的实收运费是多少，按天列出|实收运费|线路|false",
                "同城、跨市两种运输方式分别贡献多少实收运费|实收运费|城市|false",
                "同城、跨市两种运输方式分别贡献多少实收运费|实收运费|运输方式|true",
                "按线路统计实收运费，再按城市分组|实收运费|线路|false",
                "按线路汇总实收运费|实收运费|无|false",
                "按城市汇总运输优惠，取前三名|运输优惠|城市|true"
            })
    void checksMetricAndDimensionAcrossPublishedCandidates(String question, String metric, String group, boolean valid)
            throws SQLException {
        ready();
        when(row.question()).thenReturn(question);
        var candidates = crossBindingCandidates();
        var fee = new Field("deliveries", "fee");
        var rebate = new Field("deliveries", "rebate");
        var city = new Field("deliveries", "city");
        var mode = new Field("deliveries", "mode");
        var tables = deliveryTable(
                "biz_a",
                11,
                new Column(13, 13, "fee", "int", false, "", 2),
                new Column(14, 14, "rebate", "int", false, "", 3),
                new Column(15, 15, "city", "varchar", false, "", 4),
                new Column(16, 16, "mode", "varchar", false, "", 5));
        var facts = Map.of(
                "METRIC:20",
                freightMetric("20", "实收运费", "fee"),
                "METRIC:21",
                freightMetric("21", "运输优惠", "rebate"),
                "METRIC:22",
                freightMetric("22", "运费", "fee"));
        for (var basis : candidates) {
            // 两份等价发布均能提供这两类指标，重排不应制造新的分组歧义。
            when(basis.labels())
                    .thenReturn(Map.of(fee, "实收运费", rebate, "运输优惠", city, "城市", label, "线路名称", mode, "运输方式"));
            when(basis.tables()).thenReturn(tables);
            when(basis.facts()).thenReturn(facts);
        }
        var field = Map.of("城市", city, "线路", label, "运输方式", mode).get(group);
        var dimension = new Grouping(field == null ? label : field, "DESC", 3);
        var proposal = new Plan(
                "READY",
                null,
                "6",
                "SUM",
                metric,
                "元",
                List.of(metric.equals("实收运费") ? fee : rebate),
                List.of(),
                null,
                dimension);
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(
                        valid
                                ? proposal
                                : new Plan("CLARIFY", "请确认指标和分组。", null, null, null, null, List.of(), List.of()));
        when(jdbc.compile(any(), any())).thenAnswer(call -> {
            // 对照真实编译器生成的指标列与分组。
            return new QuerySql().compile(call.getArgument(0), call.getArgument(1), false, "logistics");
        });
        when(requests.waitForAnswer(eq(id), eq(2), anyString())).thenReturn(1);
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                .thenReturn("DENY");
        worker.work();
        if (valid) {
            // 仅编译回包指定的发布，主计划进入独立复核后仍尊重复核拒绝。
            var expected = dimension;
            verify(jdbc).compile(eq(candidates.get(0)), argThat(p -> expected.equals(p.grouping())));
            verify(jdbc, never()).compile(eq(candidates.get(1)), any());
            verify(models)
                    .check(
                            any(),
                            eq("semantic"),
                            anyLong(),
                            anyInt(),
                            argThat(input -> input.plan().fields().equals(proposal.fields())
                                    && expected.equals(input.plan().grouping())),
                            isNull(),
                            isNull());
        } else {
            // 口径冲突在派发前要求用户确认。
            verify(requests).waitForAnswer(eq(id), eq(2), anyString());
        }
        verify(requests, never()).permit(any());
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
    }

    /**
     * 使用同一种金额单位的运费与优惠，计算列分别由确认依据确定。
     */
    private GovernanceFactVO freightMetric(String target, String name, String column) {
        var definition = JsonMapper.builder()
                .build()
                .readTree(
                        """
                {"rule":"SUM(deliveries.%s)","metricRules":{"dateMode":"NONE","fixedFilters":[],
                 "unitMode":"FIXED","unit":"元"}}
                """
                                .formatted(column));
        return new GovernanceFactVO(
                new GovernanceTargetVO("11", "METRIC", target), target, 1, "11", name, definition, List.of());
    }

    /**
     * 复述的固定条件不掩盖冲突，显式业务值、同值数值和已确认 SKU 都按各自依据核对。
     */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "varchar|PAID|UNPAID|查华东区的订单金额|true|false",
                "varchar|PAID|UNPAID|查华东区已支付订单的金额|false|true",
                "int|1|1.0|查华东区的订单金额|true|true",
                "bigint|7|7|查华东区的订单金额|true|true"
            })
    void comparesConfirmedConditionsAcrossBindings(
            String type,
            String primaryValue,
            String alternativeValue,
            String question,
            boolean compareSibling,
            boolean accepts)
            throws SQLException {
        ready();
        when(row.question()).thenReturn(question);
        var candidates = crossBindingCandidates();
        var amount = new Field("deliveries", "amount");
        var scope = new Field("deliveries", "category");
        var tables = deliveryTable(
                "biz_a",
                11,
                new Column(13, 13, amount.column(), "int", false, "", 2),
                new Column(14, 14, scope.column(), type, false, "", 3));
        var mapper = JsonMapper.builder().build();
        var column = new GovernanceFactVO(
                new GovernanceTargetVO("11", "COLUMN", "14"),
                "40",
                1,
                "11",
                "支付状态",
                mapper.readTree(
                        """
                        {"valueMappings":[{"code":"PAID","meaning":"已支付"},{"code":"UNPAID","meaning":"未支付"}]}
                        """),
                List.of());
        var fixedValues = List.of(primaryValue, alternativeValue);
        for (int i = 0; i < candidates.size(); i++) {
            // 两份发布共享物理字段，但各自携带确认过的固定值。
            var basis = candidates.get(i);
            var fact = new GovernanceFactVO(
                    new GovernanceTargetVO("11", "METRIC", "20"),
                    "30",
                    1,
                    "11",
                    "订单金额",
                    mapper.readTree(
                            """
                            {"rule":"SUM(deliveries.amount)","metricRules":{"dateMode":"NONE",
                             "fixedFilters":[{"fieldId":"14","value":"%s"}],"unitMode":"FIXED","unit":"元"}}
                            """
                                    .formatted(fixedValues.get(i))),
                    List.of(new GovernanceTargetVO("11", "COLUMN", "14")));
            when(basis.tables()).thenReturn(tables);
            when(basis.labels()).thenReturn(Map.of(amount, "订单金额", scope, "bigint".equals(type) ? "SKU ID" : "支付状态"));
            when(basis.fields()).thenReturn(Map.of("14", scope));
            when(basis.facts()).thenReturn(Map.of("METRIC:20", fact, "COLUMN:14", column));
            when(basis.fact("COLUMN", 14)).thenReturn(column);
        }
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(new Plan(
                        "READY",
                        null,
                        "6",
                        "SUM",
                        "订单金额",
                        null,
                        List.of(amount),
                        List.of(new Condition(scope, primaryValue))));
        when(jdbc.compile(any(), any())).thenAnswer(call -> {
            // 候选按实际 SQL 编译后再走冲突与商品校验。
            return new QuerySql().compile(call.getArgument(0), call.getArgument(1), false, "logistics");
        });
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull()))
                .thenReturn("DENY");

        // 使用真实参数类型绑定比较等价性。Java 不可擅自执行第二个发布。
        if (compareSibling) {
            var one = QuerySql.bindFilter(candidates.get(0), new Condition(scope, primaryValue));
            var two = QuerySql.bindFilter(candidates.get(1), new Condition(scope, alternativeValue));
            assertThat(one.equals(two)).isEqualTo(accepts);
        }
        if (!accepts) {
            decision("route", new QueryModels.Resolution(QueryModels.Next.GAP, null, null, null, false, List.of()));
        }
        worker.work();
        verify(jdbc, never()).compile(eq(candidates.get(1)), any());
        if (accepts) {
            // 通过候选与商品核验后，仍使用常规独立语义复核。
            verify(models).check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull());
        } else {
            // 不可用首选发布的复述值遮挡影响结果的后备口径冲突。
            verify(models, never()).check(any(), eq("semantic"), anyLong(), anyInt(), any(), isNull(), isNull());
        }
    }

    /**
     * 原话条件独立于模型是否复述，用同一份条件排除不适用的发布并送独立复核。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "only-omit",
                "only-echo",
                "exclude",
                "unlimited",
                "sku",
                "supplement",
                "clipped",
                "collated",
                "same-release",
                "same-release-reversed"
            })
    void reviewsOnlyBoundUserConditionsAndRealProjection(String scenario) throws SQLException {
        ready();
        var candidates = crossBindingCandidates();
        var amount = new Field("deliveries", "amount");
        boolean sku = "sku".equals(scenario);
        boolean clipped = "clipped".equals(scenario);
        boolean collated = "collated".equals(scenario);
        boolean negated = "exclude".equals(scenario) || collated;
        boolean amended = "supplement".equals(scenario);
        boolean sameRelease = scenario.startsWith("same-release");
        boolean unlimited = "unlimited".equals(scenario);
        var field = new Field("deliveries", sku ? "sku_code" : "payment_state");
        var firstValue = sku ? "CODE-900" : collated ? "paid" : "PAID";
        var otherValue = sku ? "CODE-500" : unlimited ? "PAID" : "UNPAID";
        var value = sku ? "CODE-500" : "已支付";
        var phrase = sku ? "指定 CODE-500" : negated || clipped ? "不统计已支付" : "只统计已支付";
        var question = unlimited || sameRelease ? "查订单金额" : "查订单金额，" + phrase;
        var terms = unlimited || sameRelease
                ? List.<RequestedTerm>of()
                : List.of(
                        new RequestedTerm(clipped ? "统计已支付" : question, value, null, negated ? "EXCLUDE" : "INCLUDE"));
        var correction = "改为只统计未支付";
        var revised = new RequestedTerm(correction, "未支付", null, "INCLUDE", null, "REPLACE");
        var plannedTerms = amended
                ? List.of(terms.get(0).from("QUESTION"), revised.from("SUPPLEMENT"))
                : terms.stream().map(term -> term.from("QUESTION")).toList();
        var requested = new Condition(field, sku ? "CODE-500" : amended ? "UNPAID" : "PAID", negated ? true : null);
        if (sameRelease) {
            // 两段独立确认的指标共享发布，但片段序号不同，交换召回顺序应给出同一澄清结果。
            var binding = candidates.get(0).binding();
            var other = candidates.get(1);
            var second = new Hit("6", 1, "second-fragment");
            var first = new Hit("6", 0, "digest");
            when(other.binding()).thenReturn(binding);
            when(other.ordinal()).thenReturn(1);
            when(corpus.basis(SOURCE, second)).thenReturn(other);
            when(models.retrieve(any(), anyString(), anyList(), anyInt()))
                    .thenReturn(scenario.endsWith("reversed") ? List.of(second, first) : List.of(first, second));
        }
        var tables = deliveryTable(
                "biz_a",
                11,
                new Column(13, 13, amount.column(), "int", false, "", 2),
                new Column(14, 14, field.column(), "varchar", false, "", 3));
        var mapper = JsonMapper.builder().build();
        for (int i = 0; i < candidates.size(); i++) {
            // 两份候选针对同一物理指标，字段解释从正式确认的映射读取。
            var basis = candidates.get(i);
            var fixedValue = i == 0 ? firstValue : otherValue;
            var fixed = i == 0 && unlimited ? "[]" : "[{\"fieldId\":\"14\",\"value\":\"" + fixedValue + "\"}]";
            var metric = new GovernanceFactVO(
                    new GovernanceTargetVO("11", "METRIC", "20"),
                    "30",
                    1,
                    "11",
                    "订单金额",
                    mapper.readTree(
                            """
                            {"rule":"SUM(deliveries.amount)","metricRules":{"dateMode":"NONE",
                             "fixedFilters":%s,"unitMode":"FIXED","unit":"元"}}
                            """
                                    .formatted(fixed)),
                    List.of(new GovernanceTargetVO("11", "COLUMN", "14")));
            var mapping = sku
                    ? "{}"
                    : """
                    {"valueMappings":[{"code":"PAID","meaning":"已支付"},{"code":"UNPAID","meaning":"未支付"}]}
                    """;
            var column = new GovernanceFactVO(
                    new GovernanceTargetVO("11", "COLUMN", "14"),
                    "40",
                    1,
                    "11",
                    sku ? "SKU 编码" : "支付状态",
                    mapper.readTree(mapping),
                    List.of());
            when(basis.tables()).thenReturn(tables);
            when(basis.labels()).thenReturn(Map.of(amount, "订单金额", field, column.getLabel()));
            when(basis.fields()).thenReturn(Map.of("14", field));
            when(basis.facts()).thenReturn(Map.of("METRIC:20", metric, "COLUMN:14", column));
            when(basis.fact("COLUMN", 14)).thenReturn(column);
            when(basis.text()).thenReturn("");
        }
        // 真实规划有时重复用户的排除条件，实际 SQL 仍只采用独立绑定的方向和编码。
        var filters = "only-omit".equals(scenario)
                ? List.<Condition>of()
                : "exclude".equals(scenario)
                        ? List.of(new Condition(field, "已支付", true))
                        : List.of(new Condition(field, firstValue));
        when(row.question()).thenReturn(question);
        when(models.understand(any(), eq(31L), anyInt(), eq(question), any()))
                .thenReturn(new Intent(question, terms, false));
        if (amended) {
            // 同一轮保留原问题回执，最新范围只从补充节点取得。
            when(row.supplement()).thenReturn(correction);
            when(models.understandSupplement(
                            any(), eq(31L), anyInt(), eq(correction), any(), isNull(), eq(question), isNull(), any()))
                    .thenReturn(new Intent(correction, plannedTerms, false));
        }
        if (collated) {
            // 源端实际比较规则视两个不同大小写的参数为同值。
            var equivalent = new TextPair("paid", "PAID");
            when(jdbc.compareText(eq(candidates.get(0)), eq(field), eq(List.of(equivalent)), anyInt()))
                    .thenReturn(Map.of(equivalent, true));
        }
        when(models.plan(
                        any(),
                        anyLong(),
                        anyInt(),
                        anyString(),
                        anyList(),
                        anyList(),
                        any(),
                        argThat(intent -> plannedTerms.equals(intent.conditions()))))
                .thenReturn(new Plan("READY", null, "6", "SUM", "订单金额", null, List.of(amount), filters));
        when(jdbc.compile(any(), any())).thenAnswer(call -> {
            // 检查真实编译器生成的实际绑定，而非只看模型返回形状。
            return new QuerySql().compile(call.getArgument(0), call.getArgument(1), false, "logistics");
        });
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), any(), any()))
                .thenReturn("DENY");
        when(requests.waitForAnswer(id, 2, "有多个已发布的统计口径，你想查哪个范围？")).thenReturn(1);
        when(requests.waitForAnswer(id, 2, "你想包含或排除哪些业务范围？")).thenReturn(1);

        if (clipped || unlimited || sameRelease) {
            var prompt = clipped ? "你想包含或排除哪些业务范围？" : "有多个已发布的统计口径，你想查哪个范围？";
            decision("route", new QueryModels.Resolution(QueryModels.Next.WAIT, null, prompt, null, false, List.of()));
        } else {
            var selectedId = negated || sku || amended ? "7" : "6";
            var actualFilters = negated ? List.of(requested, new Condition(field, otherValue)) : List.of(requested);
            var bound = new Plan("READY", null, selectedId, "SUM", "订单金额", null, List.of(amount), actualFilters);
            decision(
                    "bind",
                    new QueryModels.Resolution(QueryModels.Next.READY, bound, null, null, false, List.of(requested)));
        }
        worker.work();

        if (clipped) {
            // 截掉否定词的片段不满足完整原话核对，编译器不接收其相反口径。
            verify(requests).waitForAnswer(id, 2, "你想包含或排除哪些业务范围？");
            verify(jdbc, never()).compile(any(), any());
        } else if (unlimited || sameRelease) {
            // 模型复述任何发布的条件都不构成用户限定，必须停在选择口径前。
            verify(requests).waitForAnswer(id, 2, "有多个已发布的统计口径，你想查哪个范围？");
            verify(models, never()).check(any(), eq("semantic"), anyLong(), anyInt(), any(), any(), any());
        } else {
            // 成功选路的复核输入必须带方向、确切绑定值和不采用另一候选的原因。
            var review = ArgumentCaptor.forClass(SelectionReview.class);
            var actual = ArgumentCaptor.forClass(QueryModels.Review.class);
            verify(models).check(any(), eq("semantic"), anyLong(), anyInt(), actual.capture(), review.capture(), any());
            var selected = negated || sku || amended ? "7" : "6";
            assertThat(actual.getValue().plan().binding()).isEqualTo(selected);
            assertThat(actual.getValue().plan().filters()).contains(requested);
            assertThat(actual.getValue().question()).isEqualTo(amended ? question + "\n补充：" + correction : question);
            assertThat(review.getValue().terms()).isEqualTo(plannedTerms);
            assertThat(review.getValue().conditions()).containsExactly(requested);
            // 绑定后的语义复核只能引用实际编译的片段、参数及物理身份。
            var proof = review.getValue().selected();
            assertThat(proof.snippet().getBinding()).isEqualTo(selected);
            assertThat(proof.columns()).anyMatch(identity -> identity.field().equals(field));
            assertThat(proof.observedPlan()).isEqualTo(actual.getValue().plan());
        }
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
    }

    /**
     * 同一轮召回两份已获准发布，它们的原始物理输入一致。
     */
    private List<QueryCorpus.Basis> crossBindingCandidates() {
        var first = new Hit("6", 0, "digest");
        var second = new Hit("7", 0, "another-document");
        var chosen = corpus.basis(SOURCE, first);
        var sibling = mock(QueryCorpus.Basis.class);
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(7L);
        when(binding.title()).thenReturn("另一有效发布");
        when(sibling.binding()).thenReturn(binding);
        when(sibling.labels()).thenReturn(Map.of(label, "线路"));
        when(sibling.source()).thenReturn(source);
        when(sibling.snippet()).thenReturn(new QueryEvidenceSnippetDTO("7", "另一有效发布", Map.of(), List.of()));
        when(chosen.tables()).thenReturn(deliveryTable("biz_a", 11));
        when(sibling.tables()).thenReturn(deliveryTable("biz_a", 11));
        when(corpus.bindings(SOURCE)).thenReturn(List.of(BINDING, 7L));
        when(corpus.basis(SOURCE, second)).thenReturn(sibling);
        when(models.retrieve(any(), anyString(), anyList(), anyInt())).thenReturn(List.of(first, second));
        return List.of(chosen, sibling);
    }

    /**
     * 模拟相同输出及筛选的两个编译产物，保留实际对象和连接键区别。
     */
    private Compiled crossBindingCompiled(List<QueryUsage.ObjectRef> objects, Set<Set<Field>> keys, String unit) {
        var usage = new QueryUsage(1, List.of(), objects, List.of(), List.of());
        return new Compiled(
                "SELECT route", List.of(), data.getColumns(), List.of(label), unit, "", false, null, usage, keys);
    }

    /**
     * 指定表没有可用依据时，即使另一模式的同名表完整也不能派发。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "查询 biz_a.deliveries 的线路",
                "查biz_a.deliveries的线路",
                "查询unknown_schema.deliveries里的线路",
                "请看\"未召回\".\"deliveries\"的数据"
            })
    void neverSubstitutesAnotherTableForAnUnavailableQualifiedTable(String question) throws SQLException {
        ready();
        var bases = rerankPhysicalTables("biz_b", 21, true, false);
        when(row.question()).thenReturn(question);
        when(jdbc.compile(bases.get(0), plan)).thenThrow(QueryFailure.knowledge());
        when(corpus.targetedScope(eq(SOURCE), eq(List.of(BINDING)), anyList(), any()))
                .thenThrow(QueryFailure.knowledge());

        targetTable("not_authorized", "deliveries");
        worker.work();

        verify(requests)
                .stop(
                        id,
                        2,
                        "KNOWLEDGE_INSUFFICIENT",
                        "NOT_SUBMITTED",
                        "INSUFFICIENT_KNOWLEDGE",
                        new QueryOutput().signature(List.of()),
                        null);
        verify(requests, never()).permit(any());
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
    }

    /**
     * 表名只由原话和已核验目录决定，即使模型编译到不同名的表也不能派发。
     */
    @ParameterizedTest
    @ValueSource(strings = {"recalled", "missing", "supplement", "related-table"})
    void neverUsesAnotherLogicalTableForAnExplicitlyQualifiedRequest(String scenario) throws SQLException {
        ready();
        boolean clarified = "supplement".equals(scenario);
        var bases = rerankPhysicalTables("biz_b", 21, true, clarified);
        if (!"missing".equals(scenario)) {
            // 正确表在召回结果中，但模型选择另一表的投影，匹配时会排除它。
            var requested = new Field("receipts", "route");
            var object = new ObjectRef("logistics", "biz_a", "receipts", "TABLE", null, null, null);
            var structure = new Structure(object, List.of(), List.of(), List.of(), List.of());
            var observation = new Observation(31, 1, 1L, 31L, null, null, null, structure, null);
            var column = new Column(32, 32, requested.column(), "character varying", false, "", 1);
            var entry = new GovernanceCatalog.Entry(31, 1, false, observation, List.of(column));
            var table = new QueryCorpus.Table(entry, Map.of(requested.column(), "线路"));
            if ("related-table".equals(scenario)) {
                // 即使片段也确认 B 表，实际计划仍必须使用用户指定的 A 表。
                var related = bases.get(1).tables().get(label.table());
                when(bases.get(0).tables()).thenReturn(Map.of(requested.table(), table, label.table(), related));
                when(bases.get(0).labels()).thenReturn(Map.of(requested, "线路", label, "线路"));
            } else {
                // 仅 A 表属于本次规划输入。
                when(bases.get(0).tables()).thenReturn(Map.of(requested.table(), table));
                when(bases.get(0).labels()).thenReturn(Map.of(requested, "线路"));
            }
        }
        if (clarified) {
            // 澄清中的明确表名取代原提问选择。
            when(row.question()).thenReturn("查询 biz_b.deliveries 的线路");
            when(row.clarificationCommand()).thenReturn("clarified-command");
            when(row.supplement()).thenReturn("查biz_a.receipts的线路");
        } else {
            // 准确表或整份目录缺失都不能执行模型选出的另一张表。
            when(row.question()).thenReturn("查 biz_a.receipts 的线路");
        }
        boolean missing = "missing".equals(scenario);
        if (missing) {
            // 只有定向补查仍缺少指定表时才结算知识不足。
            when(corpus.targetedScope(eq(SOURCE), eq(List.of(BINDING)), anyList(), any()))
                    .thenThrow(QueryFailure.knowledge());
        }

        targetTable("biz_a", "receipts");
        worker.work();

        verify(requests)
                .stop(
                        id,
                        2,
                        missing ? "KNOWLEDGE_INSUFFICIENT" : "TECHNICAL_FAILURE",
                        "NOT_SUBMITTED",
                        missing ? "INSUFFICIENT_KNOWLEDGE" : "QUERY_PLAN_TARGET_MISMATCH",
                        new QueryOutput().signature(List.of()),
                        null);
        if (missing) {
            // 没有依据时不调用规划模型猜测表名。
            verify(models, never())
                    .plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull());
        } else {
            // 验证模型只收到已限定过的依据，而且错误没有导致重复规划。
            var snippet = bases.get(0).snippet();
            verify(models)
                    .plan(any(), anyLong(), anyInt(), anyString(), eq(List.of(snippet)), anyList(), any(), isNull());
        }
        verify(models, never()).check(any(), anyString(), anyLong(), anyInt(), any(), isNull(), isNull());
        verify(requests, never()).permit(any());
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
    }

    /**
     * 首轮单独召回异表或完全空召回时，补查后用原指定表完成正式执行。
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void findsTheRequestedTableBeforePlanningWhenVectorRecallMissesIt(boolean emptyRecall) throws SQLException {
        ready();
        var bases = rerankPhysicalTables("biz_b", 21, true, false);
        var first = bases.get(0);
        var second = bases.get(1);
        List<Hit> hits = emptyRecall ? List.of() : List.of(new Hit("6", 1, "another-digest"));
        List<QueryCorpus.Basis> recalled = emptyRecall ? List.of() : List.of(second);
        var question = "查biz_a.deliveries的线路";
        when(row.question()).thenReturn(question);
        when(models.retrieve(any(), anyString(), anyList(), anyInt())).thenReturn(hits);
        when(corpus.targetedScope(eq(SOURCE), eq(List.of(BINDING)), eq(recalled), any()))
                .thenReturn(new Scope(List.of(first), Set.of("11")));
        var captured = record("FINALIZING");
        delivered(captured);
        when(captured.state()).thenReturn("FINALIZING");
        when(requests.permit(any())).thenReturn(1);
        doAnswer(call -> {
                    // 走真实许可回调，返回合成业务行。
                    call.<Consumer<Session>>getArgument(3).accept(new Session("fixture", 9, null, "do-query-fixture"));
                    call.<Predicate<QueryDataVO>>getArgument(4).test(data);
                    return null;
                })
                .when(jdbc)
                .execute(eq(source), anyString(), any(), any(), any());
        when(requests.capture(eq(id), anyString(), anyString())).thenAnswer(call -> {
            // 按已捕获状态校验最终交付。
            when(requests.get(id)).thenReturn(captured);
            return 1;
        });
        when(requests.deliver(id, 2)).thenReturn(1);

        targetTable("biz_a", "deliveries");
        worker.work();

        var snippet = first.snippet();
        var order = inOrder(models, corpus, requests, jdbc);
        order.verify(models).retrieve(any(), anyString(), anyList(), anyInt());
        order.verify(corpus).targetedScope(eq(SOURCE), eq(List.of(BINDING)), eq(recalled), any());
        order.verify(models)
                .plan(any(), anyLong(), anyInt(), anyString(), eq(List.of(snippet)), anyList(), any(), isNull());
        var execution = ArgumentCaptor.forClass(Compiled.class);
        order.verify(jdbc).execute(eq(source), anyString(), execution.capture(), any(), any());
        assertThat(execution.getValue().sql()).contains("FROM \"biz_a\".\"deliveries\"");
        verify(models, never()).rerank(any(), anyLong(), anyInt(), anyString(), anyList());
        verify(requests).permit(any());
        verify(requests).deliver(id, 2);
    }

    /**
     * 使用同一发布的两份目录引用，通过实际 SQL 编译器确认各自使用的物理对象。
     */
    private List<QueryCorpus.Basis> rerankPhysicalTables(
            String secondSchema, long secondId, boolean reverse, boolean clarified) {
        var hits = rerankCandidates();
        var first = corpus.basis(SOURCE, hits.get(0));
        var second = corpus.basis(SOURCE, hits.get(1));
        var binding = first.binding();
        when(second.binding()).thenReturn(binding);
        when(second.source()).thenReturn(source);
        when(second.labels()).thenReturn(Map.of(label, "线路"));
        when(first.tables()).thenReturn(deliveryTable("biz_a", 11));
        when(second.tables()).thenReturn(deliveryTable(secondSchema, secondId));
        var compiler = new QuerySql();
        when(jdbc.compile(eq(first), any()))
                .thenAnswer(call -> compiler.compile(first, call.getArgument(1), false, "logistics"));
        when(jdbc.compile(eq(second), any()))
                .thenAnswer(call -> compiler.compile(second, call.getArgument(1), false, "logistics"));
        when(models.rerank(any(), eq(51L), anyInt(), anyString(), anyList()))
                .thenReturn(new RerankOrder(reverse ? List.of(1, 0) : List.of(0, 1)));
        when(requests.freezeDecision(eq(id), eq(2), eq(clarified ? "$.clarifiedRerank" : "$.rerank"), anyString()))
                .thenReturn(1);
        return List.of(first, second);
    }

    /**
     * 创建带线路字段的物理表，根据场景补充目录中的其他列。
     */
    private Map<String, QueryCorpus.Table> deliveryTable(String schema, long id, Column... extraColumns) {
        var ref = new ObjectRef("logistics", schema, "deliveries", "TABLE", null, null, null);
        var structure = new Structure(ref, List.of(), List.of(), List.of(), List.of());
        var observation = new Observation(id, 1, 1L, id, null, null, null, structure, null);
        var columns =
                new ArrayList<>(List.of(new Column(id + 1, id + 1, label.column(), "character varying", false, "", 1)));
        columns.addAll(List.of(extraColumns));
        var entry = new GovernanceCatalog.Entry(id, 1, false, observation, columns);
        return Map.of(label.table(), new QueryCorpus.Table(entry, Map.of(label.column(), "线路")));
    }

    /**
     * 模拟上轮通过等值筛选记录日期的计划，同名表的两列在目录中具有不同原生类型。
     */
    private Plan historicalDeliveryDates(List<QueryCorpus.Basis> bases) {
        var business = new Field(label.table(), "business_date");
        var arrival = new Field(label.table(), "arrival_date");
        var labels = Map.of(label, "线路", business, "业务日", arrival, "入库日");
        when(bases.get(0).labels()).thenReturn(labels);
        when(bases.get(1).labels()).thenReturn(labels);
        var firstTable = deliveryTable(
                "biz_a",
                11,
                new Column(13, 13, business.column(), "date", false, "", 2),
                new Column(14, 14, arrival.column(), "character varying", false, "", 3));
        var secondTable = deliveryTable(
                "biz_b",
                21,
                new Column(23, 23, business.column(), "character varying", false, "", 2),
                new Column(24, 24, arrival.column(), "date", false, "", 3));
        when(bases.get(0).tables()).thenReturn(firstTable);
        when(bases.get(1).tables()).thenReturn(secondTable);
        var previous = new Plan(
                "READY",
                null,
                "6",
                "VALUES",
                null,
                null,
                List.of(label),
                List.of(new Condition(business, "2026-11-20"), new Condition(arrival, "2026-11-21")));
        historicalExecution(bases.get(0), previous);
        return previous;
    }

    /**
     * 历史计划与执行血缘由相同目录和实际编译器生成。
     */
    private void historicalExecution(QueryCorpus.Basis original, Plan previous) {
        var turn = new MemoryTurn("old-with-typed-date", "查询线路", null, previous);
        var memory = new Memory(time.toInstant(ZoneOffset.UTC).toString(), List.of(turn), List.of());
        var usage =
                new QuerySql().compile(original, previous, false, "logistics").usage();
        when(context.capture(eq(row), anyString())).thenReturn(memory);
        when(context.executionUsage(eq(row), anyString(), eq(turn))).thenReturn(usage);
    }

    /**
     * 不同业务维度共用历史继承和原轮澄清，完整重问与追问使用相同逐日口径。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "history",
                "business-name-history",
                "business-name-supplement-history",
                "answer",
                "product-history",
                "product-answer",
                "product-unaliased-answer",
                "full",
                "full-iso",
                "missing",
                "no-lineage",
                "expired-before-dispatch",
                "unknown-answer",
                "other-ambiguity",
                "resolved-ambiguity-answer",
                "unresolved-ambiguity-answer"
            })
    void preservesReferencedDimensionAndDayRange(String scenario) throws Exception {
        ready();
        var basis = corpus.basis(SOURCE, new Hit("6", 0, "digest"));
        boolean product = scenario.startsWith("product-");
        var dimension = product ? "产品" : "区域";
        var answer = product ? "原味燕麦奶" : "装配区";
        // 正式治理记录可以只有业务名称，物理列、说明和查询别名均不同。
        boolean businessName = scenario.startsWith("business-name-");
        // 只返回测试已授权的原候选，使用资格独立按原回执核验。
        when(corpus.retainHistory(anyLong(), anyList(), anyList(), any())).thenAnswer(call -> call.getArgument(2));
        var alias = businessName || "product-unaliased-answer".equals(scenario) ? "" : dimension;
        var clarification = "请补充要查询的" + dimension + "。";
        var amount = new Field("deliveries", "amount");
        var day = new Field("deliveries", "business_date");
        var region = new Field("deliveries", product ? "product_code" : "region_code");
        var shift = new Field("deliveries", "shift");
        var filter = new Condition(region, "ASSEMBLY");
        var tables = deliveryTable(
                "biz_a",
                11,
                new Column(13, 13, amount.column(), "decimal(12,2)", false, "", 2),
                new Column(14, 14, day.column(), "date", false, "", 3),
                new Column(15, 15, region.column(), "varchar(20)", false, "", 4),
                new Column(16, 16, shift.column(), "varchar(20)", false, "", 5));
        var mapper = JsonMapper.builder().build();
        var metric = new GovernanceFactVO(
                new GovernanceTargetVO("11", "METRIC", "20"),
                "30",
                1,
                "11",
                "净能耗",
                mapper.readTree(
                        """
                        {"rule":"SUM(deliveries.amount)","metricRules":{"dateMode":"BUSINESS_DAY", "dateFieldId":"14",
                        "fixedFilters":[],"unitMode":"FIXED","unit":"kWh"}}
                        """),
                List.of(new GovernanceTargetVO("11", "COLUMN", "13"), new GovernanceTargetVO("11", "COLUMN", "14")));
        var regionFact = new GovernanceFactVO(
                new GovernanceTargetVO("11", "COLUMN", "15"),
                "40",
                1,
                "11",
                dimension + "编码",
                mapper.readTree(
                        """
                        {"queryAliases":"%s","businessName":"%s","valueMappings":[{"code":"ASSEMBLY","meaning":"%s"}]}
                        """
                                .formatted(alias, businessName ? dimension : "", answer)),
                List.of());
        when(basis.tables()).thenReturn(tables);
        when(basis.fields()).thenReturn(Map.of("13", amount, "14", day, "15", region, "16", shift));
        when(basis.labels()).thenReturn(Map.of(amount, "净能耗", day, "业务日期", region, dimension + "编码", shift, "班次"));
        when(basis.facts()).thenReturn(Map.of("METRIC:20", metric, "COLUMN:15", regionFact));
        when(basis.fact("COLUMN", 15)).thenReturn(regionFact);

        var start = LocalDate.of(2026, 11, 17);
        var end = LocalDate.of(2026, 11, 20);
        var trend = new TimeSelection(day, "TREND", start.toString(), end.toString(), false);
        boolean resolvedAmbiguity = "resolved-ambiguity-answer".equals(scenario);
        boolean unresolvedAmbiguity = "unresolved-ambiguity-answer".equals(scenario);
        var expectedFilters = resolvedAmbiguity ? List.of(new Condition(shift, "白班"), filter) : List.of(filter);
        var expected = new Plan("READY", null, "6", "SUM", "净能耗", "kWh", List.of(amount), expectedFilters, trend);
        var compiler = new QuerySql();
        var expectedSql = compiler.compile(basis, expected, false, "logistics");
        boolean full = scenario.startsWith("full");
        var dates = "full-iso".equals(scenario) ? "2026-11-17 至 2026-11-20" : "2026 年 11 月 17 日到 20 日";
        boolean otherAmbiguity = "other-ambiguity".equals(scenario) || resolvedAmbiguity || unresolvedAmbiguity;
        boolean expiredBeforeDispatch = "expired-before-dispatch".equals(scenario);
        var question = (full ? answer : "同一个" + dimension) + "，" + dates + "的逐日净能耗呢？用折线图展示。"
                + (otherAmbiguity ? "白班或夜班。" : "");
        when(row.question()).thenReturn(question);
        when(models.understand(any(), eq(31L), anyInt(), eq(question), any()))
                .thenReturn(
                        full
                                ? new Intent(question)
                                : new Intent(
                                        question,
                                        List.of(),
                                        otherAmbiguity,
                                        otherAmbiguity ? "SCOPE" : null,
                                        dimension));
        if (scenario.endsWith("history") || "no-lineage".equals(scenario) || otherAmbiguity || expiredBeforeDispatch) {
            // 旧日期和旧班次不属于本轮回指的维度。
            var previous = compiler.withTime(
                    expected,
                    List.of(filter, new Condition(shift, "DAY")),
                    new TimeSelection(day, "DAY", end.toString(), end.toString(), false));
            historicalExecution(basis, previous);
            if ("no-lineage".equals(scenario)) {
                // 原记录缺少可核验的血缘时，不凭模型回执猜业务维度。
                when(context.executionUsage(eq(row), anyString(), any())).thenReturn(null);
            }
            if (expiredBeforeDispatch) {
                // 理解阶段仍可读取，派发时历史已失效。
                var usage =
                        compiler.compile(basis, previous, false, "logistics").usage();
                when(context.executionUsage(eq(row), anyString(), any())).thenReturn(usage, usage, (QueryUsage) null);
            }
        }
        if ("business-name-supplement-history".equals(scenario)) {
            // 反馈复验已带入原补充，没有重新向复验人发出澄清。
            when(row.supplement()).thenReturn(answer);
            var term = new RequestedTerm(answer, answer, null, "INCLUDE", null, "REPLACE", answer);
            when(models.understandSupplement(
                            any(), eq(31L), anyInt(), eq(answer), any(), isNull(), eq(question), isNull(), any()))
                    .thenReturn(new Intent(answer, List.of(term.from("SUPPLEMENT")), false, null, dimension, null));
        }
        if (scenario.endsWith("answer")) {
            // 只给取值的答复由实际澄清问题帮助识别。
            var supplied = otherAmbiguity ? "班次为白班" : "unknown-answer".equals(scenario) ? "未知值" : answer;
            var livePrompt = otherAmbiguity ? "你想包含或排除哪些业务范围？" : clarification;
            var term = otherAmbiguity
                    ? new RequestedTerm(supplied, "白班", "班次", "INCLUDE", null, "APPEND")
                    : new RequestedTerm(supplied, supplied, null, "INCLUDE", null, "APPEND");
            when(row.clarificationCommand()).thenReturn("clarified-command");
            when(row.clarification()).thenReturn(livePrompt);
            when(row.supplement()).thenReturn(supplied);
            when(models.understandSupplement(
                            any(),
                            eq(31L),
                            anyInt(),
                            eq(supplied),
                            any(),
                            eq(livePrompt),
                            eq(question),
                            isNull(),
                            any()))
                    .thenReturn(new Intent(
                            supplied,
                            List.of(term.from("SUPPLEMENT")),
                            unresolvedAmbiguity,
                            unresolvedAmbiguity ? "SCOPE" : null,
                            dimension,
                            resolvedAmbiguity));
        }
        boolean mustAsk =
                "missing".equals(scenario) || "no-lineage".equals(scenario) || otherAmbiguity && !resolvedAmbiguity;
        var waitingPrompt = otherAmbiguity ? "你想包含或排除哪些业务范围？" : clarification;
        when(requests.waitForAnswer(id, 2, waitingPrompt)).thenReturn(1);
        var proposed = compiler.withTime(
                expected,
                full ? List.of(filter) : List.of(new Condition(region, "WRONG")),
                "full-iso".equals(scenario)
                        ? trend
                        : new TimeSelection(day, "DAY", start.toString(), start.toString(), false));
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(proposed);
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), any(Intent.class)))
                .thenReturn(proposed);
        when(models.check(any(), eq("semantic"), anyLong(), anyInt(), any(), any(), any()))
                .thenReturn("ALLOW");
        when(jdbc.compile(eq(basis), any())).thenAnswer(call -> {
            // 使用真实编译器核对边界和 SQL，模型给错的区域及单日都不得进入派发。
            var compiled = compiler.compile(basis, call.getArgument(1), false, "logistics");
            assertThat(compiled.sql()).isEqualTo(expectedSql.sql()).contains("BETWEEN ? AND ?", "GROUP BY");
            assertThat(compiled.parameters()).containsExactlyElementsOf(expectedSql.parameters());
            assertThat(compiled.parameters()).contains(start, end, "ASSEMBLY").doesNotContain("DAY", "WRONG");
            assertThat(compiled.series().getStart()).isEqualTo(start.toString());
            assertThat(compiled.series().getEnd()).isEqualTo(end.toString());
            return compiled;
        });
        var captured = record("FINALIZING");
        delivered(captured);
        when(captured.state()).thenReturn("FINALIZING");
        doAnswer(call -> {
                    // 使用真实派发许可及原轮次的捕获回调，源端返回合成结果。
                    call.<Consumer<Session>>getArgument(3).accept(new Session("fixture", 9, null, "do-query-fixture"));
                    call.<Predicate<QueryDataVO>>getArgument(4).test(data);
                    return null;
                })
                .when(jdbc)
                .execute(eq(source), anyString(), any(), any(), any());
        when(requests.permit(any())).thenReturn(1);
        when(requests.capture(eq(id), anyString(), anyString())).thenAnswer(call -> {
            // 捕获和交付继续使用原请求编号。
            when(requests.get(id)).thenReturn(captured);
            return 1;
        });
        when(requests.deliver(id, 2)).thenReturn(1);

        if (mustAsk || "unknown-answer".equals(scenario) || "product-unaliased-answer".equals(scenario)) {
            decision(
                    "route",
                    new QueryModels.Resolution(QueryModels.Next.WAIT, null, waitingPrompt, null, false, List.of()));
        } else {
            decision(
                    "bind",
                    new QueryModels.Resolution(
                            QueryModels.Next.READY,
                            expected,
                            null,
                            scenario.endsWith("history") || expiredBeforeDispatch || resolvedAmbiguity
                                    ? "old-with-typed-date"
                                    : null,
                            false,
                            expected.filters()));
        }
        worker.work();

        if (expiredBeforeDispatch) {
            // 原计划可以编译，派发锁内的核验必须阻止实际执行许可。
            verify(jdbc).compile(eq(basis), any());
            verify(requests, never()).permit(any());
            verify(requests, never()).deliver(anyString(), anyInt());
            return;
        }
        if (mustAsk || "unknown-answer".equals(scenario) || "product-unaliased-answer".equals(scenario)) {
            // 维度缺失、取值未知或还有独立歧义时不得派发扩大范围的 SQL。
            if (mustAsk) {
                verify(requests).waitForAnswer(id, 2, waitingPrompt);
            }
            verify(requests, never()).permit(any());
            verify(jdbc, never()).compile(any(), any());
            return;
        }
        verify(requests)
                .permit(argThat(permit -> permit.id().equals(id)
                        && (!scenario.endsWith("history") || permit.usageRefs().contains("old-with-typed-date"))));
        verify(requests).deliver(id, 2);
        verify(jdbc)
                .compile(
                        eq(basis),
                        argThat(candidate -> candidate.time().equals(trend)
                                && candidate.filters().equals(expectedFilters)));
        if (!full) {
            // 模型拿到明确的业务维度，同时保留原问的指标、日期和图表要求。
            verify(models)
                    .plan(
                            any(),
                            anyLong(),
                            anyInt(),
                            argThat(input -> input.contains("净能耗") && input.contains("折线图")),
                            anyList(),
                            anyList(),
                            any(),
                            any(Intent.class));
        }
    }

    /**
     * 双日期历史在首个片段缺一列时仍应澄清，候选顺序不能决定要调整的日期。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void clarifiesAmbiguousHistoricalDateEvenWithAnIncompleteFragment(boolean partialFirst) throws SQLException {
        ready();
        var hits = rerankCandidates();
        var complete = corpus.basis(SOURCE, hits.get(0));
        var partial = corpus.basis(SOURCE, hits.get(1));
        var businessDate = new Field("deliveries", "business_date");
        var arrivalDate = new Field("deliveries", "arrival_date");
        var tables = deliveryTable(
                "biz_a",
                11,
                new Column(13, 13, businessDate.column(), "date", false, "", 2),
                new Column(14, 14, arrivalDate.column(), "date", false, "", 3));
        var binding = complete.binding();
        when(partial.binding()).thenReturn(binding);
        when(complete.tables()).thenReturn(tables);
        when(partial.tables()).thenReturn(tables);
        when(complete.labels()).thenReturn(Map.of(label, "线路", businessDate, "业务日", arrivalDate, "入库日"));
        when(partial.labels()).thenReturn(Map.of(label, "线路", businessDate, "业务日"));
        var oldPlan = new Plan(
                "READY",
                null,
                "6",
                "VALUES",
                null,
                null,
                List.of(label),
                List.of(new Condition(businessDate, "2026-11-20"), new Condition(arrivalDate, "2026-11-21")));
        historicalExecution(complete, oldPlan);
        var question = "那前一天呢？";
        var clarification = "上一轮无法确定要调整的日期条件。请说明要调整哪一列，如有新日期请一并给出。";
        when(row.question()).thenReturn(question);
        var order = partialFirst ? List.of(1, 0) : List.of(0, 1);
        when(models.rerank(any(), eq(51L), anyInt(), anyString(), anyList())).thenReturn(new RerankOrder(order));
        when(requests.freezeDecision(eq(id), eq(2), eq("$.rerank"), anyString()))
                .thenReturn(1);
        when(requests.waitForAnswer(id, 2, clarification)).thenReturn(1);

        decision(
                "route",
                new QueryModels.Resolution(QueryModels.Next.WAIT, null, clarification, null, false, List.of()));
        worker.work();

        verify(requests).waitForAnswer(id, 2, clarification);
        verify(jdbc, never()).compile(any(), any());
        verify(requests, never()).permit(any());
    }

    /**
     * 使用同源两段已批准正文替换默认单条召回。
     */
    private List<Hit> rerankCandidates() {
        var first = new Hit("6", 0, "digest");
        var second = new Hit("6", 1, "another-digest");
        var initial = corpus.basis(SOURCE, first);
        var alternate = mock(QueryCorpus.Basis.class);
        when(initial.text()).thenReturn("第一段");
        when(alternate.text()).thenReturn("第二段");
        when(alternate.snippet()).thenReturn(new QueryEvidenceSnippetDTO("6", "第二段", Map.of(), List.of()));
        when(corpus.basis(SOURCE, second)).thenReturn(alternate);
        var hits = List.of(first, second);
        when(models.retrieve(any(), anyString(), anyList(), anyInt())).thenReturn(hits);
        when(models.rerankRevision()).thenReturn(51L);
        return hits;
    }

    /**
     * 新轮次缺少问题理解模型时停止，避免跳过该步骤或借用其他模型。
     */
    @Test
    void stopsBeforeRetrievalWhenIntentModelIsUnassigned() throws SQLException {
        ready();
        when(models.revision("intent")).thenThrow(QueryFailure.modelUnavailable());

        worker.work();

        verify(models, never()).understand(any(), anyLong(), anyInt(), anyString(), any());
        verify(models, never()).retrieve(any(), anyString(), anyList(), anyInt());
        verify(requests, never()).permit(any());
    }

    /**
     * 已知的复合运算没有合法执行计划时，模型即使给出可读字段也不能偷换为单项结果。
     */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "当月所有下单记录中，后来被取消的占几成？看2026年11月。|TENTHS|1 成",
                "取消订单占全部订单的百分之几？|PERCENT|百分比",
                "卖出的商品件数除以付款成功的订单笔数，结果是多少？|DIVISION|分母",
                "平均每个工单消耗多少材料？|AVERAGE|平均",
                "各设备的平均温度，按运行时间加权|AVERAGE|平均",
                "每段工时乘以该段费率再求和|PRODUCT|乘积",
                "完成的工单数和维修总时长分别是多少？|PARALLEL|分别提问"
            })
    void neverReturnsOnlyOneOperand(String question, String kind, String detail) throws SQLException {
        ready();
        when(row.question()).thenReturn(question);
        // 运算缺口由 Python 判定，Java 只校验终态、只读派发和公开文案。
        String code = "UNSUPPORTED_" + kind;
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(new Plan(code, null, null, null, null, null, List.of(), List.of()));
        worker.work();
        verify(requests)
                .stop(
                        id,
                        2,
                        "KNOWLEDGE_INSUFFICIENT",
                        "NOT_SUBMITTED",
                        code,
                        new QueryOutput().signature(List.of()),
                        null);
        verify(requests, never()).permit(any());
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
        // 回看时只公开固定原因，不回显用户条件或模型响应。
        when(row.state()).thenReturn("KNOWLEDGE_INSUFFICIENT");
        when(row.failureCode()).thenReturn(code);
        assertThat(service.read(id).getFailureDetail()).contains(detail).doesNotContain(question);
    }

    /**
     * 各规划判定必须转成封闭的任务状态，并且不能触发 JDBC。
     */
    @ParameterizedTest
    @CsvSource({
        "DENIED,PERMISSION_DENIED",
        "NO_KNOWLEDGE,KNOWLEDGE_INSUFFICIENT",
        "OUT_OF_SCOPE,OUT_OF_SCOPE",
        "UNRECOGNIZED,TECHNICAL_FAILURE"
    })
    void rejectsNonExecutablePlan(String decision, String state) throws SQLException {
        ready();
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(new Plan(decision, null, null, null, null, null, List.of(), List.of()));
        worker.work();
        verify(requests)
                .stop(
                        id,
                        2,
                        state,
                        "NOT_SUBMITTED",
                        "NO_KNOWLEDGE".equals(decision) ? "QUERY_DOCUMENT_GAP" : diagnostic(state),
                        new QueryOutput().signature(List.of()),
                        null);
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
    }

    /**
     * 请求明确但没有合适口径时，按真实边界结案，禁止重复追问或提交 SQL。
     */
    @Test
    void preservesScopeGapWithoutRepeatingQuestion() throws SQLException {
        ready();
        var reason = "MISSING_SHARE_UNION";
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(new Plan(reason, null, null, null, null, null, List.of(), List.of()));
        worker.work();
        verify(requests)
                .stop(
                        id,
                        2,
                        "KNOWLEDGE_INSUFFICIENT",
                        "NOT_SUBMITTED",
                        reason,
                        new QueryOutput().signature(List.of()),
                        null);
        verify(requests, never()).waitForAnswer(anyString(), anyInt(), anyString());
        verify(requests, never()).permit(any());
        when(row.state()).thenReturn("KNOWLEDGE_INSUFFICIENT");
        when(row.failureCode()).thenReturn(reason);
        assertThat(service.read(id).getFailureDetail()).contains("多个取值").doesNotContain(reason);
    }

    /**
     * 只用匹配已确认公式的指标和实际缺失依赖生成入队指纹。
     */
    @ParameterizedTest
    @CsvSource({"METRIC_RULES,false", "METRIC_COLUMNS,true"})
    void persistsVerifiedMetricGap(String kind, boolean missingColumn) throws SQLException {
        ready();
        var basis = corpus.basis(SOURCE, new Hit("6", 0, "digest"));
        var amount = new Field("deliveries", "amount");
        when(row.question()).thenReturn("查订单金额合计");
        when(basis.labels()).thenReturn(Map.of(amount, "金额"));
        when(basis.tables()).thenReturn(deliveryTable("biz_a", 11, new Column(13, 13, "amount", "int", false, "", 2)));
        var definition = JsonMapper.builder().build().createObjectNode();
        definition.put("rule", "SUM(deliveries.amount)");
        if (missingColumn) {
            // 指标已记录执行规则，但片段仍缺确认依赖的字段。
            var rules =
                    definition.putObject("metricRules").put("dateMode", "NONE").put("unitMode", "NONE");
            rules.putArray("fixedFilters");
        }
        var dependency = new GovernanceTargetVO("11", "COLUMN", "14");
        var fact = new GovernanceFactVO(
                new GovernanceTargetVO("11", "METRIC", "20"), "30", 1, "11", "订单金额", definition, List.of(dependency));
        when(basis.facts()).thenReturn(Map.of("METRIC:20", fact));
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(new Plan("READY", null, "6", "SUM", "订单金额", null, List.of(amount), List.of()));
        var signature = new QueryOutput().signature(List.of());
        var gap = new QueryFailure.Gap(kind, "30", missingColumn ? List.of("14") : List.of());
        when(fingerprints.command("feedback.query.verifiedGap", Long.toString(SOURCE), List.of(USER, signature, gap)))
                .thenReturn(new byte[32]);

        worker.work();

        verify(requests)
                .stop(
                        id,
                        2,
                        "KNOWLEDGE_INSUFFICIENT",
                        "NOT_SUBMITTED",
                        "INSUFFICIENT_KNOWLEDGE",
                        signature,
                        "0".repeat(64));
        verify(requests, never()).permit(any());
    }

    /**
     * 等待用户补充时，在原轮次写入提示，缺失提示不转空等待。
     */
    @Test
    void pausesOnlyWhenClarificationIsPresent() throws SQLException {
        ready();
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(
                        new Plan("CLARIFY", "请输入线路名称", null, null, null, null, List.of(), List.of()),
                        new Plan("CLARIFY", " ", null, null, null, null, List.of(), List.of()));
        when(requests.waitForAnswer(id, 2, "请输入线路名称")).thenReturn(1);
        worker.work();
        worker.work();
        verify(requests).waitForAnswer(id, 2, "请输入线路名称");
        verify(requests)
                .stop(
                        id,
                        2,
                        "KNOWLEDGE_INSUFFICIENT",
                        "NOT_SUBMITTED",
                        "INSUFFICIENT_KNOWLEDGE",
                        new QueryOutput().signature(List.of()),
                        null);
    }

    /**
     * 回执未知、SQL 响应未知和模型坏输入保留不同状态。
     */
    @ParameterizedTest
    @ValueSource(strings = {"sql", "runtime", "credential", "pending", "input", "cancel", "moved"})
    void keepsRecoveryAndSourceFailureBoundaries(String mode) throws SQLException {
        ready();
        switch (mode) {
            case "sql" -> doAnswer(call -> {
                        // 真正派发后丢失 JDBC 响应，台账已经保留执行编号。
                        when(row.state()).thenReturn("EXECUTING");
                        when(row.executionId()).thenReturn("known");
                        throw new SQLException("lost");
                    })
                    .when(jdbc)
                    .execute(any(), anyString(), any(), any(), any());
            case "runtime" -> when(models.plan(
                            any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                    .thenThrow(new IllegalStateException("internal"));
            case "credential" -> when(models.plan(
                            any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                    .thenAnswer(call -> {
                        // 使用真实凭据保护组件复现原模型密钥版本缺失。
                        return new SourceSecretCodec(new SourceConnectionProperties())
                                .decrypt(new byte[28], "fixture", "1");
                    });
            case "pending" -> when(models.retrieve(any(), anyString(), anyList(), anyInt()))
                    .thenThrow(new QueryFailure("RECOVERY_PENDING"));
            case "input" -> when(corpus.indexes(eq(SOURCE), anyList())).thenReturn(List.of());
            case "cancel" -> when(row.cancelRequested()).thenReturn(true);
            case "moved" -> when(row.runInput())
                    .thenReturn(json.write(new RunInput(
                            "stale",
                            new Memory(time.toInstant(ZoneOffset.UTC).toString(), List.of(), List.of()),
                            List.of(BINDING),
                            1,
                            2,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null)));
            default -> throw new AssertionError(mode);
        }
        worker.work();
        if ("pending".equals(mode) || "sql".equals(mode)) {
            if ("sql".equals(mode)) {
                // 数据源失联后保留原执行，仅安排核实。
                verify(requests).verifyExecution(id, 2, "known");
            }
            if ("pending".equals(mode)) {
                // 故障恢复使用原轮次退避，不占着当前工作线程。
                verify(requests).deferReceipt(id, 2);
            }
            verify(requests, never()).stop(anyString(), anyInt(), anyString(), anyString(), any(), any(), any());
        } else {
            String expected =
                    switch (mode) {
                        case "input" -> "KNOWLEDGE_INSUFFICIENT";
                        case "cancel" -> "USER_CANCELLED";
                        case "moved" -> "PERMISSION_DENIED";
                        default -> "TECHNICAL_FAILURE";
                    };
            verify(requests)
                    .stop(
                            id,
                            2,
                            expected,
                            "NOT_SUBMITTED",
                            "credential".equals(mode)
                                    ? FailureCode.CREDENTIAL_KEY_NOT_CONFIGURED.name()
                                    : diagnostic(expected),
                            "cancel".equals(mode) ? null : new QueryOutput().signature(List.of()),
                            null);
        }
    }

    /**
     * 捕获异常且台账无法回读时保留结果，恢复后先读后台记录再补写原执行。
     */
    @Test
    void readsTheLedgerBeforeRetryingAnUnconfirmedCapture() throws SQLException {
        ready();
        var executing = record("EXECUTING");
        var captured = record("FINALIZING");
        delivered(captured);
        when(captured.state()).thenReturn("FINALIZING");
        when(requests.permit(any())).thenReturn(1);
        when(requests.capture(eq(id), anyString(), anyString()))
                .thenThrow(new TransientDataAccessResourceException("未写入"))
                .thenAnswer(call -> {
                    // 补写后可以由当前代次交付。
                    when(requests.get(id)).thenReturn(captured);
                    return 1;
                });
        when(requests.byExecution(eq(id), anyString()))
                .thenThrow(new TransientDataAccessResourceException("读库暂不可用"))
                .thenReturn(executing);
        when(requests.deliver(id, 2)).thenReturn(1);
        doAnswer(call -> {
                    // 源端数据只读一次，第二次调用模拟恢复后的同一份内存结果。
                    call.<Consumer<Session>>getArgument(3).accept(new Session("fixture", 9, null, "do-query-fixture"));
                    var save = call.<Predicate<QueryDataVO>>getArgument(4);
                    assertThat(save.test(data)).isFalse();
                    assertThat(save.test(data)).isTrue();
                    return null;
                })
                .when(jdbc)
                .execute(eq(source), anyString(), any(), any(), any());

        worker.work();

        var order = inOrder(requests);
        var execution = ArgumentCaptor.forClass(String.class);
        order.verify(requests).capture(eq(id), execution.capture(), anyString());
        order.verify(requests, times(2)).byExecution(id, execution.getValue());
        order.verify(requests).capture(eq(id), eq(execution.getValue()), anyString());
        order.verify(requests).deliver(id, 2);
    }

    /**
     * 接管时按原会话核实，探针失败或未获得源端结束证据都保留防重。
     */
    @Test
    void takesOverOriginalSqlWithoutDispatchingAgain() throws SQLException {
        ready();
        var session = new Session("fixture", 9, null, "do-query-fixture");
        when(row.state()).thenReturn("EXECUTING");
        when(row.executionId()).thenReturn("known");
        when(row.executionState()).thenReturn("UNKNOWN");
        when(row.sourceSession()).thenReturn(json.write(session));
        when(row.reasoning()).thenReturn(json.write(new Reasoning(null, null, List.of(), List.of(), null, 4L)));
        when(requests.byExecution(id, "known")).thenReturn(row);
        when(jdbc.isStopped(SOURCE, 4L, session))
                .thenThrow(new SQLException("observer unavailable"))
                .thenReturn(true);

        worker.work();
        verify(requests).verifyExecution(id, 2, "known");
        verify(requests, never()).finishMissing(id, 2, "known");

        worker.work();
        verify(requests).finishMissing(id, 2, "known");
        verify(requests, times(3)).byExecution(id, "known");
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
        verify(requests, never()).permit(any());
    }

    /**
     * 没有生效知识保存可归组的确切事实，模型不会被用来猜测根因。
     */
    @Test
    void absentPublishedKnowledgeCreatesSourceLevelDiagnostic() throws SQLException {
        ready();
        when(corpus.bindings(SOURCE)).thenReturn(List.of());
        worker.work();
        verify(requests)
                .stop(
                        id,
                        2,
                        "KNOWLEDGE_INSUFFICIENT",
                        "NOT_SUBMITTED",
                        "NO_PUBLISHED_KNOWLEDGE",
                        new QueryOutput().signature(List.of()),
                        null);
        verify(models, never()).retrieve(any(), anyString(), anyList(), anyInt());
    }

    /**
     * 读不到故障发生时的台账仍保留原诊断，且不能靠旧快照结算。
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void logsOriginalFailureWhenLedgerReadAlsoFails(CapturedOutput output) throws SQLException {
        ready();
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenAnswer(call -> {
                    // 模型步骤先失败，故障处理回读台账时再遇到平台库故障。
                    when(requests.get(id)).thenThrow(new TransientDataAccessResourceException("fixture-ledger-detail"));
                    throw new IllegalStateException("fixture-provider-detail");
                });

        assertThat(worker.work()).isFalse();

        assertThat(output.getAll())
                .contains(
                        "requestId=" + id,
                        "phase=UNCONFIRMED",
                        "executionState=UNCONFIRMED",
                        "diagnostic=QUERY_RUNTIME_FAILURE",
                        "errorType=IllegalStateException")
                .doesNotContain("fixture-ledger-detail", "fixture-provider-detail");
        verify(requests, never()).stop(anyString(), anyInt(), anyString(), anyString(), any(), any(), any());
    }

    /**
     * 校验自动事项的允许范围，其他终态保持空诊断。
     */
    private String diagnostic(String state) {
        return switch (state) {
            case "KNOWLEDGE_INSUFFICIENT" -> "INSUFFICIENT_KNOWLEDGE";
            case "TECHNICAL_FAILURE" -> "QUERY_RUNTIME_FAILURE";
            default -> null;
        };
    }

    /**
     * 同一问题先回答范围再明确指标时，已答的范围留在同一意图里，不重问或换成历史值。
     */
    @Test
    void keepsEarlierResolvedDimensionWhenNextAnswerOnlyNamesMetric() throws SQLException {
        ready();
        var question = "指定线路的运费";
        var first = "东线";
        var last = "净运费";
        var goal = new QueryGoal("运费", null, null, null, null, new Ranking("NONE", null), null);
        var original = new Intent(
                question, List.of(new RequestedTerm(question, null, "线路", "INCLUDE")), true, "SCOPE", null, null, goal);
        var prior = new Intent(
                first,
                List.of(new RequestedTerm(first, first, null, "INCLUDE", null, "APPEND", first)),
                false,
                null,
                null,
                true,
                goal);
        var revised = new QueryGoal(last, null, null, null, null, new Ranking("NONE", null), null);
        // 最后一次回执已包含此前答复，接管时不得重复追加。
        var current = new Intent(
                last,
                List.of(new RequestedTerm(first, first, null, "INCLUDE", "SUPPLEMENT", "APPEND", first, "线路")),
                false,
                null,
                "线路",
                true,
                revised);
        var answers = List.of(
                new Clarification(command, "请补充要查询的线路。", first, prior, null),
                new Clarification("second", "哪种运费？", last, current, null));
        var frozen = new RunInput(
                new QueryOutput().signature(List.of()),
                new Memory(time.toInstant(ZoneOffset.UTC).toString(), List.of(), List.of()),
                List.of(BINDING),
                1L,
                2L,
                null,
                null,
                31L,
                0L,
                null,
                0L,
                null,
                null,
                null,
                answers,
                2);
        when(row.runInput()).thenReturn(json.write(frozen));
        when(row.question()).thenReturn(question);
        when(row.supplement()).thenReturn(first + "；" + last);
        when(row.clarification()).thenReturn("哪种运费？");
        when(row.clarificationCommand()).thenReturn("second");
        when(models.understand(any(), eq(31L), anyInt(), eq(question), any())).thenReturn(original);
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), any(Intent.class)))
                .thenThrow(QueryFailure.knowledge());
        worker.work();
        var captured = ArgumentCaptor.forClass(Intent.class);
        verify(models).plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), captured.capture());
        assertThat(captured.getValue().conditions()).singleElement().satisfies(term -> {
            assertThat(term.value()).isEqualTo(first);
            assertThat(term.replyDimension()).isEqualTo("线路");
        });
        assertThat(captured.getValue().goal().measure()).isEqualTo(last);
        verify(requests, never()).waitForAnswer(anyString(), anyInt(), anyString());
    }

    /**
     * 版本三按真实工具边界推进，不能接受跳过复核的跨阶段动作。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void checksAuthorizedTransitions(boolean crossed) throws SQLException {
        ready();
        when(models.workflowVersion()).thenReturn(3);
        var actions = new ArrayList<QueryDispatch.Stage>();
        when(models.dispatch(any(), any())).thenAnswer(call -> {
            var observation = call.<QueryDispatch.Observation>getArgument(1);
            actions.add(observation.stage());
            var action =
                    switch (observation.stage()) {
                        case OPEN -> QueryDispatch.Action.UNDERSTAND;
                        case INTENT -> QueryDispatch.Action.RECALL;
                        case HITS -> QueryDispatch.Action.USE_HITS;
                        case EVIDENCE -> crossed ? QueryDispatch.Action.REVIEW : QueryDispatch.Action.PLAN;
                        case COMPILED -> QueryDispatch.Action.REVIEW;
                        default -> throw new AssertionError();
                    };
            return new QueryDispatch.Decision(observation.stage(), action);
        });
        worker.work();
        if (crossed) {
            verify(requests, never()).permit(any());
            verify(models, never()).plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), any());
            return;
        }
        assertThat(actions)
                .containsExactly(
                        QueryDispatch.Stage.OPEN,
                        QueryDispatch.Stage.INTENT,
                        QueryDispatch.Stage.HITS,
                        QueryDispatch.Stage.EVIDENCE,
                        QueryDispatch.Stage.COMPILED);
        verify(models).check(any(), eq("semantic"), anyLong(), anyInt(), any(), any(), any());
    }

    /**
     * 纯知识答复只交付确切审核章节，错误章节不能进入 JDBC 或正式交付。
     */
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void knowledgeAnswerUsesPublishedTextWithoutJdbc(int section) throws SQLException {
        ready();
        var basis = corpus.basis(SOURCE, new Hit("6", 0, "digest"));
        var excerpt = "按实际完成时间归属业务日";
        when(basis.text()).thenReturn(excerpt);
        when(basis.snippet()).thenReturn(new QueryEvidenceSnippetDTO("6", excerpt, Map.of(), List.of()));
        when(models.revision("sql-generate")).thenReturn(32L);
        when(models.revision("sql-semantic-check")).thenReturn(33L);
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(
                        new Plan("KNOWLEDGE", null, "6", null, null, null, List.of(), List.of(), null, null, section));
        when(requests.deliverKnowledge(eq(id), eq(2), eq(BINDING), anyString(), anyString()))
                .thenReturn(1);
        worker.work();
        verify(requests, never()).permit(any());
        verify(jdbc, never()).execute(any(), anyString(), any(), any(), any());
        if (section != 0) {
            verify(requests, never()).deliverKnowledge(anyString(), anyInt(), anyLong(), anyString(), anyString());
            return;
        }
        var captured = ArgumentCaptor.forClass(String.class);
        verify(requests).deliverKnowledge(eq(id), eq(2), eq(BINDING), anyString(), captured.capture());
        assertThat(captured.getValue()).doesNotContain(basis.text());
        var binding = basis.binding();
        when(binding.documentRevisionId()).thenReturn(4L);
        when(versions.requirePinnedForQuery(SOURCE, BINDING)).thenReturn(binding);
        when(publishedIndex.verifiedChunks(binding))
                .thenReturn(List.of(new KnowledgeQueryIndex.Chunk(0, excerpt, "[]", "digest")));
        when(row.state()).thenReturn("KNOWLEDGE_DELIVERED");
        when(row.reasoning()).thenReturn(captured.getValue());
        when(row.bindingId()).thenReturn(BINDING);
        when(row.ruleSignature()).thenReturn(new QueryOutput().signature(List.of()));
        var answer = service.read(id);
        assertThat(answer.getKnowledge()).isEqualTo(basis.text());
        assertThat(answer.getSql()).isNull();
        assertThat(answer.getResult()).isNull();
        when(versions.requirePinnedForQuery(SOURCE, BINDING)).thenThrow(BizIllegalException.denied());
        assertThatThrownBy(() -> service.read(id)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 已领取请求的同版来源、构造计划、合法审核和 JDBC 结果复用同一夹具。
     */
    private void ready() throws SQLException {
        // 测试源默认区分不同的文本，大小写等价等场景另行绑定明确的返回结果。
        when(jdbc.compareText(any(), any(), anyList(), anyInt())).thenAnswer(call -> {
            List<TextPair> pairs = call.getArgument(2);
            return pairs.stream().collect(Collectors.toMap(pair -> pair, pair -> false));
        });
        when(requests.candidates()).thenReturn(List.of(id));
        when(requests.next(id)).thenReturn(row);
        when(requests.claim(id, 2)).thenReturn(1);
        when(requests.freeze(eq(id), eq(2), anyString())).thenReturn(1);
        when(requests.stage(eq(id), eq(2), anyString())).thenReturn(1);
        when(context.capture(eq(row), anyString()))
                .thenReturn(new Memory(time.toInstant(ZoneOffset.UTC).toString(), List.of(), List.of()));
        when(corpus.bindings(SOURCE)).thenReturn(List.of(BINDING));
        when(corpus.indexes(eq(SOURCE), anyList()))
                .thenReturn(List.of(new Index<>("6", "7", "8", "digest", "fixture", List.of(), null)));
        when(models.revision("intent")).thenReturn(31L);
        when(models.understand(any(), eq(31L), anyInt(), anyString(), any())).thenReturn(new Intent("按已确认线路统计物流状态"));
        when(models.understandSupplement(
                        any(), eq(31L), anyInt(), anyString(), any(), isNull(), anyString(), isNull(), any()))
                .thenReturn(new Intent("按已确认线路统计物流状态"));
        // 新任务的日期澄清也要携带实际追问、原问和固定上下文。
        when(models.understandSupplement(
                        any(),
                        eq(31L),
                        anyInt(),
                        anyString(),
                        any(),
                        anyString(),
                        anyString(),
                        isNull(),
                        any(QueryProtocol.ClarificationContext.class)))
                .thenReturn(new Intent("按已确认线路统计物流状态"));
        var hit = new Hit("6", 0, "digest");
        when(models.retrieve(any(), anyString(), anyList(), anyInt())).thenReturn(List.of(hit));
        var basis = mock(QueryCorpus.Basis.class);
        var binding = mock(Binding.class);
        when(binding.id()).thenReturn(BINDING);
        when(binding.title()).thenReturn("物流口径");
        when(basis.binding()).thenReturn(binding);
        when(basis.source()).thenReturn(source);
        when(basis.labels()).thenReturn(Map.of(label, "线路"));
        when(basis.snippet()).thenReturn(new QueryEvidenceSnippetDTO("6", "", Map.of(), List.of()));
        when(basis.evidence()).thenReturn(new QueryEvidenceVO("物流口径", 1, "4", 0));
        when(corpus.basis(SOURCE, hit)).thenReturn(basis);
        when(models.plan(any(), anyLong(), anyInt(), anyString(), anyList(), anyList(), any(), isNull()))
                .thenReturn(plan);
        when(models.check(any(), anyString(), anyLong(), anyInt(), any(), isNull(), isNull()))
                .thenReturn("ALLOW");
        var usage = new QueryUsage(1, List.of(), List.of(), List.of(), List.of());
        var compiled = new Compiled(
                "SELECT route", List.of(), data.getColumns(), List.of(label), "", "", false, null, usage, Set.of());
        when(jdbc.compile(eq(basis), any())).thenReturn(compiled);
        doAnswer(call -> {
                    call.<Consumer<Session>>getArgument(3).accept(new Session("fixture", 9, null, "do-query-fixture"));
                    call.<Predicate<QueryDataVO>>getArgument(4).test(data);
                    return null;
                })
                .when(jdbc)
                .execute(eq(source), anyString(), eq(compiled), any(), any());
    }

    /**
     * 权威请求保留当前代次，并设置有效租约和剩余预算。
     */
    private Request record(String state) {
        var request = mock(Request.class);
        when(request.id()).thenReturn(id);
        when(request.userId()).thenReturn(USER);
        when(request.sourceId()).thenReturn(SOURCE);
        when(request.authenticationVersion()).thenReturn(1L);
        when(request.conversationId()).thenReturn(UUID.randomUUID().toString());
        when(request.question()).thenReturn("物流状态");
        when(request.state()).thenReturn(state);
        when(request.executionState()).thenReturn("NOT_SUBMITTED");
        when(request.runVersion()).thenReturn(2);
        when(request.remainingMillis()).thenReturn(120000);
        when(request.createdAt()).thenReturn(time);
        when(request.updatedAt()).thenReturn(time);
        when(request.processingStartedAt()).thenReturn(time);
        when(request.leaseUntil()).thenReturn(time.plusMinutes(2));
        return request;
    }

    /**
     * 回读或捕获恢复使用经过真实 JSON 序列化的结果和执行依据。
     */
    private void delivered(Request request) {
        when(request.state()).thenReturn("RESULT_DELIVERED");
        when(request.executionState()).thenReturn("SUCCEEDED");
        when(request.executedAt()).thenReturn(time);
        when(request.bindingId()).thenReturn(BINDING);
        when(request.ruleSignature()).thenReturn(new QueryOutput().signature(List.<OutputRuleVO>of()));
        when(request.result()).thenReturn(json.write(data));
        when(request.reasoning())
                .thenReturn(json.write(new Reasoning(
                        new QueryEvidenceVO("物流口径", 1, "4", 0), "SELECT route", List.of(label), List.of(), plan, 4L)));
    }

    /**
     * 普通投影中混入实际受限数值，用与当前授权一致的签名进行复验。
     */
    private String restrictedResult(String cell) {
        var rules = List.of(new OutputRuleVO("1", "采购限制", "不得返回商品采购成本或采购单价", 1, null));
        grant.setRules(rules);
        data.setRows(List.of(List.of(cell)));
        return new QueryOutput().signature(rules);
    }
}
