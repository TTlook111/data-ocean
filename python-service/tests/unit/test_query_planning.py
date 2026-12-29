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
    Column,
    Condition,
    ContextJob,
    ExpressionSelection,
    MetricChoice,
    ModelJob,
    Plan,
    QuestionIntent,
    ReferenceAudit,
    RequestedTerm,
    ScopeEdit,
    TurnLink,
)
from dataocean_ai.query.workflow import run as run_workflow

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


def member_review_job(grouped=True):
    """
    模拟同一批成员在绑定、已编译计划与用户条件三处重复出现的审核输入。
    """
    field = {"table": "line", "column": "state"}
    picks = [("已发出", "S"), ("待调度", "P"), ("已到达", "D")]
    filters = [{"field": field, "value": code, "member": True} for _, code in picks]
    statement = "2026年10月，已发出、待调度、已到达三种状态" + (
        "各有多少笔运单" if grouped else "一共有多少笔运单"
    )
    terms = [
        {"value": name, "phrase": statement, "mode": "INCLUDE", "source": "QUESTION"}
        for name, _ in picks
    ]
    plan = Plan(
        decision="READY",
        binding="1",
        operation="COUNT_DISTINCT",
        metric="运单数",
        fields=[{"table": "line", "column": "id"}],
        filters=[*filters, FIXED],
        grouping={"field": field} if grouped else None,
    )
    snippet = {
        "binding": "1",
        "tables": {"line": {"state": "运输状态"}},
        "semantic": {
            "version": 1,
            "concepts": [
                {
                    "kind": "COLUMN",
                    "objectId": "2",
                    "id": "3",
                    "revision": "6",
                    "label": "line.state",
                    "businessName": "运输状态",
                    "mappings": [{"code": code, "meaning": name} for name, code in picks],
                }
            ],
        },
    }
    selection = {
        "terms": terms,
        "conditions": filters,
        "excluded": [],
        "selected": {
            "observedPlan": plan,
            "actualObjects": ["2"],
            "columns": [],
            "boundDates": [],
            "snippet": snippet,
        },
    }
    item = job(
        plan=plan,
        selection=selection,
        requestedTerms=terms,
        evidence=[snippet],
        goal={"ranking": {"order": "NONE"}},
    )
    return item.model_copy(update={"question": statement})


@pytest.mark.parametrize("grouped", [True, False])
@pytest.mark.parametrize("step", ["semantic", "semantic-retry"])
def test_members_reach_review_as_one_set_without_mutating_receipts(grouped, step, monkeypatch):
    """
    审核看到集合与实际分组，普通筛选仍在。模型的任一否决都不得被替换为允许。
    """
    item = member_review_job(grouped)
    before = item.model_dump_json()
    call = provider(monkeypatch, Check(decision="MISMATCH"))
    assert asyncio.run(planning.decide(step, item)).decision == "MISMATCH"
    _, _, payload, schema = call.await_args.args
    sent = json.loads(payload)
    condition = {
        "field": {"table": "line", "column": "state"},
        "operator": "IN",
        "values": ["S", "P", "D"],
    }
    assert sent["plan"]["filters"] == [condition, FIXED]
    assert sent["selection"]["conditions"] == [condition]
    assert sent["selection"]["selected"]["observedPlan"]["filters"] == [condition, FIXED]
    assert ("grouping" in sent["plan"]) == grouped
    assert sent["question"] == item.question and item.model_dump_json() == before
    assert set(schema.model_fields) == {"filters", "metric", "period", "evidence", "grouping"}
    # 每个检查维度都能独立阻断，日志只包含受控结论。
    approved = dict.fromkeys(schema.model_fields, "ALLOW")
    for dimension in approved:
        # 任一维度不符合都要保留真实的拒绝决定。
        assert (
            schema.model_validate(approved | {dimension: "MISMATCH"}).verdict().decision
            == "MISMATCH"
        )
    assert schema.model_validate(approved).verdict().decision == "ALLOW"


@pytest.mark.parametrize(
    "tamper",
    ["omitted", "reversed", "other_column", "observed", "duplicate", "lost", "repeated_code"],
)
def test_inconsistent_members_stop_before_semantic_approval(monkeypatch, tamper):
    """
    编译依据、用户清单和实际计划不一致时不能由模型弥补差异。
    """
    item = member_review_job()
    terms = item.selection.conditions
    if tamper == "lost":
        # 计划只剩一个成员，不能把集合查询变成单值查询。
        item.plan.filters = item.plan.filters[:1]
    elif tamper == "repeated_code":
        # 即使两个输入同时带有重复项，仍然不能改变清单的真实数量。
        item.plan.filters[1] = item.plan.filters[0]
        terms[1] = terms[0]
    elif tamper == "observed":
        # 只篡改观察到的执行范围。
        item.selection.selected.observedPlan = item.plan.model_copy(
            update={"filters": item.plan.filters[1:]}
        )
    elif tamper == "omitted":
        # 少一个单值仍不是相同集合。
        terms.pop()
    elif tamper == "duplicate":
        # 重复编码不得充当另一名成员。
        terms[-1] = terms[0]
    elif tamper == "other_column":
        # 同表不同字段也不允许代替。
        terms[0] = terms[0].model_copy(update={"field": item.plan.fields[0]})
    else:
        # 模型不能把排除反转为正向成员。
        terms[0] = terms[0].model_copy(update={"exclude": True})
    call = provider(monkeypatch, Check(decision="ALLOW"))
    assert asyncio.run(planning.decide("semantic", item)).decision == "MISMATCH"
    call.assert_not_awaited()


def test_grouped_member_review_keeps_other_constraints_and_negative_verdict(monkeypatch):
    """
    分组列的多个选值同样会编译为 IN。逐项审核的拒绝仍然生效，不能靠重试改变决定。
    """
    item = member_review_job()
    for conditions in (item.plan.filters, item.selection.conditions):
        # 模拟没有显式清单标志的分组取值。
        for condition in conditions:
            condition.member = None
    # 另一个同名字段及反向限制必须仍然是独立条件。
    extra = {"field": {"table": "vehicle", "column": "state"}, "value": "S", "exclude": True}
    item.plan.filters.append(Condition.model_validate(extra))

    async def review(_model, _prompt, text, schema):
        """
        依据本次真实审核契约生成不通过的回复。
        """
        sent = json.loads(text)
        assert sent["plan"]["filters"][-1] == extra
        assert sent["plan"]["filters"][0]["values"] == ["S", "P", "D"]
        return schema.model_validate(
            dict.fromkeys(schema.model_fields, "ALLOW") | {"grouping": "DENY"}
        ), None

    monkeypatch.setattr(planning, "generate", review)
    assert asyncio.run(planning.decide("semantic", item)).decision == "DENY"


@pytest.mark.parametrize("legacy", ["no_selection", "no_observation"])
def test_member_review_preserves_the_limits_of_older_evidence(legacy, monkeypatch):
    """
    缺少旧版观察记录时不能伪造编译证据或免去独立复核。
    """
    item = member_review_job()
    if legacy == "no_selection":
        # 旧任务只有计划与原问。
        item.selection = None
    else:
        # 中间版本保留用户绑定，没有实际选中候选快照。
        item.selection.selected = None
    call = provider(monkeypatch, Check(decision="INSUFFICIENT"))
    assert asyncio.run(planning.decide("semantic", item)).decision == "INSUFFICIENT"
    sent = json.loads(call.await_args.args[2])
    assert sent["plan"]["filters"][0]["operator"] == "IN"
    assert "selected" not in sent.get("selection", {})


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


@pytest.mark.parametrize("restored", [False, True])
@pytest.mark.parametrize("phrase", ["净入库重量", "已验收净入库重量"])
def test_missing_net_measure_never_substitutes_gross(monkeypatch, restored, phrase):
    """
    同单位且共享输入的毛重不能代替净重。独立选择和实际计划复核都需完整证据。
    """
    net = {
        "name": "净入库重量",
        "meaning": "扣除包装后的实际净重",
        "metricRules": {"unit": "千克", "operation": "SUM", "fields": [FIELD]},
    }
    gross = {
        "name": "毛重",
        "meaning": "含包装的总重",
        "metricRules": {"unit": "千克", "operation": "SUM", "fields": [SITE]},
    }
    goal = {
        "measure": phrase,
        "answer": {
            "mode": "DATA",
            "calculations": [],
            "requirement": {
                "kind": "MEASURE",
                "expression": phrase,
                "unit": "千克",
                "numerator": "UNKNOWN",
                "denominator": "",
            },
        },
    }
    item = job(
        goal=goal, evidence=[{"binding": "1", "metrics": [gross, *([net] if restored else [])]}]
    )
    item.question = "本月" + phrase + "是多少千克？"
    wrong = Plan(decision="READY", binding="1", metric="毛重", operation="SUM", fields=[SITE])
    correct = Plan(
        decision="READY", binding="1", metric="净入库重量", operation="SUM", fields=[FIELD]
    )
    if not restored:
        call = provider(monkeypatch, MetricChoice(index=None))
        assert asyncio.run(planning.decide("plan", item)).decision == "NO_KNOWLEDGE"
        call.assert_awaited_once()
    else:
        # 完整名称确定时不必再次选择；状态限定的别名必须独立核验。
        answers = [correct] if phrase == net["name"] else [MetricChoice(index=0), correct]
        provider(monkeypatch, *answers)
        assert asyncio.run(planning.decide("plan", item)).metric == net["name"]
    item.plan = wrong
    # 即使后续普通语义审核本来会放行，完全缺失或不匹配的度量不能通过。
    answers = (
        [] if restored and phrase == net["name"] else [MetricChoice(index=0 if restored else None)]
    )
    call = provider(monkeypatch, *answers, Check(decision="ALLOW"))
    assert asyncio.run(planning.decide("semantic", item)).decision == (
        "MISMATCH" if restored else "INSUFFICIENT"
    )
    assert call.await_count == len(answers)
    if restored:
        item.plan = correct
        provider(monkeypatch, *answers, Check(decision="ALLOW"))
        assert asyncio.run(planning.decide("semantic", item)).decision == "ALLOW"


def test_absent_quantity_is_knowledge_gap_not_unit_conversion(monkeypatch):
    """
    只检索到金额、均值或对象数时没有累计件数的依据，不进入字段规划或复核。
    """
    text = "每天入库多少箱"
    goal = {
        "axis": "日期",
        "answer": {
            "mode": "DATA",
            "calculations": [],
            "requirement": {
                "kind": "MEASURE",
                "expression": "每天入库多少箱",
                "unit": "箱",
                "numerator": "UNKNOWN",
                "denominator": "",
            },
        },
    }
    metrics = [
        {"name": "每单入库量", "metricRules": {"unit": "箱/单", "operation": "SUM_PER_DISTINCT"}},
        {"name": "入库单数", "metricRules": {"unit": "单", "operation": "COUNT_DISTINCT"}},
        {"name": "入库费用", "metricRules": {"unit": "元", "operation": "SUM"}},
    ]
    item = job(goal=goal, evidence=[{"binding": "1", "metrics": metrics}])
    item.question = text
    call = provider(monkeypatch)
    assert asyncio.run(planning.decide("plan", item)).decision == "NO_KNOWLEDGE"
    call.assert_not_awaited()
    item.plan = Plan(
        decision="READY",
        binding="1",
        metric="每单入库量",
        operation="SUM_PER_DISTINCT",
        fields=[FIELD, SITE],
    )
    assert asyncio.run(planning.decide("semantic", item)).decision == "INSUFFICIENT"
    call.assert_not_awaited()
    # 补回同版累计量，独立选择节点只接收相同量纲，不用单位代替口径。
    metrics.append(
        {"name": "入库量", "metricRules": {"unit": "箱", "operation": "SUM", "fields": [FIELD]}}
    )
    item.plan = None
    item.evidence[0]["metrics"] = metrics
    valid = Plan(decision="READY", binding="1", metric="入库量", operation="SUM", fields=[FIELD])
    call = provider(monkeypatch, MetricChoice(index=0), valid)
    assert asyncio.run(planning.decide("plan", item)) == valid
    assert [c["name"] for c in json.loads(call.await_args_list[0].args[2])["choices"]] == ["入库量"]


@pytest.mark.parametrize(
    "metric,op,field,verdict",
    [
        ("毛重", "SUM", SITE, "ALLOW"),
        ("净重", "SUM", FIELD, "MISMATCH"),
        ("毛重", "SUM_PRODUCT", [FIELD, SITE], "MISMATCH"),
    ],
)
def test_named_gross_measure_remains_valid_and_wrong_formula_is_rejected(
    monkeypatch, metric, op, field, verdict
):
    """
    明确询问调整前指标时仍允许原有口径；同名但不同运算或计算列必须阻断。
    """
    choices = [
        {"name": "毛重", "metricRules": {"unit": "千克", "operation": "SUM", "fields": [SITE]}},
        {"name": "净重", "metricRules": {"unit": "千克", "operation": "SUM", "fields": [FIELD]}},
    ]
    goal = {
        "measure": "毛重",
        "answer": {
            "mode": "DATA",
            "calculations": [],
            "requirement": {
                "kind": "MEASURE",
                "expression": "毛重",
                "unit": "千克",
                "numerator": "UNKNOWN",
                "denominator": "",
            },
        },
    }
    item = job(goal=goal, evidence=[{"binding": "1", "metrics": choices}])
    item.question = "本月毛重为多少千克"
    item.plan = Plan(
        decision="READY",
        binding="1",
        metric=metric,
        operation=op,
        fields=field if isinstance(field, list) else [field],
    )
    call = provider(monkeypatch, Check(decision="ALLOW"))
    assert asyncio.run(planning.decide("semantic", item)).decision == verdict
    assert call.await_count == (1 if verdict == "ALLOW" else 0)


def test_metric_choice_separates_fixed_scope_and_user_filters(monkeypatch):
    """
    同版正式净量支持独立筛选与逐日展示，选择节点获得真实固定编码语义和明确序号。
    """
    status = {"table": "line", "column": "state"}
    metric = {
        "name": "入库净重",
        "meaning": "已验收记录中的实际净量，扣除包装",
        "rule": "SUM(line.fee)",
        "metricRules": {
            "unit": "千克",
            "operation": "SUM",
            "fields": [FIELD],
            "fixedFilters": [{"field": status, "value": "A"}],
        },
    }
    text = "东站每天已验收入库净重是多少千克"
    snippet = {
        "binding": "1",
        "metrics": [metric],
        "semantic": {
            "version": 1,
            "concepts": [
                {
                    "kind": "COLUMN",
                    "id": "10",
                    "objectId": "2",
                    "revision": "21",
                    "label": "line.state",
                    "businessName": "验收状态",
                    "mappings": [{"code": "A", "meaning": "已验收"}],
                }
            ],
        },
    }
    item = job(
        goal={
            "measure": "已验收入库净重",
            "qualifier": "已验收",
            "axis": "日期",
            "answer": {
                "mode": "DATA",
                "calculations": [],
                "requirement": {
                    "kind": "MEASURE",
                    "expression": "已验收入库净重",
                    "unit": "千克",
                    "numerator": "UNKNOWN",
                    "denominator": "",
                },
            },
        },
        requestedTerms=[{"phrase": text, "value": "东站", "mode": "INCLUDE"}],
        evidence=[snippet],
    )
    item.question = text
    call = provider(monkeypatch, MetricChoice(index=0))
    chosen = asyncio.run(planning.select_qualified_metric(item))
    assert chosen == {**metric, "binding": "1"}
    payload = json.loads(call.await_args.args[2])
    assert payload["requestedTerms"][0]["value"] == "东站"
    assert payload["choices"][0]["index"] == 0
    assert payload["choices"][0]["confirmedFixedScope"] == [
        {"field": status, "value": "A", "confirmedNames": ["A", "已验收"]}
    ]
    assert "JSON Schema" in call.await_args.args[1]
    assert "index" in MetricChoice.model_json_schema()["required"]
    # 缺失才是知识缺口，不因恢复了范围证据便允许近似指标。
    call = provider(monkeypatch, MetricChoice(index=None))
    assert asyncio.run(planning.select_qualified_metric(item)).decision == "NO_KNOWLEDGE"
    call.assert_awaited_once()


def test_unnamed_measure_keeps_confirmed_calculation_evidence(monkeypatch):
    """
    口语计量进入规划后必须能读取实际公式列语义，不依赖用户说出登记名称。
    """
    field = {"table": "cargo", "column": "qty"}
    metric = {
        "name": "装运总量",
        "meaning": "累计实际托运件数",
        "rule": "SUM(cargo.qty)",
        "metricRules": {"unit": "件", "operation": "SUM", "fields": [field]},
    }
    text = "东站每天托运多少件？"
    item = job(
        goal={
            "axis": "日期",
            "answer": {
                "mode": "DATA",
                "calculations": [],
                "requirement": {
                    "kind": "MEASURE",
                    "expression": "每天托运多少件",
                    "unit": "件",
                    "numerator": "UNKNOWN",
                    "denominator": "",
                },
            },
        },
        requestedTerms=[{"phrase": text, "value": "东站", "mode": "INCLUDE"}],
        evidence=[
            {
                "binding": "1",
                "metrics": [
                    {
                        "name": "运单数",
                        "metricRules": {"unit": "笔", "operation": "COUNT_DISTINCT"},
                    },
                    metric,
                    {"name": "每单件数", "metricRules": {"unit": "件/笔"}},
                ],
                "semantic": {
                    "version": 1,
                    "concepts": [
                        {
                            "kind": "COLUMN",
                            "id": "20",
                            "objectId": "3",
                            "revision": "24",
                            "label": "cargo.qty",
                            "businessName": "托运件数",
                        }
                    ],
                },
            }
        ],
    )
    item.question = text
    call = provider(monkeypatch, MetricChoice(index=0))
    assert asyncio.run(planning.select_qualified_metric(item)) == {**metric, "binding": "1"}
    payload = json.loads(call.await_args.args[2])
    assert payload["measureRequest"]["name"] is None
    assert payload["measureRequest"]["expression"] == "每天托运多少件"
    assert payload["measureRequest"]["unit"] == "件"
    assert [choice["name"] for choice in payload["choices"]] == ["装运总量"]
    assert payload["choices"][0]["confirmedCalculationFields"] == [
        {"field": field, "confirmedNames": ["托运件数"]}
    ]
    # 相同量纲不自动构成证明，真实独立选择为无匹配时保留缺口。
    call = provider(monkeypatch, MetricChoice(index=None))
    assert asyncio.run(planning.select_qualified_metric(item)).decision == "NO_KNOWLEDGE"
    call.assert_awaited_once()


@pytest.mark.parametrize("restored", [False, True])
def test_published_name_index_prevents_nearby_amount_substitution(monkeypatch, restored):
    """
    完整发布名称存在但正文未召回时，不能把同单位指标作为替代，更不能依赖模型自行拒绝。
    """
    wanted = {
        "name": "货物净金额",
        "meaning": "扣除运费后的净额",
        "metricRules": {"unit": "元", "operation": "SUM", "fields": [FIELD]},
    }
    gross = {
        "name": "原始金额",
        "metricRules": {"unit": "元", "operation": "SUM", "fields": [SITE]},
    }
    text = "东站货物净金额是多少元？按验收记录统计"
    item = job(
        goal={
            "measure": "净金额",
            "qualifier": "按验收记录统计",
            "answer": {
                "mode": "DATA",
                "calculations": [],
                "requirement": {
                    "kind": "MEASURE",
                    "expression": "东站货物净金额",
                    "unit": "元",
                    "numerator": "UNKNOWN",
                    "denominator": "",
                },
            },
        },
        evidence=[
            {
                "binding": "1",
                "publishedMetricNames": ["净金额", "货物净金额", "原始金额"],
                "metrics": [gross, *([wanted] if restored else [])],
            }
        ],
    )
    item.question = text
    assert planning.published_metric_request(item) == {"货物净金额"}
    wrong = Plan(decision="READY", binding="1", metric="原始金额", operation="SUM", fields=[SITE])
    correct = Plan(
        decision="READY", binding="1", metric="货物净金额", operation="SUM", fields=[FIELD]
    )
    if restored:
        # 只提供所求正式身份的召回定义，不向模型发送完整名称目录。
        call = provider(monkeypatch, MetricChoice(index=0), correct)
        assert asyncio.run(planning.decide("plan", item)) == correct
        assert [c["name"] for c in json.loads(call.await_args_list[0].args[2])["choices"]] == [
            "货物净金额"
        ]
        assert "publishedMetricNames" not in call.await_args.args[2]
    else:
        # 即使模型本来会选择错误金额，也不得再外发。
        call = provider(monkeypatch, MetricChoice(index=0), wrong)
        assert asyncio.run(planning.decide("plan", item)).decision == "NO_KNOWLEDGE"
        call.assert_not_awaited()
        # 实际工作流先于普通计划及表达式选择拒绝，而不是仅测试辅助函数。
        assert asyncio.run(run_workflow("plan", item)).decision == "NO_KNOWLEDGE"
        call.assert_not_awaited()
    item.plan = wrong
    call = provider(monkeypatch, MetricChoice(index=0), Check(decision="ALLOW"))
    result = asyncio.run(planning.decide("semantic", item))
    assert result.decision == ("MISMATCH" if restored else "INSUFFICIENT")


def test_named_index_keeps_independent_spans_not_just_longest_name():
    """
    同一位置的子串不覆盖不同位置点名的另一个指标；不把并列量伪装为单一指标。
    """
    text = "比较净金额和货物净金额"
    item = job(
        goal={
            "answer": {
                "mode": "DATA",
                "calculations": ["PARALLEL"],
                "requirement": {
                    "kind": "MEASURE",
                    "expression": text,
                    "unit": "",
                    "numerator": "UNKNOWN",
                    "denominator": "",
                },
            }
        },
        evidence=[{"binding": "1", "publishedMetricNames": ["净金额", "货物净金额"]}],
    )
    item.question = text
    assert planning.published_metric_request(item) == {"净金额", "货物净金额"}


@pytest.mark.parametrize("restored", [False, True])
def test_ranked_quantity_does_not_inherit_object_count_role(monkeypatch, restored):
    """
    历史角色回执将结果组数误报为对象计数时，身份核对仍以已冻结的排行度量原词为准。
    缺少对应正式量时停止；恢复同版定义后才允许进入规划，不重写用户意图。
    """
    text = "东站已签收货物，按累计托运件数列出前三个站点"
    wanted = {
        "name": "托运总量",
        "metricRules": {"unit": "件", "operation": "SUM", "fields": [FIELD]},
    }
    other = {
        "name": "签收运单数",
        "metricRules": {
            "unit": "笔",
            "operation": "COUNT_DISTINCT",
            "fields": [SITE],
            "fixedFilters": [FIXED],
        },
    }
    item = job(
        goal={
            "measure": "累计托运件数",
            "dimension": "站点",
            "qualifier": "已签收",
            "ranking": {"order": "DESC", "limit": 3},
            "answer": {
                "mode": "DATA",
                "calculations": ["PARALLEL"],
                "requirement": {
                    "kind": "COUNT_KEYS",
                    "expression": "按累计托运件数列出前三个站点",
                    "unit": "",
                    "numerator": "UNKNOWN",
                    "denominator": "",
                },
            },
        },
        evidence=[
            {
                "binding": "1",
                "publishedMetricNames": ["托运总量", "签收运单数"],
                "metrics": [other, *([wanted] if restored else [])],
            }
        ],
    )
    item.question = text
    call = provider(monkeypatch, MetricChoice(index=1 if restored else None))
    selected = asyncio.run(planning.select_qualified_metric(item))
    payload = json.loads(call.await_args.args[2])
    # 候选身份不受出参条数或错误的运算角色暗示影响。
    assert payload["measureRequest"]["expression"] == "累计托运件数"
    assert "goal" not in payload
    assert "question" not in payload
    assert "COUNT_KEYS" not in json.dumps(payload, ensure_ascii=False)
    assert item.goal.answer.requirement.kind == "COUNT_KEYS"
    if restored:
        # 正式量重新召回后才可选择，原意图及筛选条件未变。
        assert selected == {**wanted, "binding": "1"}
    else:
        # 固定状态吻合的另一种量缺乏身份依据，不能发起查询计划。
        assert selected.decision == "NO_KNOWLEDGE"
        call = provider(monkeypatch, MetricChoice(index=None))
        assert asyncio.run(run_workflow("plan", item)).decision == "NO_KNOWLEDGE"
        call.assert_awaited_once()


def test_ranked_explicit_count_preserves_published_name():
    """
    用户真正要求对象计数并以其排行时，同样允许正式指标身份核验。
    """
    text = "按签收运单数展示前三个站点"
    item = job(
        goal={
            "measure": "签收运单数",
            "dimension": "站点",
            "ranking": {"order": "DESC", "limit": 3},
            "answer": {
                "mode": "DATA",
                "calculations": [],
                "requirement": {
                    "kind": "COUNT_KEYS",
                    "expression": text,
                    "unit": "",
                    "numerator": "UNKNOWN",
                    "denominator": "",
                },
            },
        },
        evidence=[{"binding": "1", "publishedMetricNames": ["运单数", "签收运单数"]}],
    )
    item.question = text
    assert planning.published_metric_request(item) == {"签收运单数"}


def test_non_ranked_count_does_not_enter_rank_identity_path():
    """
    理解节点使用 NONE 记录未要求排行的事实，不能将普通计数误认为排行。
    """
    text = "查询东站的签收运单数"
    item = job(
        goal={
            "measure": "签收运单数",
            "ranking": {"order": "NONE"},
            "answer": {
                "mode": "DATA",
                "calculations": [],
                "requirement": {
                    "kind": "COUNT_KEYS",
                    "expression": "签收运单数",
                    "unit": "",
                    "numerator": "UNKNOWN",
                    "denominator": "",
                },
            },
        }
    )
    item.question = text
    assert planning.explicit_measure(item) == ""
    assert planning.metric_choice_payload(item, [])["question"] == text


def test_named_metric_semantic_review_does_not_choose_identity_again(monkeypatch):
    """
    当前发布的完整名称已经唯一确认，实际公式仍须核对。
    语义复核检查范围和口径，但不再次选择已冻结的指标身份。
    """
    text = "已验收入库净重是多少千克"
    metric = {
        "name": "入库净重",
        "metricRules": {"unit": "千克", "operation": "SUM", "fields": [FIELD]},
    }
    plan = Plan(decision="READY", binding="1", metric="入库净重", operation="SUM", fields=[FIELD])
    item = job(
        goal={
            "measure": "已验收入库净重",
            "answer": {
                "mode": "DATA",
                "calculations": [],
                "requirement": {
                    "kind": "MEASURE",
                    "expression": "已验收入库净重",
                    "unit": "千克",
                    "numerator": "UNKNOWN",
                    "denominator": "",
                },
            },
        },
        evidence=[
            {"binding": "1", "publishedMetricNames": ["入库净重", "毛重"], "metrics": [metric]}
        ],
        plan=plan,
    )
    item.question = text
    call = provider(monkeypatch, Check(decision="ALLOW"))
    assert asyncio.run(planning.decide("semantic", item)).decision == "ALLOW"
    call.assert_awaited_once()
    assert call.await_args.args[3] is Check
    payload = json.loads(call.await_args.args[2])
    assert payload["plan"]["metric"] == "入库净重"
    # 执行前实际条件与公式仍然受到独立语义核验；原计划错误不调用模型。
    item.plan = plan.model_copy(update={"fields": [Column.model_validate(SITE)]})
    call = provider(monkeypatch, Check(decision="ALLOW"))
    assert asyncio.run(planning.decide("semantic", item)).decision == "MISMATCH"
    call.assert_not_awaited()
    item.plan = plan
    item.evidence[0]["metrics"] = []
    assert asyncio.run(planning.decide("semantic", item)).decision == "INSUFFICIENT"
    call.assert_not_awaited()
