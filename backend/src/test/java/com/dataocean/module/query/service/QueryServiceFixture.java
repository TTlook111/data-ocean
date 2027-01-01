package com.dataocean.module.query.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.entity.vo.OutputRuleVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.source.SourceJdbc.TextPair;
import com.dataocean.module.datasource.source.SourceMetadata.Session;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.IdentityDirectory;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.iam.service.ServiceActorPermission;
import com.dataocean.module.knowledge.service.KnowledgeQueryIndex;
import com.dataocean.module.knowledge.service.KnowledgeVersionService;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;
import com.dataocean.module.query.entity.dto.QueryEvidenceSnippetDTO;
import com.dataocean.module.query.entity.vo.QueryColumnVO;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.entity.vo.QueryEvidenceVO;
import com.dataocean.module.query.mapper.QueryConversationMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.Request;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Hit;
import com.dataocean.module.query.service.QueryProtocol.Index;
import com.dataocean.module.query.service.QueryProtocol.Intent;
import com.dataocean.module.query.service.QueryProtocol.Memory;
import com.dataocean.module.query.service.QueryProtocol.MemoryTurn;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.Reasoning;
import com.dataocean.module.query.service.QueryProtocol.RunInput;
import com.dataocean.module.query.service.QuerySql.Compiled;

import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

/**
 * 只在测试内提供同一套授权、事务和固定 Python 回执，每个用例独立创建。
 */
abstract class QueryServiceFixture {
    /**
     * 固定为业务测试身份，并使测试后续可模拟重试及连接改绑。
     */
    static final long USER = 7L;

    /**
     * 物流业务源的固定编号，限定会话和知识范围。
     */
    static final long SOURCE = 72L;

    /**
     * 查询计划所引用的发布绑定编号。
     */
    static final long BINDING = 6L;

    /**
     * 当前问数轮次的唯一标识。
     */
    final String id = UUID.randomUUID().toString();

    /**
     * 本次提问的幂等键，供核实原提交。
     */
    final String command = UUID.randomUUID().toString();

    /**
     * 固定同一用例内问数记录的 UTC 时间。
     */
    final LocalDateTime time = LocalDateTime.now(ZoneOffset.UTC);

    /**
     * 选择物流线路字段核对计划与返回列。
     */
    final Field label = new Field("deliveries", "route");

    /**
     * 模拟只读库交付的一行线路明细。
     */
    final QueryDataVO data = new QueryDataVO(
            List.of(new QueryColumnVO("route", "线路")), List.of(List.of("三号线")), false, "", "", null, null);

    /**
     * 按固定发布绑定读取线路字段的明细计划。
     */
    final Plan plan = new Plan("READY", null, "6", "VALUES", null, null, List.of(label), List.of());

    /**
     * 用已启用的物流来源模拟连接和快照状态。
     */
    final Source source = new Source(SOURCE, "物流", "ENABLED", 4L, 3L, 1, false, null, null, null, null);

    /**
     * 保留真实控制逻辑，替换平台数据库及外部系统输入。
     */
    final QueryRequestMapper requests = mock(QueryRequestMapper.class);

    /**
     * 控制会话归属及历史轮次的查找结果。
     */
    final QueryConversationMapper conversations = mock(QueryConversationMapper.class);

    /**
     * 隔离追问历史及前文条件的组装。
     */
    final QueryContext context = mock(QueryContext.class);

    /**
     * 控制已交付结果对应的说明修订。
     */
    final QueryExplanations explanations = mock(QueryExplanations.class);

    /**
     * 模拟用户当前的数据源授权和输出范围。
     */
    final AccessScopeService access = mock(AccessScopeService.class);

    /**
     * 模拟后台执行时对原提问人身份的复核。
     */
    final ServiceActorPermission actors = mock(ServiceActorPermission.class);

    /**
     * 控制当前操作者拥有的问数功能。
     */
    final PermissionService permissions = mock(PermissionService.class);

    /**
     * 为查询提供当前来源及其元数据版本。
     */
    final GovernanceCatalog catalog = mock(GovernanceCatalog.class);

    /**
     * 控制问数所依赖的知识版本是否仍然可用。
     */
    final KnowledgeVersionService versions = mock(KnowledgeVersionService.class);

    /**
     * 提供当前来源可参与问数的知识片段。
     */
    final QueryCorpus corpus = mock(QueryCorpus.class);

    /**
     * 替代外部模型调用并控制各步骤回执。
     */
    final QueryModels models = mock(QueryModels.class);

    /**
     * 早期用例回放第二版输入，当前协议用例沿用真实的冻结逻辑。
     */
    int fixtureVersion = 2;

    /**
     * 旧请求已保存的参数修正修订。
     */
    long frozenRepair;

    /**
     * 模拟只读 SQL 的派发、执行和停止情况。
     */
    final QueryJdbc jdbc = mock(QueryJdbc.class);

    /**
     * 按真实序列化规则构造和读取测试快照。
     */
    final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 控制原请求和重试内容是否一致。
     */
    final Fingerprints fingerprints = mock(Fingerprints.class);

    /**
     * 用于无额外输出限制场景的授权范围。
     */
    final AccessScopeVO grant = new AccessScopeVO(null, List.of(), List.of());

    /**
     * 提问和结果读取使用正式接口服务。
     */
    QueryService service;

    /**
     * 队列执行和过期处理使用独立工作者。
     */
    QueryWorker worker;

    /**
     * 问答回看只读取同版知识原文。
     */
    final KnowledgeQueryIndex publishedIndex = mock(KnowledgeQueryIndex.class);

    /**
     * 各用例按执行阶段设置的请求记录。
     */
    Request row;

    /**
     * 输入来自 Python 回执，测试不在 Java 中按原话构造任何业务规则。
     */
    void frameDecision(
            QueryDispatch.Action action,
            String prompt,
            String search,
            boolean restated,
            List<QueryTableSelection.Name> targets) {
        doAnswer(call -> {
                    var input = call.<QueryModels.FrameInput>getArgument(1);
                    var memory = input.memory();
                    var prior = memory.recent().isEmpty()
                            ? null
                            : memory.recent().get(memory.recent().size() - 1);
                    var calendar = new QueryCalendar(
                            Instant.parse(memory.timeAnchor())
                                    .atZone(ZoneId.of("Asia/Shanghai"))
                                    .toLocalDate(),
                            QueryCalendar.Kind.NONE,
                            null,
                            null,
                            false,
                            false,
                            false,
                            restated,
                            null);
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

    /**
     * 目标是 Python 确认的物理表，Java 仍须核对实际目录和编译血缘。
     */
    void targetTable(String schema, String name) {
        frameDecision(
                QueryDispatch.Action.UNDERSTAND,
                null,
                null,
                false,
                List.of(new QueryTableSelection.Name(schema, name)));
    }

    /**
     * 原轮次只读复用，执行许可检查仍基于真实原始血缘。
     */
    void reuse(Plan bound) {
        frameDecision(QueryDispatch.Action.RECALL, null, null, false, List.of());
        decision(
                "route",
                new QueryModels.Resolution(
                        QueryModels.Next.READY, bound, null, "old-with-typed-date", true, bound.filters()));
    }

    /**
     * 提供一次确定阶段回执，不允许伪造 JDBC 的执行结果。
     */
    void decision(String step, QueryModels.Resolution value) {
        doReturn(value).when(models).resolve(any(), eq(step), any(), any(), anyList(), anyList(), any(), any());
    }

    /**
     * 测试使用真实服务安全上下文和事务回调。
     */
    @BeforeEach
    void setup() {
        when(models.initialInput(anyString(), any(), anyList(), anyBoolean())).thenAnswer(call -> {
            // 复用已授权的正式快照，历史样本只覆盖当时的版本与提案配置。
            var input = (RunInput) call.callRealMethod();
            if (fixtureVersion == QueryProtocol.CURRENT_WORKFLOW) {
                // 当前工作流直接使用生产实现。
                return input;
            }
            return new RunInput(
                    input.signature(),
                    input.memory(),
                    input.bindings(),
                    32L,
                    input.semanticRevision(),
                    input.outputRevision(),
                    frozenRepair,
                    input.intentRevision(),
                    input.historySummaryRevision(),
                    null,
                    input.rerankRevision(),
                    null,
                    null,
                    null,
                    List.of(),
                    fixtureVersion);
        });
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
     * 已领取请求的同版来源、构造计划、合法审核和 JDBC 结果复用同一夹具。
     */
    void ready() throws SQLException {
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
    Request record(String state) {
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
    void delivered(Request request) {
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
    String restrictedResult(String cell) {
        var rules = List.of(new OutputRuleVO("1", "采购限制", "不得返回商品采购成本或采购单价", 1, null));
        grant.setRules(rules);
        data.setRows(List.of(List.of(cell)));
        return new QueryOutput().signature(rules);
    }
}
