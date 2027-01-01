package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataocean.module.query.service.QueryModels.MemberQuery;
import com.dataocean.module.query.service.QueryModels.Next;
import com.dataocean.module.query.service.QueryModels.Presence;
import com.dataocean.module.query.service.QueryModels.Resolution;
import com.dataocean.module.query.service.QueryProtocol.Changes;
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Intent;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QueryProtocol.RequestedTerm;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 成员取证不提供其他列、其他名字或更改统计口径的机会。
 */
class QueryMemberContractTest {
    /**
     * 站点维度的已核实物理字段。
     */
    private final Field field = new Field("meter", "site");

    /**
     * 唯一获准的原始参数。
     */
    private final Condition original = new Condition(field, "青峰站点");

    /**
     * 候选必须能从用户本次的同一等值筛选定位。
     */
    private final MemberQuery lookup = new MemberQuery(original, "青峰");

    /**
     * 使用受控单值计划检验只改变参数的回执。
     */
    private Resolution bound(Condition value) {
        var filters = List.of(value);
        var plan = new Plan("READY", null, "4", "SUM", "供电量", "度", List.of(new Field("meter", "kwh")), filters);
        return new Resolution(Next.READY, plan, null, null, false, filters);
    }

    /**
     * 测试第五版与无变更字段的旧回执。
     */
    private Intent request(String variant) {
        var changes = new Changes("UNSET", "TOTAL", null, null, null, null, "VALUE", null, null, null);
        var word = "foreign".equals(variant) ? "另一个站点" : original.value();
        var terms = List.of(new RequestedTerm(word, word, null, "INCLUDE"));
        return new Intent(
                "站点",
                "nullList".equals(variant) ? null : terms,
                false,
                null,
                null,
                null,
                null,
                null,
                "legacy".equals(variant) ? null : changes);
    }

    /**
     * 确认两种唯一匹配及无法唯一确定时的停点。
     */
    @Test
    void acceptsOnlyVerifiedParameter() {
        var start = bound(original);
        lookup.requireRequest(true, false, request("same"), start);
        lookup.requireReply(start, start, new Presence(true, false));
        lookup.requireReply(start, bound(new Condition(field, "青峰")), new Presence(false, true));
        lookup.requireReply(
                start, new Resolution(Next.WAIT, null, "请选择名称", null, false, List.of()), new Presence(true, true));
        assertThat(QueryProtocol.structured(5)).isTrue();
        assertThat(QueryProtocol.dispatched(5)).isTrue();
        assertThatThrownBy(() -> QueryProtocol.structured(99)).isInstanceOf(QueryFailure.class);
    }

    /**
     * 请求端禁止越界、伪造候选或切换资格。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "policy",
                "generated",
                "missing",
                "legacy",
                "nullTerm",
                "nullValue",
                "negative",
                "member",
                "null",
                "blank",
                "other",
                "duplicate",
                "lost",
                "missingParameter",
                "foreign",
                "nullList"
            })
    void rejectsUnknownEvidence(String mode) {
        var term =
                switch (mode) {
                    case "nullTerm" -> null;
                    case "nullValue" -> new Condition(field, null);
                    case "negative" -> new Condition(field, "青峰站点", true);
                    case "member" -> new Condition(field, "青峰站点", false, true);
                    default -> original;
                };
        var candidate =
                switch (mode) {
                    case "null" -> null;
                    case "blank" -> " ";
                    case "other" -> "南山";
                    case "duplicate" -> original.value();
                    default -> lookup.candidate();
                };
        var source = bound(original);
        var input = new Resolution(
                Next.READY,
                "missingParameter".equals(mode)
                        ? bound(new Condition(field, "南山")).plan()
                        : source.plan(),
                null,
                null,
                false,
                "lost".equals(mode) ? List.of() : source.conditions());
        var proposal = new MemberQuery(term, candidate);
        assertThatThrownBy(() -> proposal.requireRequest(
                        !"policy".equals(mode),
                        "generated".equals(mode),
                        "missing".equals(mode) ? null : request(mode),
                        input))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 证据返回后不能重新申请查询、调换成员、篡改历史或改变任意其他参数。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "loop", "plan", "noValue", "both", "history", "retain", "field", "exclude", "member", "fake", "swap",
                "tamper"
            })
    void rejectsChangedPlan(String mode) {
        var value =
                switch (mode) {
                    case "field" -> new Condition(new Field("meter", "secret"), "青峰");
                    case "exclude" -> new Condition(field, "青峰", true);
                    case "member" -> new Condition(field, "青峰", false, true);
                    case "fake" -> new Condition(field, "南山");
                    case "swap" -> original;
                    default -> new Condition(field, "青峰");
                };
        var result = new Resolution(
                "plan".equals(mode) ? Next.PLAN : Next.READY,
                "tamper".equals(mode) ? bound(original).plan() : bound(value).plan(),
                null,
                "history".equals(mode) ? "42" : null,
                "retain".equals(mode),
                "noValue".equals(mode) ? List.of() : List.of(value),
                "loop".equals(mode) ? lookup : null);
        assertThatThrownBy(() -> lookup.requireReply(bound(original), result, new Presence("both".equals(mode), true)))
                .isInstanceOf(QueryFailure.class);
    }
    /** 名录原值必须存在且唯一。重名、未命中或替换成未给出的短名均须阻断。 */
    @Test
    void exactNameRequiresOneAuthorizedMatch() {
        var exact = new MemberQuery(original, original.value(), "DIRECTORY");
        var start = bound(original);
        exact.requireRequest(true, false, request("valid"), start);
        exact.requireReply(start, start, new Presence(true, false, false));
        for (var proof : List.of(
                new Presence(false, false, false), new Presence(true, false, true), new Presence(false, true, false))) {
            assertThatThrownBy(() -> exact.requireReply(start, start, proof)).isInstanceOf(QueryFailure.class);
        }
        var unknown = new MemberQuery(original, original.value(), "EXTRA");
        assertThatThrownBy(() -> unknown.requireRequest(true, false, request("valid"), start))
                .isInstanceOf(QueryFailure.class);
    }
}
