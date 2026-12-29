"""
跨行业验证业务判断归属，所有用例直接运行生产绑定函数。
"""

import asyncio
import json

import pytest

from dataocean_ai.adapters.chat import ModelFailure
from dataocean_ai.query.binding import Priority, bind_metric, prioritize, share
from dataocean_ai.query.contracts import (
    MAX_PLAN_EVIDENCE,
    Intent,
    ModelJob,
    Plan,
    QueryGoal,
    Requirement,
)
from dataocean_ai.query.roles import (
    RoleProof,
    ScopeBinding,
    apply_proof,
    bind_scope,
    independent_unit,
    negated_atom,
    retain_measure,
    unavailable,
)

AMOUNT = {"table": "routes", "column": "fee"}
KEY = {"table": "routes", "column": "id"}
STATE = {"table": "routes", "column": "state"}
METRIC = "运费"


def job(calculations=(), **parts):
    """
    模拟已获准的意图和同一份绑定的确认事实。
    """
    goal = QueryGoal(
        measure=METRIC, answer={"mode": "DATA", "calculations": list(calculations)}, **parts
    )
    return ModelJob(
        model={
            "protocol": "OPENAI_CHAT_COMPLETIONS",
            "modelName": "test",
            "revisionId": "1",
            "endpoint": "local",
        },
        question="线路运费",
        goal=goal,
        evidence=[
            {
                "binding": "1",
                "metrics": [
                    {
                        "name": METRIC,
                        "metricRules": {
                            "operation": "SUM",
                            "fields": [AMOUNT],
                            "unitMode": "FIXED",
                            "unit": "元",
                        },
                    }
                ],
            }
        ],
    )


def proposal(**changes):
    """
    模型不能通过调整列顺序或单位改写公式。
    """
    return Plan.model_validate(
        {"decision": "READY", "binding": "1", "operation": "SUM", "metric": METRIC, **changes}
    )


@pytest.mark.parametrize(
    "kind", ["PERCENT", "TENTHS", "PRODUCT", "AVERAGE", "DIVISION", "PARALLEL"]
)
def test_single_measure_cannot_replace_calculation(kind):
    """
    单项数量无法代替需要额外分母或输入的运算。
    """
    assert bind_metric(job([kind]), proposal()).decision == f"UNSUPPORTED_{kind}"


@pytest.mark.parametrize(
    "operation", ["SUM_PER_DISTINCT", "SUM_RATIO", "SUM_PRODUCT", "SUM_DIFFERENCE"]
)
def test_confirmed_inputs_only(operation):
    """
    绑定缺失输入，拒绝逆序与冲突公式，分母改正必须保持原字段次序。
    """
    current = job()
    rule = current.evidence[0]["metrics"][0]["metricRules"]
    rule.update(operation=operation, fields=[AMOUNT, KEY])
    bound = bind_metric(current, proposal(operation=operation))
    assert [c.model_dump() for c in bound.fields] == [AMOUNT, KEY]
    assert (
        bind_metric(current, proposal(operation=operation, fields=[KEY, AMOUNT])).decision
        == "NO_KNOWLEDGE"
    )
    if operation == "SUM_PER_DISTINCT":
        assert (
            bind_metric(current, proposal(operation="SUM_RATIO", fields=[AMOUNT, KEY])).operation
            == operation
        )
    current.evidence.append(
        {
            "binding": "1",
            "metrics": [{"name": METRIC, "metricRules": dict(rule, fields=[KEY, AMOUNT])}],
        }
    )
    assert bind_metric(current, proposal(operation=operation)).decision == "NO_KNOWLEDGE"


@pytest.mark.parametrize(
    "unit,expected",
    [
        ("元每吨", "READY"),
        ("元／吨", "READY"),
        ("元/笔", "MISSING_UNIT_SCALE"),
        ("万元", "MISSING_UNIT_SCALE"),
        ("元", "MISSING_UNIT_SCALE"),
    ],
)
def test_result_unit_is_separate_from_inputs(unit, expected):
    """
    同一分母的写法可不同，量级、大小写和分母不得替换。
    """
    current = job()
    current.evidence[0]["metrics"][0]["metricRules"]["unit"] = "元/吨"
    assert bind_metric(current, proposal(unit=unit)).decision == expected


@pytest.mark.parametrize("kind,unit", [("TENTHS", "成"), ("PERCENT", "%")])
def test_subset_is_not_a_population_filter(kind, unit):
    """
    只消除确认的分子重复项，排除、另选分母、并列及未映射条件不能放行。
    """
    current = job([kind], subset="退回")
    current.question = "退回占所有任务的比例"
    rule = current.evidence[0]["metrics"][0]["metricRules"]
    rule.update(operation="COUNT_SHARE", fields=[KEY, STATE])

    current.evidence[0]["semantic"] = {"concepts": count_catalog()}
    plan = proposal(operation="COUNT_SHARE", filters=[{"field": STATE, "value": "R"}])
    bound = bind_metric(current, plan)
    assert bound.unit == unit and bound.filters == []
    assert (
        bind_metric(
            current, proposal(operation="COUNT_SHARE", filters=[{"field": STATE, "value": "C"}])
        ).decision
        == "NO_KNOWLEDGE"
    )
    # 当模型在分子保留对象时，同时验证状态短名、同编码完整别名及总体对象。

    current.goal.answer.requirement = requirement("SHARE", "退回的任务", numerator="EQUAL")
    aliases = current.evidence[0]["semantic"]["concepts"][1]["mappings"][0]
    aliases["queryAliases"] = "退回任务"
    current.goal.population = "所有任务"
    current.goal.measure = current.goal.subset = "退回的任务"
    current.question = "所有任务中，退回的任务占百分之几"
    assert bind_metric(current, plan).decision == "READY"
    for text in ("未退回的任务", "退回和完成的任务", "退回的其他任务", "退回的订单"):
        # 不能把前缀、附加条件或者另一对象的词组截为同一个已确认值。
        current.question = "所有任务中，" + text + "占百分之几"
        current.goal.measure = current.goal.subset = text
        assert bind_metric(current, plan).decision == "NO_KNOWLEDGE"
    current.goal.measure = METRIC
    current.goal.subset = "退回"
    current.question = "退回占所有任务的比例"
    current.goal.population = "完成"
    assert bind_metric(current, plan).decision == "MISSING_SHARE_BASE"
    current.goal.population = None
    for phrase in ["未退回", "退回和完成", "另一状态"]:
        current.question = phrase + "占所有任务的比例"
        assert bind_metric(current, plan).decision == "NO_KNOWLEDGE"


def test_preserve_same_named_values_and_other_revisions():
    """
    同名真实值和冲突修订必须保留，原问限制不得静默消失。
    """
    text = "未退回的任务数"
    intent = Intent(
        retrievalQuery=text,
        conditions=[{"phrase": text, "source": "QUESTION", "mode": "INCLUDE", "value": "未退回"}],
        goal={
            "answer": {
                "mode": "DATA",
                "calculations": [],
                "requirement": {
                    "kind": "COUNT_KEYS",
                    "expression": "任务数",
                    "unit": "",
                    "numerator": "UNKNOWN",
                    "denominator": "",
                },
            }
        },
    )
    field = {
        "kind": "COLUMN",
        "objectId": "2",
        "id": "3",
        "revision": "18",
        "label": "state",
        "mappings": [{"code": "R", "meaning": "退回"}],
    }

    def resolve(*columns):
        """
        同版字段由本次请求提供。
        """
        return asyncio.run(bind_scope(ScopeBinding(question=text, intent=intent, domains=columns)))

    assert resolve(field).conditions[0].mode == "EXCLUDE"
    assert resolve(field, dict(field, revision="19")) == intent
    assert (
        resolve(dict(field, mappings=[*field["mappings"], {"code": "X", "meaning": "未退回"}]))
        == intent
    )


@pytest.mark.parametrize("by_unit", [True, False])
def test_recall_window_never_creates_an_evidence_identity(by_unit):
    """
    正式全名或明确结果单位可以保留低位召回，仍须返回全部原始序号。
    """
    result = Intent(retrievalQuery="按线路统计", goal=job().goal)
    if by_unit:
        result.goal.measure = None
        result.goal.answer = result.goal.answer.model_copy(update={"requirement": None})
        result.goal.answer = type(result.goal.answer).model_validate(
            {
                "mode": "DATA",
                "calculations": [],
                "requirement": {
                    "kind": "MEASURE",
                    "expression": "线路",
                    "unit": "元",
                    "numerator": "UNKNOWN",
                    "denominator": "",
                },
            }
        )
    metrics = [[] for _ in range(12)]
    metrics[9] = job().evidence[0]["metrics"]
    order = asyncio.run(prioritize(Priority(intent=result, metrics=metrics))).order
    assert order[:8] == [*range(7), 9]
    assert sorted(order) == list(range(12))


@pytest.mark.parametrize(
    "measure,metric,unit,operation,column",
    [
        ("卖出多少件", "商品销量", "件", "SUM", "quantity"),
        ("托运多少件", "托运量", "件", "SUM", "packages"),
        ("成交订单笔数", "成交订单数", "笔", "COUNT_DISTINCT", "order_id"),
        ("商品种数", "商品种数", "种", "COUNT_DISTINCT", "product_id"),
        ("运单数量", "运单数", "单", "COUNT_DISTINCT", "waybill_id"),
        ("有多少件", "包裹数", "件", "COUNT_DISTINCT", "parcel_id"),
    ],
)
def test_measured_quantities_use_published_grain(measure, metric, unit, operation, column):
    """
    口语数量保留原文，计量单位和相同问法都不能代替已发布的聚合操作及字段。
    """
    text = "甲区每天" + measure + "，按日期升序，只看完成的记录"
    current = job(axis="日期")
    current.goal.measure = measure
    current.question = text
    intent = Intent(retrievalQuery="甲区，按日期升序，只看完成的记录", goal=current.goal)
    proof = RoleProof(kind="COUNT_KEYS", expression="甲区每天" + measure, role="NONE", value="")
    result = apply_proof(intent, text, proof, None)
    assert proof.expression in result.retrievalQuery
    required = result.goal.answer.requirement
    if "多少" in measure:
        # 缺少键身份的计量问法不得强制认定为去重。
        assert required.kind == "MEASURE" and required.unit == unit
    else:
        assert required.kind == "COUNT_KEYS"
    current.goal = result.goal
    target = {"table": "routes", "column": column}
    item = current.evidence[0]["metrics"][0]
    item["name"] = metric
    item["metricRules"].update(operation=operation, fields=[target], unit=unit)
    plan = proposal(metric=metric, operation=operation)
    bound = bind_metric(current, plan)
    assert bound.decision == "READY" and bound.fields[0].model_dump() == target
    assert bound.unit == unit
    wrong = "COUNT_DISTINCT" if operation == "SUM" else "SUM"
    assert bind_metric(current, proposal(metric=metric, operation=wrong)).decision == "NO_KNOWLEDGE"
    if required.unit:
        # 明确单位能够从原召回集合保住低位候选。缺少对应单位时不得误用金额。
        metrics = [[] for _ in range(12)]
        metrics[10] = [item]
        assert 10 in asyncio.run(prioritize(Priority(intent=result, metrics=metrics))).order[:8]
        item["metricRules"]["unit"] = "元"
        assert bind_metric(current, plan).decision == "MISSING_UNIT_SCALE"


@pytest.mark.parametrize(
    "measure,name,unit", [("已验收维修费用", "维修费用", "元"), ("托运多少件", "托运量", "件")]
)
def test_marginal_metric_precedes_relationship_neighbours(measure, name, unit):
    """
    同一候选集只调整已有依据的次序。关系相近、复合单位及同名冲突不应替代目标。
    """
    goal = job().goal
    goal.measure = measure
    goal.answer.requirement = requirement("MEASURE", measure, unit=unit)
    intent = Intent(retrievalQuery=measure, goal=goal)
    candidate = {"name": name, "metricRules": {"unit": unit, "operation": "SUM"}}
    other = {"name": "平均值", "metricRules": {"unit": unit + "/次"}}
    metrics = [[other] for _ in range(12)]
    if measure.endswith(name):
        # 另一个同单位口径不能靠单位取得相同的文本优先级。
        metrics[0] = [{"name": "优惠", "metricRules": {"unit": unit}}]
    metrics[4] = [candidate]
    order = asyncio.run(prioritize(Priority(intent=intent, metrics=metrics))).order
    assert order == [4, 0, 1, 2, 3, *range(5, 12)]
    # 无可用目标时不得从外部补入片段。
    missing = asyncio.run(prioritize(Priority(intent=intent, metrics=metrics[:4]))).order
    assert missing == list(range(4))
    metrics[-1] = [candidate]
    order = asyncio.run(prioritize(Priority(intent=intent, metrics=metrics))).order
    assert {4, 11} <= set(order[:MAX_PLAN_EVIDENCE])
    assert sorted(order) == list(range(12))


@pytest.mark.parametrize(
    "subject,measure,unit",
    [("甲仓", "入库费用", "元"), ("南线", "托运多少件", "件"), ("北厂", "累计用电", "千瓦时")],
)
def test_retrieval_keeps_confirmed_roles_separate(subject, measure, unit):
    """
    只在有原话依据时附上计量与筛选角色，保留日期、原有检索表述、条件方向及顺序。
    """
    statement = f"本月，{subject}的{measure}，单位为{unit}，只看已完成"
    goal = QueryGoal(
        measure=measure,
        answer={
            "mode": "DATA",
            "calculations": [],
            "requirement": requirement("MEASURE", measure, unit=unit),
        },
    )
    terms = [
        {"phrase": statement, "mode": "INCLUDE", "value": word}
        for word in (subject, "已完成", subject)
    ]
    old = Intent(retrievalQuery=f"本月{subject}已完成的{measure}", goal=goal, conditions=terms)
    enriched = retain_measure(old, statement)
    assert enriched.retrievalQuery.startswith(old.retrievalQuery)
    assert enriched.retrievalQuery.endswith(
        f"指标名称：{measure}。单位：{unit}。筛选条件：{subject}、已完成"
    )
    assert enriched.conditions == old.conditions and enriched.goal == old.goal
    assert retain_measure(enriched, statement) == enriched
    # 不把无原话定位的量级、排除项或旧上下文转写为正向条件。
    for change in (
        {"mode": "EXCLUDE"},
        {"value": "外部值"},
        {"action": "REPLACE"},
        {"source": "SUPPLEMENT"},
    ):
        term = old.conditions[0].model_copy(update=change)
        other = old.model_copy(update={"conditions": [term]})
        assert retain_measure(other, statement) == other
    long = old.model_copy(update={"retrievalQuery": old.retrievalQuery.ljust(600, "甲")})
    assert retain_measure(long, statement) == long
    old.goal.answer.requirement.unit = "未知单位"
    assert retain_measure(old, statement) == old


def test_single_governed_unit_can_retain_a_measure_with_no_short_label():
    """
    理解没有单独输出度量简称，但原文明确给出单位时，保护唯一命中的同单位定义。
    """
    phrase = "累计运输多少箱"
    intent = Intent(
        retrievalQuery=phrase,
        goal={
            "answer": {
                "mode": "DATA",
                "calculations": [],
                "requirement": requirement("MEASURE", phrase, unit="箱"),
            }
        },
    )
    options = [[{"name": "运输单价", "metricRules": {"unit": "元/箱"}}] for _ in range(12)]
    options[10] = [{"name": "运输量", "metricRules": {"unit": "箱"}}]
    order = asyncio.run(prioritize(Priority(intent=intent, metrics=options))).order
    assert order[0] == 10 and sorted(order) == list(range(12))
    # 另一个同单位指标不能靠前后次序成为唯一口径。
    options[9] = [{"name": "退回量", "metricRules": {"unit": "箱"}}]
    order = asyncio.run(prioritize(Priority(intent=intent, metrics=options))).order
    assert order[0] == 0 and {9, 10} <= set(order[:8])


def test_measure_and_unit_require_independent_spans():
    """
    同一原文位置不能同时解释为指标和单位，另行说明的单位必须保留。
    """

    assert independent_unit("电量", "输入电量", "按机组统计输入电量") == ""
    assert independent_unit("安", "安全电流", "安全电流按安报告") == "安"
    assert independent_unit("万千瓦时", "输入电量", "输入电量按万千瓦时报告") == "万千瓦时"


@pytest.mark.parametrize(
    "qualifier,requested,statement,expected",
    [
        ("折算前金额", "折算前金额", "统计运费，只取折算前金额", "READY"),
        ("万元", "万元", "统计运费，单位万元", "MISSING_UNIT_SCALE"),
        ("净值", "万元", "统计运费净值，单位万元", "MISSING_UNIT_SCALE"),
        ("净值", "净值", "统计运费净值，单位净值", "MISSING_UNIT_SCALE"),
    ],
)
def test_qualifier_cannot_masquerade_as_a_separate_result_unit(
    qualifier, requested, statement, expected
):
    """
    只有一次出现的原词不能同时声明度量限定和独立结果单位。
    保留独立的单位声明及与正式单位存在量级差异的要求。
    """

    current = job(qualifier=qualifier)
    current.question = statement
    current.goal.answer.requirement = requirement("MEASURE", statement, unit=requested)
    actual = bind_metric(current, proposal(unit="元"))
    assert actual.decision == expected
    if expected == "READY":
        # 交付单位始终来自同版的固定规则。
        assert actual.unit == "元"


def test_column_unit_is_resolved_once_against_confirmed_unit_domain():
    """
    计量单位来自同一版的指定列，不能将名称当真实编码或按相近拼法擅自换算。
    """
    current = job()
    current.question = "以千克报告运费"
    rules = current.evidence[0]["metrics"][0]["metricRules"]
    rules.update(unitMode="COLUMN", unitField=STATE, unit=None)
    domain = [{"code": "kg", "meaning": "千克"}, {"code": "g", "meaning": "克"}]
    current.evidence[0]["semantic"] = {
        "concepts": [{"kind": "COLUMN", "label": "routes.state", "mappings": domain}]
    }
    assert bind_metric(current, proposal(unit="千克")).unit == "kg"
    domain.append({"code": "x", "meaning": "千克"})
    assert bind_metric(current, proposal(unit="千克")).decision == "MISSING_UNIT_SCALE"


def requirement(kind, expression="", **overrides):
    """
    构造已定位的计算声明，测试不得从候选推断未声明的方向。
    """

    return Requirement.model_validate(
        dict(kind=kind, expression=expression, numerator="UNKNOWN", denominator="", unit="")
        | overrides
    )


def count_catalog():
    """
    使用同一个计数键和已核实的两种状态组成条件占比。
    """
    key = {"operator": "COLUMN", "value": "1"}
    test = {
        "operator": "WHEN_EQUAL",
        "arguments": [
            {"operator": "COLUMN", "value": "2"},
            {"operator": "LITERAL", "value": "R"},
            key,
        ],
    }
    tree = {
        "operator": "DIVIDE",
        "arguments": [
            {"operator": "COUNT_DISTINCT", "arguments": [test]},
            {"operator": "COUNT_DISTINCT", "arguments": [key]},
        ],
    }
    return [
        {"kind": "METRIC", "label": METRIC, "expression": tree},
        {
            "kind": "COLUMN",
            "id": "2",
            "mappings": [{"code": "R", "meaning": "退回"}, {"code": "C", "meaning": "完成"}],
        },
    ]


@pytest.mark.parametrize(
    "subset,population,reason",
    [
        ("退回", "所有任务", None),
        ("未退回", "所有任务", "MISSING_SHARE_EXCLUSION"),
        ("退回和完成", "所有任务", "MISSING_SHARE_UNION"),
        ("退回", "完成", "MISSING_SHARE_BASE"),
        (None, "所有任务", None),
    ],
)
def test_detects_incompatible_populations_only_with_catalog_evidence(subset, population, reason):
    """
    同列的确认取值可以核对集合，不同总体不能因状态代码相近就复用。
    """

    current = job(["PERCENT"], subset=subset, population=population)
    current.goal.answer.requirement = requirement("SHARE")
    current.evidence[0]["semantic"] = {"concepts": count_catalog()}
    actual = unavailable(current)
    assert (actual.decision if actual else None) == reason


def test_approved_weight_and_unit_are_independent_constraints():
    """
    切换权重或单位时保留缺口，不能将历史中无出处的角色绑定到这一轮。
    """

    current = job(weight="重量")
    current.question = "按重量计算运费，单位万元"
    current.goal.answer.requirement = requirement("WEIGHTED", unit="万元")
    catalog = count_catalog()
    catalog[0]["expression"]["arguments"][1] = {"operator": "SUM", "arguments": [{"value": "2"}]}
    catalog[1]["businessName"] = "件数"
    current.evidence[0]["semantic"] = {"concepts": catalog}
    assert unavailable(current).decision == "MISSING_WEIGHT_BASIS"
    catalog[1]["businessName"] = "实际重量"
    assert unavailable(current).decision == "MISSING_UNIT_SCALE"
    current.goal.answer.requirement = requirement("WEIGHTED", "不存在的条件")
    assert unavailable(current).decision == "NO_KNOWLEDGE"
    current.goal.answer.requirement = requirement("WEIGHTED", unit="元")
    assert unavailable(current) is None


def test_result_unit_cannot_become_weight_during_role_review():
    """
    唯一出现的结果单位不能追加一个用户未提出的加权计算。
    """
    question = "实收运费是多少元"
    target = Intent(
        retrievalQuery=question,
        goal={
            "measure": "实收运费",
            "weight": "元",
            "answer": {"mode": "DATA", "calculations": []},
        },
    )
    proof = RoleProof(
        kind="WEIGHTED", expression="实收运费", role="NONE", value="", weight="元", unit="元"
    )
    checked = apply_proof(target, question, proof, None)
    assert checked.goal.weight is None and checked.goal.answer.requirement.kind == "MEASURE"


@pytest.mark.parametrize(
    "invalid", ["missing", "product", "sum", "predicate", "key", "column", "unit"]
)
def test_share_requires_a_single_verified_conditional_key(invalid):
    """
    独立改变一个原子条件、运算或键身份时，不能再沿用原公式。
    """

    current = job(["PERCENT"], subset="退回")
    current.question = "退回占所有任务的比例"
    plan = proposal(
        operation="COUNT_SHARE", fields=[KEY, STATE], filters=[{"field": AMOUNT, "value": "15"}]
    )
    catalog = count_catalog()
    assert share(current, plan, catalog).filters == plan.filters
    tree = catalog[0]["expression"]
    left, right = tree["arguments"]
    match invalid:
        case "missing":
            catalog.clear()
        case "product":
            tree["operator"] = "MULTIPLY"
        case "sum":
            left["operator"] = "SUM"
        case "predicate":
            left["arguments"][0]["operator"] = "WHEN_NOT_EQUAL"
        case "key":
            right["arguments"] = [{"operator": "COLUMN", "value": "8"}]
        case "column":
            catalog.pop()
        case "unit":
            plan.unit = "件"
    assert share(current, plan, catalog).decision == "NO_KNOWLEDGE"


def test_ordinal_and_group_guards_are_enforced_when_the_model_omits_evidence():
    """
    遇到过多同名口径不静默截断，名单不能变成输出维度。
    """

    current = job(memberCount=2)
    assert bind_metric(current, proposal(grouping={"field": KEY})).decision == "NO_KNOWLEDGE"
    current.evidence[0]["groupFields"] = [KEY]
    assert bind_metric(current, proposal()).decision == "NO_KNOWLEDGE"
    assert bind_metric(current, proposal(operation="COUNT_DISTINCT")).decision == "NO_KNOWLEDGE"
    current.evidence[0]["metrics"] = []
    assert bind_metric(current, proposal(operation="VALUES")).decision == "READY"
    duplicate = Priority(
        intent=Intent(retrievalQuery="运费", goal=current.goal),
        metrics=[[{"name": "运费"}]] * (MAX_PLAN_EVIDENCE + 1),
    )
    with pytest.raises(ModelFailure, match="QUERY_RESOURCE_LIMIT"):
        asyncio.run(prioritize(duplicate))


def test_scope_binding_does_not_guess_an_unconfirmed_dimension():
    """
    全量描述只匹配正式名称的唯一后缀，真实取值、重复出现或不同动作不自动消歧。
    """
    text = "全部状态的任务数"
    term = {"phrase": text, "source": "QUESTION", "mode": "INCLUDE", "value": "全部状态"}
    query = Intent(
        retrievalQuery=text, conditions=[term], ambiguous=True, ambiguity="SCOPE", goal=job().goal
    )
    query.goal.answer.requirement = requirement("COUNT_KEYS")
    state = {
        "id": "1",
        "objectId": "2",
        "revision": "3",
        "kind": "COLUMN",
        "label": "routes.state",
        "businessName": "运输状态",
        "mappings": [{"code": "R", "meaning": "退回"}],
    }
    current = ScopeBinding(question=text, intent=query, domains=[state])
    result = asyncio.run(bind_scope(current))
    assert not result.ambiguous and result.goal.whole == "全部状态"
    current.question += text
    assert asyncio.run(bind_scope(current)) == query
    current.question = text
    current.intent.conditions[0].field = "状态"
    assert asyncio.run(bind_scope(current)) == query
    current.intent.conditions[0].field = None
    current.domains[0].mappings = []
    assert asyncio.run(bind_scope(current)) == query


def test_role_proof_rejects_unlocated_and_ambiguous_phrases():
    """
    只在有独立证据时消除重复时间或全量占位；不能额外丢掉真实范围。
    """

    assert not negated_atom("未退回又退回", "退回")
    assert independent_unit("日", None, "2026年10月3日逐日展示") == ""
    proof = RoleProof(kind="COUNT_KEYS", expression="数量", operator="全部", role="ALL", value="")
    empty = Intent(retrievalQuery="数量")
    assert apply_proof(empty, "数量", proof, None) == empty
    question = "全部状态的数量"
    target = Intent(
        retrievalQuery=question,
        conditions=[{"phrase": question, "value": "全部状态", "mode": "INCLUDE"}],
        goal=job().goal,
        ambiguous=True,
        ambiguity="SCOPE",
    )
    whole = apply_proof(target, question, proof, None)
    assert not whole.ambiguous and whole.goal.whole == "全部状态"
    target.conditions[0].field = "状态"
    assert apply_proof(target, question, proof, None).conditions[0].field is None
    question = "2026年2月的数量"
    target.conditions[0].field = None
    target.conditions[0].value = "2026年2月"
    target.conditions[0].phrase = question
    proof.period = "2026年2月"
    assert apply_proof(target, question, proof, None).conditions == []
    proof = RoleProof(kind="WEIGHTED", role="NONE", value="", weight="件数", expression="加权")
    weighted = apply_proof(target, "按件数加权", proof, None)
    assert weighted.goal.weight == "件数"
    proof = RoleProof(kind="COUNT_KEYS", role="FILTER", value="完成", expression="数量")
    target.goal = job(subset="完成", dimension="完成记录").goal
    target.conditions = []
    count = apply_proof(target, "完成记录数量", proof, None)
    assert count.conditions[0].value == "完成" and count.goal.dimension is None


@pytest.mark.parametrize("problem", ["rule", "unit", "field", "filter", "scale", "weight", None])
def test_published_expression_requires_complete_matching_evidence(problem):
    """
    正式条件不能被额外推广到总体，缺少字段、单位或计算结构时禁止执行。
    """
    current = job()
    metric = current.evidence[0]["metrics"][0]
    rules = metric["metricRules"]
    rules.update(operation="EXPRESSION", fields=[AMOUNT, STATE])
    metric["rule"] = json.dumps(
        {
            "operator": "SUM",
            "arguments": [
                {
                    "operator": "WHEN_EQUAL",
                    "arguments": [
                        {"operator": "COLUMN", "value": "routes.state"},
                        {"operator": "LITERAL", "value": "R"},
                        {"operator": "COLUMN", "value": "routes.fee"},
                    ],
                }
            ],
        }
    )
    plan = proposal(operation="EXPRESSION", fields=[AMOUNT, STATE])
    expected = "NO_KNOWLEDGE"
    if problem == "rule":
        metric.pop("rule")
    elif problem == "unit":
        rules.pop("unit")
    elif problem == "field":
        rules.pop("fields")
    elif problem == "filter":
        plan = proposal(
            operation="EXPRESSION", fields=[AMOUNT, STATE], filters=[{"field": STATE, "value": "R"}]
        )
    elif problem == "scale":
        current.question = "用万元显示运费"
        current.goal.answer.requirement = requirement("MEASURE", unit="万元")
        expected = "MISSING_UNIT_SCALE"
    elif problem == "weight":
        current.question = "按件数加权计算运费"
        current.goal.weight = "件数"
        current.goal.answer.requirement = requirement("WEIGHTED", "按件数加权")
        expected = "MISSING_WEIGHT_BASIS"
    else:
        expected = "READY"
    assert bind_metric(current, plan).decision == expected


@pytest.mark.parametrize("operation", ["SUM_RATIO", "EXPRESSION"])
@pytest.mark.parametrize("variant", ["correct", "other", "ambiguous", "missing", "unquoted"])
def test_weight_belongs_to_selected_denominator(operation, variant):
    """
    相同运算结构的不同权重不能互换，其他版本的正确分母不能补足当前目录。
    """
    current = job(weight="件数")
    current.question = "按件数加权的运费" if variant != "unquoted" else "运费"
    current.goal.answer.requirement = requirement("WEIGHTED")
    source = current.evidence[0]
    column = {"kind": "COLUMN", "id": "1", "businessName": "实际件数", "label": "routes.id"}
    current.evidence.append({"binding": "2", "semantic": {"concepts": [column]}})
    columns = [column]
    if variant == "missing":
        columns = []
    elif variant == "other":
        columns = [dict(column, businessName="重量")]
    elif variant == "ambiguous":
        columns.append(dict(column, id="2", label="routes.other"))
    source["semantic"] = {"concepts": columns}
    metric = source["metrics"][0]
    metric["metricRules"].update(operation=operation, fields=[AMOUNT, KEY])
    if operation == "EXPRESSION":
        weight = {"operator": "COLUMN", "value": "routes.id"}
        product = {
            "operator": "MULTIPLY",
            "arguments": [{"operator": "COLUMN", "value": "routes.fee"}, weight],
        }
        metric["rule"] = json.dumps(
            {
                "operator": "DIVIDE",
                "arguments": [
                    {"operator": "SUM", "arguments": [value]} for value in (product, weight)
                ],
            }
        )
    result = bind_metric(current, proposal(operation=operation))
    assert result.decision == ("READY" if variant == "correct" else "MISSING_WEIGHT_BASIS")


@pytest.mark.parametrize("rank", [4, 5, 10])
def test_confirmed_measure_beats_nearby_incompatible_units(rank):
    """
    原始固定前四不包含目标；仅在完整召回窗口内按单位保护低位候选。
    """
    text = "某站每天的处理量是多少箱"
    intent = Intent(
        retrievalQuery=text,
        goal={
            "measure": "处理量",
            "answer": {
                "mode": "DATA",
                "calculations": [],
                "requirement": requirement("MEASURE", text, unit="箱"),
            },
        },
    )
    metrics = [[{"name": "平均处理量", "metricRules": {"unit": "箱/次"}}] for _ in range(12)]
    # 同名指标和不同单位不能挤占真实计量结果。
    metrics[0] = [{"name": "处理量", "metricRules": {"unit": "次"}}]
    metrics[rank] = [{"name": "累计处理量", "metricRules": {"unit": "箱", "operation": "SUM"}}]
    narrow = asyncio.run(prioritize(Priority(intent=intent, metrics=metrics[:4]))).order
    assert sorted(narrow) == list(range(4))
    order = asyncio.run(prioritize(Priority(intent=intent, metrics=metrics))).order
    assert order[0] == rank and sorted(order) == list(range(12))
