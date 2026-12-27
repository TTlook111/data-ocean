package com.dataocean.module.feedback.service;

import com.dataocean.common.Ids;
import com.dataocean.common.PageQuery;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.UserContext;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.feedback.entity.vo.FeedbackGovernanceCandidateVO;
import com.dataocean.module.governance.entity.vo.GovernanceFactOptionVO;
import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;
import com.dataocean.module.governance.service.GovernanceKnowledgeService;
import com.dataocean.module.governance.service.GovernanceTarget;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Reference;
import com.dataocean.module.knowledge.service.KnowledgeDocuments;
import com.dataocean.module.query.entity.vo.FeedbackQuestionVO;
import com.dataocean.module.query.service.QueryService;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/**
 * 从已核权的原问证据缩小治理对象范围，保留人工选择和同源检索。
 */
@Service
@RequiredArgsConstructor
public class FeedbackGovernanceCandidates {

    /**
     * 首屏只保留便于逐项核对的相关对象。
     */
    private static final int LIMIT = 5;

    /**
     * 引用正文按句核对，避免一个章节里无关的表字段一起入选。
     */
    private static final Pattern SENTENCE = Pattern.compile("[。；;！？!?\\r\\n]+");

    /**
     * 回答中用引号或代码样式明确标出的词可以作为弱证据。
     */
    private static final Pattern QUOTED_NAME = Pattern.compile("[“「\u0060]([^”」\u0060\\r\\n]{3,36})[”」\u0060]");

    /**
     * 仅用连续汉字核对原问题与引用句中的共同业务措辞。
     */
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}{3,}");

    /**
     * 复用事项核查资格和原问证据的可见范围。
     */
    private final FeedbackIssueQueryService issues;

    /**
     * 本人当前数据源与输出范围。
     */
    private final AccessScopeService access;

    /**
     * 沿用现行来源与治理确认的资格校验。
     */
    private final GovernanceCatalog catalog;

    /**
     * 回读当前仍可选择的治理确认修订。
     */
    private final GovernanceKnowledgeService governance;

    /**
     * 回读原引用的确切章节和同源名称检索。
     */
    private final KnowledgeDocuments documents;

    /**
     * 获取原查询已经保存的执行使用记录和按权文本。
     */
    private final QueryService queries;

    /**
     * 实际执行优先，引用仅保留与原问相关的条目；已有对象在本轮仍可回看。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<FeedbackGovernanceCandidateVO> list(String id) {
        var issue = issues.detail(id);
        var flow = issue.getKnowledgeWorkflow();
        if (flow == null ? !issue.isCanReview() : !flow.canReview()) {
            throw BizIllegalException.denied();
        }
        var question = issue.getQuestion();
        if (question == null || issue.isEvidenceRestricted()) {
            return List.of();
        }
        long sourceId = Ids.parse(issue.getIssue().sourceId());
        var scope = access.requireSource(UserContext.getUser(), sourceId);
        var source = catalog.source(sourceId, false);
        var evidence = new LinkedHashMap<GovernanceTarget, Basis>();
        queries.feedbackExecutedFacts(question, sourceId)
                .forEach((target, revision) -> evidence.put(target, new Basis("EXECUTED", null, revision, 0)));
        addCitedFacts(evidence, question, scope, source);
        if (evidence.isEmpty()) {
            addAnswerMatches(evidence, question, sourceId);
        }
        if (flow != null && "GOVERNANCE".equals(flow.route()) && flow.fact() != null) {
            // 原已选对象留在首屏，并优先显示已有的真实依据。
            var target = address(sourceId, flow.fact());
            var basis = evidence.getOrDefault(target, new Basis("SELECTED", null, flow.factRevisionId(), 0));
            evidence.put(target, new Basis(basis.kind(), basis.match(), basis.revision(), -1));
        }

        var result = new ArrayList<FeedbackGovernanceCandidateVO>();
        for (var item : evidence.entrySet().stream()
                .sorted(Comparator.comparingInt(
                        candidate -> candidate.getValue().priority()))
                .toList()) {
            try {
                var fact = governance.require(source, item.getKey());
                var label = queries.feedbackText(scope, fact.getLabel());
                if (label != null) {
                    var basis = item.getValue();
                    // 章节正文只在服务端匹配，回传的名称和匹配词仍按问数范围分别校验。
                    result.add(new FeedbackGovernanceCandidateVO(
                            fact.getTarget(),
                            fact.getRevisionId(),
                            label,
                            basis.kind(),
                            queries.feedbackText(scope, basis.match()),
                            basis.revision()));
                }
            } catch (BizIllegalException unavailable) {
                // 已失效或无权读取的历史条目不可选，继续核对其余候选。
            }
            if (result.size() == LIMIT) {
                break;
            }
        }
        return List.copyOf(result);
    }

    /**
     * 同一发布修订按实际命中章节读取；正文引用只能说明相关性。
     */
    private void addCitedFacts(
            Map<GovernanceTarget, Basis> evidence, FeedbackQuestionVO question, AccessScopeVO scope, Source source) {
        var citation = question.getEvidence();
        if (citation == null || citation.getRevisionId() == null || citation.getFragment() < 0) {
            return;
        }
        try {
            long revision = Ids.parse(citation.getRevisionId());
            var row = documents.fromRevision(source.id(), revision);
            if (row == null) {
                return;
            }
            var document = documents.detail(source.id(), Ids.parse(row.getId()), revision);
            var sections = document.getContent().getSections();
            int section = citation.getFragment();
            if (section >= sections.size()) {
                return;
            }
            var body = sections.get(section).getBody();
            if (body == null) {
                return;
            }
            String questionText = normalized(question.getQuestion()) + " " + normalized(question.getSupplement());
            String answer = normalized(question.getAnswerText());
            var sentences = SENTENCE.split(normalized(body));
            var refs = document.getReferences().stream()
                    .filter(ref -> ref.isSelected() && ref.getSectionIndex() == section)
                    .toList();
            var metricRules = citedMetricRules(refs, questionText, scope, source);
            for (var ref : refs) {
                var target = address(source.id(), ref.getTarget());
                var label = normalized(ref.getLabel()).strip();
                if (label.isBlank()) {
                    continue;
                }
                if (mentions(questionText, label)) {
                    evidence.putIfAbsent(target, new Basis("CITED", ref.getLabel(), ref.getFactRevisionId(), 1));
                    continue;
                }
                var match = chapterMatch(questionText, label, sentences);
                var metric = "COLUMN".equals(target.kind())
                        ? metricRules.entrySet().stream()
                                .filter(entry -> mentions(entry.getValue(), label))
                                .map(Map.Entry::getKey)
                                .findFirst()
                                .orElse(null)
                        : null;
                if (metric != null) {
                    evidence.putIfAbsent(target, new Basis("CITED", metric + "的计算字段", ref.getFactRevisionId(), 2));
                } else if (match != null) {
                    evidence.putIfAbsent(target, new Basis("CITED", match, ref.getFactRevisionId(), 3));
                } else if (mentions(answer, label)) {
                    evidence.putIfAbsent(target, new Basis("ANSWER_MATCH", ref.getLabel(), ref.getFactRevisionId(), 4));
                }
            }
        } catch (BizIllegalException unavailable) {
            // 原文档可能因保留期限或权限不可读取，保留已有执行依据与搜索入口。
        }
    }

    /**
     * 用原问点名且确认修订一致的指标公式补足计算字段，不采用指标的新版本猜测原含义。
     */
    private Map<String, String> citedMetricRules(
            List<Reference> refs, String question, AccessScopeVO scope, Source source) {
        var rules = new LinkedHashMap<String, String>();
        for (var ref : refs) {
            if (!"METRIC".equals(ref.getTarget().getKind())
                    || ref.getLabel() == null
                    || !mentions(question, normalized(ref.getLabel()))) {
                continue;
            }
            try {
                var fact = governance.require(source, address(source.id(), ref.getTarget()));
                if (ref.getFactRevisionId().equals(fact.getRevisionId()) && fact.getContent() != null) {
                    var rule = queries.feedbackText(
                            scope, fact.getContent().path("rule").asString());
                    if (rule != null && !rule.isBlank()) {
                        rules.put(ref.getLabel(), normalized(rule));
                    }
                }
            } catch (BizIllegalException unavailable) {
                // 无法核对同一确认修订时，仍保留章节正文能够支持的候选。
            }
        }
        return rules;
    }

    /**
     * 缺少可靠执行和章节候选时，仅用原答表头或显式标出的名称尝试精确匹配。
     */
    private void addAnswerMatches(Map<GovernanceTarget, Basis> evidence, FeedbackQuestionVO question, long source) {
        Set<String> names = new LinkedHashSet<>();
        if (question.getAnswerData() != null && question.getAnswerData().getColumns() != null) {
            question.getAnswerData().getColumns().forEach(column -> names.add(column.getLabel()));
        }
        QUOTED_NAME
                .matcher(Objects.toString(question.getAnswerText(), ""))
                .results()
                .map(match -> match.group(1).strip())
                .forEach(names::add);
        for (String name : names.stream()
                .filter(value -> value != null && value.length() >= 3 && value.length() <= 36)
                .limit(LIMIT)
                .toList()) {
            documents.facts(source, null, null, name, new PageQuery()).getItems().stream()
                    .map(GovernanceFactOptionVO::getFact)
                    .filter(fact -> fact != null && normalized(fact.getLabel()).equals(normalized(name)))
                    .forEach(fact -> evidence.putIfAbsent(
                            address(source, fact.getTarget()), new Basis("ANSWER_MATCH", fact.getLabel(), null, 3)));
        }
    }

    /**
     * 找出同一句里同时出现的对象名和原问业务词；技术名需按完整身份命中。
     */
    private static String chapterMatch(String question, String label, String[] sentences) {
        String best = null;
        for (String sentence : sentences) {
            if (!mentions(sentence, label)) {
                continue;
            }
            var namedScope = QUOTED_NAME
                    .matcher(sentence)
                    .results()
                    .map(match -> match.group(1))
                    .filter(question::contains)
                    .findFirst();
            if (namedScope.isPresent()) {
                return namedScope.get();
            }
            for (var word :
                    HAN.matcher(question).results().map(match -> match.group()).toList()) {
                for (int start = 0; start <= word.length() - 3; start++) {
                    for (int end = Math.min(word.length(), start + 12); end >= start + 3; end--) {
                        String portion = word.substring(start, end);
                        if ((best == null || portion.length() > best.length()) && sentence.contains(portion)) {
                            best = portion;
                        }
                    }
                }
            }
        }
        return best;
    }

    /**
     * 完整限定名避免把相似字段编号或另一个表的同名列当成该条目。
     */
    private static boolean mentions(String text, String name) {
        return name.matches("[a-z0-9_.]+")
                ? Pattern.compile("(?<![a-z0-9_.])" + Pattern.quote(name) + "(?![a-z0-9_.])")
                        .matcher(text)
                        .find()
                : text.contains(name);
    }

    /**
     * 匹配兼容引用正文中用标识符引号标记的限定名。
     */
    private static String normalized(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replace("\u0060", "");
    }

    /**
     * 推荐中的目标仍使用治理模块认可的当前源内身份。
     */
    private static GovernanceTarget address(long source, GovernanceTargetVO target) {
        return new GovernanceTarget(
                source, Ids.parse(target.getObjectId()), target.getKind(), Ids.parse(target.getTargetId()));
    }

    /**
     * 原始修订和命中位置仅用于说明相关性与排序。
     */
    private record Basis(String kind, String match, String revision, int priority) {}
}
