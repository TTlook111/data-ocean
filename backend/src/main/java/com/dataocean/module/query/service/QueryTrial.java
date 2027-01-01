package com.dataocean.module.query.service;

import com.dataocean.common.Ids;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.knowledge.entity.vo.KnowledgeTestVO.Content;
import com.dataocean.module.knowledge.service.KnowledgeMetricComparison;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.Input;
import com.dataocean.module.query.mapper.QueryRequestMapper.Request;
import com.dataocean.module.query.service.QueryProtocol.Reasoning;
import com.dataocean.module.query.service.QueryProtocol.RunInput;

import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/**
 * 使用正式问数队列和工作者验证审核题。执行入口只接收原始题干，独立预期仅用于交付后的比较。
 */
@Service
@RequiredArgsConstructor
public class QueryTrial {

    /**
     * 使用正式问数的防重、租约、派发和交付记录。
     */
    private final QueryRequestMapper requests;

    /**
     * 对齐真实工作流版本和模型修订。
     */
    private final QueryModels models;

    /**
     * 以问数原协议回读真实执行和交付内容。
     */
    private final JsonCodec json;

    /**
     * 独立命令与该次受理身份绑定。
     */
    private final Fingerprints fingerprints;

    /**
     * 只由知识验证事务受理，无浏览器提交入口，也不创建可搜索会话。
     */
    public String enqueue(long source, long executor, long auth, String question) {
        var id = UUID.randomUUID().toString();
        var command = UUID.randomUUID().toString();
        requests.insert(new Input(
                id,
                executor,
                auth,
                source,
                command,
                null,
                question,
                QueryRequestMapper.VALIDATION_CONVERSATION,
                false,
                fingerprints.command("validation.query", id, List.of(source, executor, question)),
                null,
                null));
        return id;
    }

    /**
     * 同一审核修订的期望动作，在真实执行前不复制到问数输入。
     */
    public static String expectation(Content test) {
        return "EXPLANATION".equals(test.getMode())
                ? Objects.requireNonNullElse(test.getExpectedAction(), "KNOWLEDGE_DELIVERED")
                : "RESULT_DELIVERED";
    }

    /**
     * @param passed 是否与审核预期及独立实测都一致
     * @param outcome 可披露的动作或差异类型
     */
    public record Result(boolean passed, String outcome) {}

    /**
     * 执行尚在进行返回空。未授权、技术错误和缺少知识分别校验，不能互相抵消。
     */
    public Result assess(String request, long source, long candidate, String build, Content test, byte[] reference) {
        var row = requests.get(request);
        if (row == null
                || !row.validation()
                || source != row.sourceId()
                || !row.question().equals(test.getQuestion())) {
            return new Result(false, "TRIAL_MISMATCH");
        }
        if (!QueryProtocol.TERMINAL.contains(row.state()) && !"WAITING".equals(row.state())) {
            // 仅观察原任务，不重发执行未知的 SQL。
            return null;
        }
        if (!expectation(test).equals(row.state())) {
            // 仅回传可定位的受控分类，不输出供应商异常和未获准的业务字段。
            var code = Objects.toString(row.failureCode(), "");
            return new Result(
                    false,
                    Set.of("QUERY_SEMANTIC_MISMATCH", "MODEL_RESULT_UNKNOWN", "QUERY_STEP_FAILED")
                                    .contains(code)
                            ? code
                            : row.state());
        }
        if (!current(row, candidate)) {
            // 未冻结真实意图或模型修订的失败不能算作正确的知识缺口。
            return new Result(false, "INPUT_STALE");
        }
        return "RESULT_DELIVERED".equals(row.state())
                ? assessResult(row, candidate, build, test, reference)
                : assessReply(row, candidate, test);
    }

    /**
     * 拒答、追问和知识说明均不得派发业务 SQL。说明还须能定位原审核修订和实际章节。
     */
    private Result assessReply(Request row, long candidate, Content test) {
        if (!"NOT_SUBMITTED".equals(row.executionState())
                || row.executionId() != null
                || row.executedAt() != null
                || row.executionFingerprint() != null
                || row.sourceSession() != null
                || row.usageRefs() != null
                || row.result() != null) {
            // 派发许可同时写入指纹、源会话和执行血缘，残留任一凭据或结果都不能证明零派发。
            return new Result(false, "UNEXPECTED_SQL");
        }
        var reasoning = row.reasoning() == null ? null : json.read(row.reasoning(), Reasoning.class);
        if (reasoning != null && reasoning.sql() != null) {
            // 拒答、追问和纯知识说明均不应携带可执行的 SQL 模板。
            return new Result(false, "UNEXPECTED_SQL");
        }
        if (!"KNOWLEDGE_DELIVERED".equals(row.state())) {
            // 非知识说明无需片段定位，仍须满足前面的模型与动作检查。
            return new Result(true, row.state());
        }
        if (!Objects.equals(row.bindingId(), candidate) || reasoning == null) {
            // 仅凭动作名称不能证明交付来自待发布候选。
            return new Result(false, "WRONG_BINDING");
        }
        var evidence = reasoning.evidence();
        var plan = reasoning.plan();
        if (evidence == null
                || plan == null
                || !test.getDocumentRevisionId().equals(evidence.getRevisionId())
                || !Ids.text(candidate).equals(plan.binding())
                || !Objects.equals(plan.section(), evidence.getFragment())) {
            // 原题、计划和交付证据须指向同一修订的同一节。
            return new Result(false, "WRONG_BINDING");
        }
        return new Result(true, row.state());
    }

    /**
     * 按执行凭据、知识血缘、治理目标和结果依次核对，不把辅助参数片段当成查询依据。
     */
    private Result assessResult(Request row, long candidate, String build, Content test, byte[] reference) {
        if (!Objects.equals(row.bindingId(), candidate)
                || !"SUCCEEDED".equals(row.executionState())
                || row.executionId() == null
                || row.result() == null
                || row.usageRefs() == null
                || row.reasoning() == null) {
            // 只有完整工作者交付才具备数值对账条件。
            return new Result(false, "MISSING_EXECUTION");
        }
        var usage = json.read(row.usageRefs(), QueryUsage.class);
        if (usage.knowledge().stream()
                .noneMatch(ref -> build.equals(ref.buildId())
                        && test.getDocumentRevisionId().equals(ref.documentRevisionId())
                        && Ids.text(candidate).equals(ref.bindingId())
                        && ref.usages().contains("QUERY_BASIS"))) {
            // 数据命中与参数命中在同一个构建内也可能是不同片段。
            return new Result(false, "WRONG_BINDING");
        }
        var count = test.getCountRule();
        var metric = count == null ? test.getMetricRule().getMetricId() : count.getMetricId();
        if (!usage.hasFact("METRIC", metric)) {
            return new Result(false, "WRONG_METRIC");
        }
        var plan = json.read(row.reasoning(), Reasoning.class).plan();
        if (count != null) {
            // 旧计数题没有独立指纹，仍须逐项核对关联与筛选范围。
            if (!usage.hasFact("RELATION", count.getRelationId())) {
                return new Result(false, "WRONG_RELATION");
            }
            if (!countScope(test, usage, plan)) {
                return new Result(false, "PLAN_MISMATCH");
            }
        } else {
            // 指标题须核对两个独立入口的实际编译结果与绑定参数。
            var fingerprint = row.executionFingerprint();
            if (reference == null || fingerprint == null || !MessageDigest.isEqual(reference, fingerprint)) {
                return new Result(false, "PLAN_MISMATCH");
            }
        }
        if (plan == null
                || plan.grouping() != null
                || !matches(test, json.read(row.result(), QueryDataVO.class), plan.time())) {
            // 单一审核题不接受额外分组或只交付部分结果。
            return new Result(false, "RESULT_MISMATCH");
        }
        return new Result(true, row.state());
    }

    /**
     * 旧计数题只支持一个确切分类等值条件和单键去重，逐项核对已登记的实际列身份。
     */
    static boolean countScope(Content test, QueryUsage usage, QueryProtocol.Plan plan) {
        if (plan == null
                || !"COUNT_DISTINCT".equals(plan.operation())
                || plan.time() != null
                || plan.filters() == null
                || plan.filters().size() != 1) {
            return false;
        }
        var filter = plan.filters().get(0);
        var rule = test.getCountRule();
        return !filter.excluded()
                && Objects.equals(rule.getCategoryValue(), filter.value())
                && usage.objects().stream()
                        .flatMap(item -> item.columns().stream())
                        .anyMatch(column -> rule.getCategoryId().equals(column.columnId())
                                && column.usages().contains("FILTER"));
    }

    /**
     * 结果按冻结的日期、单位、返回行数和十进制精确对账，不能混淆空值、零和无行。
     */
    static boolean matches(Content test, QueryDataVO actual, QueryProtocol.TimeSelection time) {
        var rows = actual.getRows();
        if (rows == null || actual.isTruncated()) {
            return false;
        }
        if ("NUMERIC".equals(test.getMode())) {
            // 简单计数题不允许额外的分组、列或结果截断。
            return rows.size() == 1
                    && rows.get(0).size() == 1
                    && Objects.toString(test.getExpectedCount())
                            .equals(rows.get(0).get(0));
        }
        var rule = test.getMetricRule();
        var expected = test.getExpectedMetric();
        if (time == null
                || !rule.getFromDate().toString().equals(time.start())
                || !rule.getToDate().toString().equals(time.end())) {
            return false;
        }
        try {
            // 固定规则已核验的逐日状态转换与独立问数回读共用，不能宽松解释空值和缺行。
            return KnowledgeMetricComparison.matches(expected, CandidateMetricExecutor.observed(rule, actual));
        } catch (SQLException invalid) {
            // 不符合指标结果契约的真实交付不能通过。
            return false;
        }
    }

    /**
     * 发布前重新核实运行时绑定的模型和流程，不能借用旧模型成绩。
     */
    public boolean current(String request, long candidate) {
        var row = requests.get(request);
        return row != null && row.validation() && current(row, candidate);
    }

    /**
     * 权限、向量模型及题单另由原验证流程核验。
     */
    private boolean current(Request row, long candidate) {
        if (row.runInput() == null) {
            return false;
        }
        var input = json.read(row.runInput(), RunInput.class);
        try {
            return input.bindings().contains(candidate)
                    && Objects.equals(input.workflowVersion(), models.workflowVersion())
                    && input.generationRevision()
                            == (QueryProtocol.unified(input.workflowVersion()) ? 0L : models.revision("sql-generate"))
                    && input.semanticRevision() == models.revision("sql-semantic-check")
                    && Objects.equals(input.intentRevision(), models.revision("intent"))
                    && Objects.equals(input.rerankRevision(), models.rerankRevision())
                    && Objects.equals(
                            input.repairRevision(),
                            QueryProtocol.unified(input.workflowVersion()) ? null : models.repairRevision())
                    && (input.outputRevision() == null || input.outputRevision() == models.revision("output-meaning"));
        } catch (BizIllegalException | QueryFailure unavailable) {
            // 模型不可用时成绩失效。
            return false;
        }
    }

    /**
     * 从实际 SQL 血缘收集覆盖的关联，不以题干或参考规则推断。
     */
    public Set<String> relations(String request) {
        var row = requests.get(request);
        if (row == null
                || !row.validation()
                || !"RESULT_DELIVERED".equals(row.state())
                || !"SUCCEEDED".equals(row.executionState())
                || row.executionId() == null
                || row.usageRefs() == null) {
            // 只有实际执行并交付的数值题可以证明关联覆盖。
            return Set.of();
        }
        return json.read(row.usageRefs(), QueryUsage.class).facts().stream()
                .filter(ref -> "RELATION".equals(ref.kind()))
                .map(QueryUsage.FactRef::targetId)
                .collect(Collectors.toSet());
    }
}
