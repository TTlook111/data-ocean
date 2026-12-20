package com.dataocean.module.query.service;

import com.dataocean.common.Ids;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.query.mapper.QueryRequestMapper;
import com.dataocean.module.query.mapper.QueryRequestMapper.Request;
import com.dataocean.module.query.service.QueryDispatch.Action;
import com.dataocean.module.query.service.QueryDispatch.Stage;
import com.dataocean.module.query.service.QueryProtocol.RerankOrder;
import com.dataocean.module.query.service.QueryProtocol.RunInput;
import com.dataocean.module.query.service.QueryTableSelection.Scope;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 只提供当前轮次可以使用的候选知识，复用已固定的理解和排序回执。
 */
@Service
@Slf4j
@RequiredArgsConstructor
class QueryEvidenceRetrieval {
    /**
     * 与 Python 的召回及重排协议一致，独立于规划正文上限和获准发布数。
     */
    private static final int MAX_RECALL_HITS = 12;

    /**
     * 向量召回预算独立于排序及规划。
     */
    private static final int RETRIEVAL_TIMEOUT_SECONDS = 19;

    /**
     * 保证证据始终在本轮原发起人的规则范围内。
     */
    private final QueryRunAccess runAccess;

    /**
     * 从正式发布回读索引及确切片段。
     */
    private final QueryCorpus corpus;

    /**
     * 在候选带入上轮语境时重新核实历史。
     */
    private final QueryContext context;

    /**
     * 发起有固定修订的问数节点调用。
     */
    private final QueryModels models;

    /**
     * 按当前租约保存已采用的重排决定。
     */
    private final QueryRequestMapper requests;

    /**
     * 按正式协议写入可恢复的排序决定。
     */
    private final JsonCodec json;

    /**
     * 只从仍受当前权限约束的正式索引取证据，模型回包后再次核对。
     */
    RetrievedBasis retrieveBasis(
            Request row,
            String signature,
            String question,
            RunInput frozen,
            QueryModels.Run run,
            QueryProtocol.Memory memory,
            boolean fixedDateFollowup,
            QueryCalendar calendar,
            QueryHistory reference) {
        String search = reference != null ? reference.search() : retrievalText(question, memory);
        QueryProtocol.Intent intent = null;
        if (frozen.intentRevision() != null && !fixedDateFollowup) {
            // 问题和历史上下文仅在本轮申请人的规则仍有效时发给已分配的理解模型。
            verifyHistory(row, signature, memory);
            try {
                // 保留原问题与已核验的上轮检索上下文，再补充理解节点整理的表达。
                intent = readIntent(row, frozen.intentRevision(), run, memory, signature, frozen, calendar);
                var flow = new QueryDispatch(models, run);
                boolean missing = Boolean.TRUE.equals(intent.ambiguous()) && "MEMBERS".equals(intent.ambiguity());
                boolean candidate = missing
                        && (reference != null
                                ? reference.shortValue() != null
                                        && (intent.goal() == null
                                                || intent.goal().memberCount() == null)
                                : canResolvePreviousValue(row.question(), row.supplement(), memory, intent));
                if (flow.active()
                        ? flow.next(
                                        Stage.INTENT,
                                        Set.of(Action.RECALL, Action.WAIT),
                                        missing ? "MEMBERS_MISSING" : null,
                                        candidate ? "VALUE_CANDIDATE" : null)
                                == Action.WAIT
                        : missing && !candidate) {
                    // 还缺少名单时不调用向量和重排，保留原问与已识别的部分成员继续等待。
                    return new RetrievedBasis(List.of(), null, intent);
                }
                var understood = intent.retrievalQuery();
                if (!question.equals(understood)) {
                    // 原样返回时已有本轮原话，避免重复加入同一句。
                    search += "\n" + understood;
                }
            } finally {
                // 外部理解期间取消或撤权时，不进入后续知识检索。
                runAccess.requireRules(row, signature);
            }
        }
        var indexes = runAccess.asActor(row, () -> {
            // 只为可信原发起者取得当前仍有权使用的索引。
            runAccess.requireRules(row, signature);
            context.verify(row, signature, memory);
            return corpus.indexes(row.sourceId(), frozen.bindings());
        });
        if (indexes.isEmpty()) {
            // 正式知识范围为空时按知识不足结束。
            throw QueryFailure.knowledge();
        }
        List<QueryProtocol.Hit> hits;
        try {
            // 调用属于同一运行的正式召回节点。
            hits = models.retrieve(run, search, indexes, RETRIEVAL_TIMEOUT_SECONDS);
        } finally {
            // 即使上游返回失败，也先落实在等待期间发生的取消与撤权。
            runAccess.requireRules(row, signature);
        }
        var bindingIds = frozen.bindings().stream().map(Ids::text).collect(Collectors.toSet());
        if (hits.size() > MAX_RECALL_HITS
                || hits.stream().anyMatch(hit -> hit == null || !bindingIds.contains(hit.binding()))
                || hits.stream().distinct().count() != hits.size()) {
            // 数量、身份及所属绑定都须合法，不允许重复片段占用规划名额。
            throw QueryFailure.technical();
        }
        var ranked = rankBasis(row, signature, search, frozen, run, memory, hits);
        if (Integer.valueOf(3).equals(run.workflowVersion())
                && row.supplement() == null
                && memory.recent().isEmpty()) {
            // 有界编码域用于核对原话中的范围和排除，不能更改发布候选或原问题。
            runAccess.requireRules(row, signature);
            intent = models.bindScope(run, row.question(), intent, ranked.bases());
        }
        var candidates = ranked.bases();
        if (intent != null && candidates.size() > QueryCorpus.MAX_PLAN_EVIDENCE) {
            // 只接受原列表的完整排列，任何越界、重复或丢失都禁止进入规划。
            runAccess.requireRules(row, signature);
            var order = models.prioritize(run, intent, candidates).order();
            if (!QueryReranking.permutation(order, candidates.size())) {
                throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
            }
            candidates = order.stream().map(ranked.bases()::get).toList();
        }
        return new RetrievedBasis(candidates, ranked.modelRevision(), intent);
    }

    /**
     * 原问复用自己的回执，补充单独识别并按真实来源标记。
     */
    private QueryProtocol.Intent readIntent(
            Request row,
            long revision,
            QueryModels.Run run,
            QueryProtocol.Memory memory,
            String signature,
            RunInput frozen,
            QueryCalendar calendar) {
        if (memory.recent().isEmpty()
                && memory.earlier().isEmpty()
                && (calendar != null
                        ? calendar.restated()
                        : QueryDates.restatesMonth(row.question(), row.supplement()))) {
            // 原问只有月份且没有可用前文，补充是首份完整问题，不能让模型对不存在的条件做替换。
            var stated = models.understand(run, revision, QueryModels.MODEL_TIMEOUT_SECONDS, row.supplement(), memory);
            var conditions = stated.conditions() == null
                    ? null
                    : stated.conditions().stream()
                            .map(term -> new QueryProtocol.RequestedTerm(
                                    term.phrase(), term.value(), term.field(), term.mode(), "SUPPLEMENT", "APPEND"))
                            .toList();
            return new QueryProtocol.Intent(
                    stated.retrievalQuery(),
                    conditions,
                    stated.ambiguous(),
                    stated.ambiguity(),
                    stated.scopeReference(),
                    null,
                    stated.goal());
        }
        var original = models.understand(
                new QueryModels.Run(run.id(), run.version(), 0, run.workflowVersion()),
                revision,
                QueryModels.MODEL_TIMEOUT_SECONDS,
                row.question(),
                memory);
        var scopeReference = Boolean.TRUE.equals(frozen.scopedFollowups()) ? original.scopeReference() : null;
        if (row.supplement() == null) {
            // 原问的条件和回指都保留原始来源。
            return original.conditions() == null
                    ? original
                    : new QueryProtocol.Intent(
                            original.retrievalQuery(),
                            original.conditions().stream()
                                    .map(term -> term.from("QUESTION"))
                                    .toList(),
                            original.ambiguous(),
                            original.ambiguity(),
                            scopeReference,
                            null,
                            original.goal());
        }
        runAccess.requireRules(row, signature);
        // 新版补充只解析最新答复，较早的条件从本轮已核权回执还原。
        boolean structured = original.goal() != null && original.goal().ranking() != null;
        boolean needsMembers = "MEMBERS".equals(original.ambiguity());
        boolean unified = QueryProtocol.structured(frozen.workflowVersion());
        boolean includeContext = unified && row.clarification() != null || scopeReference != null || structured;
        var terms = new ArrayList<QueryProtocol.RequestedTerm>();
        if (original.conditions() != null) {
            // 旧回执可只有检索文字，完整回执保留原问条件。
            original.conditions().forEach(term -> terms.add(term.from("QUESTION")));
        }
        var answers = frozen.clarifications();
        var current = answers.isEmpty() ? null : answers.get(answers.size() - 1);
        // 仅允许本轮已经明确定位到的唯一缺项，不能从当前答复反推另一个字段。
        var pending = unified && !needsMembers
                ? (scopeReference == null ? missingDimension(row.question(), original) : scopeReference)
                : null;
        var prefix = new StringBuilder();
        var goal = unified || structured ? original.goal() : null;
        for (int i = 0; i < answers.size() - 1; i++) {
            // 原始位置按同一分隔符平移，不能用后一次回复重解释前一次的排除和覆盖。
            var past = answers.get(i);
            if (past.intent() != null) {
                addTerms(terms, past.intent(), prefix.toString(), pending, past);
                if (!needsMembers && past.intent().goal() != null) {
                    goal = past.intent().goal();
                }
            }
            prefix.append(past.answer()).append('；');
        }
        var expected = needsMembers && goal != null ? goal.memberCount() : null;
        int received = QueryProtocol.Intent.suppliedMembers(terms);
        var amendment = current == null ? null : current.intent();
        if (amendment == null) {
            // 初次补充和接管共用步骤编号。已解析的名单人数只决定剩余槽位，不改变原始意图。
            amendment = models.understandSupplement(
                    run,
                    revision,
                    QueryModels.MODEL_TIMEOUT_SECONDS,
                    current == null ? row.supplement() : current.answer(),
                    memory,
                    includeContext ? row.clarification() : null,
                    includeContext ? row.question() : null,
                    expected == null || expected <= received ? null : expected - received,
                    unified
                            ? new QueryProtocol.ClarificationContext(
                                    goal,
                                    answers.stream()
                                            .limit(Math.max(0, answers.size() - 1))
                                            .map(QueryProtocol.Clarification::answer)
                                            .toList())
                            : null);
            if (current != null
                    && requests.freezeDecision(
                                    row.id(), row.runVersion(), run.answerPath("intent"), json.write(amendment))
                            != 1) {
                // 旧代次不得覆盖已经冻结的补充。
                throw QueryFailure.technical();
            }
        }
        if (original.conditions() == null && amendment.conditions() == null && scopeReference == null) {
            // 不改变旧检索回执的形状。
            return amendment;
        }
        addTerms(terms, amendment, prefix.toString(), pending, current);
        boolean answeredEarlier =
                pending != null && terms.stream().anyMatch(term -> pending.equals(term.replyDimension()));
        if (answeredEarlier) {
            // 已在对应轮次回答的占位不能随下一次补充复活。
            terms.removeIf(
                    term -> "QUESTION".equals(term.source()) && term.value() == null && pending.equals(term.field()));
            scopeReference = pending;
        }
        // 当前补充、此前的有效回答与未补齐名单分别核对。
        boolean resolved = Boolean.FALSE.equals(amendment.ambiguous())
                && Boolean.TRUE.equals(amendment.resolvesClarification())
                && ("METRIC".equals(original.ambiguity())
                        || amendment.conditions() != null
                                && !amendment.conditions().isEmpty());
        if (resolved
                && amendment.conditions() != null
                && scopeReference == null
                && !needsMembers
                && answers.size() <= 1) {
            // 已回答唯一缺项时只移走空占位，用户其他原始条件和补充的真实出处保持不变。
            var missing = missingDimension(row.question(), original);
            if (missing != null
                    && amendment.conditions().size() == 1
                    && QueryRequestedScope.answersReference(
                            amendment.conditions().get(0).from("SUPPLEMENT"),
                            row.supplement(),
                            missing,
                            dimensionPrompt(missing).equals(row.clarification()))) {
                terms.removeIf(term ->
                        "QUESTION".equals(term.source()) && term.value() == null && missing.equals(term.field()));
                scopeReference = missing;
            }
        }
        // 名单和回指都须得到有效补充，空回答不能把已限定的集合放宽到全体。
        boolean originalAmbiguous = (scopeReference != null || needsMembers)
                && Boolean.TRUE.equals(original.ambiguous())
                && !resolved
                && !answeredEarlier;
        if (expected != null && QueryProtocol.Intent.suppliedMembers(terms) != expected) {
            // 跨答复重复的同名成员不能抵扣数量。真实源列等价仍在范围核验时去重。
            originalAmbiguous = true;
        }
        if (!needsMembers
                && amendment.goal() != null
                && (unified || amendment.goal().ranking() != null)) {
            // 只有补充节点给出的完整目标可以替换此前排行，不能从检索改写恢复。
            goal = amendment.goal();
        } else if ("RANKING".equals(original.ambiguity())) {
            // 没有补齐目标时继续追问。
            originalAmbiguous = true;
        }
        return new QueryProtocol.Intent(
                amendment.retrievalQuery(),
                terms,
                originalAmbiguous ? Boolean.TRUE : amendment.ambiguous(),
                originalAmbiguous ? original.ambiguity() : amendment.ambiguity(),
                scopeReference,
                unified
                                && !originalAmbiguous
                                && Boolean.TRUE.equals(amendment.resolvesClarification())
                                && Boolean.FALSE.equals(amendment.ambiguous())
                        ? Boolean.TRUE
                        : null,
                goal);
    }

    /**
     * 上一轮已有实际筛选且当前没有名单数量时，允许先查发布映射再判定是否真的缺少成员。
     */
    static boolean canResolvePreviousValue(
            String question, String supplement, QueryProtocol.Memory memory, QueryProtocol.Intent intent) {
        if (supplement != null
                || memory.recent().isEmpty()
                || intent.goal() != null && intent.goal().memberCount() != null
                || QueryRequestedScope.shortFollowupValue(question) == null) {
            // 多成员与补答依旧需要按原请求逐一补齐。
            return false;
        }
        var previous = memory.recent().get(memory.recent().size() - 1).plan();
        return previous != null
                && previous.filters() != null
                && !previous.filters().isEmpty();
    }

    /**
     * 只接受原话中明确、唯一且缺值的正向维度。分组、名单和否定条件不作单值补全。
     */
    static String missingDimension(String question, QueryProtocol.Intent intent) {
        if (!"SCOPE".equals(intent.ambiguity()) || intent.scopeReference() != null || intent.conditions() == null) {
            return null;
        }
        var missing = intent.conditions().stream()
                .filter(term -> term.value() == null)
                .toList();
        if (missing.size() != 1) {
            // 多个缺项不得自动分配同一个答复。
            return null;
        }
        var term = missing.get(0);
        var field = term.field();
        return "INCLUDE".equals(term.mode())
                        && term.action() == null
                        && field != null
                        && !field.isBlank()
                        && field.length() <= 80
                        && term.phrase() != null
                        && term.phrase().contains(field)
                        && question.contains(term.phrase())
                        && (intent.goal() == null || !field.equals(intent.goal().dimension()))
                ? field
                : null;
    }

    /**
     * 缺值提示与回执匹配共用同一原话维度，不让模型自拟的提问改变值的归属。
     */
    static String dimensionPrompt(String dimension) {
        return "请补充要查询的" + dimension + "。";
    }

    /**
     * 所有补充共用来源与原文位置核验，未提供条件的旧回执不产生筛选。
     */
    static void addTerms(
            List<QueryProtocol.RequestedTerm> terms,
            QueryProtocol.Intent intent,
            String prefix,
            String pending,
            QueryProtocol.Clarification turn) {
        if (intent.conditions() == null) {
            return;
        }
        for (var raw : intent.conditions()) {
            var term = raw.after(prefix);
            if (pending != null
                    && turn != null
                    && intent.conditions().size() == 1
                    && Boolean.FALSE.equals(intent.ambiguous())
                    && Boolean.TRUE.equals(intent.resolvesClarification())
                    && dimensionPrompt(pending).equals(turn.prompt())
                    && QueryRequestedScope.answersReference(term, turn.answer(), pending, true)) {
                // 先核对这一次短答，不把累计补充串当成多个待绑定成员。
                term = new QueryProtocol.RequestedTerm(
                        term.phrase(),
                        term.value(),
                        term.field(),
                        term.mode(),
                        term.source(),
                        term.action(),
                        term.through(),
                        pending);
            }
            terms.add(term);
        }
    }

    /**
     * 指标待确定时，只列出当前用户已获准的召回片段提供的确认指标。
     */
    String metricClarification(List<QueryCorpus.Basis> bases) {
        var options = bases.stream()
                .flatMap(basis -> basis.facts().values().stream())
                .filter(fact -> "METRIC".equals(fact.getTarget().getKind()))
                .map(fact -> fact.getLabel())
                .filter(label -> label != null && !label.isBlank() && label.length() <= 32)
                .distinct()
                .limit(3)
                .toList();
        return options.isEmpty() ? "你想看哪个指标？" : "你想看哪个指标？可查看" + String.join("、", options) + "。";
    }

    /**
     * 在调用规划模型前固定指定表的依据范围，首轮漏召回时定向补查。
     */
    Scope planningScope(
            Request row, String signature, RunInput frozen, QueryProtocol.Memory memory, RetrievedBasis retrieval) {
        var recalled = retrieval.bases();
        if (!QueryTableSelection.mayMentionTable(row.question(), row.supplement())) {
            // 采用 Python 返回的候选次序，容量受平台上限约束。
            return new Scope(recalled, java.util.Set.of());
        }
        var matching = QueryTableSelection.recalledScope(recalled, row.question(), row.supplement());
        if (matching.isPresent()) {
            // 已有指定表的候选时，规划只使用这些候选。
            return matching.orElseThrow();
        }
        return runAccess.asActor(row, () -> {
            // 补查仍受本轮发布、原发起者和当前权限约束。
            runAccess.requireRules(row, signature);
            context.verify(row, signature, memory);
            var scope =
                    corpus.targetedScope(row.sourceId(), frozen.bindings(), recalled, row.question(), row.supplement());
            runAccess.requireRules(row, signature);
            return scope;
        });
    }

    /**
     * 外发前及回包后都从当前授权下的发布版本回看候选正文。
     */
    private List<QueryCorpus.Basis> verifiedBasis(
            Request row, String signature, QueryProtocol.Memory memory, List<QueryProtocol.Hit> hits) {
        return runAccess.asActor(row, () -> {
            // 复核查询权限、检索表述依赖的历史，以及每条片段的确切身份。
            runAccess.requireRules(row, signature);
            context.verify(row, signature, memory);
            return corpus.bases(row.sourceId(), hits);
        });
    }

    /**
     * 复用已有召回集合，只在多候选且配置可用时尝试排序。
     */
    private RetrievedBasis rankBasis(
            Request row,
            String signature,
            String search,
            RunInput frozen,
            QueryModels.Run run,
            QueryProtocol.Memory memory,
            List<QueryProtocol.Hit> hits) {
        var bases = verifiedBasis(row, signature, memory, hits);
        Long revision = frozen.rerankRevision();
        var flow = new QueryDispatch(models, run);
        boolean available = revision != null && revision != 0L;
        boolean rerank = flow.active()
                ? flow.next(
                                Stage.HITS,
                                Set.of(Action.USE_HITS, Action.RERANK),
                                available ? "RERANK_AVAILABLE" : null,
                                hits.size() > 1 ? "MULTIPLE" : null)
                        == Action.RERANK
                : available && hits.size() > 1;
        if (rerank && (!available || hits.size() < 2)) {
            throw QueryFailure.technical("QUERY_PROTOCOL_INVALID");
        }
        if (!rerank) {
            // 旧快照、单候选和未配置模型都沿用现有召回路径。
            return new RetrievedBasis(bases, null);
        }
        var answers = frozen.clarifications();
        var decision = !run.clarified()
                ? frozen.rerank()
                : answers.isEmpty()
                        ? frozen.clarifiedRerank()
                        : answers.get(answers.size() - 1).rerank();
        if (decision == null) {
            RerankOrder order = null;
            try {
                // 仅向第三方提交已核验正文以及本轮相同检索表述。
                order = models.rerank(
                        run,
                        revision,
                        QueryModels.MODEL_TIMEOUT_SECONDS,
                        search,
                        bases.stream().map(QueryCorpus.Basis::text).toList());
            } catch (QueryFailure | BizIllegalException unavailable) {
                if (unavailable instanceof QueryFailure failure && "RECOVERY_PENDING".equals(failure.state())) {
                    // 原重排仍可能完成，先核实同一回执。
                    throw failure;
                }
                // 无法恢复的可选重排回退到原始候选次序。
                log.info("问数候选重排回退，request={}", row.id());
            }
            bases = verifiedBasis(row, signature, memory, hits);
            decision = QueryReranking.decide(hits, order);
            var path =
                    !run.clarified() ? "$.rerank" : answers.isEmpty() ? "$.clarifiedRerank" : run.answerPath("rerank");
            if (requests.freezeDecision(row.id(), row.runVersion(), path, json.write(decision)) != 1) {
                // 结果和回退都需要固定，迟到结果不能改变已发出的规划输入。
                throw QueryFailure.technical();
            }
        }
        return new RetrievedBasis(QueryReranking.restore(hits, bases, decision), decision.applied() ? revision : null);
    }

    /**
     * 下游读取实际获准的证据次序及采用的模型修订。
     */
    record RetrievedBasis(List<QueryCorpus.Basis> bases, Long modelRevision, QueryProtocol.Intent intent) {
        /**
         * 排序阶段只负责核对候选，不改写问题理解回执。
         */
        private RetrievedBasis(List<QueryCorpus.Basis> bases, Long modelRevision) {
            this(bases, modelRevision, null);
        }
    }

    /**
     * 在可信原发起人下核实轮次归属、当前规则和历史证据。
     */
    void verifyHistory(Request row, String signature, QueryProtocol.Memory memory) {
        runAccess.asActor(row, () -> {
            runAccess.requireRules(row, signature);
            context.verify(row, signature, memory);
            return null;
        });
    }

    /**
     * 检索使用有界同源上下文，步骤回执指纹同时绑定原提问和已确认条件。
     */
    private String retrievalText(String question, QueryProtocol.Memory memory) {
        if (memory.recent().isEmpty()) {
            // 没有可采用的前文时只使用当前用户原话。
            return question;
        }
        var prior = memory.recent().get(memory.recent().size() - 1);
        var metric = prior.plan() == null ? "" : Objects.toString(prior.plan().metric(), "");
        return question + "\n同源上轮：" + prior.question() + "\n已确认指标：" + metric;
    }
}
