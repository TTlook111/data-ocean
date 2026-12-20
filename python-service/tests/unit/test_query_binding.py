"""跨行业验证业务判断归属，所有用例直接运行生产绑定函数。"""

import asyncio

import pytest

from dataocean_ai.query.binding import Priority, bind_metric, prioritize
from dataocean_ai.query.contracts import Intent, ModelJob, Plan, QueryGoal
from dataocean_ai.query.roles import ScopeBinding, bind_scope

AMOUNT = {"table": "routes", "column": "fee"}
KEY = {"table": "routes", "column": "id"}
STATE = {"table": "routes", "column": "state"}
METRIC = "运费"


def job(calculations=(), **parts):
    """模拟已获准的意图和同一份绑定的确认事实。"""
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
    """模型不能通过调整列顺序或单位改写公式。"""
    return Plan.model_validate(
        {"decision": "READY", "binding": "1", "operation": "SUM", "metric": METRIC, **changes}
    )


@pytest.mark.parametrize(
    "kind", ["PERCENT", "TENTHS", "PRODUCT", "AVERAGE", "DIVISION", "PARALLEL"]
)
def test_single_measure_cannot_replace_calculation(kind):
    """单项数量无法代替需要额外分母或输入的运算。"""
    assert bind_metric(job([kind]), proposal()).decision == f"UNSUPPORTED_{kind}"


@pytest.mark.parametrize(
    "operation", ["SUM_PER_DISTINCT", "SUM_RATIO", "SUM_PRODUCT", "SUM_DIFFERENCE"]
)
def test_confirmed_inputs_only(operation):
    """绑定缺失输入，拒绝逆序与冲突公式，分母改正必须保持原字段次序。"""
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
    """同一分母的写法可不同，量级、大小写和分母不得替换。"""
    current = job()
    current.evidence[0]["metrics"][0]["metricRules"]["unit"] = "元/吨"
    assert bind_metric(current, proposal(unit=unit)).decision == expected


@pytest.mark.parametrize("kind,unit", [("TENTHS", "成"), ("PERCENT", "%")])
def test_subset_is_not_a_population_filter(kind, unit):
    """只消除确认的分子重复项，排除、另选分母、并列及未映射条件不能放行。"""
    current = job([kind], subset="退回")
    current.question = "退回占所有任务的比例"
    rule = current.evidence[0]["metrics"][0]["metricRules"]
    rule.update(operation="COUNT_SHARE", fields=[KEY, STATE])

    def expr(operator, *args, value=None):
        """使用正式目录的条件去重树，避免从文本公式反推。"""
        return {"operator": operator, "arguments": list(args), "value": value}

    key = expr("COLUMN", value="1")
    test = expr("WHEN_EQUAL", expr("COLUMN", value="2"), expr("LITERAL", value="R"), key)
    tree = expr("DIVIDE", expr("COUNT_DISTINCT", test), expr("COUNT_DISTINCT", key))
    current.evidence[0]["semantic"] = {
        "concepts": [
            {"kind": "METRIC", "label": METRIC, "expression": tree},
            {
                "kind": "COLUMN",
                "id": "2",
                "mappings": [{"code": "R", "meaning": "退回"}, {"code": "C", "meaning": "完成"}],
            },
        ]
    }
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
    from dataocean_ai.query.contracts import Requirement

    current.goal.answer.requirement = Requirement(
        kind="SHARE", expression="退回的任务", numerator="EQUAL", denominator="", unit=""
    )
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
    """同名真实值和冲突修订必须保留，原问限制不得静默消失。"""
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
        """同版字段由本次请求提供。"""
        return asyncio.run(bind_scope(ScopeBinding(question=text, intent=intent, domains=columns)))

    assert resolve(field).conditions[0].mode == "EXCLUDE"
    assert resolve(field, dict(field, revision="19")) == intent
    assert (
        resolve(dict(field, mappings=[*field["mappings"], {"code": "X", "meaning": "未退回"}]))
        == intent
    )


@pytest.mark.parametrize("by_unit", [True, False])
def test_recall_window_never_creates_an_evidence_identity(by_unit):
    """正式全名或明确结果单位可以保留低位召回，仍须返回全部原始序号。"""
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


def test_measure_and_unit_require_independent_spans():
    """同一原文位置不能同时解释为指标和单位，另行说明的单位必须保留。"""
    from dataocean_ai.query.roles import independent_unit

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
    from dataocean_ai.query.contracts import Requirement

    current = job(qualifier=qualifier)
    current.question = statement
    current.goal.answer.requirement = Requirement(
        kind="MEASURE", expression=statement, numerator="UNKNOWN", denominator="", unit=requested
    )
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
