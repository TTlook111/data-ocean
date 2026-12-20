"""结构化表达式的作用域、权限和能力选择不依赖业务名称。"""

import json

import pytest

from dataocean_ai.governance.definition import DefinitionInput, inspect_definition
from dataocean_ai.query.binding import satisfies
from dataocean_ai.semantics import Expression


def op(code, *children, value=None):
    """只有叶子携带数据。"""
    return Expression(operator=code, arguments=list(children), value=value)


def test_tree_references_are_unique_and_ordered():
    """同一字段多次使用只需确认一次，条件值不是依赖。"""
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
    """自由 SQL、未经引用的列、嵌套聚合和不合法的去重键均不能成为批准表达式。"""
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
    """强制核对运算内部的真实值域，分子条件或分母条件都不能再作用于外层。"""
    from types import SimpleNamespace

    from dataocean_ai.query.contracts import Column, Plan, QueryGoal
    from dataocean_ai.query.resolution import Evidence, internal_roles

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
    assert (internal_roles(source, plan, [proof]) == {base, subset}) is expected
