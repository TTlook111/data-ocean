"""
跨行业验证逐日计量中点名主体从原话到执行前复核的完整性。
"""

import asyncio
import json
from unittest.mock import AsyncMock

import pytest

from dataocean_ai.query import planning
from dataocean_ai.query.contracts import (
    Check,
    Column,
    Condition,
    Intent,
    MetricChoice,
    ModelJob,
    Plan,
    SubjectChoice,
)
from dataocean_ai.query.expansion import Input
from dataocean_ai.query.frame import FrameInput, frame
from dataocean_ai.query.resolution import resolve
from dataocean_ai.query.roles import RoleProof, apply_proof

# 业务对象使用自由文本名称，状态则使用固定枚举。
NAME = Column(table="asset", column="label")
STATE = Column(table="runs", column="state")
DAY = Column(table="runs", column="day")
QUANTITY = Column(table="runs", column="quantity")
ACTIVE = Condition(field=STATE, value="A")


def scenario(subject="东线二号机", measure="加工多少件"):
    """
    重建理解只提取状态、规划也可能只留下固定条件的两种回执。
    """
    expression = "每天" + measure
    # 不同计量动作分别使用自己的正式定义，避免测试用另一行业的指标代答。
    metric = measure.removesuffix("多少件") + "量"
    question = f"2026年11月1日至7日，{subject}{expression}？只看已验收记录，按日期升序。"
    intent = Intent(
        retrievalQuery=question,
        ambiguous=False,
        conditions=[{"phrase": "只看已验收记录，按日期升序", "value": "已验收", "mode": "INCLUDE"}],
        goal={
            "axis": "日期",
            "ranking": {"order": "NONE"},
            "measure": measure,
            "answer": {
                "mode": "DATA",
                "calculations": [],
                "requirement": {
                    "kind": "MEASURE",
                    "expression": expression,
                    "unit": "件",
                    "numerator": "UNKNOWN",
                    "denominator": "",
                },
            },
        },
    )
    rules = {
        "fields": [QUANTITY.model_dump()],
        "operation": "SUM",
        "dateField": DAY.model_dump(),
        "unitMode": "FIXED",
        "unit": "件",
        "fixedFilters": [ACTIVE.model_dump()],
    }
    snippet = {
        "binding": "1",
        "metrics": [{"name": metric, "metricRules": rules}],
        "tables": {
            "asset": {"label": "设备名称"},
            "runs": {"state": "验收状态", "quantity": "加工数量", "day": "加工日期"},
        },
        "semantic": {
            "version": 1,
            "concepts": [
                {
                    "id": "1",
                    "objectId": "1",
                    "kind": "COLUMN",
                    "revision": "11",
                    "label": "asset.label",
                    "businessName": "设备名称",
                },
                {
                    "id": "2",
                    "objectId": "2",
                    "kind": "COLUMN",
                    "revision": "22",
                    "label": "runs.state",
                    "businessName": "验收状态",
                    "mappings": [{"code": "A", "meaning": "已验收"}],
                },
            ],
        },
    }
    job = ModelJob(
        model={
            "protocol": "OPENAI_CHAT_COMPLETIONS",
            "endpoint": "https://test.invalid/v1",
            "apiKey": "fixture-only",
            "timeoutSeconds": 9,
            "modelName": "fixture",
            "revisionId": "1",
        },
        question=question,
        goal=intent.goal,
        requestedTerms=intent.conditions,
        evidence=[snippet],
    )
    proposal = Plan(
        decision="READY",
        binding="1",
        metric=metric,
        operation="SUM",
        unit="件",
        fields=[QUANTITY],
        filters=[ACTIVE],
        time={"field": DAY, "mode": "TREND", "start": "2026-11-01", "end": "2026-11-07"},
    )
    return job, intent, proposal


def bind(job, intent, plan):
    """
    模拟平台传回本轮已授权的字段，完整执行日期、条件和固定口径的核验。
    """
    context = FrameInput(
        question=job.question,
        memory={"timeAnchor": "2026-11-15T00:00:00Z", "recent": [], "earlier": []},
    )
    request = Input(
        context=context,
        frame=asyncio.run(frame(context)),
        intent=intent,
        draft=plan,
        evidence=[
            {
                "snippet": job.evidence[0],
                "fields": {"1": NAME, "2": STATE, "3": DAY, "4": QUANTITY},
                "dates": [DAY],
            }
        ],
    )
    return asyncio.run(resolve(request))


@pytest.mark.parametrize(
    "subject,measure",
    [("东线二号机", "加工多少件"), ("北港快线", "托运多少件"), ("样品甲", "卖出多少件")],
)
def test_subject_never_disappears_with_fixed_status(subject, measure, monkeypatch):
    """
    原问中的主体不能只留在检索词里。首提议缺项时复用唯一纠正机会，避免按全体交付。
    """
    job, intent, omitted = scenario(subject, measure)
    proof = RoleProof(
        kind="MEASURE", expression="每天" + measure, unit="件", role="FILTER", value="已验收"
    )
    checked = apply_proof(intent, job.question, proof, None)
    assert {term.value for term in checked.conditions} == {subject, "已验收"}
    # 即使恢复的是旧意图，范围绑定和独立审核也不能放行没有对象的计划。
    assert bind(job, intent, omitted).action != "READY"
    model = AsyncMock(return_value=(Check(decision="ALLOW"), None))
    monkeypatch.setattr(planning, "generate", model)
    assert (
        asyncio.run(planning.decide("semantic", job.model_copy(update={"plan": omitted}))).decision
        != "ALLOW"
    )
    model.assert_not_awaited()
    # 纠正以原文与获准列为据，不能把状态映射或业务日期当成主体列。
    named = Condition(field=NAME, value=subject)
    corrected = omitted.model_copy(update={"filters": [named, ACTIVE]})
    # 先从正式定义选指标，再给原有的两次字段提议，不能增加字段纠错预算。
    model.side_effect = [(MetricChoice(index=0), None), (omitted, None), (corrected, None)]
    proposal = asyncio.run(planning.decide("plan", job))
    assert model.await_count == 3
    assert model.await_args_list[0].args[3] is MetricChoice
    payload = json.loads(model.await_args.args[2])
    assert subject in [term["value"] for term in payload["requestedTerms"]]
    result = bind(job, intent, proposal)
    assert result.action == "READY" and result.plan.filters == [named, ACTIVE]
    assert result.plan.time.mode == "TREND" and result.plan.fields == [QUANTITY]
    # 独立语义复核仍然执行，不能以原词匹配代替。
    model.side_effect = [(MetricChoice(index=0), None), (Check(decision="ALLOW"), None)]
    assert (
        asyncio.run(
            planning.decide("semantic", job.model_copy(update={"plan": result.plan}))
        ).decision
        == "ALLOW"
    )
    assert model.await_count == 5


def test_subject_without_measure_name_and_repeated_omission(monkeypatch):
    """
    意图没有度量名时仍可由核实过的计量表达定位点名对象；连续两次遗漏必须停止。
    """
    job, intent, plan = scenario()
    job.goal.measure = None
    intent.goal.measure = None
    proposal = plan.model_copy(
        update={"filters": [ACTIVE, Condition(field=NAME, value="东线二号机")]}
    )
    assert bind(job, intent, proposal).action == "READY"
    generator = AsyncMock(side_effect=[(MetricChoice(index=0), None), (plan, None), (plan, None)])
    monkeypatch.setattr(planning, "generate", generator)
    assert asyncio.run(planning.decide("plan", job)).decision != "READY"
    assert generator.await_count == 3
    for field, value in (
        (NAME, "二号机"),
        (STATE, "东线二号机"),
        (DAY, "东线二号机"),
        (Column(table="other", column="name"), "东线二号机"),
    ):
        # 禁止截取长名称、覆盖枚举域或跨列借用未经授权的字段。
        wrong = plan.model_copy(update={"filters": [Condition(field=field, value=value)]})
        assert bind(job, intent, wrong).action != "READY"


@pytest.mark.parametrize("subject", ["", "全部设备", "所有设备", "上周"])
def test_no_member_created_from_calendar_or_universal_scope(subject):
    """
    日期和全量声明都不产生新的成员等值筛选。
    """
    job, intent, plan = scenario(subject)
    checked = apply_proof(
        intent,
        job.question,
        RoleProof(kind="MEASURE", expression="每天加工多少件", unit="件", role="NONE", value=""),
        None,
    )
    assert checked.conditions == intent.conditions


@pytest.mark.parametrize("subject", ["北港和西港", "不含北港", "北港以外"])
def test_unresolved_composite_or_negative_subject_stops(subject):
    """
    主体的方向或组合不明确时不补造原值，更不能放行仅带固定条件的总量。
    """
    job, intent, plan = scenario(subject)
    checked = apply_proof(
        intent,
        job.question,
        RoleProof(kind="MEASURE", expression="每天加工多少件", role="NONE", value=""),
        None,
    )
    assert checked.ambiguous and checked.ambiguity == "SCOPE"
    assert bind(job, intent, plan).action != "READY"


def test_bare_name_with_no_unit_still_requires_a_unique_binding():
    """
    另一列有同名映射时不能只依靠先出现的字段决定实际范围。
    """
    job, intent, plan = scenario("北港快线", "托运多少")
    intent.goal.answer.requirement.unit = ""
    assert bind(job, intent, plan).action != "READY"
    for item in job.evidence[0]["semantic"]["concepts"]:
        # 在两个字段中分别加入同名但编码不同的确认值。
        item.setdefault("mappings", []).append({"code": item["id"], "meaning": "北港快线"})
    field_plan = plan.model_copy(update={"filters": [ACTIVE, Condition(field=NAME, value="1")]})
    assert bind(job, intent, field_plan).action != "READY"


@pytest.mark.parametrize(
    "choice,expected", [(0, "READY"), (None, "NO_KNOWLEDGE"), (5, "NO_KNOWLEDGE")]
)
def test_rank_protocol_repairs_only_missing_subject(monkeypatch, choice, expected):
    """
    v4 已经选择正式计量并形成合法日期、状态提议时，缺失主体只用一次列选择修复。
    不能重新生成整份条件，更不能由模型改变原词或其他业务条件。
    """
    job, intent, plan = scenario("西港快线", "托运多少件")
    # 本轮发布身份索引存在；角色表达是否含“每天”不改变已经提取的主体。
    job.evidence[0]["publishedMetricNames"] = [plan.metric]
    intent.goal.answer.requirement.expression = "托运多少件"
    job.goal.answer.requirement.expression = "托运多少件"
    checked = apply_proof(
        intent,
        job.question,
        RoleProof(
            kind="MEASURE", expression="托运多少件", role="FILTER", value="已验收", unit="件"
        ),
        None,
    )
    job.requestedTerms = checked.conditions
    call = AsyncMock(
        side_effect=[
            (MetricChoice(index=0), None),
            (plan, None),
            (SubjectChoice(index=choice), None),
        ]
    )
    monkeypatch.setattr(planning, "generate", call)
    result = asyncio.run(planning.decide("plan", job))
    assert result.decision == expected
    assert call.await_count == 3
    assert call.await_args.args[3] is SubjectChoice
    payload = json.loads(call.await_args.args[2])
    assert payload["subject"]["value"] == "西港快线"
    assert payload["columns"] == [
        {"index": 0, "field": NAME.model_dump(), "confirmedNames": ["设备名称"]}
    ]
    if expected == "READY":
        assert result.metric == plan.metric and result.time == plan.time
        assert result.filters == [ACTIVE, Condition(field=NAME, value="西港快线")]
        assert bind(job, checked, result).action == "READY"
