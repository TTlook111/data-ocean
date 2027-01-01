"""
检查正式目录、分析图及内部交付之间的数值语义。
"""

from datetime import date
from decimal import Decimal as D

import pytest

from dataocean_ai.query.analysis import Program, Shape, evaluate, infer, ticks
from dataocean_ai.query.calendar_scope import CalendarScope
from dataocean_ai.query.contracts import Changes, Column, QueryGoal
from dataocean_ai.query.graph_plan import Materialized, graph_plan, materialize
from dataocean_ai.query.members import Unresolved
from dataocean_ai.query.temporal import balance, state_plan
from dataocean_ai.query.terms import Evidence


def evidence():
    """
    同版的两个事实表通过同一已确认实体维度对齐。
    """
    zone = Column(table="zones", column="key")
    sheets = []
    for index, (metric, table, unit) in enumerate(
        [("收入", "orders", "元"), ("人数", "sessions", "人")]
    ):
        # 度量、时间和关系只由已确认目录提供。
        col = Column(table=table, column="amount")
        day = Column(table=table, column="day")
        rule = {
            "unitMode": "FIXED",
            "unit": unit,
            "dateField": day.model_dump(),
            "fields": [col.model_dump()],
            "fixedFilters": [],
            "operation": "SUM",
        }
        concepts = [
            {"kind": "COLUMN", "id": "4", "businessName": "分区", "label": "zones.key"},
            {"kind": "METRIC", "id": str(index + 20), "label": metric, "dimensions": ["4"]},
        ]
        sheets.append(
            Evidence(
                snippet={
                    "binding": "5",
                    "semantic": {"concepts": concepts},
                    "metrics": [{"name": metric, "metricRules": rule}],
                },
                fields={"4": zone},
                dates=[day],
            )
        )
    return sheets


def compute(steps, rows, metrics=None, period="TOTAL", baseline=0, members=False):
    """
    使用固定窗口走实际生成、序列化、回执计算。
    """
    req = Program(
        sources=metrics or ["收入"], period=period, steps=steps, baseline=baseline, members=members
    )
    change = Changes(
        period="GIVEN",
        grain="TOTAL",
        start="2026-02-01",
        end="2026-03-31",
        output="ANALYSIS",
        program=req,
    )
    plan, scope = graph_plan(
        evidence(), QueryGoal(dimension="分区"), change, [], CalendarScope(anchor=date(2026, 4, 1))
    )
    assert not scope
    return materialize(Materialized.model_validate({"plan": plan.model_dump(), "rows": rows}))


def test_whole_before_truncation():
    """
    先求占比再排序，不能只用前二名重新计算分母。
    """
    rows = [["0", None, "北", "20"], ["0", None, "东", "35"], ["0", None, "南", "45"]]
    result = compute([{"op": "SHARE", "left": 0}, {"op": "TOP", "left": 1, "size": 2}], rows)
    assert result.rows == [["南", "45"], ["东", "35"]]
    with pytest.raises(ValueError):
        # 已经截断的成员不再具备原总体加性。
        compute([{"op": "TOP", "left": 0, "size": 2}, {"op": "SHARE", "left": 1}], rows)


def test_align_and_zero_denominator():
    """
    两分支按身份而非行号对齐，单侧缺失和零分母不生成伪值。
    """
    rows = [
        ["0", None, "甲", "66"],
        ["0", None, "乙", "9"],
        ["1", None, "丙", "7"],
        ["1", None, "乙", "0"],
        ["1", None, "甲", "3"],
    ]
    result = compute([{"op": "DIVIDE", "left": 0, "right": 1}], rows, ["收入", "人数"])
    assert dict(result.rows) == {"甲": "22", "乙": None, "丙": None}
    with pytest.raises(ValueError):
        # 重复业务键不能静默覆盖。
        compute([{"op": "DIVIDE", "left": 0, "right": 1}], rows + rows[:1], ["收入", "人数"])


def test_complete_calendar():
    """
    缺一个月不能认定连续增长，一月只提供二月的基数。
    """
    rows = [
        ["0", "2026-0" + str(i + 1), who, str(v)]
        for who in ("A", "B")
        for i, v in enumerate([4, 5, 8])
        if not (i == 1 and who == "B")
    ]
    result = compute(
        [
            {"op": "LAG", "left": 0, "size": 1},
            {"op": "GT", "left": 0, "right": 1},
            {"op": "ALL", "left": 2},
        ],
        rows,
        period="MONTH",
        baseline=1,
        members=True,
    )
    assert result.rows == [["A", "是"]]


@pytest.mark.parametrize(
    "op,answer",
    [
        ("ADD", "6"),
        ("MULTIPLY", "8"),
        ("SUBTRACT", "2"),
        ("DIVIDE", "2"),
        ("GROWTH", "100"),
        ("EQ", False),
        ("GT", True),
        ("LT", False),
    ],
)
def test_numeric_contracts(op, answer):
    """
    运算顺序与单位由输入决定。
    """
    p = Program(sources=["x", "y"], period="TOTAL", steps=[{"op": op, "left": 0, "right": 1}])
    t = Shape(unit="件", grouped=False, timed=False)
    k = (None, None)
    result = evaluate(p, [t, t], [{k: D(4)}, {k: D(2)}], [None])
    assert result[k] == (D(answer) if isinstance(answer, str) else answer)


def test_reject_cycle_and_absent_month():
    """
    参数、拓扑、粒度与期间均需独立检查。
    """
    with pytest.raises(ValueError):
        Program(sources=["a"], period="MONTH", steps=[{"op": "TOTAL", "left": 1}])
    with pytest.raises(ValueError):
        ticks(date(2026, 1, 3), date(2026, 3, 31), "MONTH")
    with pytest.raises(ValueError):
        infer(
            Program(sources=["a"], period="DAY", steps=[{"op": "CUMULATIVE", "left": 0}]),
            [Shape(unit="件", timed=True, grouped=False)],
        )


def test_snapshot_is_not_a_flow():
    """
    只有完整的三十个观察日才能求日均。重复版本、漏日、缺值分别停止。
    """
    first = date(2026, 4, 1)
    last = date(2026, 4, 30)
    rows = [
        [f"2026-04-{i:02d}", str(100 if i <= 10 else 130 if i <= 20 else 110), "1"]
        for i in range(1, 31)
    ]
    assert balance(rows, first, last, False) == 110
    assert balance(rows, first, last, True) == D(3400) / 30
    for invalid in [
        rows[:-1],
        rows[1:],
        rows + rows[:1],
        rows[:-1] + [["2026-04-30", "290", "0"]],
        rows[:-1] + [["2026-04-30", None, "1"]],
    ]:
        with pytest.raises(ValueError):
            # 不能通过截短区间或补零来通过。
            balance(invalid, first, last, True)


@pytest.mark.parametrize(
    "mode,roles",
    [
        ("SNAPSHOT", ["OBSERVED_DAY"]),
        ("VERSION", ["VALID_FROM", "VALID_TO"]),
        ("DELTA", ["EVENT_DAY"]),
    ],
)
def test_state_binding_and_delivery(mode, roles):
    """
    没有明确的时间适用角色或实体键就不能使用余额列。
    """
    concepts = [{"kind": "TABLE", "objectId": "4", "id": "4", "grain": "一条记录"}]
    fields = {}
    dates = []
    for n, role in enumerate([mode, "ENTITY_KEY", *roles]):
        # 模拟平台确认角色和字段身份。
        column = Column(table="device", column=f"field_{n}")
        fields[str(n)] = column
        if n >= 2:
            dates.append(column)
        concepts.append(
            {
                "kind": "COLUMN",
                "objectId": "4",
                "id": str(n),
                "businessName": "余额" if n == 0 else role,
                "usageFacts": [
                    {"path": "fieldRole", "value": ["MEASURE", "IDENTIFIER", "TIME", "TIME"][n]},
                    {"path": "usageRule", "value": role},
                    {"path": "unit", "value": "台"},
                    {"path": "timeSemantics", "value": "业务日"},
                ],
            }
        )
    proof = Evidence(
        snippet={"binding": "22", "semantic": {"concepts": concepts}}, fields=fields, dates=dates
    )
    change = Changes(
        output="STATE_END", period="GIVEN", grain="TOTAL", start="2026-04-01", end="2026-04-30"
    )
    args = ([proof], QueryGoal(measure="余额"), change, [], CalendarScope(anchor=date(2026, 5, 1)))
    plan = state_plan(*args)
    assert plan.time.mode == mode
    assert materialize(Materialized(plan=plan, rows=[["2026-04-30", "110", "1"]])).rows == [["110"]]
    proof.dates.clear()
    with pytest.raises(Unresolved):
        # 没有可核实的日期类型。
        state_plan(*args)


@pytest.mark.parametrize(
    "op,expected",
    [
        ("END", [["甲", "12"]]),
        ("TIME_AVG", [["甲", "9"]]),
        ("MOVING_AVG", [["2026-02", "甲", None], ["2026-03", "甲", "9"]]),
        ("CUMULATIVE", [["2026-02", "甲", "6"], ["2026-03", "甲", "18"]]),
    ],
)
def test_end_average_and_windows(op, expected):
    """日历完整时区分期末、时均、累计和移动窗口。"""
    step = {"op": op, "left": 0}
    if op == "MOVING_AVG":
        step["size"] = 2
    result = compute(
        [step], [["0", "2026-02", "甲", "6"], ["0", "2026-03", "甲", "12"]], period="MONTH"
    )
    assert result.rows == expected


@pytest.mark.parametrize(
    "op,expected",
    [("RANK", [["甲", "1"], ["乙", "2"]]), ("BOTTOM", [["乙", "6"]]), ("TOTAL", [["14"]])],
)
def test_result_dimension_boundaries(op, expected):
    """聚合结果没有成员列，排序保持真实小数值次序。"""
    step = {"op": op, "left": 0}
    if op == "BOTTOM":
        step["size"] = 1
    assert compute([step], [["0", None, "乙", "6"], ["0", None, "甲", "8"]]).rows == expected


def test_weights_are_aligned_by_member():
    """两个独立分支行顺序不同，必须通过身份逐一对应，缺成员不可补零。"""
    rows = [
        ["0", None, "甲", "10"],
        ["0", None, "乙", "4"],
        ["1", None, "乙", "2"],
        ["1", None, "甲", "1"],
    ]
    steps = [{"op": "WEIGHTED_AVG", "left": 0, "right": 1}]
    assert compute(steps, rows, metrics=["收入", "人数"]).rows == [["6"]]
    with pytest.raises(ValueError):
        compute(steps, rows[:-1], metrics=["收入", "人数"])


def test_predicate_filter_and_total_broadcast():
    """先对总体求和，再用各组占比筛选。截取不得影响总体。"""
    rows = [["0", None, "乙", "2"], ["0", None, "甲", "8"]]
    steps = [
        {"op": "TOTAL", "left": 0},
        {"op": "DIVIDE", "left": 0, "right": 1},
        {"op": "PERCENT", "left": 2},
        {"op": "GT", "left": 3, "right": 3},
        {"op": "EQ", "left": 3, "right": 3},
        {"op": "OR", "left": 4, "right": 5},
        {"op": "AND", "left": 5, "right": 6},
        {"op": "FILTER", "left": 3, "right": 7},
    ]
    assert sorted(compute(steps, rows).rows) == sorted([["乙", "20.0"], ["甲", "80.0"]])
