"""
按独立业务状态验证新协议及旧协议的恢复边界。
"""

import asyncio
import json
from datetime import date
from unittest.mock import AsyncMock

import pytest

from dataocean_ai.adapters.chat import ChatConfiguration
from dataocean_ai.query.calendar_scope import CalendarScope
from dataocean_ai.query.consistency import conflict, physical
from dataocean_ai.query.contracts import (
    Changes,
    Column,
    CompiledShape,
    Condition,
    ContextJob,
    Grouping,
    Intent,
    ModelJob,
    Plan,
    QueryGoal,
    RequestedTerm,
    TimeSelection,
)
from dataocean_ai.query.delivery import RequestReview, review_request
from dataocean_ai.query.engine import Definition, combine, expand, select, temporary
from dataocean_ai.query.expansion import Input
from dataocean_ai.query.members import Unresolved, constrained, dimension, member
from dataocean_ai.query.reading import (
    Coverage,
    Edit,
    Member,
    PeriodReference,
    Reading,
    checked,
    followup,
    read_demand,
    reconcile_calendar,
    recover_basic,
    recover_daily,
    verify_scope,
)
from dataocean_ai.query.resolution import resolve
from dataocean_ai.query.semantic_route import (
    Chapter,
    EngineJob,
    Selection,
    business_choices,
    percentage,
    resolve_selected,
    roles,
    route_engine,
    verify_member,
)
from dataocean_ai.query.state import merge, reset_history, window
from dataocean_ai.query.terms import Evidence


def test_read_demand():
    """
    同一问题保留原文依据，不能把计量与展示混合。
    """
    r = Reading(
        kind="NEW",
        metric="载重",
        daily="逐日",
        changes={"period": "UNSET", "output": "VALUE", "grain": "DAY", "unit": "吨"},
    )
    intent = checked(r, "逐日载重多少吨", [])
    assert intent.changes.grain == "DAY"
    assert intent.changes.unit == "吨"
    assert "changes" not in Intent(retrievalQuery="原有问题").model_dump()
    with pytest.raises(ValueError):
        # 用户没有提到的度量不得进入状态。
        checked(r, "逐日收入是多少", [])


def test_controlled_domain():
    """
    消除有据的冗余排除，不接受未知编码或与固定口径矛盾的状态。
    """
    field = Column(table="movement", column="state")
    domain = [{"code": "A", "meaning": "有效"}, {"code": "X", "meaning": "取消"}]
    fact = {"kind": "COLUMN", "id": "3", "label": "movement.state", "mappings": domain}
    proof = Evidence(snippet={"semantic": {"concepts": [fact]}}, fields={"3": field}, dates=[])
    fixed = [Condition(field=field, value="A")]
    term = RequestedTerm(phrase="不要取消", value="取消", mode="EXCLUDE")
    assert constrained(member([proof], [], fixed, term), fixed)
    with pytest.raises(Unresolved):
        # 取消与有效互斥。
        constrained(member([proof], [], fixed, term.model_copy(update={"mode": "INCLUDE"})), fixed)
    with pytest.raises(Unresolved):
        # 未确认编码不进入计划。
        member([proof], [field], [], RequestedTerm(phrase="暂停", value="暂停", mode="INCLUDE"))


def test_independent_grain_and_edit():
    """
    已确认范围和成员只能由各自操作修改。
    """
    field = Column(table="meter", column="day")
    prior = TimeSelection(field=field, mode="RANGE", start="2026-03-01", end="2026-03-03")
    change = Changes(grain="DAY", period="SAME", output="VALUE")
    clock = CalendarScope(anchor=date(2026, 5, 1))
    daily = window(change, field, clock, prior)
    assert (daily.start, daily.end, daily.mode) == ("2026-03-01", "2026-03-03", "TREND")
    with pytest.raises(Unresolved):
        # 上文丢失不能默认成当天。
        window(change, field, clock, None)
    a = Condition(field=Column(table="meter", column="site"), value="甲")
    b = a.model_copy(update={"value": "乙"})
    assert merge([a], [(None, a)]) == [a]
    assert merge([a], [("REPLACE", b)]) == [b]
    assert all(x.member for x in merge([a], [("APPEND", b)]))
    assert merge([a], [("REMOVE", a)]) == []
    assert prior.mode == "RANGE"


@pytest.mark.parametrize("size", [1, 2])
def test_reading_limits_history_to_authorized_offsets(monkeypatch, size):
    """
    单轮按日承接沿用原范围，多轮按用户明确引用的序号选择。模型不能看到请求编号或物理列。
    """
    history = [
        {
            "requestId": "prior-1",
            "question": "上月的电耗",
            "plan": {
                "operation": "SUM",
                "metric": "电耗",
                "time": {"mode": "RANGE", "field": "internal_column"},
            },
        },
        {
            "requestId": "prior-2",
            "question": "上月的水耗",
            "plan": {"operation": "SUM", "metric": "水耗", "time": {"mode": "RANGE"}},
        },
    ][:size]
    if size == 1:
        # 没有可直接采用的编辑时，仅核实是否沿用上次窗口。
        replies = [(Edit(action="OTHER"), None), (PeriodReference(action="KEEP_AND_SPLIT"), None)]
    else:
        # 从最近一轮倒序计数，只允许选择获准的历史轮次。
        choice = Reading(
            kind="EDIT",
            previous=2,
            reference="第一轮",
            daily="按天",
            changes={"period": "SAME", "grain": "DAY", "output": "VALUE"},
        )
        replies = [(choice, None)]
    generate = AsyncMock(side_effect=replies)
    monkeypatch.setattr("dataocean_ai.query.reading.generate", generate)
    job = ContextJob.model_construct(
        question="按天看" if size == 1 else "第一轮按天看",
        memory={"timeAnchor": "2027-01-01T04:00:00Z", "recent": history},
        model=ChatConfiguration.model_construct(),
        workflowVersion=7,
    )
    result = asyncio.run(read_demand(job))
    assert result.goal.link.requestId == "prior-1"
    assert result.changes.grain == "DAY" and result.changes.period == "SAME"
    assert result.conditions == [] and result.ambiguous is False
    raw = generate.await_args_list[0].args[2]
    assert "prior-" not in raw and "internal_column" not in raw
    data = json.loads(raw)
    assert data["previousWindow"] == {"mode": "RANGE"}
    assert [turn["metric"] for turn in data.get("turns", [])] == (
        ["水耗", "电耗"] if size == 2 else []
    )


def test_structured_data_path(monkeypatch):
    """
    核对新工作流从业务身份到真实日期和固定条件的贯通，未提供模型提案。
    """
    col = Column(table="meter", column="volume")
    day = Column(table="meter", column="date")
    state = Condition(field=Column(table="meter", column="state"), value="A")
    concept = {"kind": "METRIC", "id": "11", "label": "输送量", "dimensions": []}
    rules = {
        "dateField": day.model_dump(),
        "unitMode": "FIXED",
        "unit": "升",
        "operation": "SUM",
        "fixedFilters": [state.model_dump()],
        "fields": [col.model_dump()],
    }
    evidence = Evidence(
        snippet={
            "binding": "3",
            "semantic": {"concepts": [concept]},
            "metrics": [{"name": "输送量", "metricRules": rules}],
        },
        fields={},
        dates=[day],
    )
    reading = Reading(
        kind="NEW",
        metric="输送量",
        daily="每天",
        changes={
            "period": "GIVEN",
            "output": "VALUE",
            "grain": "DAY",
            "unit": "升",
            "span": "上月",
            "start": "2026-03-01",
            "end": "2026-03-31",
        },
    )
    question = "上月每天输送量多少升"
    job = Input(
        frame={
            "calendar": {
                "anchor": date(2026, 4, 1),
                "kind": "MONTH",
                "start": date(2026, 3, 1),
                "end": date(2026, 3, 31),
            },
            "history": {"search": question},
            "targets": [],
            "earlier": [],
            "action": "UNDERSTAND",
        },
        context={
            "question": question,
            "memory": {"timeAnchor": "2026-04-01T12:00:00Z", "recent": [], "earlier": []},
        },
        evidence=[evidence],
        intent=checked(reading, question, []),
    )
    result = asyncio.run(resolve(job))
    assert result.action == "READY"
    assert result.plan.time.mode == "TREND"
    assert result.plan.fields == [col]
    assert result.plan.filters == [state]
    assert not result.conditions

    # 第七版直接展开，故意使所有旧提案不可用。
    generator = AsyncMock(side_effect=AssertionError("不得调用提案"))
    monkeypatch.setattr("dataocean_ai.query.semantic_route.generate", generator)
    fresh = EngineJob.model_construct(input=job)
    answer = asyncio.run(route_engine(fresh))
    assert answer.resolution.plan == result.plan
    assert not generator.await_count
    # 目录定位可同时补全业务名称和答复类型，但不能改动期间、展示粒度或固定条件。
    alias = job.model_copy(deep=True)
    alias.intent.goal.measure = "输送"
    mixed = resolve_selected(alias, Selection(action="MIXED", metric="输送量"))
    assert mixed.intent.goal.answer.mode == "MIXED"
    assert mixed.intent.goal.measure == "输送量"
    assert mixed.intent.changes == job.intent.changes
    assert mixed.resolution.plan == result.plan
    assert alias.intent.goal.measure == "输送" and alias.intent.goal.answer.mode == "DATA"
    alias.intent.changes.output = "FIELD_SUM"
    with pytest.raises(ValueError, match="不能修改临时公式"):
        # 临时公式的输入不可按同义名称换成正式指标。
        resolve_selected(alias, Selection(action="DATA", metric="输送量"))
    # 旧提案即使内容正确也不能进入该入口。
    with pytest.raises(ValueError):
        asyncio.run(
            route_engine(
                EngineJob.model_construct(input=job.model_copy(update={"draft": result.plan}))
            )
        )
    evidence.snippet.update(section=0, text="按日累计已确认的记录")
    # 只有候选身份，日期及固定条件仍来自同一已核实日历和定义。
    partial = job.model_copy(update={"intent": None})
    complete = resolve_selected(partial, Selection(action="DATA", metric="输送量", daily=True))
    assert complete.resolution.plan == result.plan
    # 同一期间仍要区分按业务日筛选和独立要求展开日期轴。
    for split, mode in ((True, "TREND"), (False, "DAY")):
        clock = CalendarScope(
            anchor=date(2026, 4, 1),
            kind="DAY",
            start=date(2026, 3, 2),
            end=date(2026, 3, 2),
            daily=split,
        )
        once = partial.model_copy(
            update={"frame": partial.frame.model_copy(update={"calendar": clock})}
        )
        point = resolve_selected(once, Selection(action="DATA", metric="输送量", daily=True))
        assert point.resolution.plan.time.mode == mode
        assert point.resolution.plan.filters == [state]
    # 候选身份超出目录仅允许纠正一次，不改变原发布依据、用户范围或调用端点。
    available = Selection(action="DATA", metric="输送量", daily=True)
    missing = Selection(action="DATA", metric="虚构定义", daily=True)
    finish = EngineJob.model_construct(model=object(), input=partial)
    generator.side_effect = [(missing, None), (available, None)]
    assert asyncio.run(route_engine(finish)).resolution.plan == result.plan
    assert (
        generator.await_count == 2
        and generator.await_args_list[0].args[2] == generator.await_args_list[1].args[2]
    )
    generator.side_effect = [(missing, None), (missing, None)]
    assert asyncio.run(route_engine(finish)).resolution.action == "GAP"
    assert generator.await_count == 4
    with pytest.raises(ValueError):
        resolve_selected(
            partial, Selection(action="DATA", metric="输送量", members=[{"value": "陌生成员"}])
        )
    with pytest.raises(ValueError):
        resolve_selected(partial, Selection(action="DATA", metric="输送量", dimension="其他维度"))
    with pytest.raises(ValueError):
        resolve_selected(partial, Selection(action="DATA", metric="输送量", follow="NEXT"))
    chosen = resolve_selected(job, Selection(action="KNOWLEDGE", chapter=0))
    assert chosen.resolution.plan.decision == "KNOWLEDGE"
    # 问两个正式指标不能只交付其中一个的章节。
    second = evidence.model_copy(deep=True)
    second.snippet.update(text="计量人数的定义", section=1, metrics=[{"name": "计量人数"}])
    both = partial.model_copy(
        update={
            "context": partial.context.model_copy(update={"question": "输送量与计量人数怎么统计"}),
            "evidence": [evidence, second],
        }
    )
    assert (
        resolve_selected(both, Selection(action="KNOWLEDGE", chapter=1)).resolution.action == "GAP"
    )
    second.snippet.update(text="输送量与计量人数的正式定义")
    assert (
        resolve_selected(both, Selection(action="KNOWLEDGE", chapter=1)).resolution.plan.section
        == 1
    )
    # 知识路由的模型只能选章，不传递普通的取数计划。
    explain = EngineJob.model_construct(
        model=object(), input=partial.model_copy(update={"intent": chosen.intent})
    )
    generator.side_effect = [(Chapter(chapter=0), None), (Chapter(chapter=4), None)]
    assert asyncio.run(route_engine(explain)).resolution.plan == chosen.resolution.plan
    assert generator.await_args.args[-1] is Chapter
    assert asyncio.run(route_engine(explain)).resolution.action == "GAP"
    with pytest.raises(ValueError):
        resolve_selected(job, Selection(action="KNOWLEDGE", chapter=2))
    with pytest.raises(ValueError):
        resolve_selected(job, Selection(action="DATA", metric="虚构定义"))
    assert resolve_selected(job, Selection(action="GAP")).resolution.action == "GAP"
    assert (
        resolve_selected(job, Selection(action="WAIT", prompt="哪个时段？")).resolution.action
        == "WAIT"
    )
    # 保持同一份冻结意图，模拟最终计划在后续步骤被更改。
    audit = ModelJob.model_construct(
        plan=result.plan, changes=job.intent.changes, goal=job.intent.goal
    )
    assert conflict(audit) is None
    result.plan.time.mode = "RANGE"
    assert conflict(audit) == "GRAIN"
    result.plan.time.end = "2026-04-03"
    assert conflict(audit) == "PERIOD"


def test_raw_projection_is_separate():
    """
    原值被禁用时，即使动作词在列名之后也要识别披露用途。
    """
    job = RequestReview(
        question="能把测点号全给我吗",
        changes=Changes(period="UNSET", grain="TOTAL", output="RAW"),
        requested="测点号",
        policies=[],
        columns=[{"name": "测点号", "column": "station", "aliases": "", "restricted": True}],
    )
    assert review_request(job).decision == "DENY"


@pytest.mark.parametrize("aggregate", ["SUM", "COUNT", "COUNT_DISTINCT", "MIN", "MAX", "AVG"])
def test_field_sum_needs_approved_additivity(aggregate):
    """
    同一字段只有在明确允许累加、单位和业务时间已确认时可以临时求和。
    """
    qty = Column(table="arrival", column="qty")
    day = Column(table="arrival", column="day")
    facts = [
        {"kind": "TABLE", "objectId": "1", "id": "1", "grain": "每次签收"},
        {
            "kind": "COLUMN",
            "objectId": "1",
            "id": "2",
            "businessName": "件数",
            "usageFacts": [
                {"path": "fieldRole", "value": "MEASURE"},
                {"path": "unit", "value": "件"},
            ],
        },
        {
            "kind": "COLUMN",
            "objectId": "1",
            "id": "3",
            "usageFacts": [
                {"path": "fieldRole", "value": "TIME"},
                {"path": "timeSemantics", "value": "签收日期"},
            ],
        },
    ]
    evidence = Evidence(
        snippet={"binding": "2", "semantic": {"concepts": facts}},
        fields={"2": qty, "3": day},
        dates=[day],
    )
    with pytest.raises(Unresolved):
        # 数值列不自动具有求和资格。
        temporary([evidence], "件数")
    facts[1]["usageFacts"].append({"path": "usageRule", "value": aggregate})
    selection = temporary([evidence], "件数", operation="FIELD_" + aggregate)
    assert selection.rules["operation"] == "FIELD_" + aggregate
    assert selection.rules["unit"] == "件"
    assert selection.fixed == []


def test_date_is_not_display_grain():
    """
    给定日期或筛选值不自动声明结果需要分组。
    """
    req = Reading(
        kind="NEW",
        metric="能耗",
        changes={
            "period": "GIVEN",
            "span": "昨天",
            "start": "2026-01-01",
            "end": "2026-01-01",
            "grain": "DAY",
            "output": "VALUE",
        },
    )
    with pytest.raises(ValueError):
        # 没有独立展示依据。
        checked(req, "昨天能耗", [])
    req.changes.grain = "TOTAL"
    req.dimension = "车间"
    with pytest.raises(ValueError):
        # 指定对象不等于按对象分组。
        checked(req, "昨天甲车间能耗", [])


def test_graph_aggregates_two_sources_before_dividing():
    """
    不同事实表只按已核实的共同期间组合，不用任意明细连接。
    """
    proofs = []
    for index, (table, metric, unit) in enumerate(
        [("repair", "维修费用", "元"), ("runtime", "运行时长", "时")], 1
    ):
        field = Column(table=table, column="measure")
        day = Column(table=table, column="day")
        rules = {
            "operation": "SUM",
            "unit": unit,
            "unitMode": "FIXED",
            "dateField": day.model_dump(),
            "fields": [field.model_dump()],
            "fixedFilters": [],
        }
        sheet = {
            "binding": "43",
            "metrics": [{"name": metric, "metricRules": rules}],
            "semantic": {"concepts": [{"kind": "METRIC", "label": metric, "id": str(index)}]},
        }
        proofs.append(Evidence(snippet=sheet, fields={}, dates=[day]))
    goal = QueryGoal(measure="维修费用")
    change = Changes(
        period="GIVEN",
        start="2026-01-01",
        end="2026-01-31",
        grain="TOTAL",
        output="DIVIDE",
        operand="运行时长",
    )
    scope = CalendarScope(anchor=date(2026, 2, 1))
    plan = combine(proofs, goal, change, [], scope)
    assert plan.unit == "元/时"
    assert [leaf.field.table for leaf in plan.operands] == ["repair", "runtime"]
    assert plan.operation == "TOTAL_RATIO"
    with pytest.raises(Unresolved):
        # 不同量纲禁止做差。
        combine(proofs, goal, change.model_copy(update={"output": "SUBTRACT"}), [], scope)
    proofs[1].snippet["binding"] = "44"
    with pytest.raises(Unresolved):
        # 跨发布不隐式拼接。
        combine(proofs, goal, change, [], scope)


def test_independent_member_and_explanation(monkeypatch):
    """
    独立范围检查能纠正漏掉的对象，还能阻止把口径解释变成查数。
    """
    candidate = Reading(
        kind="NEW", metric="用量", changes={"period": "UNSET", "grain": "TOTAL", "output": "VALUE"}
    )
    job = ContextJob.model_construct(question="甲站用量", model=None)
    proof = Coverage(
        kind="FILTERED", members=[Member(phrase="甲站", value="甲站", action="INCLUDE")]
    )
    responder = AsyncMock(side_effect=[(proof, None), (Coverage(kind="KNOWLEDGE"), None)])
    monkeypatch.setattr("dataocean_ai.query.reading.generate", responder)
    verified = asyncio.run(verify_scope(job, "{}", candidate))
    assert checked(verified, job.question, []).conditions[0].value == "甲站"
    definition = asyncio.run(verify_scope(job, "{}", candidate))
    assert checked(definition, "用量的单位是什么", []).goal.answer.mode == "KNOWLEDGE"
    assert candidate.members == []
    # 新版核对筛选范围的节点不能擅自将数据请求改成定义问题。
    responder.side_effect = [(Coverage(kind="KNOWLEDGE"), None)]
    disputed = asyncio.run(
        verify_scope(job.model_copy(update={"workflowVersion": 7}), "{}", candidate)
    )
    assert disputed.kind == "OTHER" and checked(disputed, job.question, []) is None


def test_dimension_abbreviation_is_unique():
    """
    只有指标允许且业务简称唯一时可采用，不能按遍历顺序挑选。
    """
    src = Column(table="ops", column="src")
    dst = Column(table="ops", column="dst")
    evidence = Evidence(
        snippet={
            "semantic": {
                "concepts": [
                    {
                        "kind": "COLUMN",
                        "id": "1",
                        "businessName": "始发网点名称",
                        "label": "ops.src",
                    },
                    {
                        "kind": "COLUMN",
                        "id": "2",
                        "businessName": "到达网点名称",
                        "label": "ops.dst",
                    },
                ]
            }
        },
        fields={"1": src, "2": dst},
        dates=[],
    )
    assert dimension([evidence], [src], "网点") == src
    with pytest.raises(Unresolved):
        # 同一简称涉及两种角色，应请求消歧。
        dimension([evidence], [src, dst], "网点")


def test_edit_uses_real_reference_and_separates_period(monkeypatch):
    """
    只改变时间展示时，不填入上轮成员、天数或凭空指定的新日期。
    """
    question = "保留范围，逐天展示"
    reply = Edit(action="DAILY", phrase="逐天")
    monkeypatch.setattr(
        "dataocean_ai.query.reading.generate", AsyncMock(return_value=(reply, None))
    )
    job = ContextJob.model_construct(question=question, model=None)
    prior = [
        {
            "requestId": "51",
            "plan": {"operation": "SUM", "time": {"mode": "RANGE"}, "metric": "电耗"},
        }
    ]
    intent = asyncio.run(followup(job, "{}", prior, CalendarScope(anchor=date(2027, 1, 1))))
    assert intent.goal.link.requestId == "51"
    assert intent.changes.period == "SAME"
    assert intent.changes.grain == "DAY"
    assert not intent.conditions
    windowed = CalendarScope(
        anchor=date(2027, 1, 1),
        start=date(2026, 12, 24),
        end=date(2026, 12, 24),
        kind="DAY",
        timeIntent={"windows": ["去年12月24日"], "output": "SINGLE"},
    )
    original = Reading(
        kind="NEW", metric="能耗", changes={"period": "GIVEN", "grain": "TOTAL", "output": "VALUE"}
    )
    update = reconcile_calendar(original, windowed, [], "去年12月24日的能耗")
    assert update.changes.start == update.changes.end == "2026-12-24"


def test_bound_column_alias_does_not_drop_a_fixed_scope():
    """
    只允许无额外限定、唯一的直接求和按度量名匹配。
    """
    field = Column(table="dispatch", column="hours")
    evidence = Evidence(
        snippet={
            "binding": "9",
            "semantic": {
                "concepts": [
                    {"kind": "METRIC", "label": "出车工时", "id": "6"},
                    {
                        "kind": "COLUMN",
                        "label": "dispatch.hours",
                        "businessName": "耗时",
                        "id": "5",
                    },
                ]
            },
            "metrics": [
                {
                    "name": "出车工时",
                    "metricRules": {
                        "unitMode": "FIXED",
                        "unit": "时",
                        "operation": "SUM",
                        "fields": [field.model_dump()],
                        "fixedFilters": [],
                    },
                }
            ],
        },
        fields={"5": field},
        dates=[],
    )
    assert select([evidence], "耗时").fact["label"] == "出车工时"
    evidence.snippet["metrics"][0]["metricRules"]["fixedFilters"] = [
        {"field": field.model_dump(), "value": "0"}
    ]
    assert not select([evidence], "耗时")


def test_confirmed_member_boundary_does_not_authorize_blind_replacement():
    """
    原称呼和候选同时命中、同时缺失均要消歧，不能按固定后缀直接改名。
    """
    site = Column(table="station", column="site")
    day = Column(table="station", column="day")
    units = Column(table="station", column="units")
    facts = [
        {
            "kind": "COLUMN",
            "id": "1",
            "label": "station.site",
            "businessName": "站点名称",
            "usageFacts": [{"path": "fieldRole", "value": "TEXT"}],
        },
        {"kind": "METRIC", "id": "22", "label": "到发量", "dimensions": ["1"]},
    ]
    rules = {
        "dateField": day.model_dump(),
        "unitMode": "FIXED",
        "unit": "次",
        "operation": "SUM",
        "fixedFilters": [],
        "fields": [units.model_dump()],
    }
    basis = Evidence(
        snippet={
            "binding": "2",
            "semantic": {"concepts": facts},
            "metrics": [{"name": "到发量", "metricRules": rules}],
        },
        fields={"1": site},
        dates=[day],
    )
    raw = "青峰站点到发量"
    reading = Reading(
        kind="NEW",
        metric="到发量",
        members=[Member(phrase="青峰站点", value="青峰站点", action="INCLUDE")],
        changes={"period": "UNSET", "grain": "TOTAL", "output": "VALUE"},
    )
    args = Input(
        frame={
            "calendar": {"anchor": date(2026, 12, 1)},
            "history": {"search": raw},
            "targets": [],
            "earlier": [],
            "action": "UNDERSTAND",
        },
        context={
            "question": raw,
            "memory": {"timeAnchor": "2026-12-01T11:01:01Z", "recent": [], "earlier": []},
        },
        evidence=[basis],
        intent=checked(reading, raw, []),
    )
    first = asyncio.run(resolve(args))
    # 目录卡片只暴露业务维度和用户原词。只用字符串声明的肯定成员也要经过真实取证。
    candidates = business_choices(args)
    assert candidates[0]["metric"] == "到发量" and candidates[0]["dimensions"]
    without = args.model_copy(update={"intent": None})
    selected = resolve_selected(
        without, Selection(action="DATA", metric="到发量", members=["青峰站点"])
    )
    assert selected.resolution.lookup.candidate == "青峰"
    # 名称只出现一次，用户要求的是按该维度排名。排序分组和单值筛选分别校验。
    ranked = Selection(
        action="DATA",
        metric="到发量",
        dimension="站点名称",
        members=["站点名称"],
        order="DESC",
        limit=3,
    )
    assert not roles(without, ranked, "按站点名称列出到发量前三名").members
    assert roles(without, ranked, "按站点名称列出名为站点名称的对象").members
    scoped = ranked.model_copy(update={"members": ["青峰"], "order": None, "limit": None})
    assert roles(without, scoped, "青峰到发量").dimension is None
    assert roles(without, scoped, "站点名称为青峰时的到发量").dimension is None
    projected = scoped.model_copy(update={"grouping": "按站点名称分组"})
    assert roles(without, projected, "青峰到发量按站点名称分组").dimension == "站点名称"
    assert first.lookup.candidate == "青峰" and first.plan.filters[0].value == "青峰站点"
    assert "presence" not in args.model_dump()
    # 独立目录里有两条同名记录时，不能把名称当成唯一身份继续执行。
    duplicate = Input.model_validate(
        {**args.model_dump(), "presence": {"original": True, "candidate": False, "ambiguous": True}}
    )
    assert asyncio.run(verify_member(duplicate)).resolution.action == "WAIT"
    confirmed = Input.model_validate(
        {
            **args.model_dump(),
            "presence": {"original": False, "candidate": True, "ambiguous": False},
        }
    )
    assert asyncio.run(verify_member(confirmed)).resolution.plan.filters[0].value == "青峰"
    with pytest.raises(ValueError):
        asyncio.run(verify_member(args))
    for original, candidate, expected in [
        (True, True, None),
        (False, False, None),
        (True, False, "青峰站点"),
        (False, True, "青峰"),
    ]:
        # 只有一份经过核权的存在性证明可以确定成员。
        verified = Input.model_validate(
            {**args.model_dump(), "presence": {"original": original, "candidate": candidate}}
        )
        result = asyncio.run(resolve(verified))
        if expected:
            assert result.plan.filters[0].value == expected
            assert result.lookup is None
        else:
            assert result.action == "WAIT"


def test_generic_intent_can_reenter_basic_binding():
    """
    有明确日期、对象和单一度量时不因前一个模型分支不同丢失取证机会。
    """
    clock = CalendarScope(
        anchor=date(2027, 1, 1),
        start=date(2026, 12, 1),
        end=date(2026, 12, 1),
        kind="DAY",
        timeIntent={"windows": ["上月一日"], "output": "SINGLE"},
    )
    term = RequestedTerm(phrase="青峰站点", value="青峰站点", mode="INCLUDE")
    base = Intent(
        retrievalQuery="上月一日青峰站点的能耗",
        conditions=[term],
        goal=QueryGoal(measure="能耗", answer={"mode": "DATA", "calculations": []}),
    )
    assert recover_basic(base, clock, False).changes.start == "2026-12-01"
    assert recover_basic(base, clock, True).changes is None
    uncertain = base.model_copy(update={"ambiguous": True, "ambiguity": "SCOPE"})
    assert recover_basic(uncertain, clock, False).ambiguous
    # 独立日历已经确认的同一日期不得再次充当成员。
    duplicate = term.model_copy(update={"value": "2026-12-01", "phrase": "上月一日"})
    adjusted = recover_basic(uncertain.model_copy(update={"conditions": [duplicate]}), clock, False)
    assert not adjusted.ambiguous and not adjusted.conditions
    # 明确指定字段时禁止按日期重复去掉它。
    duplicate.field = "日期编号"
    assert recover_basic(
        uncertain.model_copy(update={"conditions": [duplicate]}), clock, False
    ).ambiguous


def test_daily_after_general_understanding_retains_filters(monkeypatch):
    """
    通用目标回到独立状态协议，不能把已确认的历史区间整段覆盖回去。
    """
    job = ContextJob.model_construct(
        question="原来的范围按天展开",
        model=None,
        memory={
            "recent": [
                {
                    "requestId": "27",
                    "question": "汇总指定设备",
                    "plan": {
                        "time": {"mode": "RANGE"},
                        "operation": "SUM",
                        "metric": "耗时",
                        "unit": "小时",
                    },
                }
            ]
        },
    )
    base = Intent(
        retrievalQuery="按天展开",
        goal=QueryGoal(axis="天", measure="小时", answer={"mode": "DATA", "calculations": []}),
        conditions=[],
    )
    clock = CalendarScope(anchor=date(2027, 1, 1), kind="MODEL", daily=True)
    confirm = AsyncMock(
        side_effect=[
            (PeriodReference(action="KEEP_AND_SPLIT"), None),
            (PeriodReference(action="UNKNOWN"), None),
        ]
    )
    monkeypatch.setattr("dataocean_ai.query.reading.generate", confirm)
    confirmed = asyncio.run(recover_daily(job, base, clock))
    assert confirmed.changes.period == "SAME" and confirmed.changes.grain == "DAY"
    assert confirmed.goal.link.requestId == "27"
    undecided = asyncio.run(recover_daily(job, base, clock))
    assert undecided.ambiguous and undecided.prompt
    # 已经确认引用时不能再调用模型决定一次。
    assert asyncio.run(recover_daily(job, confirmed, clock)).changes == confirmed.changes
    assert confirm.await_count == 2


def test_time_and_business_grouping_are_orthogonal():
    """
    同一日多个业务组不能覆盖日期粒度或在分组前截断。
    """
    dim = Column(table="readings", column="zone")
    day = Column(table="readings", column="day")
    field = Column(table="readings", column="amount")
    basis = Evidence(
        snippet={
            "semantic": {
                "concepts": [
                    {"kind": "COLUMN", "id": "5", "label": "readings.zone", "businessName": "分区"}
                ]
            }
        },
        fields={"5": dim},
        dates=[day],
    )
    definition = Definition(
        "2",
        {"label": "耗量", "dimensions": ["5"]},
        {
            "fields": [field.model_dump()],
            "dateField": day.model_dump(),
            "operation": "SUM",
            "unit": "升",
            "unitMode": "FIXED",
            "fixedFilters": [],
        },
        [basis],
    )
    clock = CalendarScope(anchor=date(2027, 1, 1))
    change = Changes(
        period="GIVEN", start="2026-09-01", end="2026-09-04", grain="DAY", output="VALUE"
    )
    goal = QueryGoal(dimension="分区")
    plan, _ = expand(definition, goal, change, [], clock, None)
    assert (plan.grouping.field, plan.time.mode) == (dim, "TREND")
    assert plan.time.end == "2026-09-04"


def test_verify_bound_predicates():
    """同列名单按参数重排后仍逐个核对，拒绝遗漏、反向和截取变化。"""
    col = Column(table="asset", column="district")
    group = Grouping(field=col, order="DESC", limit=2)
    plan = Plan(
        decision="READY",
        grouping=group,
        filters=[Condition(field=col, value=v) for v in ("b", "a")],
    )
    shape = CompiledShape(
        predicates=[dict(field=col, source=i, position=2 - i, operator="IN") for i in (1, 0)],
        dimension=col,
        direction="DESC",
        maximum=2,
    )
    assert physical(plan, shape) is None
    assert physical(plan, shape.model_copy(update={"axis": col})) == "GROUPING"
    assert physical(plan, shape.model_copy(update={"maximum": 3})) == "RANKING"
    for predicates in (
        shape.predicates[:1],
        shape.predicates[::-1],
        [shape.predicates[0].model_copy(update={"operator": "NE"})],
    ):
        # 同列其他成员不能替代遗漏条件。
        assert physical(plan, shape.model_copy(update={"predicates": predicates})) == "FILTER"


@pytest.mark.parametrize("target", ["GROUP", "USER_FILTERS", "LIMIT", "ORDER"])
def test_reset_keeps_independent_history(target):
    """只允许引用本轮列表中的旧状态，历史属性逐项撤销。"""
    turns = [{"requestId": str(i), "plan": {"metric": str(i)}} for i in (1, 2)]
    reading = Reading(
        kind="EDIT",
        previous=2,
        reference="第一轮",
        changes={
            "period": "SAME",
            "grain": "KEEP",
            "output": "VALUE",
            "resets": [{"target": target, "phrase": "取消"}],
        },
    )
    intent = checked(reading, "第一轮取消", turns)
    assert intent.goal.link.requestId == "1"
    field = Column(table="specimen", column="lab")
    old = Grouping(field=field, order="DESC", limit=3)
    filters = [Condition(field=field, value="A")]
    grouping, actual = reset_history(old, filters, intent.changes, None, None)
    assert actual == ([] if target == "USER_FILTERS" else filters)
    if target == "GROUP":
        assert grouping is None
    else:
        assert grouping.field == field
        assert grouping.limit == (3 if target == "USER_FILTERS" else None)
        assert grouping.order == (None if target == "ORDER" else "DESC")
    with pytest.raises(ValueError):
        # 被撤权的历史和无原文的动作都不能使用。
        checked(reading, "第一轮取消", turns[1:])
    with pytest.raises(ValueError):
        checked(reading, "第一轮", turns)
    with pytest.raises(Unresolved):
        reset_history(None, [], intent.changes, None, None)


@pytest.mark.parametrize(
    "op",
    ["SUM_DIFFERENCE", "SUM_PRODUCT", "SUM_PER_DISTINCT", "SUM_RATIO", "COUNT_SHARE", "EXPRESSION"],
)
def test_formal_formula_uses_only_published_operands(op):
    """正式复合定义直接携带已确认列序，改变用户展示方式不会改动输入。"""
    source = [Column(table="tasks", column=x) for x in ("amount", "factor")]
    origin = Definition(
        "7",
        {"label": "业务度量", "dimensions": []},
        {
            "operation": op,
            "fields": [x.model_dump() for x in source],
            "unitMode": "FIXED",
            "unit": "组",
            "dateField": {"table": "tasks", "column": "day"},
            "fixedFilters": [],
        },
        [],
    )
    goal = QueryGoal(measure="业务度量")
    changes = Changes(
        period="GIVEN", start="2026-09-01", end="2026-09-02", grain="DAY", output="VALUE"
    )
    clock = CalendarScope(anchor=date(2026, 9, 3))
    result, terms = expand(origin, goal, changes, [], clock, None)
    assert result.fields == source and result.operation == op
    assert result.time.mode == "TREND" and not terms
    if op == "COUNT_SHARE":
        # 不把分子条件作为全局范围。
        origin.rules["fixedFilters"] = [Condition(field=source[1], value="1").model_dump()]
        with pytest.raises(Unresolved):
            expand(origin, goal, changes, [], clock, None)
    origin.rules["fields"] = []
    with pytest.raises(Unresolved):
        expand(origin, goal, changes, [], clock, None)


@pytest.mark.parametrize("order,operation", [("ASC", "BOTTOM"), ("DESC", "TOP")])
def test_share_expands_once_before_ranking(order, operation):
    """不同业务对象使用完全相同的分母和排名依赖。"""
    choice = Selection(
        action="DATA", metric="检测量", dimension="检验室", share=True, order=order, limit=4
    )
    graph = percentage(choice)
    assert [(x.op, x.left, x.size) for x in graph.steps] == [("SHARE", 0, None), (operation, 1, 4)]
    with pytest.raises(ValueError):
        percentage(choice.model_copy(update={"program": graph}))
