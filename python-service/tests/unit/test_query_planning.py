"""
验证规划和双重审核各自允许读取的信息以及模型修正预算。
"""

import asyncio
import json
import re
from unittest.mock import AsyncMock

import pytest

from dataocean_ai.query import planning, turns, understanding
from dataocean_ai.query.contracts import (
    Check,
    ContextJob,
    ExpressionSelection,
    ModelJob,
    Plan,
    QuestionIntent,
    ReferenceAudit,
    RequestedTerm,
    ScopeEdit,
    TurnLink,
)

FIELD = {"table": "line", "column": "fee"}
SITE = {"table": "line", "column": "site"}
FIXED = {"field": SITE, "value": "A"}
SECTION = {"binding": "1", "section": 1, "text": "运费是本期实际运输费用。"}


def job(**values):
    """
    本地生成配置仅供拦截节点入参，不建立外部连接。
    """
    return ModelJob(
        model={
            "protocol": "OPENAI_CHAT_COMPLETIONS",
            "revisionId": "21",
            "endpoint": "https://provider.invalid/v1",
            "modelName": "test",
            "timeoutSeconds": 8,
            "apiKey": "synthetic",
        },
        question="东站的运费（元）",
        rules=["仅允许公开输出"],
        **values,
    )


def provider(monkeypatch, *answers):
    """
    保留发送顺序，以便核实只更正格式错误。
    """
    generate = AsyncMock(side_effect=[(answer, None) for answer in answers])
    monkeypatch.setattr(planning, "generate", generate)
    return generate


@pytest.mark.parametrize("step", ["semantic", "output"])
@pytest.mark.parametrize("mode", ["KNOWLEDGE", "MIXED"])
@pytest.mark.parametrize("count", [0, 1, 2])
def test_excerpts_are_unique_and_reviewed_in_full(monkeypatch, step, mode, count):
    """
    无法唯一定位正文时拒绝出站，纯知识复核不读取其他章节。
    """
    item = job(
        evidence=[SECTION] * count,
        plan=Plan(decision=mode if mode == "KNOWLEDGE" else "READY", binding="1", section=1),
        goal={"answer": {"mode": mode, "calculations": []}},
    )
    call = provider(monkeypatch, Check(decision="ALLOW"))
    result = asyncio.run(planning.decide(step, item))
    if count != 1:
        assert result.decision == "INSUFFICIENT"
        call.assert_not_awaited()
        return
    assert result.decision == "ALLOW"
    sent = json.loads(call.await_args.args[2])
    assert sent["excerpt"] == SECTION["text"]
    assert ("rules" in sent) == (step == "output")
    if mode == "KNOWLEDGE":
        assert set(sent) - {"rules"} == {"question", "excerpt"}


@pytest.mark.parametrize("decision", ["ALLOW", "MISMATCH", "INSUFFICIENT", "DENY"])
def test_scope_review_uses_actual_source_turn(monkeypatch, decision):
    """
    非相邻回指逐项复核，其他历史取值不进入模型，原记忆保持完整。
    """
    source = {"requestId": "first", "question": "东站", "plan": {"filters": [FIXED]}}
    other = {"requestId": "last", "plan": {"filters": [{"field": SITE, "value": "private"}]}}
    link = {
        "requestId": "first",
        "period": "QUESTION",
        "scope": "站点",
        "repeat": False,
        "grouping": False,
    }
    item = job(
        memory={"recent": [source, other]},
        goal={"link": link},
        plan=Plan(decision="READY", filters=[FIXED]),
    )
    call = provider(
        monkeypatch,
        ReferenceAudit(
            reference="ALLOW", period="ALLOW", filters=decision, metric="ALLOW", evidence="ALLOW"
        ),
    )
    assert asyncio.run(planning.decide("semantic", item)).decision == decision
    sent = json.loads(call.await_args.args[2])
    assert sent["referencedTurn"] == 1
    assert sent["referenceEvidence"]["comparison"][0]["source"] == FIXED
    assert "private" not in call.await_args.args[2]
    assert "plan" in item.memory["recent"][1]
    item.memory["recent"].append(source)
    assert asyncio.run(planning.decide("semantic", item)).decision == "INSUFFICIENT"
    call.assert_awaited_once()


def test_projection_never_reuses_previous_filter_as_output(monkeypatch):
    """
    复用指标仅传布尔结论，保留真实分组，剥离历史条件。
    """
    item = job(
        memory={"recent": [{"plan": {"metric": "运费", "filters": [FIXED]}}]},
        plan=Plan(decision="READY", metric="运费", grouping={"field": SITE, "limit": 3}),
    )
    call = provider(monkeypatch, Check(decision="ALLOW"))
    asyncio.run(planning.decide("output", item))
    sent = json.loads(call.await_args.args[2])
    assert sent["sameMetric"] and "memory" not in sent
    assert sent["plan"]["grouping"] == {"field": SITE}


def test_explicit_unit_preserves_frozen_catalog(monkeypatch):
    """
    存在确切同名单位时只在当次外发收窄候选。
    """
    metrics = [{"name": "运费", "metricRules": {"unit": unit}} for unit in ("元", "万元")]
    goal = {
        "measure": "运费",
        "answer": {
            "mode": "DATA",
            "calculations": [],
            "requirement": {
                "kind": "MEASURE",
                "expression": "",
                "numerator": "UNKNOWN",
                "denominator": "",
                "unit": "元",
            },
        },
    }
    item = job(evidence=[{"metrics": metrics}], goal=goal, resolvedClarification=True)
    call = provider(
        monkeypatch,
        Plan(decision="CLARIFY", clarification="什么单位"),
        Plan(decision="NO_KNOWLEDGE"),
    )
    assert asyncio.run(planning.decide("plan", item)).decision == "NO_KNOWLEDGE"
    assert call.await_count == 2
    assert json.loads(call.await_args.args[2])["evidence"][0]["metrics"] == metrics[:1]
    assert len(item.evidence[0]["metrics"]) == 2


def choice():
    """
    表达式只能从目录取得物理字段、分组和固定范围。
    """
    return {
        "name": "运费",
        "binding": "1",
        "groups": [{"field": SITE}],
        "metricRules": {
            "unit": "元",
            "operation": "EXPRESSION",
            "fields": [FIELD],
            "fixedFilters": [FIXED],
        },
    }


def test_invalid_group_can_be_corrected_once(monkeypatch):
    """
    越界分组必须纠正，只有一个候选时可以省略序号。
    """
    item = job(
        goal={"dimension": "站点"},
        requestedTerms=[{"phrase": "东站", "value": "东站", "mode": "INCLUDE"}],
    )
    call = provider(
        monkeypatch,
        ExpressionSelection(decision="READY", index=0, groupIndex=2),
        ExpressionSelection(decision="READY", index=0, covered=True),
    )
    plan = asyncio.run(planning.select_expression(item, [choice()]))
    assert call.await_count == 2 and plan.grouping.field.model_dump() == SITE
    assert plan.filters[0].value == "A"
    assert json.loads(call.await_args.args[2])["term"] == "东站"


@pytest.mark.parametrize("decision", ["CLARIFY", "NO_KNOWLEDGE", "DENIED"])
def test_non_executable_decision_cannot_reopen_resolved_question(monkeypatch, decision):
    """
    已解决的问题禁止追问，重新返回追问也只能修正一次。
    """
    answer = ExpressionSelection(
        decision=decision, clarification="站点？" if decision == "CLARIFY" else None
    )
    call = provider(monkeypatch, answer, answer)
    task = planning.select_expression(job(goal={}, resolvedClarification=True), [choice()])
    if decision == "CLARIFY":
        with pytest.raises(planning.StructuredOutputError):
            asyncio.run(task)
        assert call.await_count == 2
    else:
        assert asyncio.run(task).decision == decision
        call.assert_awaited_once()


@pytest.mark.parametrize("missing", ["binding", "unit", "fields"])
def test_repair_cannot_switch_or_invent_metric(monkeypatch, missing):
    """
    参数修正不能改换发布身份或补造缺失的单位及物理字段。
    """
    entry = choice()
    if missing == "binding":
        entry["binding"] = "2"
    else:
        entry["metricRules"].pop(missing)
    provider(monkeypatch, ExpressionSelection(decision="READY", index=0))
    item = job(goal={}, plan=Plan(decision="READY", metric="运费", binding="1"))
    assert asyncio.run(planning.select_expression(item, [entry])).decision == "NO_KNOWLEDGE"


def test_unregistered_field_name_requires_independent_semantic_confirmation(monkeypatch):
    """
    词片段相同仍需要独立字段核验，不能把不同的业务维度借同一取值强行绑定。
    """
    item = job()
    item.plan = Plan(
        decision="READY",
        binding="1",
        operation="SUM",
        metric="运费",
        fields=[{"table": "line", "column": "fee"}],
        filters=[{"field": {"table": "line", "column": "site"}, "value": "A"}],
    )
    item.requestedTerms = [
        RequestedTerm(phrase="负责网点等于东站", field="负责网点", value="东站", mode="INCLUDE")
    ]
    item.evidence = [
        {
            "binding": "1",
            "semantic": {
                "version": 1,
                "concepts": [
                    {
                        "kind": "COLUMN",
                        "objectId": "1",
                        "id": "2",
                        "revision": "3",
                        "label": "line.site",
                        "businessName": "网点名称",
                        "mappings": [{"code": "A", "meaning": "东站"}],
                    }
                ],
            },
        }
    ]
    # 独立复核只能看到本次绑定中真实列，不能从其他片段借用同名字段。
    item.evidence.append({"binding": "2"})
    item.evidence[0]["semantic"]["concepts"].append(
        {"kind": "TABLE", "objectId": "1", "id": "1", "revision": "1", "label": "line"}
    )
    item.evidence[0]["semantic"]["concepts"].append(
        {
            "kind": "COLUMN",
            "objectId": "1",
            "id": "4",
            "revision": "4",
            "label": "line.status",
            "businessName": "运输状态",
            "mappings": [{"code": "C", "meaning": "已完成"}],
        }
    )
    provider = AsyncMock(return_value=(Check(decision="MISMATCH"), None))
    monkeypatch.setattr(planning, "generate", provider)
    assert asyncio.run(planning.decide("semantic", item)).decision == "MISMATCH"
    provider.assert_awaited_once()
    # 核验只接收字段词及正式字段名称，不发送筛选值或原计划。
    _, _, payload, _ = provider.await_args.args
    assert "负责网点" in payload and "网点名称" in payload
    assert "东站" not in payload and "运费" not in payload
    provider.reset_mock()
    provider.return_value = (Check(decision="ALLOW"), None)
    assert asyncio.run(planning.decide("semantic", item)).decision == "ALLOW"
    assert provider.await_count == 2
    # 绑定添加成员集合标志后，字段含义仍须经过同一独立复核。
    item.plan.filters[0].member = True
    provider.reset_mock()
    provider.return_value = (Check(decision="MISMATCH"), None)
    assert asyncio.run(planning.decide("semantic", item)).decision == "MISMATCH"
    provider.assert_awaited_once()


def followup(question):
    """
    模拟已授权的两轮历史，末轮具有独立统计窗口。
    """
    prior = {"mode": "DAY", "start": "2026-11-01", "end": "2026-11-01"}
    return ContextJob(
        question=question,
        model=job().model,
        memory={
            "recent": [
                {"requestId": "first", "plan": {}},
                {"requestId": "last", "plan": {"time": prior}},
            ]
        },
    )


@pytest.mark.parametrize(
    "scope,expected", [("站点", "站点"), ("原站点", "站点"), ("区域", None), (None, None)]
)
def test_ordinal_binds_only_a_confirmed_scope(monkeypatch, scope, expected):
    """
    位置必须有原文证据，未指明维度或位置不存在时不得误用末轮。
    """
    item = followup("使用第一轮站点")
    answer = turns.PositionChoice(ordinal="一", scope=scope)
    monkeypatch.setattr(turns, "generate", AsyncMock(return_value=(answer, None)))
    result = asyncio.run(turns.position_reference(item, {"一": 1}))
    if expected:
        assert result.requestId == "first" and result.scope == expected
        item.memory["earlier"] = [{}]
        assert asyncio.run(turns.position_reference(item, {"一": 1})).ambiguous
    elif scope:
        assert result.ambiguous
    else:
        assert result is None


@pytest.mark.parametrize(
    "unit,offset,expected",
    [
        ("MONTH", 1, "NEXT_MONTH"),
        ("MONTH", -1, "PREVIOUS_MONTH"),
        ("DAY", 1, "NEXT"),
        ("DAY", -1, "PREVIOUS"),
    ],
)
@pytest.mark.parametrize("source", [None, "last", "first"])
def test_period_changes_only_the_referenced_turn(monkeypatch, unit, offset, expected, source):
    """
    相邻日期变化保持原计划，引用更早轮次时不可拼上末轮日期。
    """
    item = followup("平移原期间")
    answer = turns.PeriodReference(
        quote="原期间", offset=offset, granularity=unit, onlyChange=source is None
    )
    monkeypatch.setattr(turns, "generate", AsyncMock(return_value=(answer, None)))
    current = QuestionIntent(
        retrievalQuery=item.question,
        objectScope="QUERY",
        goal={"measure": "运费"} if source else {},
    )
    selector = AsyncMock(
        return_value=TurnLink(
            requestId=source or "last", period="QUESTION", repeat=False, grouping=True
        )
    )
    monkeypatch.setattr(turns, "select_turn", selector)
    result = asyncio.run(turns.choose_turn(item, {}, current))
    assert result.period == ("QUESTION" if source == "first" else expected)
    assert result.requestId == (source or "last") and result.repeat == (source is None)
    if source is None:
        selector.assert_not_awaited()


def test_explicit_replacement_bypasses_second_classification(monkeypatch):
    """
    已确认的唯一取值替换不允许另一轮分类重新提问。
    """
    item = followup("站点改成东站")
    current = QuestionIntent(
        retrievalQuery=item.question,
        objectScope="QUERY",
        goal={"filterOnly": True},
        conditions=[
            {
                "phrase": item.question,
                "field": "站点",
                "value": "东站",
                "action": "REPLACE",
                "mode": "INCLUDE",
            }
        ],
    )
    call = AsyncMock()
    monkeypatch.setattr(turns, "generate", call)
    result = asyncio.run(turns.choose_turn(item, {}, current))
    assert result.conditions[0].value == "东站" and result.goal.filterOnly
    call.assert_not_awaited()


def test_subsequent_value_change_cannot_become_an_unrelated_topic(monkeypatch):
    """
    已批准的上一轮刚调整了范围，下一句只提供另一个值时仍须转交原绑定核对。
    """
    item = followup("再换成乙站。")
    previous = item.memory["recent"][-1]
    previous["plan"].update(binding="1", metric="运费", filters=[FIXED])
    previous["question"] = "站点改为甲站。"
    current = QuestionIntent(
        retrievalQuery=item.question,
        objectScope="QUERY",
        goal={"measure": "乙站", "answer": {"mode": "KNOWLEDGE", "calculations": []}},
        ambiguous=True,
        ambiguity="SCOPE",
        conditions=[],
    )
    call = AsyncMock(side_effect=AssertionError("不应让新分类丢失已注明的替换关系"))
    monkeypatch.setattr(turns, "generate", call)
    result = asyncio.run(turns.choose_turn(item, {}, current))
    assert result.goal.filterOnly and result.conditions[0].value == "乙站"
    assert result.conditions[0].action == "REPLACE" and not result.ambiguous


@pytest.mark.parametrize(
    "failure", [TimeoutError(), understanding.ModelFailure("MODEL_UNAVAILABLE")]
)
def test_supplement_does_not_retry_unknown_outcomes(monkeypatch, failure):
    """
    未知结果及服务不可用不能消耗结构纠正次数。
    """
    call = AsyncMock(side_effect=failure)
    monkeypatch.setattr(understanding, "generate", call)
    item = followup("东站")
    reason = "MODEL_RESULT_UNKNOWN" if isinstance(failure, TimeoutError) else "MODEL_UNAVAILABLE"
    with pytest.raises(understanding.ModelFailure, match=reason):
        asyncio.run(understanding.understand_supplement(item, item.model))
    call.assert_awaited_once()


@pytest.mark.parametrize(
    "segment,occurrence,count", [(2, 1, 1), (1, None, 1), (1, 3, 1), (1, 1, 2)]
)
def test_supplement_rejects_unproven_or_duplicated_spans(segment, occurrence, count):
    """
    片段越界、重复词缺少唯一位置或重复编辑同一位置时禁止执行。
    """
    text = "东站改东站"
    parts = list(re.finditer(".+", text))
    edit = ScopeEdit(
        segment=segment, occurrence=occurrence, action="REPLACE", value="东站", mode="INCLUDE"
    )
    with pytest.raises(understanding.ModelFailure, match="MODEL_FORMAT"):
        understanding.supplement_terms(text, parts, parts, [edit] * count)


@pytest.mark.parametrize("mode", ["替换取值", "编辑筛选", "只改日期", "沿用分组"])
def test_version_three_resolves_history_after_current_intent(monkeypatch, mode):
    """
    首次理解不得接收历史值，筛选变更与日期复用分别保留已经确认的依据。
    """
    item = followup("改成东站")
    item.workflowVersion = 3
    current = QuestionIntent(
        retrievalQuery=item.question,
        objectScope="QUERY",
        goal={"answer": {"mode": "DATA", "calculations": []}},
        conditions=[],
    )
    initial = AsyncMock(return_value=(current, None))
    monkeypatch.setattr(understanding, "generate", initial)
    action = turns.TurnChoice(mode=mode, value="东站" if mode == "替换取值" else None)
    classify = AsyncMock(return_value=(action, None))
    monkeypatch.setattr(turns, "generate", classify)
    item.memory["recent"][-1]["plan"] = {"filters": [{"value": "private"}]}
    edit = turns.Intent(
        retrievalQuery=item.question,
        conditions=[
            {
                "phrase": item.question,
                "value": "东站",
                "mode": "INCLUDE",
                "source": "SUPPLEMENT",
                "through": item.question,
            }
        ],
    )
    extract = AsyncMock(return_value=edit)
    monkeypatch.setattr(understanding, "understand_supplement", extract)
    result = asyncio.run(understanding.understand_question(item))
    initial.assert_awaited_once()
    assert "memory" not in json.loads(initial.await_args.args[2])
    assert "private" not in classify.await_args.args[2]
    if mode == "只改日期":
        assert result.goal.link.repeat and result.goal.link.requestId == "last"
    elif mode == "沿用分组":
        assert classify.await_count == 2 and result.ambiguous
    else:
        assert result.goal.filterOnly and result.conditions[0].value == "东站"
        assert extract.await_count == int(mode == "编辑筛选")


@pytest.mark.parametrize("scope", ["站点", "东站", "其他"])
def test_history_cannot_override_an_explicit_member(monkeypatch, scope):
    """
    明确点名集合成员只查该成员，分组名缺失时沿用有原文依据的范围。
    """
    item = followup("站点东站的运费")
    current = QuestionIntent(
        retrievalQuery=item.question,
        objectScope="QUERY",
        goal={"measure": "运费"},
        scopeReference="站点",
        conditions=[],
    )
    plan = item.memory["recent"][-1]["plan"]
    plan["filters"] = [{"value": "东站", "member": True}]
    plan["grouping"] = {"field": SITE}
    answer = turns.TurnChoice(mode="引用筛选", scope=scope)
    call = AsyncMock(return_value=(answer, None))
    monkeypatch.setattr(turns, "generate", call)
    result = asyncio.run(turns.select_turn(item, {}, current))
    if scope == "东站":
        assert result is None
    else:
        assert result.scope == "站点"
    plan.pop("grouping")
    item.question = "该站点的运费"
    assert asyncio.run(turns.select_turn(item, {}, current)).scope == "站点"
    call.assert_awaited_once()


def test_referenced_filter_cannot_duplicate_axis_or_group():
    """
    范围引用与明示月份只出现一次，不能再变成展示维度。
    """
    item = followup("该站点4月运费")
    current = QuestionIntent(
        retrievalQuery=item.question,
        objectScope="QUERY",
        goal={"measure": "运费", "dimension": "站点", "axis": "4月"},
        conditions=[],
    )
    link = TurnLink(
        requestId="last", period="QUESTION", grouping=False, repeat=False, scope="站点", month=4
    )
    result = asyncio.run(turns.attach_link(item, current, link, current.goal, {"4": 4}))
    assert not result.goal.dimension and not result.goal.axis and result.goal.link == link


def test_reference_evidence_keeps_only_the_requested_dimension():
    """
    同一历史计划中的其他条件不得进入局部回指的字段对照表。
    """
    state = {
        "memory": {"recent": [{"plan": {"filters": [FIXED, {"field": FIELD, "value": "23"}]}}]},
        "goal": {"link": {"scope": "站点"}},
        "plan": {"filters": [FIXED]},
        "evidence": [
            {
                "semantic": {
                    "concepts": [
                        {
                            "kind": "COLUMN",
                            "label": "line.site",
                            "businessName": "站点",
                            "aliases": "网点",
                            "mappings": [{"code": "A", "meaning": "东站"}],
                        },
                        {"kind": "COLUMN", "label": "line.fee", "businessName": "金额"},
                    ]
                }
            }
        ],
    }
    proof = planning.reference_evidence(state, 1)
    assert proof["comparison"] == [
        {"source": FIXED, "current": [FIXED], "names": ["站点", "网点"], "meaning": "东站"}
    ]


def test_output_check_includes_unit_but_not_other_metric(monkeypatch):
    """
    单位列也会交付，复核必须覆盖该列且不夹带未选参考量。
    """
    unit = {"table": "line", "column": "currency"}
    evidence = {
        "binding": "1",
        "metrics": [
            {"name": "其他"},
            {"name": "运费", "metricRules": {"unitMode": "COLUMN", "unitField": unit}},
        ],
        "tables": {"line": {"fee": "费用", "currency": "币别", "private": "内部"}},
    }
    item = job(
        plan=Plan(decision="READY", binding="1", metric="运费", fields=[FIELD]), evidence=[evidence]
    )
    call = provider(monkeypatch, Check(decision="ALLOW"))
    asyncio.run(planning.decide("output", item))
    sent = json.loads(call.await_args.args[2])
    assert sent["evidence"] == [
        {"metrics": [{"name": "运费"}], "tables": {"line": {"fee": "费用", "currency": "币别"}}}
    ]


@pytest.mark.parametrize("stage", ["semantic", "expression"])
def test_receipt_identity_cannot_generate(monkeypatch, stage):
    """
    回执身份不具备真实调用配置，所有阶段均禁止重新外发。
    """
    item = ModelJob(
        question="合计",
        model={
            "revisionId": "1",
            "protocol": "OPENAI_CHAT_COMPLETIONS",
            "modelName": "local",
            "endpoint": "local",
        },
    )
    call = provider(monkeypatch)
    request = (
        planning.select_expression(item, [choice()])
        if stage == "expression"
        else planning.decide(stage, item)
    )
    with pytest.raises(planning.ModelFailure, match="MODEL_CONFIGURATION_UNAVAILABLE"):
        asyncio.run(request)
    call.assert_not_awaited()


def test_current_member_takes_priority_over_historical_set(monkeypatch):
    """
    原集合的一名成员被单独点名且新日期明确时，不得继承整组对象。
    """
    item = followup("东站4月运费")
    item.memory["recent"][-1]["plan"]["filters"] = [
        {"value": name, "member": True} for name in ("东站", "西站")
    ]
    current = QuestionIntent(
        retrievalQuery=item.question, objectScope="QUERY", goal={"measure": "运费"}, conditions=[]
    )
    call = AsyncMock()
    monkeypatch.setattr(turns, "generate", call)
    assert asyncio.run(turns.select_turn(item, {"4": 4}, current)) is None
    call.assert_not_awaited()
