package com.dataocean.module.query.service;

import com.dataocean.common.Ids;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryProtocol.Grouping;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.QueryGoal;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 核对意图与规划绑定。只有不含排行决定的旧回执才使用原话补齐。
 */
final class QueryRanking {

    /**
     * 规划和参数修正都必须原样保留结构化要求，不用原话重新推断方向或组数。
     */
    static boolean matches(Plan plan, QueryGoal goal, List<Basis> bases) {
        var rank = goal.ranking();
        var group = plan.grouping();
        if (!goal.ranked()) {
            // 非排名问题不能凭规划示例得到排序或截取。
            return rank.limit() == null
                    && (group == null
                            || (goal.memberCount() == null || goal.dimension() != null)
                                    && group.order() == null
                                    && group.limit() == null);
        }
        if (group == null
                || group.field() == null
                || "VALUES".equals(plan.operation())
                || plan.metric() == null
                || plan.metric().isBlank()
                || goal.measure() == null
                || goal.measure().isBlank()
                || goal.dimension() == null
                || goal.dimension().isBlank()
                || !("ASC".equals(rank.order()) || "DESC".equals(rank.order()))
                || !rank.order().equals(group.order())
                || !Objects.equals(rank.limit(), group.limit())
                || rank.limit() != null && (rank.limit() < 1 || rank.limit() > QueryJdbc.MAX_RESULT_ROWS)) {
            // 遗漏、超限、方向相反或组数不符都不能进入执行。
            return false;
        }
        // 目标本身点名已发布指标时，禁止用其他同单位的指标替代。
        var metrics = QueryMetricOutput.explicitNames(goal.measure(), bases);
        if (metrics.size() == 1 && !QueryMetricOutput.matchesName(plan, metrics.get(0))) {
            return false;
        }
        var selected = bases.stream()
                .filter(basis -> Ids.text(basis.binding().id()).equals(plan.binding()))
                .toList();
        if (selected.stream().noneMatch(basis -> basis.labels().containsKey(group.field()))) {
            // 其他发布中的列不能替当前提议提供依据。
            return false;
        }
        var fields = dimensions(selected, goal.dimension());
        // 有确切名称或别名时必须命中。其他口语映射仍要经同版列校验与独立语义复核。
        return fields.isEmpty() || fields.contains(group.field());
    }

    /**
     * 仅从允许的发布中按已确认维度名查找真实候选。
     */
    private static List<QueryProtocol.Field> dimensions(List<Basis> bases, String dimension) {
        return bases.stream()
                .flatMap(basis -> basis.labels().keySet().stream()
                        .filter(field -> QueryRequestedScope.matchesDimension(basis, field, dimension)))
                .distinct()
                .toList();
    }

    /**
     * 必须带有排名对象。前几天、前几月及仅给出分档的表述不触发自动补列。
     */
    private static final Pattern RANK = Pattern.compile("(排(?:在)?最前(?:面)?的?|最[高低多少大小]的?|(?:排(?:名|在)?)?前)\\s*"
            + "([0-9]{1,6}|[一二两三四五六七八九]?十[一二三四五六七八九]?|[一二两三四五六七八九])"
            + "\\s*(?:名的?|种|个(?!月|季度|小时|星期|工作日|自然[日月])|家|台|条|组|项|位|的)\\s*"
            + "([\\p{L}\\d_]{1,32}?)(?=分别|是|有哪|[，,。；;！？!?\\s]|$)");

    /**
     * 明确升序时，“前几名”按最小值取；不能从指标名猜测越高还是越低越好。
     */
    private static final Pattern ASCENDING = Pattern.compile("升序|从低到高|从少到多|从小到大");

    /**
     * 中文十进制位的固定位序，“两”只在数词中换成“二”。
     */
    private static final String DIGITS = "零一二三四五六七八九";

    /**
     * 兼容旧回执。返回空值表示排名条件冲突或缺少唯一字段，交回原轮次澄清。
     */
    static Plan align(Plan plan, String question, List<Basis> bases) {
        var rank = RANK.matcher(question);
        if (!rank.find()) {
            // 普通问题和仅改变日期的后续提问保持现有计划。
            return plan;
        }
        if ("VALUES".equals(plan.operation())) {
            // “前十”可以是已确认的分档，但“最高的”和“排名”不能退化为未排序明细。
            return "前".equals(rank.group(1))
                            && plan.filters() != null
                            && !plan.filters().isEmpty()
                    ? plan
                    : null;
        }
        int limit = count(rank.group(2));
        String dimension = rank.group(3);
        boolean lowest = rank.group(1).matches("最[低少小]的?");
        String order = lowest || ASCENDING.matcher(question).find() ? "ASC" : "DESC";
        if (limit < 1 || limit > QueryJdbc.MAX_RESULT_ROWS || rank.find()) {
            // 一个计划只能承接一个有界排行。
            return null;
        }

        var selected = bases.stream()
                .filter(basis -> Ids.text(basis.binding().id()).equals(plan.binding()))
                .toList();
        var fields = dimensions(selected, dimension);
        var proposed = plan.grouping();
        if (proposed != null
                && (proposed.limit() != null && proposed.limit() != limit
                        || proposed.order() != null && !order.equals(proposed.order())
                        || !fields.isEmpty() && !fields.contains(proposed.field()))) {
            // 不用猜测值替换模型明确提出的另一维度或方向。
            return null;
        }
        if (proposed == null && fields.size() != 1) {
            // 未确认的同义表达交给用户澄清，不维护行业词表。
            return null;
        }
        var grouping = new Grouping(proposed == null ? fields.get(0) : proposed.field(), order, limit);
        return new Plan(
                plan.decision(),
                plan.clarification(),
                plan.binding(),
                plan.operation(),
                plan.metric(),
                plan.unit(),
                plan.fields(),
                plan.filters(),
                plan.time(),
                grouping);
    }

    /**
     * 只解析命中排名语法的阿拉伯数字或一至九十九的中文数词。
     */
    private static int count(String text) {
        if (Character.isDigit(text.charAt(0))) {
            return Integer.parseInt(text);
        }
        String value = text.replace('两', '二');
        int ten = value.indexOf('十');
        if (ten < 0) {
            return DIGITS.indexOf(value);
        }
        int tens = ten == 0 ? 1 : DIGITS.indexOf(value.charAt(0));
        return tens * 10 + (value.endsWith("十") ? 0 : DIGITS.indexOf(value.charAt(ten + 1)));
    }

    /**
     * 无状态的排行核验无需实例。
     */
    private QueryRanking() {}
}
