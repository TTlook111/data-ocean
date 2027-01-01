"""
以业务语义和结构化证据分别验证同一轮执行决定，禁止使用验收问题编号。
"""

import asyncio
import json
from datetime import date
from unittest.mock import AsyncMock

import pytest
from fastapi.encoders import jsonable_encoder
from pydantic import ValidationError

from dataocean_ai.query import planning
from dataocean_ai.query.binding import bind_metric
from dataocean_ai.query.calendar_scope import repeats_comparison_period
from dataocean_ai.query.contracts import (
    Column,
    Condition,
    Intent,
    MetricChoice,
    ModelJob,
    Plan,
    RequestedTerm,
)
from dataocean_ai.query.expansion import Input
from dataocean_ai.query.frame import FrameInput, frame, tables
from dataocean_ai.query.resolution import resolve
from dataocean_ai.query.roles import ScopeBinding, bind_scope
from dataocean_ai.query.terms import Evidence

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
    "months,echoes,expected",
    [
        ("2026年9月和2026年10月", ["2026年10月"], ("2026-09-01", "2026-10-31")),
        ("2026年9月和11月", ["2026年9月", "11月"], ("2026-09-01", "2026-11-30")),
        ("2025年10月和2026年10月", ["2025年10月"], ("2025-10-01", "2026-10-31")),
    ],
)
def test_single_comparison_month_echo_does_not_mask_embedded_scope(months, echoes, expected):
    """
    已由比较轴覆盖的月份不能遮住度量内的状态，也不能让缺少状态的总量通过。
    """
    proof = evidence()
    proof.snippet["metrics"][0]["name"] = "运单数"
    question = f"请对比{months}的已完成运单数，分别列出两个月的笔数。"
    selected = Condition(field=STATE, value="F")
    plan = BASE.model_copy(
        update={"operation": "COUNT_DISTINCT", "metric": "运单数", "filters": [selected]}
    )
    request = intent(*(term(month, phrase=question) for month in echoes), measure="已完成运单数")
    result = decide(question, plan=plan, intent=request, proof=proof)
    assert result.action == "READY" and result.plan.time.mode == "MONTH_COMPARE"
    assert (result.plan.time.start, result.plan.time.end) == expected
    assert result.plan.filters == result.conditions == [selected]
    assert [t.value for t in request.conditions] == echoes
    for changed in ([], [Condition(field=STATE, value="N")]):
        # 删除时间回声不能成为更换或删除已限定状态的依据。
        other = plan.model_copy(update={"filters": changed})
        assert decide(question, plan=other, intent=request, proof=proof).action == "GAP"


@pytest.mark.parametrize("changes", [{"mode": "EXCLUDE"}, {"field": "账期"}, {"action": "REPLACE"}])
def test_comparison_month_with_separate_role_stays_a_condition(changes):
    """
    排除、明确业务列和编辑动作不属于可归并的时间回声。
    """
    question = "对比2026年9月和2026年10月的运费"
    request = intent(term("2026年10月", phrase=question, **changes), measure="运费")
    assert decide(question, intent=request).action != "READY"


def test_month_reference_requires_a_complete_unambiguous_comparison_window():
    """
    跨年同月不能用简写猜测年份，复合标签、重复基准和第三个月也不能冒充已覆盖的窗口。
    """
    request = context("对比2025年10月和2026年10月的运费")
    calendar = asyncio.run(frame(request)).calendar
    assert repeats_comparison_period("2026年10月", calendar)
    for value in (
        "10月",
        "2026年10月和东区",
        "2025年10月和2025年10月",
        "2025年10月和2026年10月和2026年11月",
    ):
        # 不完整、跨角色或额外的时间条件都必须继续绑定或拒绝。
        assert not repeats_comparison_period(value, calendar)
    one = asyncio.run(frame(context("2026年10月的运费"))).calendar
    assert not repeats_comparison_period("2026年10月", one)


def test_comparison_keeps_other_conditions_and_rejects_lost_modifier():
    """
    额外站点与比较月份均不能替代状态。保留站点时仍需拦截未限定状态的提议。
    """
    question = "东站，请对比2026年9月和2026年10月的已完成运费，分别列出两个月的金额。"
    request = intent(term("东站"), term("2026年10月", phrase=question), measure="已完成运费")
    state = Condition(field=STATE, value="F")
    site = Condition(field=SITE, value="A")
    assert decide(question, intent=request).action == "GAP"
    plan = BASE.model_copy(update={"filters": [site, state]})
    resolved = decide(question, plan=plan, intent=request)
    assert resolved.action == "READY" and resolved.plan.filters == [site, state]


def test_excluding_one_state_does_not_authorize_another_fixed_state(monkeypatch):
    """
    去掉某一状态后仍要保留其他所有状态。限定子集的同键计数不能代替普通计数。
    """
    proof = evidence()
    key = {"table": "line", "column": "shipment"}
    base = {"operation": "COUNT_DISTINCT", "fields": [key], "dateField": DAY, "fixedFilters": []}
    limited = base | {"fixedFilters": [{"field": STATE, "value": "F"}]}
    proof.snippet["metrics"] = [
        {"name": "完结运单数", "metricRules": limited},
        {"name": "运单数", "metricRules": base},
    ]
    question = "2026年11月3日至9日，去掉退回的运单，还剩多少笔？"
    ask = intent(
        term("退回", question, mode="EXCLUDE"),
        measure="笔",
        answer={
            "mode": "DATA",
            "calculations": [],
            "requirement": {
                "kind": "COUNT_KEYS",
                "expression": "还剩多少笔",
                "unit": "",
                "numerator": "UNKNOWN",
                "denominator": "",
            },
        },
    )
    narrow = Plan(
        decision="READY", binding="1", operation="COUNT_DISTINCT", metric="完结运单数", fields=[key]
    )
    broad = narrow.model_copy(update={"metric": "运单数"})
    assert decide(question, plan=narrow, intent=ask, proof=proof).action == "GAP"
    answer = decide(question, plan=broad, intent=ask, proof=proof)
    assert answer.action == "READY" and answer.plan.filters == [
        Condition(field=STATE, value="V", exclude=True)
    ]
    # 明确点名特定口径或同时指定正向成员时不擅自去掉固定条件。
    named = question + "其中完结运单数是多少？"
    assert (
        decide(
            named,
            plan=narrow,
            intent=ask,
            proof=proof,
        ).action
        == "READY"
    )
    active = ask.model_copy(update={"conditions": [term("完成"), term("退回", mode="EXCLUDE")]})
    verified = decide("完成的运单，去掉退回，还剩多少笔", plan=narrow, intent=active, proof=proof)
    assert verified.action == "READY"
    # 固定等值已经满足用户排除要求，独立计划只应绑定一次。
    assert verified.plan.filters == [Condition(field=STATE, value="F")]
    # 验证规划只给本轮使用的视图剔除缩窄口径，原证据完整保留。
    payload = []

    async def generate(_model, _system, data, _schema):
        """
        先模拟选择已固定某个状态的错误指标，再模拟同一次预算内的普通计数提案。
        """
        payload.append(json.loads(data))
        return (narrow if len(payload) == 1 else broad), None

    monkeypatch.setattr(planning, "generate", generate)
    # 使用完整的正式目录契约核验可见范围。
    proof.snippet["semantic"]["version"] = 1
    for concept in proof.snippet["semantic"]["concepts"]:
        # 站点、状态均属于同一获准的业务表。
        concept.update(objectId="1", revision="2")
    job = ModelJob(
        question=question,
        goal=ask.goal,
        requestedTerms=ask.conditions,
        evidence=[proof.snippet],
        model={
            "protocol": "OPENAI_CHAT_COMPLETIONS",
            "revisionId": "1",
            "apiKey": "fixture-only",
            "timeoutSeconds": 8,
            "modelName": "test",
            "endpoint": "https://test.invalid/v1",
        },
    )
    assert asyncio.run(planning.decide("plan", job)) == broad
    assert len(payload) == 2 and [m["name"] for m in payload[0]["evidence"][0]["metrics"]] == [
        "运单数"
    ]
    assert len(job.evidence[0]["metrics"]) == 2


def test_comparison_does_not_erase_a_published_month_label():
    """
    同名真实的档期取值按原有绑定规则保留。
    """
    proof = evidence()
    proof.snippet["semantic"]["concepts"][1]["mappings"].append(
        {"code": "Q", "meaning": "2026年10月"}
    )
    question = "对比2026年9月和2026年10月的运费"
    request = intent(term("2026年10月", phrase=question), measure="运费")
    result = decide(question, intent=request, proof=proof)
    assert result.action == "READY" and result.plan.filters == [Condition(field=SITE, value="Q")]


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


def test_grouped_order_count_reuses_confirmed_member_instead_of_foreign_key(monkeypatch):
    """
    回放原问的冻结角色和错列提案。新规划及旧回执都必须按订单去重，保留范围和排名。
    """
    text = (
        "2026年11月，水果蔬菜类商品按已支付成交订单笔数从高到低列出前三种商品名称"
        "和成交订单笔数，同一订单中的同一商品只算一笔。"
    )
    raw = "水果蔬菜类商品"
    ask = intent(
        term(raw, text),
        whole=raw,
        dimension="商品",
        measure="成交订单笔数",
        qualifier="已支付",
        ranking={"order": "DESC", "limit": 3},
        answer={
            "mode": "DATA",
            "calculations": ["PARALLEL"],
            "requirement": {
                "kind": "MEASURE",
                "expression": "成交订单笔数",
                "unit": "笔",
                "numerator": "UNKNOWN",
                "denominator": "",
            },
        },
    )
    key = Column(table="retail_order", column="order_id")
    day = Column(table="retail_order", column="order_date")
    paid = Condition(field=Column(table="retail_order", column="order_status"), value="PAID")
    group = Column(table="retail_product", column="product_name")
    foreign = Column(table="retail_product", column="category_id")
    name = Column(table="retail_category", column="category_name")
    member = Condition(field=name, value="水果蔬菜")
    rule = {
        "operation": "COUNT_DISTINCT",
        "fields": [key.model_dump()],
        "dateField": day.model_dump(),
        "unitMode": "FIXED",
        "unit": "笔",
        "fixedFilters": [paid.model_dump()],
    }
    # 与发布一致，只有名称列持有该枚举，关联键没有值域。
    domain = {
        "kind": "COLUMN",
        "objectId": "1",
        "id": "2",
        "revision": "3",
        "label": "retail_category.category_name",
        "businessName": "类目名称",
        "mappings": [{"code": "水果蔬菜", "meaning": "水果蔬菜"}],
    }
    snippet = {
        "binding": "1",
        "tables": {"retail_product": {"product_name": "商品名称", "category_id": "商品类目编号"}},
        "metrics": [{"name": "成交订单数", "metricRules": rule}],
        "semantic": {
            "version": 1,
            "concepts": [
                domain,
                dict(
                    domain,
                    id="20",
                    label="retail_product.category_id",
                    businessName="商品类目编号",
                    mappings=[],
                ),
            ],
        },
    }
    draft = Plan(
        decision="READY",
        binding="1",
        metric="成交订单数",
        operation="COUNT_DISTINCT",
        fields=[key],
        unit="笔",
        filters=[paid, Condition(field=foreign, value=member.value)],
        time={"field": day, "mode": "RANGE", "start": "2026-11-01", "end": "2026-11-30"},
        grouping={"field": group, "order": "DESC", "limit": 3},
    )
    job = ModelJob(
        model={
            "protocol": "OPENAI_CHAT_COMPLETIONS",
            "revisionId": "1",
            "endpoint": "https://test.invalid/v1",
            "modelName": "test",
            "timeoutSeconds": 8,
            "apiKey": "fixture-only",
        },
        question=text,
        goal=ask.goal,
        requestedTerms=ask.conditions,
        evidence=[snippet, snippet],
    )
    # 一次口径选择和一次原始提议，无需请求模型重写其余字段。
    generate = AsyncMock(side_effect=[(MetricChoice(index=0), None), (draft, None)])
    monkeypatch.setattr(planning, "generate", generate)
    planned = asyncio.run(planning.decide("plan", job))
    assert generate.await_count == 2
    assert json.loads(generate.await_args.args[2])["confirmedMembers"] == [
        {"binding": "1", "field": name.model_dump(), "value": member.value, "mode": "INCLUDE"}
    ]
    assert planned == draft.model_copy(update={"filters": [paid, member]})
    proof = Evidence(
        snippet=snippet,
        dates=[day],
        fields={"2": name, "3": key, "6": day, "7": paid.field, "19": group, "20": foreign},
    )
    for proposal in (planned, draft):
        # 直接送入原始错误提议也不能把显示词传给外键，且不改写冻结对象。
        result = decide(text, plan=bind_metric(job, proposal), intent=ask, proof=proof)
        assert result.action == "READY" and result.conditions == [member]
        assert result.plan == draft.model_copy(
            update={
                "filters": [member, paid],
                "time": draft.time.model_copy(update={"defaulted": False}),
            }
        )
    assert draft.filters[1].field == foreign and ask.conditions[0].value == raw
    # 另一份真实回执将去重说明也作为独立范围。完整计数规则必须由实际采用的两列共同证明。
    snippet["semantic"]["concepts"].extend(
        [
            dict(
                domain, id="3", label="retail_order.order_id", businessName="订单编号", mappings=[]
            ),
            dict(
                domain,
                id="19",
                label="retail_product.product_name",
                businessName="商品名称",
                mappings=[],
            ),
        ]
    )
    repeated = ask.model_copy(
        update={
            "conditions": [term("水果蔬菜类", text), term("同一订单中的同一商品只算一笔", text)]
        }
    )
    result = decide(text, plan=planned, intent=repeated, proof=proof)
    assert result.action == "READY" and result.plan.filters == [member, paid]
    assert result.plan.grouping == draft.grouping and result.plan.fields == [key]
    # 即使跳过正常规划，独立复核仍须阻断错误外键和丢失范围的计划。
    for filters in (draft.filters, [paid], [paid, member.model_copy(update={"exclude": True})]):
        # 去重键、时间和排名正确不能弥补物理条件错误。
        job.plan = draft.model_copy(update={"filters": filters})
        assert asyncio.run(planning.verify_scope_names(job)).decision == "MISMATCH"
    job.plan = planned
    assert asyncio.run(planning.verify_scope_names(job)) is None
    # 被截断的值域不能从其他发布借用，正式外键有自身值域时也不能直接换列。
    other = dict(snippet, binding="2", semantic={"version": 1, "concepts": []})
    job.evidence = [snippet, other]
    hints = planning.member_hints(job)
    assert [h["binding"] for h in hints] == ["1"]
    alternate = draft.model_copy(update={"binding": "2"})
    assert planning.restore_member_column(job, alternate, hints) == alternate
    snippet["semantic"]["concepts"][1]["mappings"] = [{"code": "1", "meaning": "其他"}]
    assert planning.restore_member_column(job, draft, hints) == draft
    assert decide(text, plan=draft, intent=ask, proof=proof).action != "READY"


@pytest.mark.parametrize(
    "raw,dimension,label,alias",
    [
        ("冷藏仓线路", "线路", "仓区名称", "冷藏"),
        ("精密组的设备", "设备", "组别", "精密"),
        ("华东的班组", "班组", "区域名称", "华东"),
    ],
)
def test_grouped_member_keeps_code_and_detects_competing_identities(raw, dimension, label, alias):
    """
    只有成员、同列简称与分组对象完整覆盖原词才可拆分，保留前导零和同名冲突。
    """
    text = raw + "按运费排名"
    ask = intent(term(raw, text), dimension=dimension, whole=raw, measure="运费")
    proof = evidence()
    state, site = proof.snippet["semantic"]["concepts"]
    site.update(businessName=label, aliases="", mappings=[{"code": "007", "meaning": alias}])
    group = Column(table="line", column="name")
    proof.fields["5"] = group
    proof.snippet["semantic"]["concepts"].append(
        {"id": "5", "kind": "COLUMN", "label": "line.name", "businessName": dimension}
    )
    draft = Plan.model_validate(BASE.model_dump() | {"grouping": {"field": group}})
    result = decide(text, plan=draft, intent=ask, proof=proof)
    assert result.action == "READY" and result.plan.filters == [Condition(field=SITE, value="007")]
    # 完整的真实成员和编码优先于可拆分的较短别名。
    state["mappings"].append({"code": "Z", "meaning": raw})
    result = decide(text, plan=draft, intent=ask, proof=proof)
    assert result.plan.filters == [Condition(field=STATE, value="Z")]
    # 另一列出现相同成员时，即便模型已经指定某列，也只能针对原词澄清。
    state["mappings"][-1]["meaning"] = alias
    draft.filters = [Condition(field=SITE, value="007")]
    result = decide(text, plan=draft, intent=ask, proof=proof)
    assert result.action == "WAIT" and raw in result.prompt and "字段" in result.prompt


def test_grouped_scope_checks_all_revisions_before_truncation():
    """
    前置范围核验保留完整原词供所选发布核对，冲突修订不能因后续截断而消失。
    """
    raw = "冷藏仓线路"
    text = raw + "按运费排名"
    ask = intent(
        term(raw, text),
        dimension="线路",
        whole=raw,
        measure="运费",
        answer={
            "mode": "DATA",
            "calculations": [],
            "requirement": {
                "kind": "MEASURE",
                "expression": "运费",
                "unit": "元",
                "numerator": "UNKNOWN",
                "denominator": "",
            },
        },
    )
    ask.ambiguous, ask.ambiguity = True, "SCOPE"
    column = {
        "kind": "COLUMN",
        "objectId": "1",
        "id": "1",
        "revision": "1",
        "label": "areas.code",
        "businessName": "仓区名称",
        "mappings": [{"meaning": "冷藏", "code": "01"}],
    }
    scope = ScopeBinding(question=text, intent=ask, domains=[column, column])
    confirmed = asyncio.run(bind_scope(scope))
    assert not confirmed.ambiguous and confirmed.conditions == ask.conditions
    scope.domains[1].revision = "2"
    conflict = asyncio.run(bind_scope(scope))
    assert conflict.ambiguous and raw in conflict.prompt
    # 不同编码、同列同义和更长的正式词都不依赖遍历次序。
    scope.domains.pop()
    mapping = scope.domains[0].mappings[0]
    scope.domains[0].mappings.append(mapping.model_copy(update={"code": "02"}))
    assert asyncio.run(bind_scope(scope)).prompt == conflict.prompt


@pytest.mark.parametrize(
    "phrase,raw,mode",
    [
        ("非冷藏仓线路", "冷藏仓线路", "INCLUDE"),
        ("冷藏仓线路以外", "冷藏仓线路", "INCLUDE"),
        ("冷藏仓线路", "冷藏仓线路", "EXCLUDE"),
        ("冷藏临时线路", "冷藏临时线路", "INCLUDE"),
        ("冷藏仓线路和普通线路", "冷藏仓线路", "INCLUDE"),
        ("冷藏仓线路绩效", "冷藏仓线路", "INCLUDE"),
    ],
)
def test_grouped_member_cannot_shorten_unknown_or_negated_restrictions(phrase, raw, mode):
    """
    单独一个正确的成员编码不能证明整段未知限定、反向限制、名单或更长正式值。
    """
    proof = evidence()
    site = proof.snippet["semantic"]["concepts"][1]
    site.update(
        businessName="仓区名称",
        mappings=[{"code": "A", "meaning": "冷藏"}, {"code": "B", "meaning": "冷藏仓线路绩效"}],
    )
    draft = BASE.model_copy(update={"filters": [Condition(field=SITE, value="A")]})
    ask = intent(term(raw, phrase, mode=mode), dimension="线路", whole=raw)
    assert decide(phrase, plan=draft, intent=ask, proof=proof).action != "READY"


@pytest.mark.parametrize(
    "clause,accepted",
    [
        ("每个站点内同一运单仅计1次", True),
        ("同一运单中的同一站点只算一票", True),
        ("同一运单中的同一站点只算两票", False),
        ("同一运单中的同一客户只算一票", False),
        ("同一客户中的同一站点只算一票", False),
        ("同一运单中的同一站点只算一件", False),
        ("同一运单中的同一站点只算一票且仅限已结算", False),
    ],
)
def test_grouped_count_clause_requires_both_confirmed_columns(clause, accepted):
    """
    计次约束不能掩盖其他单位、对象、次数或业务范围，去重键缺失时不可按口头要求猜测。
    """
    proof = evidence()
    key = Column(table="line", column="shipment_id")
    proof.fields["5"] = key
    concepts = proof.snippet["semantic"]["concepts"]
    concepts.append(
        {"id": "5", "kind": "COLUMN", "label": "line.shipment_id", "businessName": "运单编号"}
    )
    rules = {"fields": [key.model_dump()], "operation": "COUNT_DISTINCT", "fixedFilters": []}
    proof.snippet["metrics"] = [{"name": "运单数", "metricRules": rules}]
    draft = Plan(
        decision="READY",
        binding="1",
        operation="COUNT_DISTINCT",
        fields=[key],
        unit="票",
        metric="运单数",
        grouping={"field": SITE},
    )
    text = "按站点统计已完成运单数，" + clause
    ask = intent(term("已完成", text), term(clause, text), dimension="站点", measure="运单数")
    result = decide(text, plan=draft, intent=ask, proof=proof)
    assert (result.action == "READY") == accepted
    if accepted:
        # 真实业务筛选仍在，且同名的枚举短语不能被删掉。
        assert result.conditions == [Condition(field=STATE, value="F")]
        concepts[1]["mappings"].append({"code": "K", "meaning": clause})
        same = decide(text, plan=draft, intent=ask, proof=proof)
        assert Condition(field=SITE, value="K") in same.conditions
        concepts[1]["mappings"].pop()
        concepts.pop()
        assert decide(text, plan=draft, intent=ask, proof=proof).action != "READY"


def test_plain_text_replacement_uses_exactly_one_previous_dimension():
    """
    假设语气不能变成字段名称。只能替换同一发布的唯一文本条件，不能猜编码或切换列。
    """
    proof = evidence()
    site = proof.snippet["semantic"]["concepts"][1]
    site.update(mappings=[], usageFacts=[{"path": "fieldRole", "value": "TEXT"}])
    q = "如果换为北院呢？"
    previous = decide("昨天南院的运费", intent=intent(term("南院", field="站点")), proof=proof).plan
    edit = intent(term("北院", phrase=q, action="REPLACE"), filterOnly=True)
    result = decide(q, plan=None, previous=previous, intent=edit, proof=proof)
    assert result.action == "READY" and result.previousId == "old"
    assert result.plan.time == previous.time
    assert result.plan.filters == [Condition(field=SITE, value="北院")]
    # 已审核的枚举不能借用同一条短问绑定成原始文本。
    assert decide(q, plan=None, previous=previous, intent=edit).action != "READY"


@pytest.mark.parametrize("linked", [False, True])
def test_repeat_day_and_change_one_member_checks_the_previous_filter(linked):
    """
    同一日期换对象要使用上轮已执行日期。当前规划给出的新对象必须逐字命中相同筛选列。
    """
    proof = evidence()
    proof.snippet["semantic"]["concepts"][1]["mappings"] = []
    old = decide("昨天北站的运费", intent=intent(term("北站", field="站点")), proof=proof).plan
    text = "改为同一天的东站，总运费多少？"
    proposal = BASE.model_copy(update={"filters": [Condition(field=SITE, value="东站")]})
    # 意图可能只提取日期回指，规划已给出正确的成员。
    link = (
        {
            "requestId": "old",
            "repeat": False,
            "period": "QUESTION",
            "grouping": False,
            "scope": "东站",
        }
        if linked
        else None
    )
    ask = intent(term("同一天", phrase=text), measure="运费", link=link)
    result = decide(text, plan=proposal, previous=old, intent=ask, proof=proof)
    assert result.action == "READY" and result.previousId == "old"
    assert result.plan.time == old.time and result.plan.filters == proposal.filters
    if linked:
        # 旧维度的其他引用与新词不同，不能借同日换值覆盖。
        other = intent(
            term("同一天", phrase=text),
            measure="运费",
            link={**link, "scope": "运输状态"},
        )
        assert (
            decide(text, plan=proposal, previous=old, intent=other, proof=proof).action != "READY"
        )
    # 错列或使用另一成员时不能沿用原日期直接执行。
    for field, value in ((STATE, "东站"), (SITE, "南站")):
        wrong = BASE.model_copy(update={"filters": [Condition(field=field, value=value)]})
        assert decide(text, plan=wrong, previous=old, intent=ask, proof=proof).action != "READY"


def test_missing_measure_with_only_qualifier_is_not_a_filter_question():
    """
    原文已经给出需核实的统计依据，缺该指标不能反复要求填写筛选范围。
    """
    text = "按实际签收算，昨日的签收时长是多少？"
    phrase = "按实际签收算"
    ask = Intent(
        retrievalQuery=text,
        conditions=[{"phrase": phrase}],
        goal={"measure": "签收时长", "qualifier": phrase},
        ambiguous=True,
        ambiguity="SCOPE",
    )
    assert decide(text, plan=None, intent=ask).action == "GAP"
    present = text.replace("签收时长", "运费")
    with_metric = ask.model_copy(update={"goal": ask.goal.model_copy(update={"measure": "运费"})})
    assert decide(present, plan=None, intent=with_metric).action == "WAIT"


def test_restate_previous_range_as_daily_values():
    """
    逐日展开必须保持上轮筛选和确切日数，不能偷换成默认窗口。
    """
    old = decide("2026年11月4日至7日东站运费合计", intent=intent(term("东站"))).plan
    goal = intent(
        link={"requestId": "old", "repeat": True, "period": "QUESTION", "grouping": False}
    )
    result = decide("这四天按天拆开看", plan=None, previous=old, intent=goal)
    assert result.action == "READY" and result.retain
    assert result.plan.time.mode == "TREND"
    assert result.plan.time.start == old.time.start and result.plan.time.end == old.time.end
    assert result.plan.filters == old.filters
    assert decide("这五天逐日列出", plan=None, previous=old, intent=goal).action != "READY"


@pytest.mark.parametrize(
    ("value", "prompt"),
    [("四个站点", "对象名称"), ("全省站点", "全部记录")],
)
def test_undefined_scope_needs_specific_clarification(value, prompt):
    """
    仅说明数量或区域总体而无法确认范围时，保持无计划并提示具体缺口。
    """
    question = value + "的运费是多少"
    decision = decide(question, intent=intent(term(value), measure="运费", whole=value))
    assert decision.action == "WAIT" and decision.plan is None and prompt in decision.prompt


def test_quantity_in_a_dimension_is_not_an_unverified_name():
    """
    模型重复总数加维度名不能证明对象名称。业务字典明确同名时仍按确认值处理。
    """
    phrase = "五个站点一共收了多少运费"
    value = "五个站点"
    goal = intent(term(value, phrase=phrase), measure="运费")
    draft = BASE.model_copy(update={"filters": [Condition(field=SITE, value=value)]})
    proof = evidence()
    fact = proof.snippet["semantic"]["concepts"][1]
    fact.update(mappings=[], businessName="站点名称")
    result = decide(phrase, intent=goal, plan=draft, proof=proof)
    assert result.action == "WAIT" and result.plan is None and "对象名称" in result.prompt
    fact["mappings"] = [{"code": value, "meaning": value}]
    assert decide(phrase, intent=goal, plan=draft, proof=proof).action == "READY"


def test_confirmed_name_list_requires_published_column_and_proposed_values():
    """
    短维度名须匹配唯一的已发布名称列，补充的多个成员进入同列清单，不得遗漏其中一个。
    """
    proof = evidence()
    proof.snippet["semantic"]["concepts"][1].update(mappings=[], businessName="站点名称")
    answer = "按全部站点汇总，包括东站、北站"
    draft = BASE.model_copy(
        update={"filters": [Condition(field=SITE, value=name) for name in ("东站", "北站")]}
    )
    goal = intent(
        *[
            term(name, phrase=answer, field="站点", source="SUPPLEMENT", action="APPEND")
            for name in ("东站", "北站")
        ],
        measure="运费",
        memberCount=2,
    ).model_copy(update={"resolvesClarification": True})
    actual = decide("两个站点运费合计", intent=goal, plan=draft, supplement=answer, proof=proof)
    assert actual.action == "READY"
    assert {c.value for c in actual.plan.filters if c.member} == {"东站", "北站"}


@pytest.mark.parametrize("echo", ["*", "站点"])
def test_grouped_aggregate_has_no_wildcard_predicate(echo):
    """
    已明确分组且没有用户条件时，模型占位星号不是数据值。明确排除不能照此处理。
    """
    q = "上月按站点分别统计运费"
    draft = Plan.model_validate(
        {
            **BASE.model_dump(),
            "grouping": {"field": SITE},
            "filters": [{"field": SITE, "value": echo}],
        }
    )
    goal = intent(dimension="站点", measure="运费")
    result = decide(q, plan=draft, intent=goal)
    assert result.action == "READY" and result.plan.grouping and not result.plan.filters
    excluded = draft.model_copy(
        update={"filters": [Condition(field=SITE, value="*", exclude=True)]}
    )
    assert decide(q, plan=excluded, intent=goal).action != "READY"


@pytest.mark.parametrize(
    ("subject", "terms"),
    [
        ("签收的北院", ["2026年10月11日签收的北院"]),
        ("签收的北院", ["北院"]),
        ("北院入账后", ["北院", "入账后"]),
        ("北院入账后", ["北院"]),
        ("北院入账后", ["入账后"]),
    ],
)
def test_text_member_bound_with_confirmed_time_and_grain(subject, terms):
    """
    只有明确的业务日、统计粒度和单一普通文本维度能共同定位日期旁的实际成员。
    """
    proof = evidence()
    concepts = proof.snippet["semantic"]["concepts"]
    concepts[1].update(mappings=[], usageFacts=[{"path": "fieldRole", "value": "TEXT"}])
    concepts.extend(
        [
            {"id": "1", "kind": "COLUMN", "label": "line.day", "businessName": "入账日期"},
            {
                "id": "9",
                "kind": "METRIC",
                "label": "运费",
                "grain": "一份已签收的单据",
                "dimensions": ["4"],
            },
        ]
    )
    text = "2026年10月11日" + subject + "的运费合计是多少元"
    goal = intent(*(term(t, phrase=text) for t in terms), measure="运费")
    result = decide(text, intent=goal, proof=proof)
    assert result.action == "READY" and result.plan.time.start == "2026-10-11"
    assert result.plan.filters == [Condition(field=SITE, value="北院")]
    # 同名固定条件和多个维度不得通过截短值或默认取第一列消歧。
    concepts[-1]["dimensions"].append("2")
    assert decide(text, intent=goal, proof=proof).action != "READY"
    concepts[-1]["dimensions"] = ["4"]
    concepts[-1]["grain"] = "一份单据"
    concepts[-2]["businessName"] = "发生日期"
    assert decide(text, intent=goal, proof=proof).action != "READY"


def test_compare_groups_within_one_explicit_day():
    """
    同一天的跨维度排行不引入第二个日期窗口。
    """
    question = "比较一下2026年10月13号各站点运费，只列最高的两个站点"
    goal = intent(dimension="站点", measure="运费", ranking={"order": "DESC", "limit": 2})
    draft = Plan.model_validate(
        {
            **BASE.model_dump(),
            "grouping": {"field": SITE, "order": "DESC", "limit": 2},
            "time": {"mode": "DAY", "field": DAY},
        }
    )
    result = decide(question, plan=draft, intent=goal)
    assert result.action == "READY" and result.plan.time.start == "2026-10-13"
    assert result.plan.time.end == "2026-10-13"
    assert result.plan.grouping == draft.grouping
    assert decide(question.replace("比较一下", "截至"), plan=draft, intent=goal).action != "READY"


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


@pytest.mark.parametrize(
    "name,member,suffix", [("类目名称", "零食饮料", "类"), ("仓区名称", "冷藏", "仓")]
)
def test_echoed_member_and_field_prefix_keep_direction(name, member, suffix, caplog):
    """
    规划原样复述口语取值时，只有本列成员与字段前缀完整覆盖原词才可绑定。
    """
    proof = evidence()
    state, site = proof.snippet["semantic"]["concepts"]
    site.update(businessName=name, aliases="", mappings=[{"code": "A", "meaning": member}])
    raw = member + suffix
    plan = BASE.model_copy(update={"filters": [Condition(field=SITE, value=raw)]})
    text = "2026年9月和2026年11月，" + raw + "的运费分别是多少"
    selected = intent(term(raw, phrase=text))
    result = decide(text, plan=plan, intent=selected, proof=proof)
    assert result.action == "READY" and result.plan.filters == [Condition(field=SITE, value="A")]
    assert result.plan.time.mode == "MONTH_COMPARE" and result.plan.time.end == "2026-11-30"
    question = "2026年10月，除" + raw + "以外，其余" + name[:2] + "的运费合计"
    # 复现带排除语句时规划提供的完整自然月窗口。
    plan = Plan.model_validate(
        plan.model_dump()
        | {"time": {"field": DAY, "mode": "RANGE", "start": "2026-10-01", "end": "2026-10-31"}}
    )
    exclusion = intent(term(raw, phrase=question, mode="EXCLUDE", field=name[:2]))
    result = decide(question, plan=plan, intent=exclusion, proof=proof)
    assert result.action == "READY" and result.plan.time.mode == "RANGE", result
    assert result.plan.filters == [Condition(field=SITE, value="A", exclude=True)]
    # 双重否定、未知词及同名异列都不能按单项补全。
    double = question.replace("除", "不排除")
    assert (
        decide(
            double, plan=plan, intent=intent(term(raw, phrase=double, mode="EXCLUDE")), proof=proof
        ).action
        != "READY"
    )
    state["mappings"].append({"code": "Z", "meaning": member})
    with caplog.at_level("INFO"):
        assert decide(text, plan=plan, intent=selected, proof=proof).action != "READY"
        assert "TERM_UNBOUND" in caplog.text and member not in caplog.text
    state["mappings"].pop()
    site["mappings"] = [{"code": "A", "meaning": "其他"}]
    assert decide(text, plan=plan, intent=selected, proof=proof).action != "READY"
    # 已登记的完整值优先于任何拆分方案，多个排除项逐个绑定。
    site["mappings"] = [{"code": raw, "meaning": raw}, {"code": "A", "meaning": member}]
    assert decide(text, plan=plan, intent=selected, proof=proof).plan.filters[0].value == raw
    phrase = "排除" + raw + "和" + member
    multiple = intent(*(term(word, phrase=phrase, mode="EXCLUDE") for word in (raw, member)))
    result = decide(phrase, plan=plan, intent=multiple, proof=proof)
    assert result.action == "READY" and {c.value for c in result.plan.filters if c.exclude} == {
        raw,
        "A",
    }


@pytest.mark.parametrize("mode", ["RANGE", "MONTH_COMPARE"])
def test_monthly_axis_consumes_only_the_verified_redundant_day(mode):
    """
    跨月比较与同列逐日分组互斥。只消除重复的日期列，独立筛选和分组不受影响。
    """
    question = "2026年9月和2026年11月，东站的已完成运费分别是多少元"
    proof = evidence()
    fixed = Condition(field=STATE, value="F")
    proof.snippet["metrics"][0]["metricRules"]["fixedFilters"] = [fixed.model_dump()]
    ask = intent(term("东站"), term("已完成"), measure="运费", ranking={"order": "NONE"})
    draft = Plan.model_validate(
        BASE.model_dump()
        | {
            "grouping": {"field": DAY},
            "time": {"mode": mode, "field": DAY, "start": "2026-09-01", "end": "2026-09-30"},
            "filters": [fixed.model_dump(), {"field": SITE, "value": "A"}],
        }
    )
    result = decide(question, plan=draft, intent=ask, proof=proof)
    assert result.action == "READY" and result.plan.grouping is None
    assert result.plan.time.mode == "MONTH_COMPARE"
    assert (result.plan.time.start, result.plan.time.end) == ("2026-09-01", "2026-11-30")
    assert result.plan.filters == [Condition(field=SITE, value="A"), fixed]
    # 业务维度、另一时间列、排序和截断不得借此路径消失。
    for group in (
        {"field": AMOUNT},
        {"field": DAY, "order": "DESC", "limit": 3},
        {"field": {"table": "line", "column": "finish_day"}},
    ):
        other = Plan.model_validate(draft.model_dump() | {"grouping": group})
        resolved = decide(question, plan=other, intent=ask, proof=proof)
        assert resolved.action != "READY" or resolved.plan.grouping == other.grouping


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


@pytest.mark.parametrize(
    ("word", "expected"),
    [
        ("第二天呢？", "2026-11-13"),
        ("次日呢？", "2026-11-13"),
        ("翌日", "2026-11-13"),
        ("再往后一天呢？", "2026-11-13"),
        ("前一天呢？", "2026-11-11"),
    ],
)
def test_relative_day_reference_has_a_fixed_direction(word, expected):
    """
    表达相邻自然日的独立短问不再由模型猜测正负方向，保留上轮已核实的筛选。
    """
    previous = decide("2026年11月12日东站的运费", intent=intent(term("东站"))).plan
    after = decide(word, previous=previous, plan=None)
    assert after.action == "READY" and after.plan.time.start == after.plan.time.end == expected
    assert after.plan.filters == previous.filters and after.previousId == "old"


def test_unmentioned_plan_members_must_cover_the_whole_declared_group():
    """
    分组字段的整域回声不得变成互斥的多项等值；仅列出部分编码时不能擅自补全。
    """
    question = "按站点统计运费"
    request = intent(dimension="站点")
    values = [Condition(field=SITE, value=v) for v in ("A", "B")]
    plan = Plan.model_validate(BASE.model_dump() | {"filters": values, "grouping": {"field": SITE}})
    result = decide(question, plan=plan, intent=request)
    assert result.action == "READY" and result.plan.grouping.field == values[0].field
    assert result.plan.filters == []
    partial = plan.model_copy(update={"filters": values[:1]})
    assert decide(question, plan=partial, intent=request).action == "GAP"


@pytest.mark.parametrize("phrase", ["东站完成", "东站 完成", "东站的完成"])
def test_two_approved_members_may_be_adjacent_when_both_are_bound(phrase):
    """
    两列都由获准映射和实际计划佐证才允许连写，已有完整命名成员时仍然禁止拆词。
    """
    conditions = [Condition(field=SITE, value="A"), Condition(field=STATE, value="F")]
    draft = BASE.model_copy(update={"filters": conditions})
    result = decide(phrase + "的运费", intent=intent(term(phrase)), plan=draft)
    assert result.action == "READY" and result.plan.filters == conditions
    unknown = decide(phrase + "的运费", intent=intent(term(phrase)), plan=BASE)
    assert unknown.action != "READY"
    for invalid in ["东站未完成", "东站或完成", "东站的未完成"]:
        # 连接词以外的内容不能随拆分丢失。
        result = decide(invalid + "的运费", intent=intent(term(invalid)), plan=draft)
        assert result.action != "READY"


@pytest.mark.parametrize("value", ["东站和西站两类合计", "东站的运"])
def test_confirmed_value_fragments_are_not_a_requested_field(value, monkeypatch):
    """
    合写的清单及相邻指标前缀都不是另一个字段别名，仍需把完整原问题交给语义审核。
    """
    question = "东站的运费" if value.endswith("运") else value + "的运费"
    items = [Condition(field=SITE, value="A")]
    # 只有清单场景包含两个同列编码。
    if "西站" in value:
        items.append(Condition(field=SITE, value="B"))
        items = [item.model_copy(update={"member": True}) for item in items]
    job = ModelJob.model_construct(
        model=None,
        question=question,
        evidence=[evidence().snippet],
        plan=BASE.model_copy(update={"filters": items}),
        requestedTerms=[term(value, phrase=question)],
    )

    async def unexpected(*args):
        """
        此处只测试初步的字段同义核对，不向提供方提交测试数据。
        """
        raise AssertionError("把清单或指标前缀送成了字段别名")

    monkeypatch.setattr(planning, "generate", unexpected)
    assert asyncio.run(planning.verify_scope_names(job)) is None


def test_trend_value_is_not_an_unproven_ratio_operand():
    """
    逐日单一求和可按已授权成员筛选。存在比例、其他总体或不同值时不得据此补出筛选。
    """
    question = "2026年11月11日至13日每天的东站的运费是多少？"
    condition = Condition(field=SITE, value="A")
    draft = BASE.model_copy(update={"filters": [condition]})
    goal = dict(measure="运费", axis="每天", subset="东站")
    result = decide(question, plan=draft, intent=intent(**goal))
    assert result.action == "READY" and result.plan.filters == [condition]
    # 逐个引入冲突，避免分子条件错误限制总体。
    for override in (
        dict(population="所有站点"),
        dict(subset="西站"),
        dict(answer={"mode": "DATA", "calculations": ["PERCENT"]}),
    ):
        assert decide(question, plan=draft, intent=intent(**(goal | override))).action != "READY"


@pytest.mark.parametrize("question", ["区域改为南区，沿用上次口径。", "换成甲类，时间不动。"])
def test_unavailable_scope_cannot_become_a_definition(question):
    """
    没有可用的上一轮时，纯修改指令需要补齐上下文，不应根据“口径”一词回答无关知识。
    """
    result = asyncio.run(frame(context(question)))
    assert result.action == "WAIT" and result.clarification
    assert asyncio.run(frame(context("请解释时间不动时的统计口径。"))).action == "UNDERSTAND"


def test_complete_window_and_named_member_preserve_their_distinct_roles():
    """
    合法的时间窗口可在模型条件中重复，不能覆盖独立业务成员或借用另一字段的名称。
    """
    window = "2026年11月11日至13日"
    chosen = Condition(field=SITE, value="A")
    state = Condition(field=STATE, value="F")
    draft = BASE.model_copy(update={"filters": [chosen]})
    question = window + "每天的东站的运费"
    result = decide(
        question, plan=draft, intent=intent(term(window), term("东站"), measure="运费", axis="每天")
    )
    assert result.action == "READY" and result.plan.filters == [chosen]
    assert result.plan.time.mode == "TREND" and result.plan.time.end == "2026-11-13"
    text = "2026-11-25 东站，限定运输状态为完成，统计运费。"
    draft = BASE.model_copy(update={"filters": [chosen, state]})
    ask = intent(term("东站"), measure="运费")
    verified = decide(text, plan=draft, intent=ask)
    assert verified.action == "READY" and verified.plan.filters == [chosen, state]
    assert decide(text.replace("运输状态", "未知状态"), plan=draft, intent=ask).action != "READY"


def test_exclusion_is_not_the_enumerated_complement():
    """
    原问排除一个值，规划只给出其余已知值时，执行仍以实际排除为准，避免遗漏未列出的取值。
    """
    chosen = Condition(field=SITE, value="A")
    others = [Condition(field=STATE, value=code) for code in ("F", "N")]
    draft = BASE.model_copy(update={"filters": [chosen, *others]})
    ask = intent(term("东站"), measure="运费", qualifier="不包含退回")
    question = "东站的运费，不包含退回。"
    result = decide(question, plan=draft, intent=ask)
    assert result.action == "READY"
    assert result.plan.filters == [chosen, Condition(field=STATE, value="V", exclude=True)]
    # 复合和双重否定不能通过单值恢复路径。
    for changed in ("不包含退回和完成", "不是不包含退回", "不包含未登记", "仅含退回"):
        assert decide("东站的运费，" + changed, plan=draft, intent=ask).action != "READY"
    partial = BASE.model_copy(update={"filters": [chosen, others[0]]})
    assert decide(question, plan=partial, intent=ask).action != "READY"


@pytest.mark.parametrize("prefix", ["排除", "不含", "不包括", "不包含", "除去"])
def test_explicit_exclusion_is_bound_before_the_model_can_pick_a_partial_complement(prefix):
    """
    末句排除一个值时依据原词和同版映射绑定，不能只执行规划猜出的某一项剩余类别。
    """
    from dataocean_ai.query.contracts import QuestionIntent
    from dataocean_ai.query.understanding import normalize_roles

    text = f"东站的运费，{prefix}退回。"
    original = QuestionIntent(
        retrievalQuery=text,
        objectScope="QUERY",
        conditions=[term("东站")],
        goal={"measure": "运费", "answer": {"mode": "DATA", "calculations": []}},
    )
    restored = normalize_roles(original, [text], text)
    assert [(c.value, c.mode) for c in restored.conditions] == [
        ("东站", "INCLUDE"),
        ("退回", "EXCLUDE"),
    ]
    assert normalize_roles(restored, [text], text).conditions == restored.conditions
    chosen = Condition(field=SITE, value="A")
    wrong = Condition(field=STATE, value="F")
    result = decide(
        text, plan=BASE.model_copy(update={"filters": [chosen, wrong]}), intent=restored
    )
    assert result.action == "READY" and result.plan.filters == [
        chosen,
        Condition(field=STATE, value="V", exclude=True),
    ]
    # 未登记的值仍然需要澄清，不能接受候选中的另一成员。
    unknown = text.replace("退回", "待核")
    missing = normalize_roles(original, [unknown], unknown)
    assert (
        decide(
            unknown, plan=BASE.model_copy(update={"filters": [chosen, wrong]}), intent=missing
        ).action
        != "READY"
    )


def test_detail_cannot_substitute_a_different_output_column():
    """
    用户点名的技术字段缺失时，不得以另一编号代答。仅作为等值筛选的字段并非输出请求。
    """
    plan = Plan(decision="READY", binding="1", operation="VALUES", fields=[SITE])
    for ask in (
        "列出客户编号 customer_key 和站点",
        "展示 partner.site 的值",
        "返回 line.trace_id",
        "请列出 line.site，trace_id。",
        "Show line.site, partner.site",
        "请返回 line.site、dept.line.access_key",
    ):
        # 多列、跨模式和英文列表中的后续技术列同样需要逐列核对。
        assert decide(ask, plan=plan, intent=intent()).action == "GAP"
    for ask in (
        "请列出 line.site",
        "以 event_key 为过滤条件，展示 line.site",
        "列出站点名称",
        "请列出 line.site，不返回 event_key",
        "只显示 line.site，按 event_key 筛选",
        "Show line.site, where source_id = 3",
    ):
        # 输出范围之外的筛选和明确排除项不属于缺失投影。
        assert decide(ask, plan=plan, intent=intent()).action == "READY"


def test_short_replacement_does_not_substitute_a_metric_for_a_value():
    """
    仅有取值的换词同时指向已发布指标时，不能无声沿用另一个指标。
    """
    previous = BASE.model_copy(update={"filters": [Condition(field=SITE, value="A")]})
    result = decide("再换成运费。", previous=previous, intent=intent(term("运费"), filterOnly=True))
    assert result.action == "WAIT"


@pytest.mark.parametrize(
    "prefix,metric,alias",
    [("已取消", "订单数", "取消；已取消订单"), ("已停机", "设备数", "停机；已停机设备")],
)
def test_same_code_inside_measure_keeps_monthly_scope(prefix, metric, alias, caplog):
    """
    同一处业务状态可有短名与连写别名，不能因月份连接词或重复映射丢弃状态。
    """
    proof = evidence()
    proof.snippet["metrics"][0]["name"] = metric
    state, site = proof.snippet["semantic"]["concepts"]
    value = {"code": "C", "meaning": prefix, "queryAliases": alias}
    state["mappings"].append(value)
    chosen = Condition(field=STATE, value="C")
    proposal = BASE.model_copy(
        update={"operation": "COUNT_DISTINCT", "metric": metric, "filters": [chosen]}
    )
    question = "请对比2026年9月和2026年10月的" + prefix + metric + "，分别列出两个月的数量。"
    ask = intent(measure=prefix + metric)
    result = decide(question, plan=proposal, intent=ask, proof=proof)
    assert result.action == "READY" and result.plan.filters == [chosen]
    assert result.plan.time.mode == "MONTH_COMPARE"
    assert (result.plan.time.start, result.plan.time.end) == ("2026-09-01", "2026-10-31")
    total = proposal.model_copy(update={"filters": []})
    # 没有提议或存在同名冲突时，不能静默交付总体。
    with caplog.at_level("INFO"):
        assert decide(question, plan=total, intent=ask, proof=proof).action == "GAP"
        assert "MODIFIER_MISSING" in caplog.text
        for column, code in ((site, "C"), (state, "X")):
            # 同一原词对应其他列或同列不同编码都不能继续。
            column["mappings"].append({"code": code, "meaning": prefix})
            assert decide(question, plan=proposal, intent=ask, proof=proof).action == "GAP"
            column["mappings"].pop()
        assert "MODIFIER_AMBIGUOUS" in caplog.text and prefix not in caplog.text
    for negative in ("未" + prefix[1:], "不含" + prefix, "未完成和" + prefix):
        # 其他状态、否定和多成员不接受单个正向状态。
        other = question.replace(prefix, negative)
        assert (
            decide(
                other, plan=proposal, intent=intent(measure=negative + metric), proof=proof
            ).action
            != "READY"
        )
    all_rows = decide(
        question.replace(prefix, "全部"), plan=total, intent=intent(measure=metric), proof=proof
    )
    assert all_rows.action == "READY" and not all_rows.plan.filters


@pytest.mark.parametrize("grouped", [False, True])
def test_count_binding_not_affected_by_nearby_metrics_or_duplicate_references(grouped, caplog):
    """
    固定同版候选，交换顺序或增加相同定义，单一计数引用、全量和分组范围均须保持。
    """
    key = {"table": "line", "column": "shipment_id"}
    proof = evidence()
    proof.fields["5"] = Column.model_validate(key)
    rules = {"operation": "COUNT_DISTINCT", "fields": [key], "dateField": DAY, "fixedFilters": []}
    count = {"name": "运单数", "metricRules": rules}
    complete = Condition(field=STATE, value="F")
    restricted = {
        "name": "完成运单数",
        "metricRules": rules | {"fixedFilters": [complete.model_dump()]},
    }
    ratio = {"name": "完成率", "metricRules": {"operation": "COUNT_SHARE", "fields": [key, STATE]}}
    average = {
        "name": "每单运费",
        "metricRules": {"operation": "SUM_PER_DISTINCT", "fields": [AMOUNT, key]},
    }
    # 模拟按字段去重但规划遗漏指标名的提案，不能拿附近的比率或单均值替代。
    text = (
        "2026年9月，各站点已完成的运单分别有多少笔"
        if grouped
        else "2026年9月，东站有多少笔运单，所有运输状态都算"
    )
    terms = [term("已完成")] if grouped else [term("东站"), term("所有运输状态")]
    ask = intent(
        *terms,
        dimension="站点" if grouped else None,
        whole=None if grouped else "所有运输状态",
        answer={
            "mode": "DATA",
            "calculations": ["PARALLEL"] if grouped else [],
            "requirement": {
                "kind": "COUNT_KEYS",
                "expression": "多少笔",
                "unit": "",
                "numerator": "UNKNOWN",
                "denominator": "",
            },
        },
    )
    draft = Plan(
        decision="READY",
        binding="1",
        operation="COUNT_DISTINCT",
        fields=[key],
        grouping={"field": SITE} if grouped else None,
    )
    for ordered in (
        [ratio, count, average, count],
        [count, average, count, ratio],
        [count, average],
    ):
        # 对照成员集合与顺序，不改变原始意图和计划。
        proof.snippet["metrics"] = ordered
        job = ModelJob.model_construct(
            model=None, question=text, goal=ask.goal, requestedTerms=terms, evidence=[proof.snippet]
        )
        plan = bind_metric(job, draft)
        assert plan.metric == "运单数"
        resolved = decide(text, plan=plan, proof=proof, intent=ask)
        assert resolved.action == "READY"
        assert resolved.plan.filters == (
            [complete] if grouped else [Condition(field=SITE, value="A")]
        )
        assert resolved.plan.grouping == draft.grouping
    with caplog.at_level("INFO"):
        # 不得用同名但范围冲突的定义、其他统计操作或不完整的依据完成计数。
        proof.snippet["metrics"] = [count, restricted | {"name": "运单数"}]
        named = draft.model_copy(update={"metric": "运单数"})
        assert bind_metric(job, named).decision == "NO_KNOWLEDGE"
        assert "METRIC_CONFLICT" in caplog.text
        proof.snippet["metrics"] = [ratio, average]
        assert bind_metric(job, draft).decision == "NO_KNOWLEDGE"
        assert "METRIC_NOT_RECALLED" in caplog.text
        for nearby in (ratio, average):
            # 另一种已登记的计算也不能替代对象去重。
            alternative = draft.model_copy(
                update={
                    "metric": nearby["name"],
                    "operation": nearby["metricRules"]["operation"],
                    "fields": [],
                }
            )
            assert bind_metric(job, alternative).decision == "NO_KNOWLEDGE"
        proof.snippet["metrics"] = [count, restricted]
        assert bind_metric(job, draft).decision == "NO_KNOWLEDGE"
        assert "PLAN_INCOMPLETE" in caplog.text
        if not grouped:
            # 明确要求全部状态时，不能隐式采用固定为完成的口径。
            narrow = draft.model_copy(update={"metric": "完成运单数"})
            assert decide(text, plan=narrow, proof=proof, intent=ask).action == "GAP"
            assert "SCOPE_CONFLICT" in caplog.text
        assert "东站" not in caplog.text and "运单数" not in caplog.text


def test_verified_member_must_be_literal_positive_and_not_a_group():
    """
    目录和提案都指向同一成员时，允许核对漏提的正向定语；否定或其他长名称不能截断。
    """
    chosen = Condition(field=SITE, value="A")
    draft = BASE.model_copy(update={"filters": [chosen]})
    result = decide("东站的运费", intent=intent(measure="运费"), plan=draft)
    assert result.action == "READY" and result.plan.filters == [chosen]
    for question in (
        "非东站的运费",
        "新东站的运费",
        "不要东站的运费",
        "西站的运费",
        "东站和西站的运费",
    ):
        # 不能将含糊、冲突或并列条件降级成单个肯定成员。
        assert decide(question, intent=intent(measure="运费"), plan=draft).action != "READY"
    extra = Plan.model_validate(draft.model_dump() | {"grouping": {"field": SITE}})
    result = decide(
        "东站的运费", intent=intent(term("东站"), measure="运费", dimension="东站"), plan=extra
    )
    assert result.action == "READY" and not result.plan.grouping


@pytest.mark.parametrize(
    "text",
    [
        "2026年11月8日，东站的完成对应的运费",
        "2026年11月8日东站完成的运费",
    ],
)
def test_omitted_companion_requires_verified_neighbour(text):
    """
    规划多给出的条件须在已核实的成员旁找到明确证据，不能截取较长名称中的相似词。
    """
    chosen = [Condition(field=SITE, value="A"), Condition(field=STATE, value="F")]
    plan = BASE.model_copy(update={"filters": chosen})
    accepted = decide(text, plan=plan, intent=intent(term("东站"), measure="运费"))
    assert accepted.action == "READY" and accepted.plan.filters == chosen
    foreign = text.replace("完成", "预完成")
    assert decide(foreign, plan=plan, intent=intent(term("东站"), measure="运费")).action != "READY"


@pytest.mark.parametrize("prefix", ["各", "各个", "每个", "每一个"])
def test_group_and_attached_qualifier_must_bind_to_separate_confirmed_fields(prefix):
    """
    理解层将取值提到限定语时，按已查证的分组与另一列真实值核实，不能把整串当作一个取值。
    """
    grouped = BASE.model_copy(update={"filters": [Condition(field=STATE, value="F")]})
    plan = Plan.model_validate(grouped.model_dump() | {"grouping": {"field": SITE}})
    ask = intent(measure="运费", dimension="站点", qualifier="完成")
    text = "查2026年11月7日" + prefix + "站点完成的运费。"
    result = decide(text, intent=ask, plan=plan)
    assert result.action == "READY" and result.plan.filters == plan.filters
    assert result.plan.grouping.field == plan.grouping.field
    # 较长词、否定、未确认的分组列和错误的编码都不能借用本次提案。
    for source in (
        text.replace("完成", "未完成"),
        text.replace("完成", "预完成"),
        text.replace("站点", "站点别名"),
    ):
        assert decide(source, intent=ask, plan=plan).action != "READY"
    assert decide(text, intent=ask, plan=grouped).action != "READY"


@pytest.mark.parametrize("lead", ["各站点", "每个站点", "按站点分组，"])
def test_group_omission_requires_exact_column_and_explicit_aggregation(lead):
    """
    规划遗漏明示的分组时，同版唯一列仍可随已核实筛选申请复核，不能覆盖冲突或猜测排序。
    """
    text = f"2026年11月7日{lead}完成的运费"
    active = Condition(field=STATE, value="F")
    draft = BASE.model_copy(update={"filters": [active]})
    ask = intent(term("完成"), measure="运费", dimension="站点", ranking={"order": "NONE"})
    result = decide(text, plan=draft, intent=ask)
    assert result.action == "READY" and result.plan.grouping.field.model_dump() == SITE
    assert result.plan.filters == [active] and draft.grouping is None
    conflict = Plan.model_validate(draft.model_dump() | {"grouping": {"field": STATE}})
    assert decide(text, plan=conflict, intent=ask).action == "GAP"
    # 禁止从不完整或被否定的分组语句、其他维度和未声明的排行恢复分组。
    for other in (
        "不要按站点分组，完成的运费",
        "各站点级别完成的运费",
        "站点完成的运费",
        "不区分各站点完成的运费",
    ):
        assert decide(other, plan=draft, intent=ask).action == "GAP"
    ranked = intent(
        term("完成"), measure="运费", dimension="站点", ranking={"order": "DESC", "limit": 2}
    )
    assert decide(text, plan=draft, intent=ranked).action == "GAP"
    # 即使提案中只有一个候选，也不能从同名的不同列中任选其一。
    ambiguous = evidence()
    ambiguous.snippet["semantic"]["concepts"][0]["aliases"] = "站点"
    assert decide(text, plan=draft, intent=ask, proof=ambiguous).action == "GAP"


def test_only_a_named_group_can_be_restored_for_distinct_counts():
    """
    去重计数与普通合计使用相同的同版分组身份。不得将“按”引出的计算方式当分组。
    """
    selection = Condition(field=STATE, value="F")
    draft = BASE.model_copy(
        update={"operation": "COUNT_DISTINCT", "metric": "批次数", "filters": [selection]}
    )
    proof = evidence()
    proof.snippet["metrics"][0]["name"] = "批次数"
    ask = intent(term("完成"), measure="批次数", dimension="站点")
    chosen = decide("查2026年11月7日各站点完成的批次数", plan=draft, intent=ask, proof=proof)
    assert chosen.action == "READY" and chosen.plan.grouping.field.model_dump() == SITE
    assert chosen.plan.filters == [selection] and chosen.plan.operation == "COUNT_DISTINCT"
    # 计算方法和单独时间轴不等价于按列分组。
    assert decide("按站点计算完成的批次数", plan=draft, intent=ask, proof=proof).action == "GAP"
    assert (
        decide(
            "各站点完成的批次数，每天分列",
            plan=draft,
            intent=intent(term("完成"), measure="批次数", dimension="站点", axis="每天"),
            proof=proof,
        ).action
        == "GAP"
    )


def test_business_date_echo_cannot_erase_an_independent_column():
    """
    仅原问中明确的业务日可去重，存在同名枚举列时仍要按正式值域核实。
    """
    question = "东站的运费，日期取2026-11-16"
    request = intent(
        term("东站的", phrase=question),
        term("2026-11-16", phrase=question, field="日期"),
        measure="运费",
    )
    result = decide(question, intent=request)
    assert result.action == "READY"
    assert result.plan.time.start == "2026-11-16" and result.plan.filters == [
        Condition(field=SITE, value="A")
    ]
    proof = evidence()
    proof.snippet["semantic"]["concepts"][0]["aliases"] = "日期"
    assert decide(question, intent=request, proof=proof).action != "READY"


def test_complete_pair_binds_as_a_set_and_not_as_one_ambiguous_member():
    """
    同列两项必须完整保留，只有一个有据的值不足以证明整份名单。
    """
    pair = [Condition(field=SITE, value="A"), Condition(field=SITE, value="B")]
    plan = BASE.model_copy(update={"filters": pair})
    text = "东站和西站两组合计"
    outcome = decide(text + "的运费", intent=intent(term(text)), plan=plan)
    assert outcome.action == "READY"
    assert [x.value for x in outcome.plan.filters] == ["A", "B"]
    assert all(x.member for x in outcome.plan.filters)


def test_same_value_cannot_be_imported_from_an_unrelated_mapping():
    """
    同名跨列的附加成员、带否定和未证实编码的提案都不能通过猜测补齐。
    """
    proof = evidence()
    proof.snippet["semantic"]["concepts"][0]["mappings"].append(dict(code="X", meaning="东站"))
    draft = BASE.model_copy(update={"filters": [Condition(field=SITE, value="A")]})
    assert (
        decide("东站的运费", plan=draft, intent=intent(measure="运费"), proof=proof).action == "GAP"
    )


@pytest.mark.parametrize(
    "label,member,alias",
    [
        ("类目名称", "水果蔬菜类", "水果蔬菜"),
        ("区域名称", "北部区域", "北部"),
    ],
)
@pytest.mark.parametrize("choice", ["valid", "missing", "wrong"])
def test_ranked_measure_preserves_narrow_whole_member(label, member, alias, choice):
    """
    排名对象和作为业务筛选的上级范围必须独立，非全量的 whole 标记不能吃掉成员。
    """
    proof = evidence()
    proof.snippet["semantic"]["concepts"][1].update(
        businessName=label, aliases=label, mappings=[{"code": alias, "meaning": alias}]
    )
    product = {"table": "line", "column": "product"}
    proof.fields["5"] = Column.model_validate(product)
    proof.snippet["semantic"]["concepts"].append(
        {"id": "5", "kind": "COLUMN", "label": "line.product", "businessName": "产品"}
    )
    rules = proof.snippet["metrics"][0]["metricRules"]
    rules.update(
        operation="SUM",
        fields=[AMOUNT],
        unit="件",
        unitMode="FIXED",
        fixedFilters=[{"field": STATE, "value": "F"}],
    )
    proof.snippet["metrics"][0]["name"] = "出库量"
    text = f"2026年11月，{member}中哪些产品出库最多？按已完成出库件数降序取前三。"
    ask = intent(
        term(member),
        whole=member,
        measure="出库件数",
        qualifier="已完成",
        dimension="产品",
        ranking={"order": "DESC", "limit": 3},
        answer={
            "mode": "DATA",
            "calculations": ["PARALLEL"],
            "requirement": {
                "kind": "COUNT_KEYS",
                "expression": "出库件数",
                "unit": "",
                "numerator": "UNKNOWN",
                "denominator": "",
            },
        },
    )
    filters = (
        []
        if choice == "missing"
        else [{"field": SITE, "value": alias if choice == "valid" else "其他"}]
    )
    draft = Plan(
        decision="READY",
        binding="1",
        metric="出库量",
        operation="SUM",
        fields=[AMOUNT],
        grouping={"field": product, "order": "DESC", "limit": 3},
        filters=filters,
    )
    result = decide(text, plan=draft, intent=ask, proof=proof)
    if choice == "valid":
        assert result.action == "READY"
        assert result.plan.grouping == draft.grouping
        assert {c.field.column: c.value for c in result.plan.filters} == {
            "site": alias,
            "state": "F",
        }
    else:
        # 没有物理提案或编码冲突时不能返回未限制的全量排行。
        assert result.action != "READY"
