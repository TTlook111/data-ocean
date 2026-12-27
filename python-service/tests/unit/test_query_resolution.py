"""
以业务语义和结构化证据分别验证同一轮执行决定，禁止使用验收问题编号。
"""

import asyncio
import json
from datetime import date

import pytest
from fastapi.encoders import jsonable_encoder
from pydantic import ValidationError

from dataocean_ai.query.contracts import Condition, Intent, Plan, RequestedTerm
from dataocean_ai.query.frame import FrameInput, frame, tables
from dataocean_ai.query.resolution import Evidence, Input, resolve

DAY = {"table": "line", "column": "day"}
STATE = {"table": "line", "column": "state"}
AMOUNT = {"table": "line", "column": "fee"}
SITE = {"table": "line", "column": "site"}
BASE = Plan(
    decision="READY", binding="1", operation="SUM", metric="运费", fields=[AMOUNT], filters=[]
)
TODAY = "2026-11-22T00:00:00Z"


def context(question, previous=None, supplement=None, prompt=None):
    """
    上一轮只有实际获准的计划可以引用，不提供表外推断或用户数据行。
    """
    recent = [] if not previous else [{"requestId": "old", "question": "上一问", "plan": previous}]
    return FrameInput(
        question=question,
        supplement=supplement,
        prompt=prompt,
        memory={"timeAnchor": TODAY, "recent": recent, "earlier": []},
    )


def evidence():
    """
    已确认映射既有别名也有带否定的独立状态。
    """
    state = {
        "id": "2",
        "kind": "COLUMN",
        "label": "line.state",
        "businessName": "运输状态",
        "aliases": "状态",
        "mappings": [
            {"code": "F", "meaning": "完成", "queryAliases": "已完成"},
            {"code": "N", "meaning": "未完成"},
            {"code": "V", "meaning": "退回"},
        ],
    }
    site = {
        "id": "4",
        "kind": "COLUMN",
        "label": "line.site",
        "businessName": "站点",
        "aliases": "网点",
        "mappings": [{"code": "A", "meaning": "东站"}, {"code": "B", "meaning": "西站"}],
    }
    return Evidence(
        snippet={
            "binding": "1",
            "semantic": {"concepts": [state, site]},
            "metrics": [
                {
                    "name": "运费",
                    "metricRules": {
                        "dateMode": "BUSINESS_DAY",
                        "dateField": DAY,
                        "fixedFilters": [],
                    },
                }
            ],
        },
        fields={"1": DAY, "2": STATE, "3": AMOUNT, "4": SITE},
        dates=[DAY],
    )


def decide(question, *, plan=BASE, intent=None, previous=None, supplement=None, proof=None):
    """
    模拟 Jackson 以 JSON 回传同一阶段，验证序列化不会遗漏关键标记。
    """
    current = context(question, previous, supplement)
    route = asyncio.run(frame(current))
    body = Input(
        frame=route, context=current, evidence=[proof or evidence()], draft=plan, intent=intent
    )
    return asyncio.run(resolve(Input.model_validate(jsonable_encoder(body))))


def term(value, phrase=None, **updates):
    """
    仅按用户实际提供的连续短语生成模型回执。
    """
    attributes = dict(phrase=phrase or value, value=value, mode="INCLUDE", source="QUESTION")
    return RequestedTerm.model_validate(attributes | updates)


def intent(*terms, **goal):
    """
    完整目标与用户原词分别传递。
    """
    return Intent(retrievalQuery="运费", conditions=list(terms), goal=goal)


@pytest.mark.parametrize(
    "question,start,end,mode",
    [
        ("运费", "2026-11-22", "2026-11-22", "DAY"),
        ("运费走势", "2026-11-16", "2026-11-22", "TREND"),
        ("上月运费合计", "2026-10-01", "2026-10-31", "RANGE"),
        ("上个月每天合计多少", "2026-10-01", "2026-10-31", "TREND"),
        ("2026年11月9日至15日每天合计多少", "2026-11-09", "2026-11-15", "TREND"),
        ("前天的运费", "2026-11-20", "2026-11-20", "DAY"),
        ("上周五", "2026-11-13", "2026-11-13", "DAY"),
        ("2026年10月和11月分别是多少？以10月为基准", "2026-10-01", "2026-11-30", "MONTH_COMPARE"),
    ],
)
def test_date_selection(question, start, end, mode):
    """
    时间轴与总计分别验证，并拒绝采用示例日期。
    """
    result = decide(question)
    assert result.action == "READY"
    value = result.plan.time
    assert (value.start, value.end, value.mode) == (start, end, mode)


@pytest.mark.parametrize("months", ["10月和11月", "2026年10月和11月"])
def test_month_compare_does_not_bind_the_month_pair_as_another_filter(months):
    """
    日历已核对的月份组合不能遮掉真实站点条件，也不能成为源库等值参数。
    """
    question = "请按2026年10月和11月分别统计东站的运费，以10月为基准"
    chosen = intent(term(months, phrase=question), term("东站", field="站点"), measure="运费")
    result = decide(question, intent=chosen)
    assert result.action == "READY" and result.plan.time.mode == "MONTH_COMPARE"
    assert [(c.field.column, c.value) for c in result.plan.filters] == [("site", "A")]


@pytest.mark.parametrize("change", [{"mode": "EXCLUDE"}, {"field": "站点"}])
def test_month_pair_as_explicit_filter_is_not_removed(change):
    """
    业务维度或排除条件仍须照常核对，不能借时间重复规则放宽范围。
    """
    question = "2026年10月和11月分别统计运费，以10月为基准"
    proposed = intent(term("10月和11月", phrase=question, **change))
    assert decide(question, intent=proposed).action != "READY"


@pytest.mark.parametrize(
    "previous_wording,kind",
    [
        ("那前一天呢？", "ADJACENT"),
        ("再后1天呢", "ADJACENT"),
        ("昨天呢？", "NEW"),
        ("前一天只看 2 号仓。", "NEW"),
        ("那上周呢？", "WEEK"),
        ("上周订单多少", "NEW"),
        ("上周？", "WEEK"),
        ("那么上个星期？", "WEEK"),
        ("那10月呢", "MONTH"),
    ],
)
def test_history_uses_authorized_previous_request(previous_wording, kind):
    """
    单独变更日期不重做指标理解，也不改变其他筛选。
    """
    previous = decide("上个月运费合计" if kind == "MONTH" else "昨天运费").plan
    previous.filters = [Condition(field=STATE, value="F")]
    receipt = asyncio.run(frame(context(previous_wording, previous)))
    assert receipt.history.kind == kind
    if kind != "NEW":
        result = decide(previous_wording, previous=previous, plan=None)
        assert (
            result.retain and result.previousId == "old" and result.plan.filters == previous.filters
        )
        assert result.plan.metric == previous.metric
        if kind == "WEEK":
            assert result.plan.time.start == "2026-11-09" and result.plan.time.end == "2026-11-15"


@pytest.mark.parametrize(
    "question,answer,expected",
    [
        ("那 10 月呢？", "2026 年 10 月的运费", True),
        ("2026年10月", "2026年10月运费", True),
        ("那10月呢", "10月的运费", False),
        ("那10月呢", "2026年11月的运费", False),
        ("2025年10月", "2026年10月运费", False),
        ("那10月呢", "2026年10月与9月比较", False),
        ("那10月呢", "只看北站", False),
        ("那13月呢", "2026年13月运费", False),
        ("那0月呢", "2026年0月运费", False),
    ],
)
def test_complete_restatement(question, answer, expected):
    """
    只有完全重述且同月的补充才是独立问题。
    """
    assert asyncio.run(frame(context(question, supplement=answer))).calendar.restated is expected


@pytest.mark.parametrize("separator", list("。,.？?！：:，"))
def test_topic_boundary_is_applied_before_retrieval(separator):
    """
    换题只在 Python 确定，既不发送旧问题也不继承旧参数。
    """
    result = asyncio.run(frame(context("换个问题" + separator + "运费", BASE)))
    assert result.first == 1 and result.history.previousId is None
    assert "上一问" not in result.history.search


@pytest.mark.parametrize(
    "value,code,mode",
    [("未完成", "N", "INCLUDE"), ("已完成", "F", "EXCLUDE"), ("完成", "F", "INCLUDE")],
)
def test_governed_mapping_and_negation(value, code, mode):
    """
    未完成是独立编码，不能套用普通否定。
    """
    result = decide(value, intent=intent(term(value, mode=mode)))
    assert result.plan.filters == [
        Condition(field=STATE, value=code, exclude=True if mode == "EXCLUDE" else None)
    ]


def test_foreign_or_ambiguous_value_never_executes():
    """
    不同列的同名映射须澄清，无来源的模型值不提交。
    """
    proof = evidence()
    proof.snippet["semantic"]["concepts"][1]["mappings"].append({"code": "R", "meaning": "完成"})
    assert decide("完成", intent=intent(term("完成")), proof=proof).action == "WAIT"
    assert decide("完成", intent=intent(term("退回"))).action == "WAIT"
    invented = BASE.model_copy(update={"filters": [Condition(field=STATE, value="X")]})
    assert decide("运费", plan=invented).action == "GAP"
    assert decide("查运费", plan=BASE.model_copy(update={"binding": "2"})).action == "GAP"


def test_cumulative_list_and_ordered_changes():
    """
    输入名单必须完全绑定，补充替换保留其余字段和原始编辑位置。
    """
    members = intent(term("东站"), term("西站"), memberCount=2)
    result = decide("东站、西站", intent=members)
    assert [(f.value, f.member) for f in result.plan.filters] == [("A", True), ("B", True)]
    assert decide("东站", intent=intent(term("东站"), memberCount=2)).action == "WAIT"
    amend = term("西站", source="SUPPLEMENT", through="西站", action="REPLACE")
    updated = decide(
        "东站已完成", supplement="西站", intent=intent(term("东站"), term("已完成"), amend)
    )
    assert [f.value for f in updated.plan.filters] == ["F", "B"]
    wrong = amend.model_copy(update={"through": "另一句"})
    assert decide("东站", supplement="西站", intent=intent(wrong)).action == "WAIT"


def test_reuse_requires_history_and_exact_column():
    """
    回指和仅补值只能从同源上轮实际参数中选择。
    """
    prior = decide("昨天东站", intent=intent(term("东站"))).plan
    scoped = intent().model_copy(update={"scopeReference": "站点"})
    assert decide("同一个站点", intent=scoped).action == "WAIT"
    result = decide("同一个站点", intent=scoped, previous=prior)
    assert result.previousId == "old" and result.plan.filters == prior.filters
    replaced = decide("那西站呢？", plan=None, previous=prior)
    assert replaced.retain and replaced.plan.filters[0].value == "B"
    # 替换取值不能把上一轮明确的日期重置为请求日。
    assert replaced.plan.time == prior.time


def test_qualified_names_and_shape():
    """
    显式限定名保留原始大小写和引号转义。禁止原始 SQL 混入执行对象。
    """
    assert tables("查biz_a.deliveries的线路")[0].namespace == "biz_a"
    assert tables('查"业务"."运""单"')[0].table == '运"单'
    assert not tables("2026.12.01")
    with pytest.raises(ValidationError):
        Plan.model_validate({"decision": "READY", "sql": "select x"})
    assert date.fromisoformat(decide("运费").plan.time.start).year == 2026


def test_nested_protocol_rejects_unknown_keys_and_scalar_coercion():
    """
    物理列、过滤和排序都不能绕过外层协议。
    """
    for delta in [
        {"fields": [dict(AMOUNT, sql="unsafe")]},
        {"filters": [{"field": STATE, "value": "A", "extra": 1}]},
        {"filters": [{"field": STATE, "value": 1}]},
        {"grouping": {"field": SITE, "order": "ASC", "limit": "2"}},
        {"time": {"field": DAY, "mode": "DAY", "defaulted": 1}},
    ]:
        with pytest.raises(ValidationError):
            Plan.model_validate(BASE.model_dump() | delta)


def test_superseded_earlier_turns_never_reach_summary():
    """
    同一运算已替换条件时删除旧条件，保留不同指标的已授权早期计划。
    """
    from dataocean_ai.query.frame import MemoryEntry, compact

    def turn(identity, metric, value):
        """
        每一条只包含可验证的来源编号和结构化计划。
        """
        return MemoryEntry(
            requestId=identity,
            plan=BASE.model_copy(
                update={"metric": metric, "filters": [Condition(field=SITE, value=value)]}
            ),
        )

    memory = context("沿用前一轮").memory
    memory.earlier = [
        turn("old", "运费", "A"),
        turn("fixed", "运费", "B"),
        turn("other", "运量", "A"),
    ]
    assert compact(memory) == ["fixed", "other"]
    memory.recent = [turn("new", "运费", "C")]
    assert compact(memory) == ["other"]


def test_multiple_publications_are_chosen_before_compilation():
    """
    冲突发布必须在 Python 消歧。不能由编译器在同名片段中另选一份。
    """
    main, other = evidence(), evidence()
    other.snippet["binding"] = "2"
    for proof, code in [(main, "F"), (other, "V")]:
        proof.snippet["metrics"][0]["metricRules"]["fixedFilters"] = [
            {"field": STATE, "value": code}
        ]
    source = context("已完成运费")
    item = Input(
        frame=asyncio.run(frame(source)),
        context=source,
        intent=intent(),
        draft=BASE,
        evidence=[main, other],
    )
    assert asyncio.run(resolve(item)).action == "WAIT"
    item.intent = intent(term("已完成"))
    bound = asyncio.run(resolve(item))
    assert bound.action == "READY" and bound.plan.binding == "1"
    assert bound.plan.filters == [Condition(field=STATE, value="F")]


def test_missing_mapping_or_group_identity_cannot_be_filled_by_example():
    """
    未知编码、异列分组、例句中的数字都没有参数授权。
    """
    result = decide("站点丙", intent=intent(term("丙", phrase="站点丙", field="站点")))
    assert result.action != "READY"
    result = decide("按站点统计", intent=intent(dimension="站点"))
    assert result.action != "READY"
    invented = BASE.model_copy(update={"filters": [Condition(field=STATE, value="1")]})
    assert decide("2026年11月运费", plan=invented, intent=intent()).action == "GAP"


def test_model_repeating_exclusion_does_not_decide_direction(monkeypatch):
    """
    不信任草案的排除位。只有独立意图与同版值域重新绑定的条件才进入最终计划。
    """
    from types import SimpleNamespace
    from unittest.mock import AsyncMock

    from dataocean_ai.adapters.chat import ModelFailure
    from dataocean_ai.query import workflow

    draft = BASE.model_copy(update={"filters": [Condition(field=STATE, value="V", exclude=True)]})
    monkeypatch.setattr(workflow, "decide", AsyncMock(return_value=draft))
    user = intent(term("退回", mode="EXCLUDE"))
    job = SimpleNamespace(goal=None, requestedTerms=user.conditions)
    runtime = SimpleNamespace(context={"job": job})
    result = asyncio.run(workflow.propose({"phase": "plan"}, runtime))["result"]
    assert result.filters[0].exclude is None
    final = decide("排除退回", plan=result, intent=user)
    assert final.plan.filters == draft.filters
    job.requestedTerms = []
    with pytest.raises(ModelFailure):
        asyncio.run(workflow.propose({"phase": "plan"}, runtime))


def test_explicit_enumeration_uses_one_set_without_a_cardinality_hint():
    """
    完整列举不依赖模型报告数量，其他列与排除项保持独立。
    """
    phrase = "东站和西站的完成量"
    target = intent(term("东站", phrase), term("西站", phrase), term("完成", phrase))
    result = decide(phrase, intent=target)
    assert [(item.value, item.member) for item in result.plan.filters] == [
        ("A", True),
        ("B", True),
        ("F", None),
    ]
    # 冲突的独立分句不能擅自合并。
    assert decide("东站。西站。", intent=intent(term("东站"), term("西站"))).action == "WAIT"
    assert (
        decide("东站和西站", intent=intent(term("东站"), term("西站"), memberCount=3)).action
        == "WAIT"
    )


def test_dimension_and_member_share_a_span_only_with_one_confirmed_binding():
    """
    字段别名和成员连写时，完整原词必须能由同一列上的发布名称组成。
    不能仅凭部分包含匹配，也不能覆盖另一条同名真实编码。
    """
    for word in ("东站网点", "站点东站"):
        # 未提供额外行业词库时，仍可定位含治理别名的唯一字段。
        result = decide(word, intent=intent(term(word)))
        assert result.action == "READY"
        assert result.plan.filters == [Condition(field=SITE, value="A")]
    for invalid in ("非东站网点", "东站其他网点", "东站状态"):
        # 任何额外成分都不能被截断为同一个正向条件。
        assert decide(invalid, intent=intent(term(invalid))).action != "READY"
    proof = evidence()
    site = proof.snippet["semantic"]["concepts"][1]
    site["mappings"].append({"code": "D", "meaning": "东站网点"})
    assert (
        decide("东站网点", intent=intent(term("东站网点")), proof=proof).plan.filters[0].value
        == "D"
    )
    site["mappings"][-1] = {"code": "C", "meaning": "东站"}
    assert decide("东站网点", intent=intent(term("东站网点")), proof=proof).action == "WAIT"


def test_filter_edit_preserves_the_bound_period():
    """
    更改筛选时保留已执行的区间和独立条件。
    """
    prior = decide("上个月东站完成运费合计", intent=intent(term("东站"), term("完成"))).plan
    edit = intent(term("西站", action="REPLACE"), filterOnly=True)
    result = decide("改成西站", plan=None, intent=edit, previous=prior)
    assert result.plan.time == prior.time
    assert {item.value for item in result.plan.filters} == {"B", "F"}


def test_reference_selects_the_frozen_source_without_copying_its_other_conditions():
    """
    只回指第一轮的站点。原日期、状态和最后一轮的站点都不能影响结果。
    """
    older = decide("上个月东站完成运费", intent=intent(term("东站"), term("完成"))).plan
    latest = decide("昨天西站运费", intent=intent(term("西站"))).plan
    current = context("沿用第一轮的站点，今天的运费是多少", latest)
    current.memory.recent.insert(
        0, current.memory.recent[0].model_copy(update={"requestId": "first", "plan": older})
    )
    link = dict(requestId="first", repeat=False, period="QUESTION", grouping=False, scope="站点")
    body = Input(
        frame=asyncio.run(frame(current)),
        context=current,
        evidence=[evidence()],
        draft=BASE,
        intent=intent(link=link),
    )
    result = asyncio.run(resolve(Input.model_validate(jsonable_encoder(body))))
    assert result.previousId == "first" and not result.retain
    assert result.plan.filters == [Condition(field=SITE, value="A")]
    assert result.plan.time.start == "2026-11-22"
    # 无权访问的编号不能回退到最后一笔。
    body.intent = intent(link=link | {"requestId": "absent"})
    assert asyncio.run(resolve(body)).action == "GAP"


def test_period_link_preserves_members_and_rejects_ambiguous_shifts():
    """
    只改时间沿用原名单。跨年相邻日、月份切换、区间歧义分别核对。
    """
    older = decide(
        "2025年12月31日东站和西站的运费",
        intent=intent(term("东站", "东站和西站"), term("西站", "东站和西站"), memberCount=2),
    ).plan
    link = dict(requestId="old", repeat=True, period="NEXT", grouping=False)
    result = decide("紧邻的后一日", plan=None, previous=older, intent=intent(link=link))
    assert result.retain and result.plan.time.start == "2026-01-01"
    assert result.plan.filters == older.filters and len(result.plan.filters) == 2
    month = decide(
        "二月仍用这两个地点",
        plan=None,
        previous=older,
        intent=intent(link=link | {"period": "QUESTION", "month": 2}),
    ).plan
    assert month.time.end == "2025-02-28" and month.filters == older.filters
    assert (
        decide("紧邻的后一日", plan=None, previous=month, intent=intent(link=link)).action == "GAP"
    )


def test_partial_link_keeps_new_operation_and_original_group():
    """
    原先按站点求和，改为按站点计数。两种运算即使在某些样本上同值也不允许互换。
    """
    from dataocean_ai.query.contracts import Grouping

    source = decide("上月运费").plan.model_copy(update={"grouping": Grouping(field=SITE)})
    updated = BASE.model_copy(update={"metric": "批次", "operation": "COUNT_DISTINCT"})
    proof = evidence()
    proof.snippet["metrics"].append({"name": "批次", "metricRules": {"dateField": DAY}})
    link = dict(requestId="old", repeat=False, period="SAME", grouping=True)
    result = decide(
        "沿用日期及分组，改算批次",
        previous=source,
        intent=intent(link=link),
        plan=updated,
        proof=proof,
    )
    assert result.plan.operation == "COUNT_DISTINCT"
    assert result.plan.grouping == source.grouping and result.plan.time == source.time
    assert result.previousId == "old" and not result.retain


def test_scope_link_cannot_choose_one_member_or_an_exclusion():
    """
    原计划有多个候选或只排除了一个取值时，不能用作本轮的唯一肯定条件。
    """
    link = dict(requestId="old", repeat=False, period="QUESTION", grouping=False, scope="站点")
    for prior in (
        decide(
            "东站和西站运费",
            intent=intent(term("东站", "东站和西站"), term("西站", "东站和西站"), memberCount=2),
        ).plan,
        decide("不要东站运费", intent=intent(term("东站", mode="EXCLUDE"))).plan,
    ):
        # 唯一肯定值不存在时应由用户决定，不能替用户选取。
        result = decide("这个站点今天的运费", previous=prior, intent=intent(link=link))
        assert result.action == "WAIT" and result.plan is None


def sum_expression(column: str) -> str:
    """
    按正式发布的表达式树协议构造求和指标，切换来源时只替换真实的输入列。
    """
    return json.dumps({"operator": "SUM", "arguments": [{"operator": "COLUMN", "value": column}]})


@pytest.mark.parametrize(
    ("value", "action"), [("南站", "WAIT"), ("已完成", "READY"), ("东站", "READY")]
)
def test_expression_requires_evidence_for_each_filter(value, action):
    """
    公式固有限定只能覆盖同一已确认编码。独立站点必须单独绑定，未知站点应澄清。
    """
    proof = evidence()
    fixed = Condition(field=STATE, value="F")
    metric = proof.snippet["metrics"][0]
    metric["rule"] = sum_expression("line.fee")
    metric["metricRules"].update(operation="EXPRESSION", fixedFilters=[fixed.model_dump()])
    plan = BASE.model_copy(update={"operation": "EXPRESSION", "filters": [fixed]})

    # 规划只给出固定条件，不能据此认定模型已经解释了用户的另一项要求。
    result = decide(f"{value}的运费", intent=intent(term(value)), proof=proof, plan=plan)
    assert result.action == action
    if action == "WAIT":
        # 不生成范围更大的可执行计划。
        assert result.plan is None
    else:
        # 正式别名与异列筛选各自只保留一次。
        expected = [Condition(field=SITE, value="A")] if value == "东站" else []
        assert result.plan.filters == [*expected, fixed]


@pytest.mark.parametrize(
    ("table", "dimension", "metric", "code"),
    [
        ("meter_readings", "supply_area", "用电量", "007"),
        ("stock_balance", "storage_zone", "可用量", "B-4"),
        ("shipments", "destination", "承运量", "N"),
    ],
)
def test_same_phrase_follows_only_the_current_published_domain(table, dimension, metric, code):
    """
    不同行业都称为北区，但必须绑定本版的物理列和编码。撤下映射后不能沿用上次结果。
    """
    scope = {"table": table, "column": dimension}
    measure = {"table": table, "column": "amount"}
    fixed = Condition(field={"table": table, "column": "valid"}, value="1")
    concept = {
        "id": "2",
        "kind": "COLUMN",
        "label": f"{table}.{dimension}",
        "mappings": [{"code": code, "meaning": "北区"}],
    }
    definition = {
        "name": metric,
        "rule": sum_expression(f"{table}.amount"),
        "metricRules": {"operation": "EXPRESSION", "fixedFilters": [fixed.model_dump()]},
    }
    proof = Evidence(
        snippet={"binding": "1", "semantic": {"concepts": [concept]}, "metrics": [definition]},
        fields={"1": measure, "2": scope, "3": fixed.field},
        dates=[],
    )
    question = f"北区的{metric}"
    request = Intent(retrievalQuery=metric, conditions=[term("北区")], goal={})
    plan = Plan(
        decision="READY",
        binding="1",
        operation="EXPRESSION",
        metric=metric,
        fields=[measure],
        filters=[fixed],
    )
    result = decide(question, intent=request, plan=plan, proof=proof)
    assert result.action == "READY"
    assert result.plan.filters == [Condition(field=scope, value=code), fixed]

    # 仅改变治理事实，同一原问、规划和固定条件均不能为消失的取值提供依据。
    proof.snippet["semantic"]["concepts"][0]["mappings"] = []
    unresolved = decide(question, intent=request, plan=plan, proof=proof)
    assert unresolved.action == "WAIT" and unresolved.plan is None


def test_filter_replacement_does_not_inherit_fixed_predicates_as_user_input():
    """
    用户修改限制时不允许穿透已经发布的固定范围。
    """
    source = evidence()
    source.snippet["metrics"][0]["metricRules"]["fixedFilters"] = [{"field": STATE, "value": "F"}]
    previous = decide("本月运费", proof=source).plan
    changed = intent(term("退回", action="REPLACE"), filterOnly=True)
    result = decide("换成退回", plan=None, previous=previous, proof=source, intent=changed)
    assert result.action != "READY" and not result.plan


def test_partial_scope_does_not_inherit_old_metric_filters_from_draft():
    """
    计划复述历史固定范围，不能覆盖本轮只引用站点的决定。
    新口径与旧口径共享物理列时仍需分开审查筛选来源。
    """
    old = decide("上月东站完成运费", intent=intent(term("东站"), term("完成"))).plan
    link = dict(requestId="old", repeat=False, period="QUESTION", scope="站点", grouping=False)
    draft = BASE.model_copy(update={"filters": old.filters})
    chosen = decide(
        "沿用这个站点，昨天不限状态的运费", previous=old, plan=draft, intent=intent(link=link)
    )
    assert chosen.previousId == "old" and not chosen.retain
    assert chosen.conditions == chosen.plan.filters == [Condition(field=SITE, value="A")]
    # 若用户真的明确提供额外条件，同一范围仍保留用户的要求。
    explicit = decide(
        "沿用这个站点，昨天退回运费",
        previous=old,
        plan=draft,
        intent=intent(term("退回"), link=link),
    )
    assert explicit.plan.filters == [
        Condition(field=SITE, value="A"),
        Condition(field=STATE, value="V"),
    ]


@pytest.mark.parametrize(
    "direction,point", [("NEXT_MONTH", "2027-01-01"), ("PREVIOUS_MONTH", "2026-11-01")]
)
def test_month_offset_uses_proven_full_window(direction, point):
    """
    缺省年份必须以实际完整月为准，不能把日观察或不完整区间扩大成整月。
    """
    prior = decide("2026年12月运费合计").plan
    link = dict(requestId="old", repeat=True, period=direction, grouping=False)
    reply = decide("以原统计月份移动", plan=None, intent=intent(link=link), previous=prior)
    assert reply.plan.time.start == point
    day = decide("昨天运费").plan
    assert decide("移动统计月份", plan=None, intent=intent(link=link), previous=day).action == "GAP"


@pytest.mark.parametrize(
    "word,expected", [("向前移一个月", "2026-11-01"), ("往后挪一个自然月", "2027-01-01")]
)
def test_only_month_shift_is_resolved_before_another_semantic_vote(word, expected):
    """
    短问只移动获准完整月。不能把附带修改的语句误作日期省略。
    """
    prior = decide("2026年12月运费合计").plan
    text = "以上一轮为基准" + word + "。"
    reply = decide(text, plan=None, previous=prior)
    assert reply.retain and reply.plan.time.start == expected
    assert asyncio.run(frame(context(text + "加上未完成的。", prior))).action == "UNDERSTAND"
    partial = decide("2026年12月20日运费合计").plan
    assert asyncio.run(frame(context(text, partial))).action == "WAIT"


def test_single_filter_cannot_add_a_second_axis_to_month_comparison():
    """
    已定位的单个站点限制结果范围，未要求按站点再次分组。
    """
    phrasing = "按2026年10月和11月分别统计东站运费，以10月为基准。"
    proposed = Plan.model_validate(BASE.model_dump() | {"grouping": {"field": SITE}})
    actual = decide(phrasing, plan=proposed, intent=intent(term("东站"), measure="运费"))
    assert actual.plan.grouping is None and actual.plan.filters == [
        Condition(field=SITE, value="A")
    ]
    by_site = decide(
        phrasing, plan=proposed, intent=intent(term("东站"), measure="运费", dimension="站点")
    )
    assert by_site.plan.grouping is not None


def test_combined_phrase_needs_every_mapped_value_and_no_extra_words():
    """
    模型合写的两个字段值必须分别唯一命中原文与同版确认条件，保留编码内空格。
    """
    proof = evidence()
    proof.snippet["semantic"]["concepts"][0].update(
        businessName="操作级别", mappings=[{"code": "P1", "meaning": "1 A"}]
    )
    plan = BASE.model_copy(
        update={"filters": [Condition(field=SITE, value="A"), Condition(field=STATE, value="P1")]}
    )
    text = "东站 1 A 级别"
    result = decide(text + "的运费", intent=intent(term(text)), plan=plan, proof=proof)
    assert result.action == "READY" and result.plan.filters == plan.filters
    for bad in ["东站 1 A 级别 其他", "东站 不含 1 A", "东站 2 A 级别"]:
        assert decide(bad, intent=intent(term(bad)), plan=plan, proof=proof).action != "READY"


def test_unique_approved_alias_does_not_become_an_unrelated_identifier():
    """
    展示值不能按另一列的编号再次筛选，额外提议和相反条件仍须拒绝。
    """
    proof = evidence()
    question = "东站的运费合计"
    target = intent(term("东站"), measure="运费")
    proposal = Condition(field={"table": "line", "column": "site_id"}, value="东站")
    proof.fields["7"] = proposal.field
    plan = BASE.model_copy(update={"filters": [proposal]})
    actual = decide(question, plan=plan, intent=target, proof=proof)
    assert actual.action == "READY" and actual.plan.filters == [Condition(field=SITE, value="A")]
    for other in ({"value": "西站"}, {"exclude": True}):
        bad = plan.model_copy(update={"filters": [proposal.model_copy(update=other)]})
        assert decide(question, plan=bad, intent=target, proof=proof).action == "GAP"


def test_explicit_calendar_always_wins_over_a_relative_proposal():
    """
    明确指定的新年月不能被相邻月提议覆盖。
    """
    prior = decide("2025年12月运费合计").plan
    link = dict(requestId="old", repeat=True, period="NEXT_MONTH", month=4, grouping=False)
    answer = decide("调整到2026年4月", plan=None, intent=intent(link=link), previous=prior)
    assert answer.plan.time.start == "2026-04-01" and answer.plan.time.end == "2026-04-30"


def test_partial_name_is_unique_in_the_previously_bound_dimension():
    """
    原词必须完整拼出正式值和同一已用列的名称前缀，不得根据全库的相似度猜测列。
    """
    from dataocean_ai.query.resolution import locate

    proof = evidence()
    proof.snippet["semantic"]["concepts"][1]["businessName"] = "服务站点"
    prior = BASE.model_copy(update={"filters": [Condition(field=SITE, value="A")]})
    request = term("西站服务", action="REPLACE")
    assert locate(request, [proof], prior).value == "B"
    assert locate(request, [proof], BASE) is None
    assert locate(term("西站其它", action="REPLACE"), [proof], prior) is None


def test_table_role_does_not_turn_confirmed_alias_into_a_new_column():
    """
    同码的短、长别名后跟表角色时，必须有同表度量与正式编码，不能猜其它表。
    """
    from dataocean_ai.query.resolution import locate

    proof = evidence()
    proof.snippet["semantic"]["concepts"][0]["mappings"][0]["queryAliases"] = "已完成；已完成作业"
    bound = Condition(field=STATE, value="F")
    plan = BASE.model_copy(update={"filters": [bound]})
    text = term("已完成作业主表")
    assert locate(text, [proof], plan, allow_proposed=False) == bound
    assert locate(text, [proof], BASE, allow_proposed=False) is None
    other = Plan.model_validate(
        plan.model_dump() | {"fields": [{"table": "other", "column": "fee"}]}
    )
    assert locate(text, [proof], other, allow_proposed=False) is None
    assert locate(term("已完成作业主表以外"), [proof], plan, allow_proposed=False) is None


def test_replace_member_can_shorten_the_single_previously_used_dimension():
    """
    复用同一时间窗，仅限上轮已筛选的列、原词和唯一获批新值同时吻合。
    """
    proof = evidence()
    proof.snippet["semantic"]["concepts"][1]["businessName"] = "服务站点"
    prior = decide("2026年10月和11月东站运费，以10月为基准", intent=intent(term("东站"))).plan
    q = "把站点改成西站，月份和算法不动"
    edits = intent(term("西站", phrase=q, field="站点", action="REPLACE"), filterOnly=True)
    answer = decide(q, previous=prior, proof=proof, intent=edits, plan=None)
    assert answer.action == "READY" and answer.plan.time == prior.time
    assert answer.plan.filters == [Condition(field=SITE, value="B")]
    # 字段名后缀在已有筛选中有两种可能时，不靠枚举值反推要修改哪个维度。
    proof.snippet["semantic"]["concepts"][0].update(businessName="始发站点")
    other = prior.model_copy(
        update={"filters": [*prior.filters, Condition(field=STATE, value="F")]}
    )
    assert decide(q, previous=other, proof=proof, intent=edits, plan=None).action != "READY"


def test_missing_governed_member_is_a_knowledge_gap_not_a_request_for_repetition():
    """
    明确指定了封闭枚举字段与新编码时，不把用户原句再次当作待补条件。
    """
    actual = decide("站点为南站", intent=intent(term("南站", "站点为南站", field="站点")))
    assert actual.action == "GAP" and actual.prompt is None


def test_calendar_transition_does_not_turn_aggregate_into_daily_series():
    """
    单日切换到整月仍为整期合计，明确要求逐日时保留时间轴。
    """
    previous = decide("昨天运费").plan
    link = dict(requestId="old", repeat=True, period="QUESTION", month=10, grouping=False)
    for query, mode in (("改为2026年10月", "RANGE"), ("按天查看2026年10月", "TREND")):
        result = decide(query, plan=None, previous=previous, intent=intent(link=link))
        assert result.plan.time.mode == mode


def test_filter_reference_and_adjacent_day_share_the_same_source():
    """
    局部引用和日期位移可以同时存在，不得丢失任何一项。
    """
    previous = decide("昨天东站运费", intent=intent(term("东站"))).plan
    link = dict(requestId="old", repeat=False, period="NEXT", scope="站点", grouping=False)
    result = decide("这个站点的下一个业务日", previous=previous, intent=intent(link=link))
    assert result.plan.time.start == "2026-11-22" and result.plan.filters == previous.filters


def test_comparison_population_requires_matching_authorized_code():
    """
    只把明确可核对的总体作为比较范围，不能借原词增加其他业务值。
    """
    scope = intent(population="东站网点", measure="运费")
    text = "比较2026年9月和10月的东站网点运费"
    current = BASE.model_copy(update={"filters": [Condition(field=SITE, value="A")]})
    assert decide(text, plan=current, intent=scope).plan.filters == current.filters
    other = BASE.model_copy(update={"filters": [Condition(field=SITE, value="B")]})
    assert decide(text, plan=other, intent=scope).action == "GAP"


@pytest.mark.parametrize(
    "kind,expected",
    [("METRIC", "运费"), ("RANKING", "排序方向"), ("MEMBERS", "编号"), ("SCOPE", "业务范围")],
)
def test_only_missing_dimension_is_requested(kind, expected):
    """
    澄清限定到意图缺口，保持模型已给出的精确问题。
    """
    current = intent()
    current.ambiguous = True
    current.ambiguity = kind
    result = decide("查一下", intent=current, plan=None)
    assert result.action == "WAIT" and expected in result.prompt
    current.prompt = "请给出站点名称"
    assert decide("查一下", intent=current).prompt == current.prompt


def test_required_filter_distinguishes_missing_answer_from_failed_binding():
    """
    首次可以补答，已答复而目录无法绑定时停止重复追问。
    """
    proof = evidence()
    proof.snippet["metrics"][0]["metricRules"]["requiredFilters"] = [SITE]
    current = intent()
    assert decide("运费", intent=current, proof=proof).action == "WAIT"
    current.resolvesClarification = True
    assert decide("运费", intent=current, proof=proof).action == "GAP"
    current.conditions = [term("东站", source="SUPPLEMENT")]
    answered = decide("运费", intent=current, supplement="东站", proof=proof)
    assert answered.action == "READY" and answered.plan.filters[0].value == "A"
    assert decide("运费", intent=current, supplement="西站", proof=proof).action == "GAP"


def test_removal_requires_bound_field_and_preserves_the_rest():
    """
    只撤销曾绑定的字段，并保留日期和另一个过滤条件。
    """
    prior = decide("昨天东站完成运费", intent=intent(term("东站"), term("完成"))).plan
    clear = intent(term(None, phrase="撤销站点", field="站点", action="REMOVE"), filterOnly=True)
    result = decide("撤销站点", intent=clear, previous=prior)
    assert result.plan.time == prior.time
    assert [item.value for item in result.plan.filters] == ["F"]
    assert decide("撤销站点", intent=clear, previous=result.plan).action == "WAIT"
    assert decide("撤销站点", intent=clear).action == "GAP"
    assert decide("撤销站点", intent=intent(filterOnly=True), previous=prior).action == "GAP"


@pytest.mark.parametrize(
    "period,start,end,month",
    [
        ("NEXT_MONTH", "2026-11-02", "2026-11-30", None),
        ("NEXT_MONTH", "2026-11-01", "2026-11-29", None),
        ("NEXT_MONTH", "2026-13-01", "2026-13-31", None),
        ("NEXT_MONTH", "9999-12-01", "9999-12-31", None),
        ("QUESTION", "2026-11-01", "2027-02-01", 3),
        ("QUESTION", "2026-11-01", "2026-11-30", None),
        ("QUESTION", "2026-13-01", "2026-13-31", 2),
        ("QUESTION", "9999-11-01", "9999-11-30", 12),
        ("SAME", None, None, None),
    ],
)
def test_incomplete_or_invalid_historical_month_never_executes(period, start, end, month):
    """
    历史月份缺损、跨年或越界时应返回受控缺口。
    """
    old = BASE.model_copy()
    if start:
        old = Plan(
            decision="READY",
            binding="1",
            metric="运费",
            operation="SUM",
            time={"field": DAY, "mode": "RANGE", "start": start, "end": end},
        )
    link = dict(requestId="old", repeat=True, period=period, month=month, grouping=False)
    assert (
        decide("沿用原统计窗口", plan=None, intent=intent(link=link), previous=old).action == "GAP"
    )


def test_conflicting_evidence_and_unavailable_draft_never_execute():
    """
    同版出现矛盾定义、候选失效或选中的展示列不一致时不猜测。
    """
    proof = evidence()
    proof.snippet["metrics"].append({"name": "运费", "metricRules": {"dateField": SITE}})
    assert decide("运费", proof=proof).action == "GAP"
    assert decide("运费", plan=Plan(decision="DENIED")).action == "GAP"
    assert decide("各站点运费", intent=intent(dimension="站点")).action == "GAP"
    link = dict(requestId="old", repeat=False, period="QUESTION", grouping=True)
    assert decide("按原来分组", intent=intent(link=link), previous=BASE).action == "GAP"


def test_date_requires_a_unique_column_and_concrete_window():
    """
    多日期不能默认今天，单日期缺少指定列时只接受唯一获准列。
    """
    assert (
        decide("2026年3月5日和6日运费", intent=intent(measure="运费")).action
        == "UNSUPPORTED_TIME_WINDOWS"
    )
    proof = evidence()
    proof.snippet["metrics"][0]["metricRules"].pop("dateField")
    assert decide("昨天运费", proof=proof).plan.time.field.model_dump() == DAY
    proof.dates = []
    assert decide("昨天运费", proof=proof).action == "GAP"


@pytest.mark.parametrize("legacy", [False, True])
@pytest.mark.parametrize(
    "question",
    ["分别统计2025年3月12日至15日，以及2025年4月的运费", "查15号和2025年3月12日的运费"],
)
@pytest.mark.parametrize(
    "draft_window", [None, ("2025-03-12", "2025-03-15"), ("2025-03-12", "2025-04-30")]
)
def test_multiple_windows_never_become_a_single_executable_plan(legacy, question, draft_window):
    """
    首次路由、合法的局部计划、拼接连续区间以及升级前局部日历回执均不能派发。
    """
    current = context(question)
    route = asyncio.run(frame(current))
    assert route.action == "UNSUPPORTED_TIME_WINDOWS" and route.clarification is None
    if legacy:
        # 模拟升级前已经保存的合法局部日历回执，保留原回执字段形状。
        route = route.model_copy(
            update={
                "action": "UNDERSTAND",
                "calendar": route.calendar.model_copy(
                    update={
                        "kind": "RANGE",
                        "start": date(2025, 3, 12),
                        "end": date(2025, 3, 15),
                        "timeIntent": None,
                    }
                ),
            }
        )
        assert "timeIntent" not in jsonable_encoder(route)["calendar"]
    draft = None
    if draft_window:
        # 模型提议格式正确，仍然缺少完整的用户范围。
        draft = Plan.model_validate(
            BASE.model_dump()
            | {
                "time": {
                    "field": DAY,
                    "mode": "RANGE",
                    "start": draft_window[0],
                    "end": draft_window[1],
                }
            }
        )
    payload = Input(frame=route, context=current, evidence=[evidence()], draft=draft)
    result = asyncio.run(resolve(Input.model_validate(jsonable_encoder(payload))))
    assert result.action == "UNSUPPORTED_TIME_WINDOWS" and result.plan is None and not result.retain


def test_multiple_windows_cannot_inherit_a_previous_execution_scope():
    """
    用户本轮明确给出独立窗口时，历史引用及只改日期的提议都不能覆盖它。
    """
    previous = decide("2025年3月12日至15日运费合计").plan
    link = dict(requestId="old", repeat=True, period="SAME", grouping=False)
    result = decide(
        "沿用刚才的运费统计口径，2025年3月12日至15日和2025年4月分别查",
        previous=previous,
        intent=intent(link=link),
        plan=None,
    )
    assert result.action == "UNSUPPORTED_TIME_WINDOWS" and result.plan is None


def test_relative_day_cannot_cover_an_independent_shorthand_day():
    """
    已归一的相对日期和简写日号仍是独立窗口，不能形成部分执行计划。
    """
    result = decide("昨天和15号的运费")
    assert result.action == "UNSUPPORTED_TIME_WINDOWS" and result.plan is None


@pytest.mark.parametrize(
    "rule", [None, "{", {"operator": "COLUMN"}, '{"operator":"COLUMN","value":"line.site"}']
)
def test_unusable_formula_is_a_gap_before_filter_clarification(rule):
    """
    无法证明分子操作数时不得询问已给出的状态，也不能降级成普通聚合。
    """
    proof = evidence()
    metric = proof.snippet["metrics"][0]
    metric["metricRules"]["operation"] = "EXPRESSION"
    if rule is not None:
        metric["rule"] = rule
    plan = BASE.model_copy(update={"operation": "EXPRESSION"})
    result = decide(
        "完成的占比", intent=intent(term("完成"), subset="完成"), proof=proof, plan=plan
    )
    assert result.action == "GAP"


def test_remove_exact_member_requires_existing_positive_value():
    """
    单值撤销只影响已有同值，不能误清除其他条件。
    """
    prior = decide("东站完成运费", intent=intent(term("东站"), term("完成"))).plan
    clear = intent(term("东站", action="REMOVE"), filterOnly=True)
    result = decide("去掉东站", previous=prior, intent=clear)
    assert [c.value for c in result.plan.filters] == ["F"]
    assert decide("去掉东站", previous=result.plan, intent=clear).action == "WAIT"


@pytest.mark.parametrize(
    "day,action", [("2026-01-01", "READY"), ("2026-02-30", "GAP"), (None, "WAIT")]
)
def test_historical_equality_can_anchor_an_adjacent_day(day, action):
    """
    旧等值条件可定位相邻日，日期不合法时不按今天计算。
    """
    filters = [Condition(field=DAY, value=day)] if day else []
    previous = BASE.model_copy(update={"filters": filters})
    result = decide("那前一天呢？", previous=previous, plan=None)
    assert result.action == action
    if action == "READY":
        assert result.plan.time.start == "2025-12-31" and not result.plan.filters


def test_unmapped_or_missing_literal_cannot_bind_another_dimension():
    """
    指定未授权维度、取值未出现在原片段时均不执行。
    """
    for item in [term("东站", field="线路"), term("西站", phrase="东站")]:
        assert decide("线路东站运费", intent=intent(item)).action == "WAIT"


@pytest.mark.parametrize(
    "question",
    [
        "那3月12日呢？",
        "那3月12号呢？",
        "2025年3月12日呢？",
        "回到2025年3月12日，仍然按原口径查。",
        "把日期改为2025年3月12日。",
        "改到12日，其他条件不变。",
        "换到12号，别的条件照旧。",
    ],
)
def test_date_only_followup_keeps_day_and_filters(question):
    """
    同源已执行的单日短问复用业务条件，不能扩大为自然月。
    """
    original = decide("2025年3月11日的运费").plan
    original.filters = [Condition(field=SITE, value="A")]
    result = decide(question, previous=original, plan=None)
    assert result.action == "READY" and result.retain
    assert result.plan.time.start == result.plan.time.end == "2025-03-12"
    assert result.plan.filters == original.filters


def test_date_only_without_an_executable_parent_does_not_choose_a_metric():
    """
    上轮无法执行时，日期不能凭召回顺序切到另一个指标。
    """
    assert asyncio.run(frame(context("2025年3月12日的呢？"))).action == "WAIT"
    assert asyncio.run(frame(context("2025年3月12日的运费呢？"))).action == "UNDERSTAND"


def test_shift_only_keeps_group_and_algorithm_or_requires_the_original_measure():
    """
    只调整月份必须有已交付的上轮，不能从别的主题检索一个默认量。
    """
    message = "只把月份调到2026年9月，保留刚才的分组和算法。"
    assert asyncio.run(frame(context(message))).action == "WAIT"
    prior = Plan.model_validate(
        decide("2026年10月运费合计").plan.model_dump() | {"grouping": {"field": SITE}}
    )
    answer = decide(message, previous=prior, plan=None)
    assert answer.retain and answer.plan.grouping == prior.grouping
    assert answer.plan.metric == prior.metric and answer.plan.time.start == "2026-09-01"
    extra = "只把月份调到2026年9月，保留刚才的分组和算法，排除未完成。"
    assert asyncio.run(frame(context(extra, prior))).action == "UNDERSTAND"


def test_day_switch_requires_one_known_month_and_explicit_continuation():
    """
    不用跨月窗口、缺失上下文或对象编号推断年月。
    """
    question = "改到12号，其他条件不变。"
    previous = decide("2025-03-28至2025-04-04的运费").plan
    assert asyncio.run(frame(context(question, previous))).action == "WAIT"
    assert asyncio.run(frame(context(question))).action == "WAIT"
    day = decide("2025年3月11日的运费").plan
    assert asyncio.run(frame(context("换到12号仓库，其他条件不变。", day))).action != "RECALL"
    assert asyncio.run(frame(context("改到31日，其他条件不变。", day))).calendar.end.day == 31
    april = decide("2025年4月11日的运费").plan
    assert asyncio.run(frame(context("改到31日，其他条件不变。", april))).action == "WAIT"


def test_cross_year_history_cannot_guess_partial_date_year():
    """
    已执行范围跨年时，没有本轮年份证据必须等待澄清。
    """
    previous = decide("2025-12-28至2026-01-04的运费").plan
    result = asyncio.run(frame(context("那1月3日呢？", previous)))
    assert result.action == "WAIT" and result.calendar.needsMonth


def test_lexical_scope_variant_requires_unique_confirmed_value_and_plan():
    """
    口语维度由规划提出，绑定不发明编码，跨列同名仍不能放行。
    """
    plan = BASE.model_copy(update={"filters": [Condition(field=SITE, value="A")]})
    spoken = intent(term("东站", phrase="负责网点等于东站", field="负责网点"))
    assert decide("负责网点等于东站", intent=spoken, plan=plan).plan.filters == plan.filters
    assert decide("负责网点等于东站", intent=spoken).action == "WAIT"
    # 同名取值不能证明一个未知的业务维度。
    mismatched = intent(term("东站", phrase="配送线路等于东站", field="配送线路"))
    assert decide("配送线路等于东站", intent=mismatched, plan=plan).action == "WAIT"
    compound = intent(term("东站站点", phrase="东站站点运费"))
    assert decide("东站站点运费", intent=compound, plan=plan).plan.filters == plan.filters
    proof = evidence()
    proof.snippet["semantic"]["concepts"][0]["mappings"].append({"code": "D", "meaning": "东站"})
    assert decide("负责网点等于东站", intent=spoken, plan=plan, proof=proof).action == "WAIT"


def test_scope_name_screening_keeps_independent_language_evidence():
    """
    短编号与一个中文字不构成等价字段名的依据。
    """
    from dataocean_ai.query.resolution import scope_name_matches

    assert scope_name_matches("distribution region", {"region name"})
    assert not scope_name_matches("id", {"id"})
    assert not scope_name_matches("配送区域", {"商品品类"})


def test_business_date_literal_is_not_an_additional_filter():
    """
    日历已经确认的日期不再充当业务条件。
    """
    result = decide("昨天运费", intent=intent(term("昨天")))
    assert result.action == "READY" and not result.plan.filters
    assert result.plan.time.start == "2026-11-21"
