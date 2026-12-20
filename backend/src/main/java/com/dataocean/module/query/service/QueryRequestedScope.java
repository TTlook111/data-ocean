package com.dataocean.module.query.service;

import com.dataocean.common.Ids;
import com.dataocean.module.governance.service.SemanticCatalog;
import com.dataocean.module.query.entity.dto.QueryEvidenceSnippetDTO;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryProtocol.CandidateEvidence;
import com.dataocean.module.query.service.QueryProtocol.CandidateExclusion;
import com.dataocean.module.query.service.QueryProtocol.ColumnIdentity;
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.ConditionComparison;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.JoinAssessment;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.RequestedTerm;
import com.dataocean.module.query.service.QuerySql.BoundFilter;
import com.dataocean.module.query.service.QuerySql.Compiled;
import com.dataocean.module.query.service.QuerySql.ValueComparison;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 一轮查询共用的用户条件及其物理字段依据，发布各自应用固定条件。
 */
record QueryRequestedScope(
        List<RequestedTerm> terms, List<VerifiedCondition> verified, Set<Field> governed, Set<Field> edited) {

    /**
     * 实际日期已由 Java 绑定，无维度的重复日期不再作为额外业务筛选。
     */
    static boolean repeatsVerifiedDate(RequestedTerm term, QueryDates.DateSelection dates) {
        return term != null
                && term.field() == null
                && term.action() == null
                && "INCLUDE".equals(term.mode())
                && dates.repeats(term.value());
    }

    /**
     * 简短追问只提取一个取值，明确说出其他业务条件时继续正常规划。
     */
    private static final Pattern SHORT_VALUE_FOLLOWUP =
            Pattern.compile("^\\s*(?:那(?:么)?|换成)\\s*([\\p{L}\\p{N}_ -]{1,40}?)\\s*呢[？?。\\s]*$");

    /**
     * 上一轮已核验的筛选及其原始请求，用于编译和派发前核对。
     *
     * @param verified 当前候选确认的物理列和值
     * @param previous 提供实际筛选的历史轮次
     */
    record ReferencedFilter(VerifiedCondition verified, QueryProtocol.MemoryTurn previous) {
        /**
         * 只向模型说明由当前证据确认的参数。
         */
        String value() {
            return verified.condition().value();
        }

        /**
         * 沿用实际筛选时仍复用普通条件的物理列和发布冲突核对。
         */
        QueryRequestedScope merge(QueryRequestedScope scope) {
            var field = verified.condition().field();
            if (scope == null) {
                // 旧模型回执允许省略条件清单。
                return new QueryRequestedScope(List.of(), List.of(verified), Set.of(field), Set.of(field));
            }
            if (scope.edited().contains(field)) {
                // 当前明确编辑与回指冲突时暂停，避免按错误的范围执行。
                return scope.verified().stream()
                                .filter(item -> field.equals(item.condition().field()))
                                .toList()
                                .equals(List.of(verified))
                        ? scope
                        : null;
            }
            var conditions = new ArrayList<>(scope.verified());
            conditions.add(verified);
            var governed = new LinkedHashSet<>(scope.governed());
            governed.add(field);
            var edited = new LinkedHashSet<>(scope.edited());
            edited.add(field);
            return new QueryRequestedScope(
                    scope.terms(), List.copyOf(conditions), Set.copyOf(governed), Set.copyOf(edited));
        }
    }

    /**
     * 从上次实际使用的授权列构造封闭候选。只外发名称及方向，不外发值或无关列。
     */
    static ReferencedFilter authorizedReference(
            List<Basis> bases,
            QueryProtocol.MemoryTurn previous,
            QueryUsage usage,
            String dimension,
            Function<QueryHistory.Reference, QueryHistory.Choice> select) {
        if (previous == null || usage == null || previous.plan().filters() == null) {
            return null;
        }
        var entries = new LinkedHashMap<VerifiedCondition, Set<String>>();
        for (var basis : bases) {
            if (!Ids.text(basis.binding().id()).equals(previous.plan().binding())) {
                continue;
            }
            for (var condition : previous.plan().filters()) {
                var field = condition.field();
                var column = QueryCorpus.confirmedColumn(basis, field);
                if (column == null || QueryCorpus.isDateField(basis, field) || !usage.usedFilter(basis, field)) {
                    continue;
                }
                // 相同物理条件可能来自多个章节，合并同一身份的授权名称。
                var verified = new VerifiedCondition(physical(basis, field), condition);
                var names = entries.computeIfAbsent(verified, key -> new LinkedHashSet<>());
                names.add(field.column());
                names.add(basis.labels().get(field));
                var fact = basis.fact("COLUMN", column.columnId());
                if (fact != null) {
                    names.add(fact.getLabel());
                    names.add(fact.getContent().path("businessName").asText(""));
                    QueryAliases.names(fact.getContent()).forEach(names::add);
                }
            }
        }
        if (entries.isEmpty()) {
            return null;
        }
        var verified = List.copyOf(entries.keySet());
        var fields = new ArrayList<QueryHistory.Field>();
        entries.forEach((key, names) -> fields.add(new QueryHistory.Field(
                fields.size(),
                names.stream()
                        .filter(Objects::nonNull)
                        .filter(name -> !name.isBlank())
                        .sorted()
                        .toList(),
                key.condition().excluded())));
        var choice = select.apply(new QueryHistory.Reference(dimension, fields));
        var index = choice.index();
        if (index == null) {
            return null;
        }
        if (index < 0
                || index >= verified.size()
                || verified.get(index).condition().excluded()) {
            throw QueryFailure.planTargetMismatch();
        }
        // 用原执行和当前发布独立验证唯一性，Python 不能通过序号授权另一个字段。
        var proof = resolveReference(bases, previous, usage, dimension);
        if (proof == null || !proof.verified().equals(verified.get(index))) {
            throw QueryFailure.planTargetMismatch();
        }
        return proof;
    }

    /**
     * 从本轮可用发布中定位上一轮实际执行且用户明确回指的等值筛选。
     */
    static ReferencedFilter resolveReference(
            List<Basis> bases, QueryProtocol.MemoryTurn previous, QueryUsage usage, String dimension) {
        if (previous == null || usage == null || previous.plan().filters() == null) {
            // 历史缺失时不得从模型草案反推原筛选。
            return null;
        }
        var matches = new LinkedHashSet<VerifiedCondition>();
        for (var basis : bases) {
            if (!Ids.text(basis.binding().id()).equals(previous.plan().binding())) {
                // 名称相同的其他发布不能代替原执行依据。
                continue;
            }
            previous.plan().filters().stream()
                    .filter(filter -> matchesDimension(basis, filter.field(), dimension)
                            && usage.usedFilter(basis, filter.field()))
                    .forEach(filter -> matches.add(new VerifiedCondition(physical(basis, filter.field()), filter)));
        }
        if (matches.size() != 1) {
            // 没有唯一实际值时由用户确认。
            return null;
        }
        var verified = matches.iterator().next();
        return verified.condition().excluded() ? null : new ReferencedFilter(verified, previous);
    }

    /**
     * 用正式字段、列说明和已发布别名识别维度，适用于不同来源的业务字段。
     */
    private static boolean identifiesDimension(Basis basis, Field field, String dimension) {
        var column = QueryCorpus.confirmedColumn(basis, field);
        if (column == null || QueryCorpus.isDateField(basis, field)) {
            // 日期仍使用独立时间解析和绑定。
            return false;
        }
        var fact = basis.fact("COLUMN", column.columnId());
        return dimension.equalsIgnoreCase(field.column())
                || dimension.equalsIgnoreCase(basis.labels().get(field))
                || fact != null
                        && (dimension.equalsIgnoreCase(fact.getLabel())
                                // 治理展示名与物理列名、说明和查询别名独立，沿用筛选也要核对该正式名称。
                                || dimension.equalsIgnoreCase(fact.getContent()
                                        .path("businessName")
                                        .asText("")
                                        .strip())
                                || QueryAliases.names(fact.getContent()).anyMatch(dimension::equalsIgnoreCase));
    }

    /**
     * 唯一名称短答可从原问的回指确认维度，带明示维度的补充继续使用原有规则。
     */
    static boolean answersReference(RequestedTerm term, String supplement, String dimension, boolean isReferenceReply) {
        return term != null
                && "SUPPLEMENT".equals(term.source())
                && "INCLUDE".equals(term.mode())
                && ("APPEND".equals(term.action()) || "REPLACE".equals(term.action()))
                && (dimension.equalsIgnoreCase(term.field())
                        || dimension.equals(term.replyDimension())
                        || isReferenceReply
                                && term.field() == null
                                && term.value() != null
                                && term.value().equals(term.phrase())
                                && clauses(supplement).equals(List.of(term.value())));
    }

    /**
     * 一个肯定的查找动作可为同句中的完整业务状态提供方向依据。
     */
    private static final Pattern POSITIVE_SELECTION = Pattern.compile("哪些|哪几个|哪几项|列出|找出|选出|(?i:\\bwhich\\b)");

    /**
     * 原话明确排除或存在组合时，保持原有范围校验。
     */
    private static final Pattern NEGATIVE_SELECTION =
            Pattern.compile("排除|剔除|去掉|不要|不含|不包括|不查|不看|不列|不统计|不是|不属于|不等于|以外|之外|除去|或|任一|之一|"
                    + "(?i:\\b(?:exclude|except|without|not|or)\\b)");

    /**
     * 示范写法可能提及编号，但不能据此将它补成实际过滤条件。
     */
    private static final Pattern EXAMPLE_MENTION = Pattern.compile("例如|比如|举例|示例|(?i:\\b(?:for example|such as)\\b)");

    /**
     * 省略「编号」时只处理含字母和数字的完整编码，纯数值继续走已有范围核对。
     */
    private static final Pattern EXPLICIT_CODE =
            Pattern.compile("(?=[A-Za-z0-9_-]*[A-Za-z])(?=[A-Za-z0-9_-]*[0-9])[A-Za-z0-9][A-Za-z0-9_-]*");

    /**
     * 获取原话里的候选值，维度必须再用前轮过滤和发布映射核对。
     */
    static String shortFollowupValue(String question) {
        if (question == null) {
            return null;
        }
        var input = SHORT_VALUE_FOLLOWUP.matcher(question);
        return input.matches() ? input.group(1).strip() : null;
    }

    /**
     * 只有旧条件中的维度可能命中时才进入沿用口径的分支。
     */
    static boolean mentionsPreviousDimension(Basis basis, Plan previous, String value) {
        if (basis.binding() == null || !Ids.text(basis.binding().id()).equals(previous.binding())) {
            return false;
        }
        return governedValues(basis, value).stream().anyMatch(candidate -> previous.filters().stream()
                .anyMatch(filter -> filter.field().equals(candidate.field())));
    }

    /**
     * 只替换一个可证明的旧等值筛选，保留其他字段、指标及已绑定的整个时间范围。
     */
    static Plan replacePreviousValue(QuerySql compiler, Basis basis, Plan previous, String value) {
        var candidates = governedValues(basis, value);
        if (candidates.size() != 1) {
            // 相同字面值命中多个字段或编码时不能自行选一个。
            return null;
        }
        var replacement = candidates.get(0);
        var old = previous.filters().stream()
                .filter(filter -> filter.field().equals(replacement.field()))
                .toList();
        if (old.size() != 1
                || old.get(0).excluded()
                || compiler.provenFixedFilters(basis, previous).stream()
                        .anyMatch(fixed -> fixed.field().equals(replacement.field()))) {
            // 固定口径、排除条件或原来没有筛选的维度不能被省略式追问改写。
            return null;
        }
        var filters = previous.filters().stream()
                .map(filter -> filter.field().equals(replacement.field()) ? replacement : filter)
                .toList();
        return compiler.withTime(previous, filters, previous.time());
    }

    /**
     * 从本片段已确认的业务值映射查找候选，按实际源字段类型核验参数。
     */
    static List<Condition> governedValues(Basis basis, String value) {
        var matches = new LinkedHashSet<Condition>();
        for (var field : basis.labels().keySet()) {
            // 日期仍由既有时间绑定处理，维度取值不得模糊匹配商品名。
            var column = QueryCorpus.confirmedColumn(basis, field);
            if (column == null || QueryCorpus.isDateField(basis, field)) {
                continue;
            }
            var fact = basis.fact("COLUMN", column.columnId());
            if (fact == null) {
                continue;
            }
            for (var mapping : fact.getContent().path("valueMappings")) {
                // 仅接受准确的发布编码或含义，禁止从文本猜测实际编码。
                var code = mapping.path("code").asText();
                if (!code.isBlank()
                        && (value.equals(code)
                                || value.equals(mapping.path("meaning").asText())
                                || QueryAliases.matches(mapping, value))) {
                    var condition = new Condition(field, code);
                    if (bindLiteral(basis, condition) != null) {
                        matches.add(condition);
                    }
                }
            }
        }
        return List.copyOf(matches);
    }

    /**
     * 优先匹配实际治理，随后核对规划提供的同一原话字面值。
     */
    private enum FieldMatch {
        CONFIRMED,
        ALIAS,
        LITERAL_PLAN
    }

    /**
     * 真实列世代和修订须一致，即使另一候选有相同逻辑表列名。
     */
    private record PhysicalField(Field field, long object, long generation, long column, long revision) {}

    /**
     * 原话经授权资料绑定后的参数与物理列。
     */
    private record VerifiedCondition(PhysicalField field, Condition condition) {}

    /**
     * 同一物理字段匹配到的编码，以其获准目录核对实际等值关系。
     */
    private record MatchedField(Basis basis, LinkedHashMap<BoundFilter, Condition> values) {}

    /**
     * 先确定编辑的字段和候选值，整列操作可覆盖尚未确认唯一值的旧编辑。
     */
    private record LocatedEdit(RequestedTerm term, PhysicalField field, MatchedField match) {}

    /**
     * 保留原句和条件值的绝对位置，旧回执也使用实际出现次数定位。
     */
    private record PositionedTerm(RequestedTerm term, boolean supplement, int end) {}

    /**
     * 核对原话片段并对各可信候选统一解析，同一用户条件只接受唯一的字段和实际值。
     */
    static QueryRequestedScope resolve(
            List<Basis> bases,
            Plan plan,
            List<RequestedTerm> terms,
            String question,
            String supplement,
            ValueComparison comparison) {
        return resolve(bases, plan, terms, question, supplement, comparison, null);
    }

    /**
     * 原话确认后，允许单值澄清沿用原问已明确的维度。
     */
    static QueryRequestedScope resolve(
            List<Basis> bases,
            Plan plan,
            List<RequestedTerm> terms,
            String question,
            String supplement,
            ValueComparison comparison,
            String answeredDimension) {
        if (terms.size() > 16 || terms.stream().anyMatch(term -> !grounded(term, question, supplement))) {
            // 没有明确原话的模型草案不能成为用户要求。
            return null;
        }
        var compiler = new QuerySql();
        var governed = new LinkedHashSet<Field>();
        var edited = new LinkedHashSet<Field>();
        var ordered = inSourceOrder(
                terms.stream()
                        .flatMap(term -> groupMembers(bases, plan, term))
                        .map(term -> completeSelectedValue(bases, plan, term))
                        .toList(),
                question,
                supplement);
        if (ordered == null || ordered.size() > 16) {
            // 原文中的出现位置无法核对，不能猜操作顺序。
            return null;
        }
        for (var basis : bases) {
            // 所选及其他召回发布中的固定条件都可能被模型复述。
            compiler.provenFixedFilters(basis, plan).forEach(condition -> governed.add(condition.field()));
        }
        var active = new ArrayList<LocatedEdit>();
        for (var term : ordered) {
            // 优先采用原话和已确认字段，源列等值匹配先于模型的字段建议。
            var locatedTerm = answeredDimension != null
                            && term.field() == null
                            && answersReference(term, supplement, answeredDimension, true)
                    ? new RequestedTerm(
                            term.phrase(),
                            term.value(),
                            answeredDimension,
                            term.mode(),
                            term.source(),
                            term.action(),
                            term.through())
                    : term;
            if (locatedTerm == term
                    && (describesWholeDimension(bases, plan, term)
                            || term.field() == null
                                    && term.action() == null
                                    && "INCLUDE".equals(term.mode())
                                    && describesGroup(bases, plan, term.phrase(), term.value()))) {
                // 全量汇总不是对名为“所有”的值做等值筛选，也不撤销其他已确认条件。
                continue;
            }
            var matches = new LinkedHashMap<PhysicalField, MatchedField>();
            for (var basis : bases) {
                // 字面相同的治理值不需要请求源库比较。
                locate(compiler, basis, plan, locatedTerm, matches, null, FieldMatch.CONFIRMED);
            }
            if (matches.isEmpty()) {
                // 立足相同的 JDBC 类型和源库规则识别已发布编码的字面别名。
                for (var basis : bases) {
                    // 由源库等值规则确认编码变体。
                    locate(compiler, basis, plan, locatedTerm, matches, comparison, FieldMatch.CONFIRMED);
                }
            }
            if (matches.isEmpty()) {
                // 字段别名只有在确切字段名找不到时生效，取值也须经当前治理确认。
                for (var basis : bases) {
                    locate(compiler, basis, plan, locatedTerm, matches, comparison, FieldMatch.ALIAS);
                }
            }
            if (matches.isEmpty() && locatedTerm == term) {
                // 无治理值对应时，仍允许规划为原话字面值建议已获准的列。
                for (var basis : bases) {
                    // 规划仍须遵守原话指定的维度和原值。
                    locate(compiler, basis, plan, term, matches, comparison, FieldMatch.LITERAL_PLAN);
                }
            }
            if (matches.isEmpty() && locatedTerm == term && shorthandIdentifier(term)) {
                // 对象简称只用指标已确认的必填编号和原话字面值补足字段身份。
                for (var basis : bases) {
                    locateShorthandIdentifier(compiler, basis, plan, term, matches);
                }
            }
            if (matches.isEmpty() && locatedTerm == term && describesSelectedSource(bases, plan, term)) {
                // 真实字段和映射优先。指标前的来源简称不再冒充额外筛选。
                continue;
            }
            if (matches.isEmpty() && locatedTerm == term && supplement != null) {
                // 原条件尚无法绑定时，给后续同列替换一次核实机会，不把占位传给业务库。
                locateReplacedField(bases, ordered, term, supplement, matches);
            }
            if (matches.size() != 1) {
                // 只能修改已绑定到唯一本轮物理字段的范围。
                return null;
            }
            var match = matches.entrySet().iterator().next();
            var field = match.getKey();
            if ("REPLACE".equals(term.action()) || clearsField(term)) {
                // 整列编辑在确认最终取值前消除作废的条件和撤销操作。
                active.removeIf(previous -> previous.field().equals(field));
            }
            if (!clearsField(term)) {
                // 定向撤销只对当前仍有可能生效的值比较。
                active.add(new LocatedEdit(term, field, match.getValue()));
            }
            edited.add(field.field());
            governed.add(field.field());
        }
        var verified = effectiveConditions(active, comparison);
        if (verified == null || verified.size() > 8) {
            // 仅确认最终生效条件的歧义和八项限制。
            return null;
        }
        return new QueryRequestedScope(ordered, List.copyOf(verified), Set.copyOf(governed), Set.copyOf(edited));
    }

    /**
     * 原问可能把数量和维度的说明误作值。只有后续单值明确替换同一已确认列，才允许暂存无值编辑。
     * 真实值和已命名的筛选在常规匹配中处理，其他列、普通追加、排除及歧义不在此处消解。
     */
    private static void locateReplacedField(
            List<Basis> bases,
            List<RequestedTerm> ordered,
            RequestedTerm original,
            String supplement,
            Map<PhysicalField, MatchedField> matches) {
        if (!"QUESTION".equals(original.source())
                || !"INCLUDE".equals(original.mode())
                || original.action() != null
                || original.field() != null
                || original.value() == null
                || NEGATIVE_SELECTION.matcher(original.phrase()).find()
                || bases.stream().anyMatch(basis -> !governedValues(basis, original.value())
                        .isEmpty())) {
            return;
        }
        var replies = ordered.stream()
                .filter(term -> "SUPPLEMENT".equals(term.source()))
                .toList();
        if (replies.size() != 1
                || !"REPLACE".equals(replies.get(0).action())
                || !"INCLUDE".equals(replies.get(0).mode())
                || !supplement.equals(replies.get(0).value())) {
            // 用户列举多个值或发起其他编辑时，不能将答复自动配给某项条件。
            return;
        }
        for (var basis : bases) {
            // 必须由答复本身的发布编码定位真实列，规划的字段提议不参与此处确认。
            for (var confirmed : governedValues(basis, supplement)) {
                var field = confirmed.field();
                var column = QueryCorpus.confirmedColumn(basis, field);
                var content = basis.fact("COLUMN", column.columnId()).getContent();
                var names = Stream.concat(
                        QueryAliases.names(content),
                        Stream.of(
                                field.column(),
                                content.path("businessName").asText(""),
                                basis.labels().get(field)));
                if (names.anyMatch(name ->
                        name != null && name.length() > 1 && original.value().endsWith(name))) {
                    // 无值编辑仍须被后续同一物理列的 REPLACE 移除，否则 effectiveConditions 会拒绝。
                    matches.putIfAbsent(physical(basis, field), new MatchedField(basis, new LinkedHashMap<>()));
                }
            }
        }
    }

    /**
     * 同列的枚举被提取为一个整体时，只有各项均精确匹配同一分组列的发布编码才可分开绑定。
     * 保留原句和包含方向，补充、排除、歧义和作为整体发布的名称都走普通核验。
     */
    private static Stream<RequestedTerm> groupMembers(List<Basis> bases, Plan plan, RequestedTerm term) {
        var value = term.value();
        if (plan.grouping() == null
                || value == null
                || !value.contains("、")
                || term.field() != null
                || !"QUESTION".equals(term.source())
                || term.action() != null
                || !"INCLUDE".equals(term.mode())
                || bases.stream()
                        .anyMatch(basis -> !governedValues(basis, value).isEmpty())) {
            return Stream.of(term);
        }
        var members = value.split("[、和与及]", -1);
        if (members.length > 8) {
            // 不截掉超出允许范围的成员。
            return Stream.of(term);
        }
        for (var member : members) {
            // 跨列同名、未知值和缺项都不能通过规划猜测。
            var matched = bases.stream()
                    .flatMap(basis -> governedValues(basis, member).stream())
                    .distinct()
                    .toList();
            if (member.isBlank()
                    || matched.size() != 1
                    || !matched.get(0).field().equals(plan.grouping().field())) {
                return Stream.of(term);
            }
        }
        return Arrays.stream(members)
                .map(member -> new RequestedTerm(term.phrase(), member, null, term.mode(), term.source(), null));
    }

    /**
     * 仅识别原问中与对象名相邻且唯一出现的肯定编码。示例、排除和补充编辑继续走原校验。
     */
    private static boolean shorthandIdentifier(RequestedTerm term) {
        return term.field() != null
                && term.action() == null
                && "INCLUDE".equals(term.mode())
                && EXPLICIT_CODE.matcher(term.value()).matches()
                && !NEGATIVE_SELECTION.matcher(term.phrase()).find()
                && !EXAMPLE_MENTION.matcher(term.phrase()).find()
                && Pattern.compile("(?<!非)" + Pattern.quote(term.field()) + "[\\s:：]*" + Pattern.quote(term.value())
                                + "(?![A-Za-z0-9_$-])")
                        .matcher(term.phrase())
                        .find()
                && Pattern.compile("(?<![A-Za-z0-9_$-])" + Pattern.quote(term.value()) + "(?![A-Za-z0-9_$-])")
                                .matcher(term.phrase())
                                .results()
                                .limit(2)
                                .count()
                        == 1;
    }

    /**
     * 在正式指标必填字段中核对对象简称。规划须原样采用该编码，多列或多来源仍保留歧义。
     */
    private static void locateShorthandIdentifier(
            QuerySql compiler,
            Basis basis,
            Plan plan,
            RequestedTerm term,
            LinkedHashMap<PhysicalField, MatchedField> matches) {
        if (plan.filters() == null
                || plan.filters().stream()
                        .noneMatch(filter -> filter != null
                                && !filter.excluded()
                                && term.value().equals(filter.value()))) {
            return;
        }
        try {
            var rules = QuerySql.confirmedMetricRules(basis, compiler.metric(basis, plan));
            if (rules == null || rules.getRequiredFilterFieldIds() == null) {
                return;
            }
            var name = Pattern.compile(
                    "(?<![A-Za-z0-9_])" + Pattern.quote(term.field())
                            + "(?:\\s*(?:编号|编码|标识|代码)|[\\s_-]+(?:id|number|code))$",
                    Pattern.CASE_INSENSITIVE);
            for (var id : rules.getRequiredFilterFieldIds()) {
                var field = basis.fields().get(id);
                var fact = basis.fact("COLUMN", Ids.parse(id));
                if (field == null
                        || fact == null
                        || Stream.of(
                                        fact.getLabel(),
                                        fact.getContent().path("businessName").asText(""),
                                        fact.getContent().path("meaning").asText(""))
                                .filter(Objects::nonNull)
                                .noneMatch(label -> name.matcher(label.strip()).find())) {
                    continue;
                }
                var condition = new Condition(field, term.value());
                var bound = bindLiteral(basis, condition);
                if (bound == null) {
                    continue;
                }
                // 不让规划在多个已确认编号里自行选一个；没有规划佐证的匹配也计入消歧。
                var found = matches.computeIfAbsent(
                        physical(basis, field), ignored -> new MatchedField(basis, new LinkedHashMap<>()));
                if (plan.filters().stream()
                        .anyMatch(filter -> filter != null
                                && !filter.excluded()
                                && field.equals(filter.field())
                                && term.value().equals(filter.value()))) {
                    found.values().putIfAbsent(bound, condition);
                }
            }
        } catch (QueryFailure incomplete) {
            // 缺少可核对的正式指标时，不采用简称回退。
        }
    }

    /**
     * 两个模型对片段方向不一致时，只用原话中的完整已治理值统一明确的肯定选择。
     */
    private static RequestedTerm completeSelectedValue(List<Basis> bases, Plan plan, RequestedTerm term) {
        if (term.action() != null
                || "SUPPLEMENT".equals(term.source())
                || plan.filters() == null
                || NEGATIVE_SELECTION.matcher(term.phrase()).find()) {
            // 已明确的排除、补充动作或维度不能由候选计划反向改写。
            return term;
        }
        if ("INCLUDE".equals(term.mode())) {
            // 正向条件可能只截出了编号的尾词，按确认原值补齐而不改变选择方向。
            return completeIncludedValue(bases, term);
        }
        if (!"EXCLUDE".equals(term.mode())
                || !POSITIVE_SELECTION.matcher(term.phrase()).find()) {
            return term;
        }
        int start = term.phrase().indexOf(term.value());
        if (term.phrase().indexOf(term.value(), start + 1) >= 0) {
            // 状态片段重复出现时，无法证明本次指的是哪一处。
            return term;
        }
        int fieldAt = term.field() == null ? start : term.phrase().indexOf(term.field());
        if (term.field() != null
                && (fieldAt + term.field().length() != start
                        || term.phrase().indexOf(term.field(), fieldAt + 1) >= 0)) {
            // 原话中单独出现的字段不能被完整状态名覆盖。
            return term;
        }
        var names = matchingPlanNames(bases, plan, name -> {
            int at = term.phrase().indexOf(name);
            return name.length() >= term.value().length()
                    && at >= 0
                    && at <= fieldAt
                    && at + name.length() >= start + term.value().length();
        });
        return completedTerm(term, names);
    }

    /**
     * 模型只截出编号片段时，用原话和已发布映射确认唯一完整编号。
     */
    private static RequestedTerm completeIncludedValue(List<Basis> bases, RequestedTerm term) {
        if (term.field() != null
                || QueryAliases.numericLiteral(term.value())
                || EXAMPLE_MENTION.matcher(term.phrase()).find()
                || bases.stream()
                        .anyMatch(basis -> !governedValues(basis, term.value()).isEmpty())) {
            // 已明确的字段、独立的数字、示例和可用的原映射不改写。
            return term;
        }
        var names = new LinkedHashSet<String>();
        for (var basis : bases) {
            for (var field : basis.labels().keySet()) {
                // 只核对可用发布中的物理字段，规划遗漏或截断的参数不参与决定原话范围。
                var column = QueryCorpus.confirmedColumn(basis, field);
                var fact = column == null || QueryCorpus.isDateField(basis, field)
                        ? null
                        : basis.fact("COLUMN", column.columnId());
                if (fact == null) {
                    continue;
                }
                for (var mapping : fact.getContent().path("valueMappings")) {
                    // 同时核对全部已发布编号；两个真实取值不能因规划只选了一个而被合并。
                    var code = mapping.path("code").asText();
                    if (!code.isBlank()) {
                        Stream.concat(Stream.of(code, mapping.path("meaning").asText()), QueryAliases.names(mapping))
                                .filter(name -> containsFullIdentifier(term, name))
                                .forEach(names::add);
                    }
                }
            }
        }
        return completedTerm(term, names);
    }

    /**
     * 补足编号的前缀或尾词，只接受原句中出现一次的完整已知编号。
     */
    private static boolean containsFullIdentifier(RequestedTerm term, String name) {
        return name.length() > term.value().length()
                && name.length() <= 120
                && (name.startsWith(term.value()) || name.endsWith(term.value()))
                && name.codePoints().anyMatch(Character::isDigit)
                && Pattern.compile("(?<![A-Za-z0-9_$-])" + Pattern.quote(name) + "(?![A-Za-z0-9_$-])")
                                .matcher(term.phrase())
                                .results()
                                .limit(2)
                                .count()
                        == 1;
    }

    /**
     * 核对规划中的真实等值枚举，确认名称来自同一物理列的已发布取值。
     */
    private static Set<String> matchingPlanNames(List<Basis> bases, Plan plan, Predicate<String> matchesName) {
        var names = new LinkedHashSet<String>();
        for (var basis : bases) {
            for (var filter : plan.filters()) {
                // 计划也必须独立选择同一字段的已确认等值参数。
                if (filter == null || filter.excluded()) {
                    continue;
                }
                var column = QueryCorpus.confirmedColumn(basis, filter.field());
                var fact = column == null ? null : basis.fact("COLUMN", column.columnId());
                if (fact == null) {
                    continue;
                }
                for (var mapping : fact.getContent().path("valueMappings")) {
                    // 既有方向修正只核实规划实际选中的状态定义。
                    if (Objects.equals(filter.value(), mapping.path("code").asText())) {
                        Stream.concat(Stream.of(mapping.path("meaning").asText()), QueryAliases.names(mapping))
                                .filter(value -> value.length() <= 120 && matchesName.test(value))
                                .max(Comparator.comparingInt(String::length))
                                .ifPresent(names::add);
                    }
                }
            }
        }
        return names;
    }

    /**
     * 只回填唯一确认的完整值，后续仍须独立核对筛选所绑定的物理字段。
     */
    private static RequestedTerm completedTerm(RequestedTerm term, Set<String> names) {
        if (names.size() != 1) {
            // 完整状态必须唯一，后续仍按已发布的物理字段进行独立核验。
            return term;
        }
        return new RequestedTerm(term.phrase(), names.iterator().next(), null, "INCLUDE", term.source(), null);
    }

    /**
     * 未找到实际业务维度时，以已选源名称证明紧邻指标的主体简称。
     */
    private static boolean describesSelectedSource(List<Basis> bases, Plan plan, RequestedTerm term) {
        return term.field() == null
                && term.action() == null
                && "INCLUDE".equals(term.mode())
                && term.value() != null
                && plan.metric() != null
                && term.phrase().contains(term.value() + plan.metric())
                && !bases.isEmpty()
                && bases.stream()
                        .allMatch(basis -> basis.source() != null
                                && basis.source().name() != null
                                && basis.source().name().equals(term.value()));
    }

    /**
     * 区分独立标识的全体和分组角色，具体编码、同名业务值和补充操作继续核验。
     */
    static boolean repeatsScopeRole(
            List<Basis> bases, Plan plan, RequestedTerm term, QueryProtocol.QueryGoal goal, String question) {
        return term != null
                && term.field() == null
                && term.action() == null
                && "QUESTION".equals(term.source())
                && "INCLUDE".equals(term.mode())
                && grounded(term, question, null)
                && (structuralValue(bases, plan, goal, question, term.value())
                        || repeatsSubset(bases, plan, goal, question, term.value()));
    }

    /**
     * 分子短语和重复抽出的原值必须在相同状态列上对应唯一、相同的确认编码。
     * 独立出现的公共筛选不能在这里被消除，实际分子仍由公式门禁核实。
     */
    private static boolean repeatsSubset(
            List<Basis> bases, Plan plan, QueryProtocol.QueryGoal goal, String question, String value) {
        if (!"COUNT_SHARE".equals(plan.operation())
                || plan.fields() == null
                || plan.fields().size() != 2
                || goal == null
                || goal.subset() == null
                || value == null
                || !goal.subset().contains(value)
                || !question.contains(goal.subset())
                || question.indexOf(value) != question.lastIndexOf(value)) {
            return false;
        }
        var field = plan.fields().get(1);
        var full = bases.stream()
                .flatMap(basis -> governedValues(basis, goal.subset()).stream())
                .distinct()
                .toList();
        var part = bases.stream()
                .flatMap(basis -> governedValues(basis, value).stream())
                .distinct()
                .toList();
        return full.size() == 1 && full.equals(part) && full.get(0).field().equals(field);
    }

    /**
     * 理解和规划中的重复角色共用同一证明。不得删除另一次出现的同名筛选、已知取值或明确名单。
     */
    static boolean structuralValue(
            List<Basis> bases, Plan plan, QueryProtocol.QueryGoal goal, String question, String value) {
        if (goal == null
                || goal.memberCount() != null
                || value == null
                || "VALUES".equals(plan.operation())
                || question.indexOf(value) < 0
                || question.indexOf(value) != question.lastIndexOf(value)) {
            return false;
        }
        var group = plan.grouping();
        boolean structural = value.equals(goal.whole())
                || value.equals(goal.dimension())
                        && group != null
                        && group.field() != null
                        && bases.stream().anyMatch(basis -> matchesDimension(basis, group.field(), value));
        return structural
                && bases.stream().allMatch(basis -> governedValues(basis, value).isEmpty());
    }

    /**
     * 仅识别汇总句中已确认维度的全称量词，具体编码、排除、撤销及未确认的维度仍按常规条件处理。
     */
    private static boolean describesWholeDimension(List<Basis> bases, Plan plan, RequestedTerm term) {
        if (!"INCLUDE".equals(term.mode()) || "REMOVE".equals(term.action()) || "VALUES".equals(plan.operation())) {
            // 明细查询和负向条件不做范围推断。
            return false;
        }
        var value = term.value();
        var dimension = value.replaceFirst("^(?:全部|所有)", "");
        if (dimension.equals(value)) {
            return false;
        }
        String name = dimension.isEmpty() ? term.field() : dimension;
        if (name == null || name.isBlank() || term.field() != null && !name.equals(term.field())) {
            // 拆成量词和字段的模型回执也要在同一分句逐字对上维度。
            return false;
        }
        String phrase = dimension.isEmpty() ? value + name : value;
        // 仅允许明确年月作为分句前缀。不能从任意名称或否定条件中间截取全量表达。
        var clause = Pattern.compile("(?:^|[，,])\\s*(?:按|统计|查询)?\\s*"
                + "(?:\\d{4}\\s*年\\s*(?:0?[1-9]|1[0-2])\\s*月(?:份)?\\s*)?"
                + Pattern.quote(phrase) + "[^，,]*(?:合计|汇总|总额|总计)");
        if (!clause.matcher(term.phrase()).find()
                || bases.stream()
                        .anyMatch(basis -> !governedValues(basis, value).isEmpty())) {
            // 如存在同名的真实业务值，继续走条件绑定和歧义核查。
            return false;
        }
        return bases.stream().anyMatch(basis -> basis.labels().keySet().stream()
                .anyMatch(field -> matchesDimension(basis, field, name)));
    }

    /**
     * “各维度”只能复述已选分组。保留真实同名编码、明确点名和排除语句。
     */
    static boolean describesGroup(List<Basis> bases, Plan plan, String phrase, String value) {
        if (plan.grouping() == null || value == null || !value.startsWith("各")) {
            return false;
        }
        var field = plan.grouping().field();
        var name = value.substring(1);
        // 分组身份由计划和已确认维度共同证明，不枚举维度后面可以接的运算词。
        var instruction = Pattern.compile("(?:^|[，,。；;]|月|按|列出|统计)\\s*" + Pattern.quote(value));
        return instruction.matcher(phrase).find()
                && bases.stream()
                        .noneMatch(basis -> !governedValues(basis, value).isEmpty())
                && bases.stream().anyMatch(basis -> matchesDimension(basis, field, name));
    }

    /**
     * 全量范围和分组使用同一确认维度，“设备”和“设备名称”都须有实际列依据。
     */
    static boolean matchesDimension(Basis basis, Field field, String name) {
        return identifiesDimension(basis, field, name) || identifiesDimension(basis, field, name + "名称");
    }

    /**
     * 仅从允许的发布中按已确认维度名查找真实候选。
     */
    static List<QueryProtocol.Field> dimensions(List<Basis> bases, String dimension) {
        return bases.stream()
                .flatMap(basis -> basis.labels().keySet().stream()
                        .filter(field -> QueryRequestedScope.matchesDimension(basis, field, dimension)))
                .distinct()
                .toList();
    }

    /**
     * 规划及复核共用已核实的维度，保留所有同名列，不按重排顺序任选一个。
     */
    static QueryEvidenceSnippetDTO snippet(Basis basis, QueryProtocol.QueryGoal goal, Integer version) {
        var snippet = basis.snippet();
        if (QueryProtocol.structured(version)) {
            // 在同一授权片段上派生，不能外查缺项。
            snippet.setSemantic(SemanticCatalog.from(basis.facts().values()));
            if (!basis.composed()) {
                // 章节号只对固定的单篇正式知识有意义。
                snippet.setSection(basis.ordinal());
            }
        }
        if (goal != null && goal.dimension() != null) {
            // 仅使用本片段已经核验的目录与别名。
            snippet.setGroupFields(dimensions(List.of(basis), goal.dimension()));
        }
        return snippet;
    }

    /**
     * 原问先于补充，补充内部按原话位置回放，包括同句或重复句里的动作。
     */
    private static List<RequestedTerm> inSourceOrder(List<RequestedTerm> terms, String question, String supplement) {
        var positions = new ArrayList<PositionedTerm>();
        var used = new LinkedHashMap<RequestedTerm, Integer>();
        for (var term : terms) {
            // 完整原句仍用于证明否定上下文，前缀只用于定位该值的这一次出现。
            boolean amendment = "SUPPLEMENT".equals(term.source());
            var source = amendment ? supplement : question;
            var focus = clearsField(term) ? term.field() : term.value();
            var starts = new ArrayList<Integer>();
            int cursor = 0;
            for (var clause : clauses(source)) {
                // 从上一个句尾向后查找可区分字面相同的句子。
                var start = source.indexOf(clause, cursor);
                if (clause.equals(term.phrase())) {
                    starts.add(start);
                }
                cursor = start + clause.length();
            }
            int end;
            if (term.through() != null) {
                // 有定位回执时，由原始文本而不是模型的列表顺序决定操作位置。
                end = term.through().length();
                if (!amendment
                        || !source.startsWith(term.through())
                        || !term.through().endsWith(focus)
                        || starts.stream()
                                .noneMatch(start -> end - focus.length() >= start
                                        && end <= start + term.phrase().length())
                        || positions.stream()
                                .anyMatch(position -> position.supplement()
                                        && position.end() == end
                                        && position.term().through() != null)) {
                    // 两项不能共用同一个定位，否则无法证明实际执行次序。
                    return null;
                }
            } else {
                // 旧回执仅在重复编辑与原句出现次数一一对应时继续处理。
                if (starts.size() > 1 && Collections.frequency(terms, term) != starts.size()) {
                    return null;
                }
                var next = starts.size() == 1 ? 0 : used.merge(term, 1, Integer::sum) - 1;
                end = starts.get(next) + term.phrase().indexOf(focus) + focus.length();
            }
            positions.add(new PositionedTerm(term, amendment, end));
        }
        return positions.stream()
                .sorted(Comparator.comparing(PositionedTerm::supplement).thenComparingInt(PositionedTerm::end))
                .map(PositionedTerm::term)
                .toList();
    }

    /**
     * 使用与候选比较相同的等值测试归并同一物理列的已确认别名。
     */
    private static Condition equivalentValue(MatchedField match, ValueComparison comparison) {
        var representative = match.values().entrySet().stream()
                .min(Comparator.comparing(entry -> entry.getValue().value()))
                .orElse(null);
        if (representative == null
                || match.values().keySet().stream()
                        .anyMatch(candidate -> !QuerySql.sameBoundFilter(
                                match.basis(), representative.getKey(), candidate, comparison))) {
            // 源库实际区分的候选值仍需要澄清。
            return null;
        }
        return representative.getValue();
    }

    /**
     * 定向撤销只影响前面同列同方向的值，最终剩余的值才需要唯一绑定。
     */
    private static List<VerifiedCondition> effectiveConditions(List<LocatedEdit> active, ValueComparison comparison) {
        var verified = new ArrayList<VerifiedCondition>();
        for (int index = 0; index < active.size(); index++) {
            // 撤销本身不会生成 SQL 条件。
            var edit = active.get(index);
            if ("REMOVE".equals(edit.term().action())) {
                continue;
            }
            boolean removed = false;
            boolean uncertain = false;
            for (var undo : active.subList(index + 1, active.size())) {
                // 只比较可能取消当前条件的后续撤销。
                if (!"REMOVE".equals(undo.term().action())
                        || !edit.field().equals(undo.field())
                        || !edit.term().mode().equals(undo.term().mode())) {
                    continue;
                }
                if (edit.term().value().equals(undo.term().value())) {
                    // 用户原样撤销旧范围时无需解决该旧值的多个编码。
                    removed = true;
                    break;
                }
                var previous = edit.match().values().keySet();
                var next = undo.match().values().keySet();
                var pairs = previous.stream()
                        .flatMap(left -> next.stream()
                                .map(right ->
                                        QuerySql.sameBoundFilter(edit.match().basis(), left, right, comparison)))
                        .toList();
                if (!pairs.isEmpty() && pairs.stream().allMatch(Boolean.TRUE::equals)) {
                    // 不同字面但在源库上明确等价的定向撤销同样生效。
                    removed = true;
                    break;
                }
                uncertain |= pairs.contains(true);
            }
            if (removed) {
                continue;
            }
            var condition = equivalentValue(edit.match(), comparison);
            if (uncertain || condition == null) {
                // 部分重叠或多个实际值仍影响查询结果，需要用户确认。
                return null;
            }
            var basis = edit.match().basis();
            var bound = QuerySql.bindFilter(basis, condition);
            if (verified.stream()
                    .noneMatch(previous -> previous.field().equals(edit.field())
                            && QuerySql.sameBoundFilter(
                                    basis, QuerySql.bindFilter(basis, previous.condition()), bound, comparison))) {
                // 追加只补充仍生效的条件，源列等价的重复值保留一份。
                verified.add(new VerifiedCondition(edit.field(), condition));
            }
        }
        return verified;
    }

    /**
     * 撤销整列范围只需辨明字段，无须提供不存在的新值。
     */
    private static boolean clearsField(RequestedTerm term) {
        return "REMOVE".equals(term.action()) && term.value() == null;
    }

    /**
     * 一份名单必须对应唯一物理列。按源库规则去重后再核对成员数，避免缺项、重复值和跨列拼凑。
     */
    QueryRequestedScope withMembers(int count) {
        var groups = verified.stream()
                .filter(item -> !item.condition().excluded())
                .collect(Collectors.groupingBy(VerifiedCondition::field));
        var sets = groups.values().stream().filter(values -> values.size() > 1).toList();
        if (count < 2 || count > 8 || sets.size() != 1 || sets.get(0).size() != count) {
            // 只有多个明确列出的成员才可放宽同一列的等值条件。
            return null;
        }
        var marked = new ArrayList<VerifiedCondition>();
        for (var item : verified) {
            // 排除项及其他实际条件的交集语义保持不变。
            var value = item.condition();
            marked.add(
                    sets.get(0).contains(item)
                            ? new VerifiedCondition(
                                    item.field(), new Condition(value.field(), value.value(), null, true))
                            : item);
        }
        return new QueryRequestedScope(terms, List.copyOf(marked), governed, edited);
    }

    /**
     * 过滤掉模型在受治理范围上提出的条件，候选之间只比较真实的物理输入。
     */
    Plan comparisonPlan(QuerySql compiler, Plan plan) {
        var filters = plan.filters() == null
                ? null
                : plan.filters().stream()
                        .filter(filter ->
                                filter == null || filter.field() == null || !governed.contains(filter.field()))
                        .toList();
        return compiler.withTime(plan, filters, plan.time());
    }

    /**
     * 单独核对同一用户条件与该发布的实际字段和固定规则。
     */
    CandidateExclusion exclusion(QuerySql compiler, Basis basis, Plan plan, ValueComparison comparison) {
        var fixed = compiler.provenFixedFilters(basis, plan);
        for (var requested : verified) {
            // 不允许另一个同名对象代替已绑定的条件字段。
            var condition = requested.condition();
            if (!requested.field().equals(physical(basis, condition.field()))) {
                return excluded(basis, "USER_FIELD_UNAVAILABLE", List.of(), null, null);
            }
            for (var rule : fixed) {
                if (rule.field().equals(condition.field())) {
                    // 包含需等于固定值，排除需与固定值不同。
                    var same = comparison.same(
                            basis,
                            rule.field(),
                            QuerySql.bindFilter(basis, rule).value(),
                            QuerySql.bindFilter(basis, condition).value());
                    if (same == condition.excluded()) {
                        return new CandidateExclusion(
                                Ids.text(basis.binding().id()),
                                basis.ordinal(),
                                "USER_CONDITION_CONFLICT",
                                List.of(rule),
                                candidateEvidence(basis, null, null),
                                new ConditionComparison(condition, same));
                    }
                }
            }
        }
        return null;
    }

    /**
     * 范围修改至少改变一个已定位字段。撤销项须来自上轮实际使用的非固定筛选。
     */
    boolean validChange(Plan previous) {
        if (edited.isEmpty() || previous.filters() == null) {
            return false;
        }
        var assigned = conditions().stream().map(Condition::field).collect(Collectors.toSet());
        return edited.stream()
                .allMatch(field -> assigned.contains(field)
                        || previous.filters().stream().anyMatch(filter -> field.equals(filter.field())));
    }

    /**
     * 为当前候选补入与其他候选相同的用户条件。
     */
    Plan apply(QuerySql compiler, Basis basis, Plan plan) {
        if (edited.isEmpty() || plan.filters() == null) {
            return plan;
        }
        var current = conditions();
        var filters = new ArrayList<>(plan.filters());
        // 当前明确指定的范围覆盖追问中保留的同列旧值，其他列继续按原范围执行。
        filters.removeIf(filter -> filter != null && filter.field() != null && edited.contains(filter.field()));
        var fixed = compiler.provenFixedFilters(basis, plan);
        if (terms.stream().anyMatch(term -> "QUESTION".equals(term.source()) && clearsField(term))
                && fixed.stream()
                        .anyMatch(rule -> edited.contains(rule.field())
                                && current.stream()
                                        .noneMatch(
                                                condition -> condition.field().equals(rule.field())))) {
            // 上轮的固定口径不能通过撤销表面条件改变。
            throw QueryFailure.knowledge();
        }
        // 已核对相容的固定等值范围采用发布原值。排除条件仍进入 SQL 再落实一次。
        current.stream()
                .filter(condition -> condition.excluded()
                        || fixed.stream().noneMatch(rule -> rule.field().equals(condition.field())))
                .forEach(filters::add);
        return compiler.withTime(plan, filters, plan.time());
    }

    /**
     * 供独立复核和用户商品条件核验读取实际绑定值。
     */
    List<Condition> conditions() {
        return verified.stream().map(VerifiedCondition::condition).distinct().toList();
    }

    /**
     * 只输出本轮已核验的发布标识与有限理由。
     */
    static CandidateExclusion excluded(
            Basis basis, String reason, List<Condition> fixed, Plan plan, Compiled compiled) {
        return new CandidateExclusion(
                Ids.text(basis.binding().id()),
                basis.ordinal(),
                reason,
                fixed,
                candidateEvidence(basis, plan, compiled),
                null);
    }

    /**
     * 使用同一取证形状提供已选和未选的实际物理身份与绑定证据。
     */
    static CandidateEvidence candidateEvidence(Basis basis, Plan plan, Compiled compiled) {
        return candidateEvidence(basis, plan, compiled, null);
    }

    /**
     * 编译失败时提供实际检查的关系和日期，成功时记录实际 SQL 范围。
     */
    static CandidateEvidence candidateEvidence(Basis basis, Plan plan, Compiled compiled, JoinAssessment assessment) {
        var columns = basis.labels().keySet().stream()
                .map(field -> physical(basis, field))
                .filter(Objects::nonNull)
                .map(field -> new ColumnIdentity(
                        field.field(),
                        Ids.text(field.object()),
                        field.generation(),
                        Ids.text(field.column()),
                        Ids.text(field.revision())))
                .toList();
        var objects = compiled == null
                ? List.<String>of()
                : compiled.usage().objects().stream()
                        .map(QueryUsage.ObjectRef::objectId)
                        .toList();
        var dates = compiled == null
                ? List.<String>of()
                : compiled.parameters().stream()
                        .filter(LocalDate.class::isInstance)
                        .map(Object::toString)
                        .distinct()
                        .toList();
        var fieldOrder = Comparator.comparing(Field::table).thenComparing(Field::column);
        var keys = compiled == null
                ? List.<List<Field>>of()
                : compiled.joinKeys().stream()
                        .map(pair -> pair.stream().sorted(fieldOrder).toList())
                        .sorted(Comparator.comparing((List<Field> pair) -> pair.get(0), fieldOrder)
                                .thenComparing(pair -> pair.get(pair.size() - 1), fieldOrder))
                        .toList();
        return new CandidateEvidence(basis.snippet(), columns, plan, objects, dates, keys, assessment);
    }

    /**
     * 字段、值和肯定或否定片段均必须来自当前真实的原文。
     */
    private static boolean grounded(RequestedTerm term, String question, String supplement) {
        var source = term != null && "SUPPLEMENT".equals(term.source()) ? supplement : question;
        return term != null
                && term.phrase() != null
                && !term.phrase().isBlank()
                && clauses(source).contains(term.phrase())
                && (term.field() == null
                        || !term.field().isBlank() && term.phrase().contains(term.field()))
                && ("SUPPLEMENT".equals(term.source())
                        ? term.action() != null
                                && Set.of("APPEND", "REPLACE", "REMOVE").contains(term.action())
                        : term.action() == null
                                || "APPEND".equals(term.action())
                                || "QUESTION".equals(term.source()) && clearsField(term))
                && (clearsField(term)
                        ? term.field() != null && term.mode() == null
                        : term.value() != null
                                && !term.value().isBlank()
                                && term.value().length() <= 120
                                && term.phrase().contains(term.value())
                                && ("INCLUDE".equals(term.mode()) || "EXCLUDE".equals(term.mode())));
    }

    /**
     * 句尾用于确认引用和操作次序，逗号、换行与列表仍留在否定上下文中。
     */
    private static List<String> clauses(String source) {
        return source == null
                ? List.of()
                : Arrays.stream(source.split("[。！？!?；;]"))
                        .map(String::strip)
                        .filter(part -> !part.isBlank())
                        .toList();
    }

    /**
     * 只用确认的值映射、明确字段和原话值，规划只能为同一原值提供候选列。
     */
    private static void locate(
            QuerySql compiler,
            Basis basis,
            Plan plan,
            RequestedTerm term,
            LinkedHashMap<PhysicalField, MatchedField> matches,
            ValueComparison comparison,
            FieldMatch match) {
        if (term.field() == null && QueryAliases.numericLiteral(term.value())) {
            // 单独抽出的数字不能靠模型建议的字段或示例编码确认。
            return;
        }
        var fixed = compiler.provenFixedFilters(basis, plan);
        basis.labels().forEach((field, label) -> {
            // 日期条件继续由现有业务日期逻辑绑定。
            var column = QueryCorpus.confirmedColumn(basis, field);
            if (column == null || "date".equalsIgnoreCase(column.nativeType())) {
                return;
            }
            var fact = basis.fact("COLUMN", column.columnId());
            var businessName =
                    fact == null ? "" : fact.getContent().path("businessName").asText("");
            var factLabel = fact == null ? "" : Objects.toString(fact.getLabel(), "");
            boolean alias = match == FieldMatch.ALIAS;
            boolean named = term.field() != null
                    && (alias
                            ? fact != null && QueryAliases.matches(fact.getContent(), term.field())
                            : term.field().equalsIgnoreCase(field.column())
                                    || term.field().equalsIgnoreCase(label)
                                    || term.field().equalsIgnoreCase(factLabel)
                                    || term.field().equalsIgnoreCase(businessName));
            if (alias && !named) {
                // 未提供明确的已确认别名时，当前尝试不能扩宽候选范围。
                return;
            }
            if (term.field() != null && !named) {
                // 原话已限定维度时，不向其他同值字段绑定。
                return;
            }
            if (clearsField(term)) {
                // 已确认字段名足以撤销用户范围，发布固定条件在候选阶段另外落实。
                matches.computeIfAbsent(
                        physical(basis, field), ignored -> new MatchedField(basis, new LinkedHashMap<>()));
                return;
            }
            var values = new LinkedHashSet<String>();
            if (fact != null) {
                // 从已确认编码和业务含义的对应关系取得实际参数。
                for (var mapping : fact.getContent().path("valueMappings")) {
                    var code = mapping.path("code").asText();
                    var meaning = mapping.path("meaning").asText();
                    if (sameLiteral(basis, field, term.value(), code, comparison)
                            || term.value().equals(meaning)
                            || QueryAliases.matches(mapping, term.value())
                            || !meaning.isBlank()
                                    && term.value().startsWith(meaning)
                                    && term.value().length() > meaning.length()
                                    && matchesDimension(
                                            basis, field, term.value().substring(meaning.length()))
                                    && (named
                                            || term.field() == null
                                                    && governedValues(basis, term.value())
                                                            .isEmpty())) {
                        // 描述性尾词只对已有确认映射生效，仍须唯一绑定实际列。
                        values.add(code);
                    }
                }
            }
            boolean knownValue = fixed.stream()
                    .anyMatch(filter -> field.equals(filter.field())
                            && sameLiteral(basis, field, term.value(), filter.value(), comparison));
            if (!alias
                    && values.isEmpty()
                    && (named
                            || knownValue
                            || match == FieldMatch.LITERAL_PLAN
                                    && plan.filters() != null
                                    && plan.filters().stream()
                                            .anyMatch(filter -> filter != null
                                                    && field.equals(filter.field())
                                                    && filter.value() != null
                                                    && sameLiteral(
                                                            basis, field, term.value(), filter.value(), comparison)))) {
                // 字面值已在原话中，且有确认列或术语归属可以绑定。
                values.add(term.value());
            }
            for (var value : values) {
                var condition =
                        "EXCLUDE".equals(term.mode()) ? new Condition(field, value, true) : new Condition(field, value);
                var bound = bindLiteral(basis, condition);
                if (bound != null) {
                    // 位置与物理列已知，多个值的唯一性留到编辑完成后确认。
                    matches.computeIfAbsent(
                                    physical(basis, field), ignored -> new MatchedField(basis, new LinkedHashMap<>()))
                            .values()
                            .putIfAbsent(bound, condition);
                }
            }
            if (named || !values.isEmpty()) {
                // 即使旧值无法绑定，确认的字段仍可让后续整列编辑覆盖它。
                matches.computeIfAbsent(
                        physical(basis, field), ignored -> new MatchedField(basis, new LinkedHashMap<>()));
            }
        });
    }

    /**
     * 业务含义仍根据已确认映射识别，编码字面值按实际列的类型及等值规则比较。
     */
    private static boolean sameLiteral(
            Basis basis, Field field, String input, String code, ValueComparison comparison) {
        if (input.equals(code)) {
            // 相同字面无需再次连接源库，最终仍检查字段类型。
            return true;
        }
        if (comparison == null || code.isBlank()) {
            return false;
        }
        var left = bindLiteral(basis, new Condition(field, input));
        var right = bindLiteral(basis, new Condition(field, code));
        return left != null && right != null && QuerySql.sameBoundFilter(basis, left, right, comparison);
    }

    /**
     * 不能转换为实际源类型的字面值不参与候选等值比较。
     */
    private static BoundFilter bindLiteral(Basis basis, Condition condition) {
        try {
            return QuerySql.bindFilter(basis, condition);
        } catch (QueryFailure invalid) {
            // 绑定仅依据目录与参数本身，未知或不可转换的类型没有已确认的候选值。
            return null;
        }
    }

    /**
     * 当前片段真实可用的物理字段及修订。
     */
    private static PhysicalField physical(Basis basis, Field field) {
        var column = QueryCorpus.confirmedColumn(basis, field);
        if (column == null) {
            return null;
        }
        var entry = basis.tables().get(field.table()).entry();
        return new PhysicalField(field, entry.id(), entry.generation(), column.columnId(), column.revisionId());
    }
}
