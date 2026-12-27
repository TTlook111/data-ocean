"""
结构化表达式的作用域、权限和能力选择不依赖业务名称。
"""

import asyncio
import json

import pytest

from dataocean_ai.governance.definition import DefinitionInput, inspect_definition
from dataocean_ai.query.binding import satisfies
from dataocean_ai.semantics import Expression


def op(code, *children, value=None):
    """
    只有叶子携带数据。
    """
    return Expression(operator=code, arguments=list(children), value=value)


def test_tree_references_are_unique_and_ordered():
    """
    同一字段多次使用只需确认一次，条件值不是依赖。
    """
    flag = op("COLUMN", value="route.flag")
    key = op("COLUMN", value="route.id")
    include = op("WHEN_EQUAL", flag, op("LITERAL", value="a.b"), key)
    other = op("WHEN_EQUAL", flag, op("LITERAL", value="Y"), key)
    ratio = op(
        "DIVIDE", op("COUNT_DISTINCT", op("COALESCE", include, other)), op("COUNT_DISTINCT", key)
    )
    decision = inspect_definition(DefinitionInput(rule=ratio.model_dump_json()))
    assert decision.allowed and decision.references == ["route.flag", "route.id"]
    assert satisfies(ratio, "MISSING_SHARE_UNION")
    assert not satisfies(ratio, "MISSING_SHARE_EXCLUSION")
    assert not satisfies(ratio, "MISSING_ROW_GRAIN")


@pytest.mark.parametrize(
    "node",
    [
        {"operator": "SQL", "value": "SELECT x"},
        {"operator": "NUMBER", "value": "1; SELECT x"},
        {"operator": "COLUMN", "value": "line.id"},
        {"operator": "COUNT", "arguments": [{"operator": "COLUMN", "value": "line.id; DELETE"}]},
        {
            "operator": "SUM",
            "arguments": [
                {"operator": "COUNT", "arguments": [{"operator": "COLUMN", "value": "a.x"}]}
            ],
        },
        {"operator": "SUM", "arguments": [{"operator": "LITERAL", "value": "a.x"}]},
        {
            "operator": "DISTINCT_BY",
            "arguments": [
                {"operator": "COLUMN", "value": "a.x"},
                {"operator": "NUMBER", "value": "2"},
            ],
        },
    ],
)
def test_never_approves_invalid_trees(node):
    """
    自由 SQL、未经引用的列、嵌套聚合和不合法的去重键均不能成为批准表达式。
    """
    assert not inspect_definition(DefinitionInput(rule=json.dumps(node))).allowed


@pytest.mark.parametrize(
    "op_name,subset,base,expected",
    [
        ("WHEN_NOT_EQUAL", "未停运", "所有线路", True),
        ("WHEN_NOT_EQUAL", "未恢复", "所有线路", False),
        ("WHEN_EQUAL", "停运", "已恢复线路", True),
    ],
)
def test_operands_are_bound_to_the_confirmed_status(op_name, subset, base, expected):
    """
    强制核对运算内部的真实值域，分子条件或分母条件都不能再作用于外层。
    """
    from types import SimpleNamespace

    from dataocean_ai.query.contracts import Column, Plan, QueryGoal
    from dataocean_ai.query.resolution import internal_roles
    from dataocean_ai.query.terms import Evidence

    flag = op("COLUMN", value="route.state")
    key = op("COLUMN", value="route.pk")
    left = op(op_name, flag, op("LITERAL", value="X"), key)
    right = key
    if op_name == "WHEN_EQUAL":
        right = op("WHEN_EQUAL", flag, op("LITERAL", value="Y"), key)
        left = op("WHEN_EQUAL", flag, op("LITERAL", value="Y"), left)
    tree = op("DIVIDE", op("COUNT_DISTINCT", left), op("COUNT_DISTINCT", right))
    field = Column(table="route", column="state")
    column = {
        "kind": "COLUMN",
        "id": "3",
        "mappings": [{"code": "X", "meaning": "停运"}, {"code": "Y", "meaning": "恢复"}],
    }
    proof = Evidence(
        snippet={
            "semantic": {"concepts": [column]},
            "metrics": [{"name": "比值", "rule": tree.model_dump_json()}],
        },
        fields={"3": field},
        dates=[],
    )
    goal = QueryGoal(subset=subset, population=base)
    source = SimpleNamespace(intent=SimpleNamespace(goal=goal))
    plan = Plan(decision="READY", operation="EXPRESSION", metric="比值")
    roles = internal_roles(source, plan, [proof])
    assert (roles is not None and set(roles) == {base, subset}) is expected


def bind_operands(job, plan, proof):
    """
    同一份证据先核对操作数，再应用独立的用户筛选。
    """
    from types import SimpleNamespace

    from dataocean_ai.query.resolution import apply_terms, internal_roles
    from dataocean_ai.query.terms import mapped_words

    # 与实际核验输入一致，操作数用例明确没有已解析的时间范围。
    job.frame = SimpleNamespace(calendar=SimpleNamespace(kind="NONE"))
    roles = internal_roles(job, plan, [proof])
    assert roles is not None
    return apply_terms(job, plan, [proof], [], [], roles, mapped_words([proof]))


def test_population_member_is_not_applied_twice():
    """
    总体短语与其中的编码原词可能同时由模型提取。
    只在原话位置、方向和条件列都可证实时消除重复。
    """
    from types import SimpleNamespace

    from dataocean_ai.query.contracts import Column, Intent, Plan, RequestedTerm
    from dataocean_ai.query.terms import Evidence

    status = op("COLUMN", value="line.state")
    key = op("COLUMN", value="line.id")
    total = op("WHEN_EQUAL", status, op("LITERAL", value="A"), key)
    part = op("WHEN_EQUAL", status, op("LITERAL", value="B"), total)
    tree = op("DIVIDE", op("COUNT_DISTINCT", part), op("COUNT_DISTINCT", total))
    column = Column(table="line", column="state")
    definition = {
        "kind": "COLUMN",
        "id": "4",
        "label": "line.state",
        "mappings": [{"code": "A", "meaning": "已启用"}, {"code": "B", "meaning": "已停运"}],
    }
    proof = Evidence(
        snippet={
            "metrics": [{"name": "比例", "rule": tree.model_dump_json()}],
            "semantic": {"concepts": [definition]},
        },
        fields={"4": column},
        dates=[],
    )
    question = "本期已启用的线路中，已停运的占几成"
    plan = Plan(decision="READY", operation="EXPRESSION", metric="比例")
    term = RequestedTerm(phrase=question, value="已启用", mode="INCLUDE", source="QUESTION")
    intent = Intent(
        retrievalQuery=question,
        conditions=[term],
        goal={"subset": "已停运", "population": "本期已启用的线路"},
    )
    job = SimpleNamespace(intent=intent, context=SimpleNamespace(question=question))
    assert bind_operands(job, plan, proof) == []
    # 同词重复出现时不再有唯一出处，不能自动删除外层筛选。
    job.context.question = question + "，另外限定已启用"
    assert bind_operands(job, plan, proof)[0].value == "A"
    # 方向冲突时不允许把排除条件当作分母的肯定条件。
    job.context.question = question
    intent.conditions = [term.model_copy(update={"mode": "EXCLUDE"})]
    assert bind_operands(job, plan, proof)[0].exclude
    # 即使排除的值与完整分子完全同字，也不能忽略方向。
    intent.conditions = [term.model_copy(update={"value": "已停运", "mode": "EXCLUDE"})]
    assert bind_operands(job, plan, proof)[0].exclude


def test_required_grain_survives_a_full_planning_window():
    """
    同名的普通合计占满规划容量时，仍需向模型提供按键去重的正式依据。
    只调整已召回片段的排列，不扩展范围、不改写原证据。
    """
    from dataocean_ai.query.binding import Priority, prioritize
    from dataocean_ai.query.contracts import MAX_PLAN_EVIDENCE, Intent

    intent = Intent(
        retrievalQuery="任务时长",
        goal={
            "measure": "时长",
            "answer": {
                "mode": "DATA",
                "calculations": [],
                "requirement": {
                    "kind": "SUM_ONCE",
                    "numerator": "UNKNOWN",
                    "denominator": "",
                    "expression": "每项只计一次",
                    "unit": "",
                },
            },
        },
    )
    duration = op("COLUMN", value="task.duration")
    program = op("DISTINCT_BY", duration, op("COLUMN", value="task.id"))
    summary = {"name": "时长", "metricRules": {"operation": "SUM"}}
    unique = {
        "name": "任务总时长",
        "rule": program.model_dump_json(),
        "metricRules": {"operation": "EXPRESSION"},
    }
    metrics = [[summary] for _ in range(MAX_PLAN_EVIDENCE)] + [[], [unique], []]
    order = asyncio.run(prioritize(Priority(intent=intent, metrics=metrics))).order
    assert MAX_PLAN_EVIDENCE + 1 in order[:MAX_PLAN_EVIDENCE]
    assert sorted(order) == list(range(len(metrics)))
    # 规划只应接收能执行所需运算的指标，不能同时删除其他片段的物理证据。
    from dataocean_ai.query.binding import expression_choices
    from dataocean_ai.query.contracts import ModelJob

    selected = ModelJob.model_construct(
        goal=intent.goal,
        question="每项只计一次",
        evidence=[
            {"binding": "1", "metrics": [summary], "tables": {"task": {"name": "名称"}}},
            {"binding": "2", "metrics": [unique]},
        ],
    )
    filtered = expression_choices(selected)
    assert filtered == [{"binding": "2", **unique}]
    assert selected.evidence[0]["tables"] == {"task": {"name": "名称"}}
    assert selected.evidence[0]["metrics"] == [summary]
    missing = expression_choices(selected.model_copy(update={"evidence": selected.evidence[:1]}))
    assert missing.decision == "MISSING_SUM_GRAIN"
    # 普通问题不应因为出现一个复合口径而失去原本的同名候选。
    intent.goal.answer.requirement = None
    assert asyncio.run(prioritize(Priority(intent=intent, metrics=metrics))).order == list(
        range(len(metrics))
    )


def test_union_operand_cannot_become_a_global_filter():
    """
    一条条件可能完整复述并集的全部成员，但不带用户后面的汇总要求。
    必须同时证明同一列、全部编码、并集运算和唯一出处。
    """
    from types import SimpleNamespace

    from dataocean_ai.query.contracts import Column, Intent, Plan, RequestedTerm
    from dataocean_ai.query.terms import Evidence

    flag = op("COLUMN", value="device.state")
    key = op("COLUMN", value="device.id")

    def branch(code):
        """
        条件只属于计数分子。
        """
        return op("WHEN_EQUAL", flag, op("LITERAL", value=code), key)

    tree = op(
        "DIVIDE",
        op("COUNT_DISTINCT", op("COALESCE", branch("A"), branch("B"))),
        op("COUNT_DISTINCT", key),
    )
    field = Column(table="device", column="state")
    mappings = [{"code": "A", "meaning": "离线"}, {"code": "B", "meaning": "维护"}]
    column = {"id": "1", "kind": "COLUMN", "label": "device.state", "mappings": mappings}
    proof = Evidence(
        snippet={
            "metrics": [{"name": "比例", "rule": tree.model_dump_json()}],
            "semantic": {"concepts": [column]},
        },
        fields={"1": field},
        dates=[],
    )
    question = "本月全部设备中，离线和维护合计占多少"
    term = RequestedTerm(phrase=question, value="离线和维护", mode="INCLUDE", source="QUESTION")
    intent = Intent(
        retrievalQuery=question,
        conditions=[term],
        goal={
            "subset": "离线和维护合计",
            "population": "本月全部设备",
            "answer": {
                "mode": "DATA",
                "calculations": ["PERCENT"],
                "requirement": {
                    "kind": "SHARE",
                    "numerator": "UNION",
                    "denominator": "本月全部设备",
                    "expression": "离线和维护合计",
                    "unit": "",
                },
            },
        },
    )
    job = SimpleNamespace(context=SimpleNamespace(question=question), intent=intent)
    plan = Plan(decision="READY", operation="EXPRESSION", metric="比例")
    assert bind_operands(job, plan, proof) == []
    # 第二处独立限制、相反方向以及局部片段不能替整个并集决定范围。
    job.context.question = question + "，只看离线和维护"
    assert bind_operands(job, plan, proof) is None
    job.context.question = question
    intent.conditions = [term.model_copy(update={"mode": "EXCLUDE"})]
    assert bind_operands(job, plan, proof) is None
    intent.conditions = [term.model_copy(update={"value": "离线和维"})]
    assert bind_operands(job, plan, proof) is None


def test_selection_cannot_overwrite_a_confirmed_operator_or_inject_fields():
    """
    模型输入不含自定义操作符和计算字段。越界序号、原始公式或 SQL 不能成为执行计划。
    """
    from pydantic import ValidationError

    from dataocean_ai.query.contracts import ExpressionSelection

    for key in ("sql", "operation", "fields", "binding", "unit", "metric", "time", "filters"):
        # 即使其他字段完整也必须拒绝协议外输入。
        with pytest.raises(ValidationError):
            ExpressionSelection.model_validate({"decision": "READY", "index": 0, key: "x"})
    for key, value in (("filters", []), ("time", None)):
        # 即使值在旧计划协议中有效，选择节点也不得重述条件和时间。
        with pytest.raises(ValidationError):
            ExpressionSelection.model_validate({"decision": "READY", "index": 0, key: value})
    with pytest.raises(ValidationError):
        ExpressionSelection(decision="READY", index=-1)


def test_approved_display_options_are_not_implicit_join_columns():
    """
    连接键与名称同属一个数据对象时，只能采用同一发布可用的输出维度。
    用户明确要求连接键，仍须服从治理声明的分组范围。
    """
    from dataocean_ai.query.binding import group_options
    from dataocean_ai.query.contracts import ModelJob, QueryGoal

    metric = {"kind": "METRIC", "label": "能耗"}
    refs = ["COLUMN:1:2", "COLUMN:2:3"]
    records = [metric, {"kind": "RELATION", "dependencies": refs}]
    for i, (table, column, title) in enumerate(
        [
            ("meter", "amount", "读数"),
            ("meter", "fk", "机组外键"),
            ("machine", "id", "机组编号"),
            ("machine", "label", "机组名称"),
        ],
        1,
    ):
        # 从键身份得到联接用途，不解析列名中是否含编号。
        records.append(
            {
                "kind": "COLUMN",
                "id": str(i),
                "objectId": str(1 if i <= 2 else 2),
                "label": f"{table}.{column}",
                "businessName": title,
            }
        )
    tables = {
        "meter": {"amount": "读数", "fk": "机组外键"},
        "machine": {"id": "机组编号", "label": "机组名称"},
    }
    source = {"binding": "3", "tables": tables, "semantic": {"concepts": records}}
    job = ModelJob.model_construct(goal=QueryGoal(dimension="机组"), evidence=[source])
    candidate = {
        "name": "能耗",
        "binding": "3",
        "metricRules": {"fields": [{"table": "meter", "column": "amount"}]},
    }
    assert [g["field"]["column"] for g in group_options(job, candidate)] == ["label"]
    job.goal.dimension = "机组编号"
    assert [g["field"]["column"] for g in group_options(job, candidate)] == ["id"]
    records.extend(
        [
            records[-1],
            records[-2],
            dict(records[-1], label="incomplete"),
            dict(records[-1], label="unknown.id"),
        ]
    )
    # 重复片段不会扩展可选列，缺少物理表或列的条目不能进入分组。
    assert len(group_options(job, candidate)) == 1
    job.goal.dimension = None
    assert not group_options(job, candidate)
    job.goal.dimension = "机组"
    assert len(group_options(job, candidate)) == 1
    metric["dimensions"] = []
    assert group_options(job, candidate) == []
    assert group_options(job, dict(candidate, binding="4")) == []


def test_multiplicity_is_not_a_filter_when_model_quotes_the_whole_sentence():
    """
    唯一的重复计量说明只属于计算方式，句中另一项实际筛选必须保留。
    """
    from dataocean_ai.query.contracts import Intent, RequestedTerm
    from dataocean_ai.query.roles import RoleProof, apply_proof

    question = "按站点汇总甲区的运费，每个运单号只计一次"
    terms = [
        RequestedTerm(phrase=question, field=field, value=value, mode="INCLUDE")
        for field, value in (("运单号", "一次"), ("区域", "甲区"))
    ]
    target = Intent(
        retrievalQuery=question,
        goal={
            "dimension": "站点",
            "measure": "运费",
            "answer": {"mode": "DATA", "calculations": []},
        },
        conditions=terms,
    )
    proof = RoleProof(
        kind="SUM_ONCE", expression="运费", multiplicity="每个运单号只计一次", role="NONE", value=""
    )
    assert apply_proof(target, question, proof, None).conditions == [terms[1]]
    # 另一个独立位置存在同一原词时，不能仅凭子串删除待核实项。
    assert apply_proof(target, question + "，一次", proof, None).conditions == terms


def test_temporal_order_requires_more_than_a_snapshot():
    """
    同一份静态状态不能证明事件次序，模型未引用到的操作顺序不得改变能力要求。
    """
    from dataocean_ai.query.contracts import Intent, ModelJob
    from dataocean_ai.query.roles import RoleProof, apply_proof, unavailable

    question = "本季度先停机再重启的机组占比"
    target = Intent(
        retrievalQuery=question,
        conditions=[],
        goal={"subset": "先停机再重启", "answer": {"mode": "DATA", "calculations": ["PERCENT"]}},
    )
    proof = RoleProof(
        kind="SHARE", expression="机组占比", sequence="先停机再重启", role="NUMERATOR", value=""
    )
    actual = apply_proof(target, question, proof, None)
    assert (
        unavailable(
            ModelJob.model_construct(goal=actual.goal, question=question, evidence=[{}])
        ).decision
        == "NO_KNOWLEDGE"
    )
    rejected = apply_proof(target, question, proof.model_copy(update={"sequence": "不存在"}), None)
    assert rejected.goal.answer.requirement.kind == "SHARE"


def test_negative_subphrase_requires_a_unique_internal_complement():
    """
    同一分子中提取的否定片段不能再作用到分母，真实同名编码与独立限制不省略。
    """
    from dataocean_ai.query.contracts import Plan, RequestedTerm
    from dataocean_ai.query.resolution import duplicates_operand
    from dataocean_ai.query.terms import Evidence

    domain = {
        "id": "1",
        "kind": "COLUMN",
        "label": "line.state",
        "mappings": [{"code": "R", "meaning": "退回"}],
    }
    item = Evidence(
        snippet={"semantic": {"concepts": [domain]}},
        fields={"1": {"table": "line", "column": "state"}},
        dates=[],
    )
    text = "未退回的工单占多少"
    term = RequestedTerm(phrase=text, value="未退回", mode="INCLUDE", source="QUESTION")
    role = {"未退回的工单": {("line.state", "R", "WHEN_NOT_EQUAL")}}
    draft = Plan(decision="READY")
    assert duplicates_operand(term, text, role, [item], draft)
    assert not duplicates_operand(term, text + "，单查未退回", role, [item], draft)
    assert not duplicates_operand(
        term, text, {"未退回的工单": {("line.state", "R", "WHEN_EQUAL")}}, [item], draft
    )
    domain["mappings"].append({"code": "U", "meaning": "未退回"})
    assert not duplicates_operand(term, text, role, [item], draft)


def test_formula_capabilities_require_distinct_operands():
    """
    加权、换算和受限分母分别需要对应的运算证据。
    """
    amount = op("COLUMN", value="item.amount")
    weight = op("COLUMN", value="item.weight")
    total = op("SUM", amount)
    scaled = op("DIVIDE", total, op("NUMBER", value="1000"))
    weighted = op("DIVIDE", op("SUM", op("MULTIPLY", amount, weight)), op("SUM", weight))
    subset = op("WHEN_EQUAL", op("COLUMN", value="item.flag"), op("LITERAL", value="A"), weight)
    share = op("DIVIDE", op("COUNT_DISTINCT", amount), op("COUNT_DISTINCT", subset))
    for tree, reason in [
        (weighted, "MISSING_WEIGHT_BASIS"),
        (scaled, "MISSING_UNIT_SCALE"),
        (share, "MISSING_SHARE_BASE"),
    ]:
        tree.validate_level()
        assert satisfies(tree, reason)
        assert not satisfies(total, reason)
    assert not satisfies(share, "UNKNOWN")
    # 分母换成另一个未参与行内乘积的列时，运算符集合不变，也不能作为权重。
    mismatch = op("DIVIDE", weighted.arguments[0], op("SUM", op("COLUMN", value="item.count")))
    assert not satisfies(mismatch, "MISSING_WEIGHT_BASIS")
