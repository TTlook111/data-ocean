"""
验证问数接口、安全序列化、跨配置召回以及外部故障边界。
"""

import asyncio
import json
from unittest.mock import AsyncMock, Mock

import pytest
from fastapi import FastAPI
from fastapi.encoders import jsonable_encoder
from fastapi.testclient import TestClient
from pydantic import ValidationError

from dataocean_ai.adapters import model_receipts
from dataocean_ai.adapters.chat import ModelFailure, StructuredOutputError, structured_issues
from dataocean_ai.query import api, contracts, explanation, planning, retrieval, understanding
from dataocean_ai.query.calculation import calculation_hint
from dataocean_ai.query.journal import stable


@pytest.mark.parametrize(
    ("question", "numerator", "denominator", "display"),
    [
        ("所有下单记录中，后来被取消的占几成？", "后来被取消的", "所有下单记录", "成"),
        ("停机设备占全部设备的百分之几？", "停机设备", "全部设备", "%"),
        (
            "卖出的商品件数除以付款成功的订单笔数，结果是多少？",
            "卖出的商品件数",
            "付款成功的订单笔数",
            None,
        ),
        ("已验收工单数除以有效工时", "已验收工单数", "有效工时", None),
        ("有效工时÷已验收工单数", "有效工时", "已验收工单数", None),
        ("当月用电除以上月用电", "当月用电", "上月用电", None),
    ],
)
def test_calculation_preserves_order_and_display(question, numerator, denominator, display):
    """
    对照交换方向、限定状态和展示尺度，不预设行业公式。
    """
    hint = calculation_hint(question)
    assert hint["numerator"] == numerator
    assert hint["denominator"] == denominator
    assert hint.get("display") == display


def test_average_and_parallel_are_not_explicit_division():
    """
    平均值需要确认粒度，并列量和普通过滤都不能拆成分子、分母。
    """
    assert calculation_hint("平均每个批次的损耗") == {"operation": "average"}
    assert calculation_hint("交付件数和签收笔数分别是多少？") == {"operation": "parallel"}
    assert calculation_hint("除以下班次外的工时") is None


def test_share_operands_do_not_become_global_filters(monkeypatch, http):
    """
    工单占比的子集与总体只用于核对计算口径，独立的现场范围和排除条件须保留。
    """
    question = "当月所有工单中，后来撤销的占几成？"
    terms = [
        contracts.RequestedTerm(phrase=question, value=value, mode="INCLUDE")
        for value in ("当月所有工单", "后来撤销的")
    ]
    intent = contracts.QuestionIntent(
        objectScope="QUERY", retrievalQuery=question, conditions=terms, ambiguous=False
    )
    monkeypatch.setattr(understanding, "generate", AsyncMock(return_value=(intent, None)))
    job = {"model": model_config("OPENAI_CHAT_COMPLETIONS"), "question": question}
    response = http.post("/internal/v1/query/intent", json=job)
    assert response.status_code == 200
    assert response.json()["conditions"] == []
    assert response.json()["goal"]["subset"] == "后来撤销的"
    assert response.json()["retrievalQuery"] == question
    # 即使模型重复给出相同字面量，已有维度、排除和补充动作都不能删除。
    keep = [
        terms[1].model_copy(update=patch)
        for patch in (
            {"field": "状态"},
            {"mode": "EXCLUDE"},
            {"action": "APPEND"},
            {"value": "撤销"},
        )
    ]
    scoped = intent.model_copy(update={"conditions": terms + keep})
    resolved = understanding.separate_share_operands(scoped, calculation_hint(question))
    assert resolved.conditions == keep
    assert understanding.separate_share_operands(intent, calculation_hint("工时除以人数")) == intent
    region = contracts.RequestedTerm(
        phrase="东区中，后来撤销的占几成", value="东区", mode="INCLUDE"
    )
    limited = intent.model_copy(update={"conditions": [region]})
    hint = calculation_hint(region.phrase)
    separated = understanding.separate_share_operands(limited, hint)
    assert separated.conditions == limited.conditions
    assert separated.goal.subset == "后来撤销的"
    assert separated.goal.population == hint["denominator"]
    # 独立度量相除不能带上模型误提的子集和总体。
    ratio = understanding.separate_share_operands(separated, calculation_hint("工时除以人数"))
    assert ratio.goal.subset is None and ratio.goal.population is None
    # 只采纳分子原文可定位的完整状态。分母里的值不能挪到分子。
    term = contracts.ShareOperand(before="后来", state="撤销", after="的", relation="EQUAL")
    state = intent.model_copy(update={"numerator": term})
    assert understanding.separate_share_operands(state, hint).goal.subset == "撤销"
    for change in (
        {"state": "东区", "before": ""},
        {"relation": "EXCLUDE"},
        {"relation": "COMPOUND"},
    ):
        # 不能引用总体的词，也不能把排除或组合状态当作单值等式。
        wrong = intent.model_copy(update={"numerator": term.model_copy(update=change)})
        assert understanding.separate_share_operands(wrong, hint).goal.subset == hint["numerator"]
    # 两端边界齐全时只取真实原文，模型自己改写的标准名不能进入下一层。
    rewritten = intent.model_copy(update={"numerator": term.model_copy(update={"state": "已撤销"})})
    assert understanding.separate_share_operands(rewritten, hint).goal.subset == "撤销"
    # 即使模型错误标注为等值，也不能截取否定或并列中的肯定状态。
    for phrase in ("未撤销的笔数", "撤销和完成的笔数", "尚未撤销", "完成或撤销"):
        # 保留整个原始分子，交给治理值映射精确核对。
        compound = {**hint, "numerator": phrase}
        assert understanding.separate_share_operands(state, compound).goal.subset == phrase
    # 时间修饰未完整抄回时，唯一的原始状态仍可定位。相同状态出现多次须有完整的左右界。
    single = {**hint, "numerator": "上月登记后撤销的笔数"}
    repeat = {**hint, "numerator": "撤销再登记后撤销的笔数"}
    assert understanding.separate_share_operands(state, single).goal.subset == "撤销"
    assert understanding.separate_share_operands(state, repeat).goal.subset == repeat["numerator"]
    assert (
        understanding.separate_share_operands(
            limited.model_copy(update={"conditions": []}), hint
        ).goal
        == separated.goal
    )


def test_division_keeps_operands_in_intent_and_plan(monkeypatch, http):
    """
    真实内部接口只把分子和分母原话交给理解与规划，不向调用方暴露额外协议字段。
    """
    question = "有效工时除以完成的工单数，结果是多少？"
    expected = {"operation": "division", "numerator": "有效工时", "denominator": "完成的工单数"}
    job = {"model": model_config("OPENAI_CHAT_COMPLETIONS"), "question": question}
    intent = contracts.QuestionIntent(
        objectScope="QUERY", retrievalQuery=question, conditions=[], ambiguous=False
    )
    understand = AsyncMock(return_value=(intent, None))
    monkeypatch.setattr(understanding, "generate", understand)
    response = http.post("/internal/v1/query/intent", json=job)
    assert response.status_code == 200
    assert json.loads(understand.await_args.args[2])["calculationHint"] == expected
    assert "calculationHint" not in response.json()

    # 规划缺少可执行依据时沿用知识不足，不能补写数值或切换到单个聚合。
    model = AsyncMock(return_value=(contracts.Plan(decision="NO_KNOWLEDGE"), None))
    monkeypatch.setattr(planning, "generate", model)
    plan = asyncio.run(planning.decide("plan", contracts.ModelJob.model_validate(job)))
    assert json.loads(model.await_args.args[2])["calculationHint"] == expected
    assert plan.decision == "NO_KNOWLEDGE"


@pytest.mark.parametrize("measure", ["净能耗", "编造的能耗"])
def test_preserves_only_verbatim_goal_through_planning(monkeypatch, http, measure):
    """
    检索措辞可以改写，结构化统计目标必须来自原话。旧回执不增加空字段。
    """
    question = "北站逐日净能耗是多少度"
    job = {"model": model_config("OPENAI_CHAT_COMPLETIONS"), "question": question}
    intent = contracts.QuestionIntent(
        objectScope="QUERY", retrievalQuery="每日用电净值", conditions=[], goal={"measure": measure}
    )
    monkeypatch.setattr(understanding, "generate", AsyncMock(return_value=(intent, None)))
    result = http.post("/internal/v1/query/intent", json=job).json()
    expected = {"measure": measure} if measure in question else {}
    expected["ranking"] = {"order": "NONE"}
    assert result.get("goal") == expected
    planning_job = contracts.ModelJob(**job, goal=result.get("goal"))
    generate = AsyncMock(return_value=(contracts.Plan(decision="NO_KNOWLEDGE"), None))
    monkeypatch.setattr(planning, "generate", generate)
    asyncio.run(planning.decide("plan", planning_job))
    assert json.loads(generate.await_args.args[2]).get("goal") == expected
    assert "goal" not in contracts.ModelJob(**job).model_dump()


@pytest.mark.parametrize("weight", ["产量", "额定产量"])
def test_weight_is_quoted_independently_of_output_unit(monkeypatch, http, weight):
    """
    加权字段可以进入规划，但不能凭模型补写原文中不存在的权重或把它当作业务等值条件。
    """
    question = "各机组的平均能耗，按实际生产的产量加权，单位千瓦时。"
    job = {"model": model_config("OPENAI_CHAT_COMPLETIONS"), "question": question}
    intent = contracts.QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=question,
        conditions=[],
        goal={"measure": "平均能耗", "weight": weight},
    )
    monkeypatch.setattr(understanding, "generate", AsyncMock(return_value=(intent, None)))
    result = http.post("/internal/v1/query/intent", json=job).json()
    expected = {"measure": "平均能耗", "ranking": {"order": "NONE"}}
    if weight in question:
        # 以原句为准，保留未被改写的度量和权重。
        expected["weight"] = weight
    assert result["goal"] == expected
    assert result["conditions"] == []


@pytest.mark.parametrize("step", ["plan", "repair-parameter"])
def test_rank_is_bound_from_intent_without_reinterpreting_words(monkeypatch, step):
    """
    不同原问和修正节点都只能把同一份排序、数量绑定到已发布的列。
    """
    question = "按销量由少到多取前五种单品"
    job = {"question": question, "model": model_config("OPENAI_CHAT_COMPLETIONS")}
    rank = {"order": "ASC", "limit": 5}
    goal = {"measure": "销量", "dimension": "单品", "ranking": rank}
    intent = contracts.QuestionIntent(
        objectScope="QUERY", retrievalQuery="销量", goal=goal, conditions=[]
    )
    generate = AsyncMock(return_value=(intent, None))
    monkeypatch.setattr(understanding, "generate", generate)
    parsed = asyncio.run(understanding.understand_question(contracts.ContextJob(**job)))
    assert parsed.goal.model_dump(exclude_none=True) == goal
    generate.assert_awaited_once()
    # 规划只负责绑定列。现有修正也使用相同的已核验对象。
    field = contracts.Column(table="catalog", column="label")
    proposal = contracts.Plan(
        decision="READY",
        binding="1",
        metric="商品销量",
        operation="SUM",
        fields=[contracts.Column(table="lines", column="amount")],
        grouping=contracts.Grouping(field=field),
    )
    evidence = [
        {
            "binding": "1",
            "tables": {"catalog": {"label": "商品名称"}},
            "metrics": [{"name": "商品销量"}],
        }
    ]
    # 刻意移去原问中的排序文字，绑定不需要重复理解方向和数量。
    model_job = contracts.ModelJob(
        **{**job, "question": "销量"}, goal=parsed.goal, evidence=evidence
    )
    planning_model = AsyncMock(return_value=(proposal, None))
    monkeypatch.setattr(planning, "generate", planning_model)
    result = asyncio.run(planning.decide(step, model_job))
    assert result.grouping == contracts.Grouping(field=field, order="ASC", limit=5)
    assert json.loads(planning_model.await_args.args[2])["goal"] == goal
    assert proposal.grouping.order is None
    for change in ({"order": "DESC"}, {"limit": 4}):
        # 已明确提出的冲突不能被悄悄覆盖。
        wrong = proposal.grouping.model_copy(update=change)
        planning_model.return_value = (proposal.model_copy(update={"grouping": wrong}), None)
        assert asyncio.run(planning.decide(step, model_job)).decision == "CLARIFY"


@pytest.mark.parametrize(
    "change",
    [{"order": None}, {"limit": 0}, {"limit": 2001}, {"order": "NONE"}],
)
def test_rank_with_missing_or_unverified_basis_needs_clarification(change):
    """
    不完整、越界或无法匹配原文的排序不能退化为统计合计。
    """
    question = "各机组按产量排序后只展示两组"
    rank = {"order": "ASC", "limit": 2, **change}
    goal = contracts.QueryGoal(measure="产量", dimension="机组", ranking=rank)
    stated = contracts.Intent(retrievalQuery=question, conditions=[], goal=goal)
    checked = understanding.confirm_ranking(stated, understanding.stated_numbers(question))
    assert checked.ambiguous and checked.ambiguity == "RANKING"


def test_rank_needs_a_verbatim_measure_and_dimension():
    """
    排序存在也不能替换无原话依据的维度。
    """
    question = "找产量最低的两个机组"
    proposed = contracts.QueryGoal(
        measure="产量", dimension="站点", ranking={"order": "ASC", "limit": 2}
    )
    checked = understanding.grounded_goal(proposed, question)
    intent = contracts.Intent(retrievalQuery=question, conditions=[], goal=checked)
    assert understanding.confirm_ranking(intent, {"两": 2}).ambiguity == "RANKING"


def test_rank_limit_must_come_from_a_whole_number():
    """
    日期数字的尾数、名次偏移和从示例抄来的数字都不能替代用户要求的组数。
    """
    question = "2026年11月按产量从大到小列五组设备"
    numbers = understanding.stated_numbers(question)
    assert numbers == {"2026": 2026, "11": 11, "五": 5}
    assert understanding.stated_numbers("两、十二、二十五、一百零三、２０００") == {
        "两": 2,
        "十二": 12,
        "二十五": 25,
        "一百零三": 103,
        "２０００": 2000,
    }
    for limit in (5, 6, 25):
        # 意图引用不存在的数量时返回澄清，不替用户选另一个值。
        goal = contracts.QueryGoal(
            measure="产量", dimension="设备", ranking={"order": "DESC", "limit": limit}
        )
        intent = contracts.Intent(
            retrievalQuery=question, goal=goal, conditions=[], ambiguous=False
        )
        checked = understanding.confirm_ranking(intent, numbers)
        assert checked.ambiguous == (limit != 5)


def test_scope_ambiguity_survives_a_structural_retry(monkeypatch):
    """
    无法确认对象的合计仍需追问，已确认的格式失败只重试一次。
    """
    job = contracts.ContextJob(
        question="选中的几台机器总耗电量是多少", model=model_config("OPENAI_CHAT_COMPLETIONS")
    )
    reply = contracts.QuestionIntent(
        objectScope="QUERY",
        retrievalQuery="耗电合计",
        ambiguous=True,
        ambiguity="SCOPE",
        conditions=[],
    )
    retry = AsyncMock(side_effect=[StructuredOutputError("MODEL_FORMAT"), (reply, None)])
    monkeypatch.setattr(understanding, "generate", retry)
    result = asyncio.run(understanding.understand_question(job))
    assert retry.await_count == 2
    assert result.ambiguity == "SCOPE" and result.ambiguous
    assert result.goal.ranking.order == "NONE"


@pytest.mark.parametrize("scope", ["MEMBERS", "UNRESOLVED", "QUERY"])
def test_selected_objects_cannot_silently_expand_to_all(monkeypatch, scope):
    """
    没有落实成员的指定集合需要补充。全体合计保持同一个无排序决定。
    """
    question = "所选设备的累计用量" if scope != "QUERY" else "全部设备的累计用量"
    job = contracts.ContextJob(question=question, model=model_config("OPENAI_CHAT_COMPLETIONS"))
    reply = contracts.QuestionIntent(
        objectScope=scope, retrievalQuery="用量", conditions=[], ambiguous=False
    )
    monkeypatch.setattr(understanding, "generate", AsyncMock(return_value=(reply, None)))
    result = asyncio.run(understanding.understand_question(job))
    assert result.ambiguous == (scope != "QUERY")
    assert result.goal.ranking.order == "NONE"
    assert "objectScope" not in result.model_dump()


def test_initial_intent_hides_edit_fields_and_limits_count_choices(monkeypatch):
    """
    首问不引入补充动作，数量越出真实数值集合时只纠正一次，不接受偏移计算。
    """
    q = "2026年11月按产量选最多的五个机组"
    job = contracts.ContextJob(question=q, model=model_config("OPENAI_CHAT_COMPLETIONS"))
    schema = json.loads(
        understanding.schema_prompt(
            contracts.QuestionIntent, understanding.stated_numbers(q)
        ).split("：", 1)[1]
    )
    assert set(schema["$defs"]["RequestedTerm"]["properties"]) == {
        "value",
        "field",
        "mode",
        "phrase",
    }
    assert schema["$defs"]["Ranking"]["properties"]["limit"]["enum"] == [5, 11, None]
    replies = [
        (
            contracts.QuestionIntent(
                objectScope="QUERY",
                retrievalQuery=q,
                ambiguous=False,
                goal={
                    "dimension": "机组",
                    "measure": "产量",
                    "ranking": {"order": "DESC", "limit": n},
                },
                conditions=[
                    {
                        "phrase": "2026年11月",
                        "value": "2026-11",
                        "mode": "INCLUDE",
                        "action": "APPEND",
                    }
                ],
            ),
            None,
        )
        for n in (6, 5)
    ]
    generate = AsyncMock(side_effect=replies)
    monkeypatch.setattr(understanding, "generate", generate)
    intent = asyncio.run(understanding.understand_question(job))
    assert generate.await_count == 2 and not intent.ambiguous
    assert intent.goal.ranking.limit == 5 and intent.conditions == []


@pytest.mark.parametrize("value", ["四", "四个", "四组设备"])
def test_declared_count_is_not_a_single_member(monkeypatch, value):
    """
    即使模型声称名单已经完整，也不能将数量短语当成一个真实对象。
    """
    question = f"本次选中的{value}合计用电多少"
    first = contracts.QuestionIntent(
        objectScope="MEMBERS",
        retrievalQuery=question,
        goal={"memberCount": 4},
        conditions=[{"phrase": question, "value": value, "mode": "INCLUDE"}],
        ambiguous=False,
    )
    monkeypatch.setattr(understanding, "generate", AsyncMock(return_value=(first, None)))
    job = contracts.ContextJob(question=question, model=model_config("OPENAI_CHAT_COMPLETIONS"))
    result = asyncio.run(understanding.understand_question(job))
    assert result.conditions == [] and result.goal.memberCount == 4
    assert result.ambiguous and result.ambiguity == "MEMBERS"


def test_member_count_and_placeholder_are_not_filters():
    """
    同一问题保留独立状态条件，移除未确认名单的指代和人数。
    """
    q = "所选的五个站点合计处理多少件，只统计完成的"
    draft = contracts.QuestionIntent(
        objectScope="UNRESOLVED",
        memberReference="所选的五个站点",
        retrievalQuery=q,
        goal={"memberCount": 5},
        ambiguous=True,
        conditions=[
            {"phrase": q, "mode": "INCLUDE", "value": v} for v in ["五", "五个站点", "完成"]
        ],
    )
    checked = understanding.member_scope(draft, q, understanding.stated_numbers(q))
    assert checked.goal.memberCount == 5
    assert [term.value for term in checked.conditions] == ["完成"]
    assert "memberReference" not in checked.model_dump()


@pytest.mark.parametrize(
    "values", [["甲", "乙", "丙"], ["甲", "乙"], ["甲", "乙", "乙"], ["甲", "乙", "丁"]]
)
def test_named_member_reply_requires_distinct_original_values(monkeypatch, values):
    """
    只补名单时，错数、重复或答复中不存在的名称不得进入后续范围。
    """
    job = contracts.ContextJob(
        question="站点名称是甲、乙、丙。只算这些站点的合计。",
        originalQuestion="选中的三个站点合计多少",
        clarification="请列出要统计的对象名称或编号。",
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        memberCount=3,
    )
    reply = contracts.MemberList(field="站点名称", values=values)
    generate = AsyncMock(return_value=(reply, None))
    monkeypatch.setattr(understanding, "generate", generate)
    result = asyncio.run(understanding.understand_question(job, amendment=True))
    assert generate.await_args.args[3] == contracts.MemberList
    if values == ["甲", "乙", "丙"]:
        # 程序恢复的每个位置都要能指向原始成员。
        assert result.resolvesClarification is True
        assert [term.value for term in result.conditions] == values
        assert [term.through for term in result.conditions] == [
            "站点名称是甲",
            "站点名称是甲、乙",
            "站点名称是甲、乙、丙",
        ]
        assert all(
            term.mode == "INCLUDE" and term.field == "站点名称" for term in result.conditions
        )
    elif values == ["甲", "乙"]:
        # 缺一项时只返回本轮确切成员，标记为继续等待。
        assert result.ambiguous and not result.resolvesClarification
        assert [term.value for term in result.conditions] == values
    else:
        assert result.ambiguous and not result.conditions


@pytest.mark.parametrize("field", [None, "丙"])
def test_later_member_answer_only_reads_remaining_slot(monkeypatch, http, field):
    """
    第二次补充沿用独立检查点，原问的数量不会覆盖本轮还缺的数量。
    """
    reply = contracts.MemberList(field=field, values=["丙"])
    generate = AsyncMock(return_value=(reply, None))
    monkeypatch.setattr(understanding, "generate", generate)
    request = {
        "model": model_config("OPENAI_CHAT_COMPLETIONS"),
        "originalQuestion": "查询三个站点合计",
        "clarification": "还缺一个站点",
        "question": "丙",
        "memberCount": 1,
    }
    data = http.post(
        "/internal/v1/query/intent",
        json=request,
        headers={"x-query-step": "supplement-scope-clarified-2"},
    ).json()
    assert data["resolvesClarification"] and not data["ambiguous"]
    assert data["conditions"][0]["value"] == "丙"
    assert data["conditions"][0]["field"] is None
    assert generate.await_args.args[3] is contracts.MemberList
    assert generate.await_args.args[2] == "丙"
    generate.assert_awaited_once()


def test_members_keep_their_position_and_common_field(monkeypatch):
    """
    同句名单的字段可以在句首，多个成员和否定条件不能共用位置或改变方向。
    """
    job = contracts.ContextJob(
        question="站点名称是甲、乙、丙。排除撤销。",
        originalQuestion="选中的三个站点合计多少",
        clarification="请列出要统计的对象名称或编号。",
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
    )
    edits = [
        dict(segment=i, action="APPEND", value=v, field="站点名称", mode="INCLUDE")
        for i, v in enumerate("甲乙丙", 1)
    ]
    edits.append(dict(segment=4, action="APPEND", value="撤销", mode="EXCLUDE"))
    reply = contracts.SupplementIntent(
        retrievalQuery="站点合计", edits=edits, ambiguous=False, resolvesClarification=True
    )
    monkeypatch.setattr(understanding, "generate", AsyncMock(return_value=(reply, None)))
    result = asyncio.run(understanding.understand_question(job, amendment=True))
    assert [term.field for term in result.conditions] == ["站点名称"] * 3 + [None]
    assert [term.through for term in result.conditions[:3]] == [
        "站点名称是甲",
        "站点名称是甲、乙",
        "站点名称是甲、乙、丙",
    ]
    assert result.conditions[-1].mode == "EXCLUDE"


def test_history_reference_is_neither_a_missing_list_nor_a_literal_filter(monkeypatch):
    """
    含空值的独立回指只交给 Java 从上轮核验，同时保留当前时间轴。
    """
    question = "同一个站点，逐日展示产量"
    job = contracts.ContextJob(question=question, model=model_config("OPENAI_CHAT_COMPLETIONS"))
    first = contracts.QuestionIntent(
        objectScope="UNRESOLVED",
        retrievalQuery=question,
        goal={"measure": "产量", "dimension": "逐日", "axis": "逐日", "ranking": {"order": "ASC"}},
        conditions=[contracts.RequestedTerm(phrase="同一个站点")],
        scopeReference="站点",
        ambiguous=True,
        ambiguity="MEMBERS",
    )
    review = contracts.ReferenceScopeReview(ambiguous=False)
    monkeypatch.setattr(
        understanding, "generate", AsyncMock(side_effect=[(first, None), (review, None)])
    )
    parsed = asyncio.run(understanding.understand_question(job))
    assert parsed.conditions == [] and parsed.scopeReference == "站点"
    assert not parsed.ambiguous and parsed.goal.ranking.order == "NONE"
    assert parsed.goal.axis == "逐日" and parsed.goal.dimension is None
    assert parsed.goal.referenceClause == "同一个站点"
    # 单独的日期范围和未经验证的原文前缀均不能主导后续查询。
    bad = contracts.QueryGoal(measure="用量", axis="2026年3月", referenceClause="站点")
    verified = understanding.grounded_goal(bad, "站点2026年3月用量")
    assert verified.model_dump() == {"measure": "用量"}


def test_new_group_is_not_reused_as_a_previous_filter():
    """
    用户只提及一次分组维度，不能同时向其索取单个成员。
    """
    question = "改按机型列出产量"
    result = contracts.QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=question,
        goal={"dimension": "机型"},
        scopeReference="机型",
        conditions=[],
    )
    parsed = understanding.member_scope(result, question, {})
    assert parsed.scopeReference is None and parsed.goal.dimension == "机型"


def test_exact_group_clause_is_not_an_empty_member_or_a_reason_to_drop_filters():
    """
    唯一分组声明可被复述，明确的否定、待补字段和其它范围仍然保留。
    """
    group = "同样按车间分组"
    question = group + "，每组统计合格设备的运行时长，每台设备只计算一次。"
    job = contracts.ContextJob.model_construct(question=question)
    real = contracts.RequestedTerm(phrase=question, value="合格", mode="INCLUDE")
    empty = contracts.RequestedTerm(phrase=group)
    intent = contracts.Intent(
        retrievalQuery=question,
        goal={"dimension": "车间"},
        conditions=[empty, real],
        ambiguous=False,
    )
    current = asyncio.run(understanding.verify_group_role(job, intent, [question]))
    assert current.conditions == [real] and current.goal.dimension == "车间"
    for alternative in [
        empty.model_copy(update={"mode": "EXCLUDE"}),
        empty.model_copy(update={"phrase": "按车间分组"}),
    ]:
        changed = intent.model_copy(update={"conditions": [alternative, real]})
        assert asyncio.run(understanding.verify_group_role(job, changed, [question])) == changed


def test_plain_group_removes_unrequested_order_only_by_correcting_proposal(monkeypatch):
    """
    用已有纠错机会修正越权的排序，第二次仍冲突时不能静默删除。
    """
    job = contracts.ModelJob(
        question="按机型列出产量",
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        goal={"dimension": "机型", "ranking": {"order": "NONE"}},
    )
    field = contracts.Column(table="plant", column="type")
    wrong = contracts.Plan(
        decision="READY",
        operation="SUM",
        metric="产量",
        grouping=contracts.Grouping(field=field, order="ASC"),
    )
    right = wrong.model_copy(update={"grouping": contracts.Grouping(field=field)})
    generate = AsyncMock(side_effect=[(wrong, None), (right, None), (wrong, None), (wrong, None)])
    monkeypatch.setattr(planning, "generate", generate)
    assert asyncio.run(planning.decide("plan", job)) == right
    assert asyncio.run(planning.decide("plan", job)).decision == "CLARIFY"
    assert generate.await_count == 4


def test_rank_binding_requires_evidence_and_respects_explicit_no_rank():
    """
    限量提议不能覆盖普通合计。缺列、跨版本、未确认指标和旧回执分开处理。
    """
    field = contracts.Column(table="plant", column="name")
    proposal = contracts.Plan(
        decision="READY",
        binding="1",
        operation="SUM",
        metric="产量",
        grouping=contracts.Grouping(field=field, order="DESC", limit=3),
    )
    job = contracts.ModelJob(question="机组产量", model=model_config("OPENAI_CHAT_COMPLETIONS"))
    assert planning.bind_ranking(job, proposal) is proposal
    assert "ranking" not in contracts.QueryGoal(measure="产量").model_dump()
    job.goal = contracts.QueryGoal(measure="产量", ranking={"order": "NONE"})
    assert planning.bind_ranking(job, proposal).decision == "CLARIFY"
    total = proposal.model_copy(update={"grouping": None})
    assert planning.bind_ranking(job, total) is total
    job.goal = contracts.QueryGoal(
        measure="产量", dimension="机组", ranking={"order": "DESC", "limit": 3}
    )
    assert planning.bind_ranking(job, total).decision == "CLARIFY"
    job.evidence = [
        {"binding": "1", "metrics": [{"name": "产量"}]},
        {"binding": "2", "tables": {"plant": {"name": "机组"}}},
    ]
    assert planning.bind_ranking(job, proposal).decision == "NO_KNOWLEDGE"
    # 同版维度只形成待编译提议，不能借另一发布的字段。
    job.evidence[1]["binding"] = "1"
    assert planning.bind_ranking(job, proposal).decision == "READY"
    denied = contracts.Plan(decision="DENIED")
    assert planning.bind_ranking(job, denied) is denied


def test_supplement_can_complete_rank_without_creating_a_filter(monkeypatch):
    """
    只在明确排行补充时交出新完整目标。原问题的指标和维度要能逐字定位。
    """
    job = contracts.ContextJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        originalQuestion="按机组统计产量",
        clarification="确认方向和组数",
        question="从小到大取两组",
    )
    goal = contracts.QueryGoal(
        measure="产量",
        dimension="机组",
        ranking={"order": "ASC", "limit": 2},
    )
    reply = contracts.SupplementIntent(
        retrievalQuery="机组产量", edits=[], ambiguous=False, resolvesClarification=True, goal=goal
    )
    monkeypatch.setattr(understanding, "generate", AsyncMock(return_value=(reply, None)))
    result = asyncio.run(understanding.understand_question(job, amendment=True))
    assert result.goal == goal
    assert result.conditions == []
    assert result.resolvesClarification


@pytest.mark.parametrize("ambiguous", [True, False])
def test_group_coverage_needs_confirmation(monkeypatch, ambiguous):
    """
    独立全量说明与追加单个成员要分开，模型不明确时禁止转成单值筛选。
    """
    clause = "停机的也计入"
    question = "按区域统计设备数。" + clause
    job = contracts.ContextJob(model=model_config("OPENAI_CHAT_COMPLETIONS"), question=question)
    first = contracts.QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=question,
        goal={"dimension": "区域"},
        conditions=[{"phrase": clause, "mode": "INCLUDE", "value": "停机"}],
    )
    check = contracts.ReferenceScopeReview(ambiguous=ambiguous)
    generate = AsyncMock(return_value=(check, None))
    monkeypatch.setattr(understanding, "generate", generate)
    result = asyncio.run(understanding.verify_coverage(job, first, question.split("。")))
    if ambiguous:
        # 无证据时保留原始条件用于后续澄清。
        assert result.ambiguous and result.conditions == first.conditions
    else:
        assert result.goal.whole == clause and not result.conditions
    # 直接陈述全体时沿用原词，不再额外调用模型。
    whole = "所有工况"
    job.question = "按区域统计设备数，含" + whole
    first.conditions = [contracts.RequestedTerm(phrase="含" + whole, mode="INCLUDE", value=whole)]
    result = asyncio.run(understanding.verify_coverage(job, first, [job.question]))
    assert result.goal.whole == whole and result.conditions == first.conditions
    assert generate.await_count == 1


def test_coverage_uses_restored_clause_and_ignores_date_echo(monkeypatch, http):
    """
    首问把月份复述成条件且只抄了例子的名称，必须在恢复末句之后再确认覆盖范围。
    """
    question = "2026年8月按区域统计设备数。停机的也计入。"
    initial = contracts.QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=question,
        goal={"dimension": "区域"},
        conditions=[
            {"phrase": "2026年8月", "value": "2026年8月", "mode": "INCLUDE"},
            {"phrase": "停机", "value": "停机", "mode": "INCLUDE"},
        ],
    )
    checked = contracts.ReferenceScopeReview(ambiguous=False)
    generate = AsyncMock(side_effect=[(initial, None), (checked, None)])
    monkeypatch.setattr(understanding, "generate", generate)
    reply = http.post(
        "/internal/v1/query/intent",
        json={"model": model_config("OPENAI_CHAT_COMPLETIONS"), "question": question},
    ).json()
    assert reply["conditions"] == []
    assert reply["goal"]["whole"] == "停机的也计入"
    assert generate.await_count == 2


@pytest.mark.parametrize("corrected", [True, False])
def test_unquoted_field_and_code_share_the_original_retry(monkeypatch, corrected):
    """
    模型把历史中的列名和编码抄作条件时只纠正一次，仍无原文就暂停。
    """
    question = "改按产线汇总运行中的设备数量"
    job = contracts.ContextJob(model=model_config("OPENAI_CHAT_COMPLETIONS"), question=question)
    first = contracts.QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=question,
        ambiguous=False,
        conditions=[
            {"phrase": "运行中的设备", "field": "state", "value": "ACTIVE", "mode": "INCLUDE"}
        ],
    )
    second = first.model_copy(deep=True)
    if corrected:
        # 第二次只提供原话，实际数据库编码仍交给 Java 核准。
        second.conditions = [
            contracts.RequestedTerm(phrase=question, value="运行中", mode="INCLUDE")
        ]
    generate = AsyncMock(side_effect=[(first, None), (second, None)])
    monkeypatch.setattr(understanding, "generate", generate)
    result = asyncio.run(understanding.understand_question(job))
    assert generate.await_count == 2
    assert result.ambiguous is not corrected
    if corrected:
        assert result.conditions[0].value == "运行中" and result.conditions[0].field is None


def test_goal_keeps_dimension_separate_from_the_measure():
    """
    未从用户原话定位到的内容不影响其他已核对字段，分组属性可独立传给规划。
    """
    goal = contracts.QueryGoal(dimension="站点", measure="平均电费")
    question = "各站点平均每台设备用电多少度"
    assert understanding.grounded_goal(goal, question).model_dump() == {"dimension": "站点"}
    assert understanding.grounded_goal(None, question) is None
    assert understanding.grounded_goal(goal, "查询用电量") is None


@pytest.mark.parametrize("reply", ["区域", "车间", None, "ambiguous", "failure"])
def test_empty_value_needs_independent_group_confirmation(monkeypatch, http, reply):
    """
    重放含独立日期、分组字段和真实条件的回执。确认后仅移走缺值分组项。
    """
    question = "2026年11月运行中的设备，按区域汇总发电量，各区分别是多少度"
    first = contracts.QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=question,
        ambiguous=True,
        ambiguity="SCOPE",
        conditions=[
            {"field": "区域", "phrase": "按区域汇总", "mode": "INCLUDE"},
            {"value": "运行中", "phrase": "运行中的设备", "mode": "INCLUDE"},
        ],
    )
    check = contracts.ReferenceScopeReview(ambiguous=reply == "ambiguous", dimension=reply)
    second = ModelFailure("MODEL_FORMAT") if reply == "failure" else (check, None)
    generate = AsyncMock(side_effect=[(first, None), second])
    monkeypatch.setattr(understanding, "generate", generate)
    response = http.post(
        "/internal/v1/query/intent",
        json={"model": model_config("OPENAI_CHAT_COMPLETIONS"), "question": question},
    )
    assert response.status_code == 200
    result = response.json()
    assert generate.await_count == 2
    assert result["ambiguous"] is (reply != "区域")
    if reply == "区域":
        # 真实取值不随分组项消失。
        assert result["goal"] == {"dimension": "区域", "ranking": {"order": "NONE"}}
        assert [t["value"] for t in result["conditions"]] == ["运行中"]


@pytest.mark.parametrize(
    "change",
    [{"mode": "EXCLUDE"}, {"field": "产线"}, {"field": None}, {"action": "REMOVE"}],
)
def test_group_review_cannot_drop_unverified_terms(change):
    """
    排除、撤销和原话中不存在的维度不能被提升为分组。
    """
    term = contracts.RequestedTerm(field="区域", phrase="按区域汇总", mode="INCLUDE")
    job = contracts.ContextJob(model=model_config("OPENAI_CHAT_COMPLETIONS"), question=term.phrase)
    intent = contracts.Intent(
        retrievalQuery=term.phrase, conditions=[term.model_copy(update=change)]
    )
    assert asyncio.run(understanding.verify_group_role(job, intent, [term.phrase])) == intent


@pytest.mark.parametrize(
    ("selection", "change", "decision"),
    [
        ({"index": 1}, {}, "READY"),
        ({"index": 1}, {"metric": "入库净重"}, "NO_KNOWLEDGE"),
        ({"index": 1}, {"binding": "2"}, "NO_KNOWLEDGE"),
        ({"index": 1}, {"decision": "DENIED"}, "DENIED"),
        ({"index": 2}, {}, "NO_KNOWLEDGE"),
        ({"index": None}, {}, "NO_KNOWLEDGE"),
        ({"index": None, "ambiguous": True}, {}, "CLARIFY"),
    ],
)
def test_selects_basis_before_planning_same_unit_totals(monkeypatch, selection, change, decision):
    """
    同为千克的净值和调整前重量按含义选择，不能由首个命中、重复章节或模型自填名称替代。
    """
    measures = [
        {"name": "入库净重", "rule": "SUM(lots.net)", "metricRules": {"unit": "千克"}},
        {
            "name": "毛重",
            "rule": "SUM(lots.weight * lots.packs)",
            "metricRules": {"unit": "千克", "operation": "SUM_PRODUCT"},
        },
        {"name": "未确认的重量", "metricRules": None},
    ]
    evidence = {"binding": "1", "metrics": measures}
    job = contracts.ModelJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        question="各车间扣除损耗之前共有多少千克",
        goal={"qualifier": "扣除损耗之前"},
        evidence=[evidence, evidence],
    )
    proposal = contracts.Plan(decision="READY", metric="毛重", binding="1", operation="SUM_PRODUCT")
    generate = AsyncMock(
        side_effect=[
            (contracts.MetricChoice(**selection), None),
            (proposal.model_copy(update=change), None),
        ]
    )
    monkeypatch.setattr(planning, "generate", generate)
    result = asyncio.run(planning.decide("plan", job))
    assert result.decision == decision
    options = json.loads(generate.await_args_list[0].args[2])["choices"]
    assert [choice["name"] for choice in options] == ["入库净重", "毛重"]
    if selection.get("index") == 1:
        # 同一发布下的完整定义传入下一步规划。
        assert json.loads(generate.await_args.args[2])["selectedMetric"] == {
            **measures[1],
            "binding": "1",
        }
    else:
        assert generate.await_count == 1


@pytest.mark.parametrize("qualified", [True, False])
def test_complete_metric_and_member_outrank_short_name_and_foreign_key(monkeypatch, qualified):
    """
    计量短语有更完整的已发布指标，不能仅因状态或金额单位相同选择主表金额。
    """
    name = {"table": "areas", "column": "name"}
    foreign = {"table": "items", "column": "area_id"}
    detail = {"table": "items", "column": "fee"}
    total = {"table": "runs", "column": "fee"}
    raw = "冷藏仓"
    text = "2026年9月和2026年11月，冷藏仓的分拣费用分别是多少元？按已完成任务统计。"
    goal = {
        "measure": "费用",
        "qualifier": "按已完成任务统计" if qualified else None,
        "answer": {
            "mode": "DATA",
            "calculations": [],
            "requirement": {
                "kind": "MEASURE",
                "expression": "冷藏仓的分拣费用",
                "unit": "元",
                "numerator": "UNKNOWN",
                "denominator": "",
            },
        },
    }
    metrics = [
        {
            "name": label,
            "metricRules": {"operation": "SUM", "fields": [col], "unit": "元", "unitMode": "FIXED"},
        }
        for label, col in [("费用", total), ("分拣费用", detail)]
    ]
    snippet = {
        "binding": "1",
        "metrics": metrics,
        "tables": {"areas": {"name": "仓区名称"}, "items": {"area_id": "仓区编号"}},
        "semantic": {
            "version": 1,
            "concepts": [
                {
                    "id": "1",
                    "objectId": "2",
                    "revision": "4",
                    "kind": "COLUMN",
                    "label": "areas.name",
                    "businessName": "仓区名称",
                    "mappings": [{"code": "C", "meaning": "冷藏"}],
                }
            ],
        },
    }
    job = contracts.ModelJob(
        question=text,
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        goal=goal,
        requestedTerms=[{"phrase": text, "mode": "INCLUDE", "value": raw}],
        evidence=[snippet, snippet],
    )
    wrong = contracts.Plan(
        decision="READY",
        binding="1",
        operation="SUM",
        metric="费用",
        fields=[total],
        filters=[{"field": foreign, "value": "冷藏"}],
    )
    correct = contracts.Plan(
        decision="READY",
        binding="1",
        operation="SUM",
        metric="分拣费用",
        fields=[detail],
        filters=[{"field": name, "value": "C"}],
    )
    attempts = []

    async def generate(_model, _system, payload, schema):
        """
        第一份提议同时选错粒度与字段，第二份只能在原有预算内修正。
        """
        data = json.loads(payload)
        if schema is contracts.MetricChoice:
            # 同名短口径不能靠同一个固定状态重新取得优先级。
            assert [v["name"] for v in data["choices"]] == ["分拣费用"]
            return contracts.MetricChoice(index=0), None
        attempts.append(data)
        return (wrong if len(attempts) == 1 else correct), None

    monkeypatch.setattr(planning, "generate", generate)
    assert asyncio.run(planning.decide("plan", job)) == correct
    assert len(attempts) == 2
    assert attempts[0]["confirmedMembers"] == [
        {"binding": "1", "field": name, "value": "C", "mode": "INCLUDE"}
    ]
    assert attempts[0]["selectedMetric"]["name"] == "分拣费用"


def test_whole_scope_cannot_invent_members(monkeypatch):
    """
    分组列没有明确列举的成员时，生成的额外筛选只能走一次结构纠错。
    """
    field = contracts.Column(table="devices", column="zone")
    job = contracts.ModelJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        question="全部工况按区域统计设备数",
        goal={"dimension": "区域", "whole": "全部工况", "ranking": {"order": "NONE"}},
        requestedTerms=[],
    )
    valid = contracts.Plan(
        decision="READY", operation="COUNT_DISTINCT", grouping=contracts.Grouping(field=field)
    )
    wrong = valid.model_copy(
        update={"filters": [contracts.Condition(field=field, value="example")]}
    )
    generate = AsyncMock(side_effect=[(wrong, None), (valid, None)])
    monkeypatch.setattr(planning, "generate", generate)
    assert asyncio.run(planning.decide("plan", job)) == valid
    assert generate.await_count == 2


def test_counting_rule_cannot_confirm_coverage(monkeypatch):
    """
    完整计次说明不能被判断为举例，不用它删除尚待确认的范围。
    """
    clause = "多次出现也只算一项"
    question = "按设备统计维修记录。" + clause
    job = contracts.ContextJob(model=model_config("OPENAI_CHAT_COMPLETIONS"), question=question)
    first = contracts.QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=question,
        goal={"dimension": "设备"},
        conditions=[{"phrase": clause, "value": clause, "mode": "INCLUDE"}],
    )
    generate = AsyncMock()
    monkeypatch.setattr(understanding, "generate", generate)
    assert asyncio.run(understanding.verify_coverage(job, first, question.split("。"))) is first
    generate.assert_not_awaited()


def test_metric_selection_shares_the_plan_format_retry(monkeypatch):
    """
    限定口径选择格式出错时只纠正一次。已确认的指标选择不能被规划重试重新改写。
    """
    job = contracts.ModelJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        question="各车间扣除损耗之前共有多少千克",
        goal={"qualifier": "扣除损耗之前"},
        evidence=[{"binding": "1", "metrics": [{"name": "毛重", "metricRules": {"unit": "千克"}}]}],
    )
    chosen = (contracts.MetricChoice(index=0), None)
    plan = contracts.Plan(decision="READY", metric="毛重", binding="1", operation="SUM_PRODUCT")
    error = StructuredOutputError("MODEL_FORMAT")
    generate = AsyncMock(side_effect=[error, chosen, (plan, None), error, chosen, error])
    monkeypatch.setattr(planning, "generate", generate)
    assert asyncio.run(planning.decide("plan", job)) == plan
    with pytest.raises(ModelFailure):
        asyncio.run(planning.decide("plan", job))
    assert generate.await_count == 6


def test_qualified_measure_requires_source_text_and_authorized_evidence():
    """
    既不能将模型猜测的限定当成问句，也不能在缺少确认指标时拼装公式。
    """
    for qualifier in ("扣除损耗前", "扣除损耗后"):
        job = contracts.ModelJob(
            model=model_config("OPENAI_CHAT_COMPLETIONS"),
            question="扣除损耗前的重量",
            goal={"qualifier": qualifier},
        )
        assert asyncio.run(planning.decide("plan", job)).decision == "NO_KNOWLEDGE"


def model_config(kind: str, revision: str = "21") -> dict:
    """
    在当前测试进程构造合成模型配置。
    """
    return {
        "revisionId": revision,
        "protocol": kind,
        "endpoint": "https://provider.invalid/v1",
        "modelName": "model-fixture",
        "timeoutSeconds": 9,
        "apiKey": "secret-fixture-value",
    }


def index(binding: str = "11", revision: str = "21") -> dict:
    """
    向量索引都绑定各自的发布代次和摘要。
    """
    return {
        "binding": binding,
        "candidate": "35",
        "revision": "44",
        "fingerprint": "a" * 64,
        "collection": f"industry_{binding}",
        "fragments": [{"ordinal": 0, "digest": "b" * 64}],
        "embedding": model_config("OPENAI_EMBEDDINGS", revision),
    }


@pytest.fixture
def http(monkeypatch):
    """
    以 HTTP 测契约，将持久化调用交给专门的真实 Redis 测试。
    """
    app = FastAPI()
    app.include_router(api.router)

    async def run_step(_request, _job, invoke):
        """
        模拟当前请求已经获准登记，仍执行各实际接口逻辑。
        """
        return await invoke()

    app.dependency_overrides[api.verify_java] = lambda: None
    monkeypatch.setattr(api, "journal", run_step)
    return TestClient(app)


def test_validation_does_not_echo_credentials_and_request_body(http):
    """
    内部输入不合法时只返回可识别错误码。
    """
    response = http.post(
        "/internal/v1/query/model/plan",
        json={"model": model_config("OPENAI_EMBEDDINGS"), "question": "internal question"},
    )
    assert response.status_code == 422
    assert response.json() == {"code": "QUERY_INPUT_INVALID"}


def test_intent_uses_its_model_and_only_authorized_context(monkeypatch, http):
    """
    问题理解只发送原问题和同源历史，使用自己的模型修订。
    """
    result = {
        "retrievalQuery": "按线路查询妥投量，不统计已支付订单",
        "conditions": [
            {
                "phrase": "不统计已支付订单",
                "value": "已支付",
                "field": None,
                "mode": "EXCLUDE",
                "source": None,
                "action": None,
            }
        ],
        "ambiguous": False,
    }
    generate = AsyncMock(
        return_value=(
            contracts.QuestionIntent.model_validate({**result, "objectScope": "QUERY"}),
            None,
        )
    )
    monkeypatch.setattr(understanding, "generate", generate)
    context = {
        "question": "按线路呢？不统计已支付订单",
        "memory": {"recent": [{"question": "妥投量是多少？"}]},
    }
    job = {"model": model_config("OPENAI_CHAT_COMPLETIONS", "31"), **context}

    response = http.post("/internal/v1/query/intent", json=job)

    assert response.status_code == 200
    assert response.json() == {**result, "goal": {"ranking": {"order": "NONE"}}}
    config, prompt, data, schema = generate.await_args.args
    assert config.revision_id == "31"
    assert json.loads(data) == {**context, "clauses": ["按线路呢", "不统计已支付订单"]}
    assert schema is contracts.QuestionIntent
    assert "保留否定语义" in prompt
    assert "排除用 EXCLUDE" in prompt
    assert http.post("/internal/v1/query/intent", json={**job, "evidence": []}).status_code == 422
    generate.assert_awaited_once()


def test_intent_restores_a_uniquely_grounded_short_phrase():
    """
    短引文恢复完整原句，重复引文保留歧义而不猜实际句子。
    """
    original = "查订单金额，不要华东区，华南照常统计"
    condition = contracts.RequestedTerm(phrase="不要华东区", value="华东区", mode="EXCLUDE")
    intent = contracts.Intent(retrievalQuery="排除华东区", conditions=[condition], ambiguous=False)

    restored = understanding.restore_question_clauses(intent, [original])
    assert restored.conditions[0].phrase == original
    assert restored.conditions[0].mode == "EXCLUDE"
    uncertain = understanding.restore_question_clauses(intent, [original, "不要华东区，另外看库存"])
    assert uncertain.ambiguous is True


def test_repeated_value_in_two_sentences_needs_full_context():
    """
    不同句子内的同一站点应保留实际状态筛选；无法定位的短引文仍要求澄清。
    """
    clauses = ["西站的逐日能耗是多少", "仅看西站正常生产，排除检修"]
    terms = [
        contracts.RequestedTerm(phrase=clauses[0], value="西站", mode="INCLUDE"),
        contracts.RequestedTerm(phrase=clauses[1], value="正常生产", mode="INCLUDE"),
        contracts.RequestedTerm(phrase=clauses[1], value="检修", mode="EXCLUDE"),
    ]
    intent = contracts.Intent(retrievalQuery="西站能耗", conditions=terms, ambiguous=False)
    assert understanding.restore_question_clauses(intent, clauses) == intent
    short = terms[0].model_copy(update={"phrase": "西站"})
    unclear = intent.model_copy(update={"conditions": [short, *terms[1:]]})
    assert understanding.restore_question_clauses(unclear, clauses).ambiguous


def test_intent_discards_only_an_unspoken_dimension():
    """
    保留明确的区域取值及原句，去掉模型补出的维度名。
    """
    clause = "2026-11-20 装配区的净能耗是多少"
    term = contracts.RequestedTerm(phrase="装配区", value="装配区", field="区域", mode="INCLUDE")
    intent = contracts.Intent(retrievalQuery=clause, conditions=[term], ambiguous=False)

    restored = understanding.restore_question_clauses(intent, [clause])
    assert restored.ambiguous is False
    assert restored.conditions == [term.model_copy(update={"phrase": clause, "field": None})]

    explicit = "区域是装配区"
    assert understanding.restore_question_clauses(intent, [explicit]).conditions == [
        term.model_copy(update={"phrase": explicit})
    ]
    assert (
        understanding.restore_question_clauses(intent, ["冷却区的净能耗是多少"]).ambiguous is True
    )
    ambiguous = intent.model_copy(update={"ambiguous": True})
    assert understanding.restore_question_clauses(ambiguous, [clause]).ambiguous is True


@pytest.mark.parametrize("value", ["2026-11", "2026年11月"])
def test_detached_month_instruction_does_not_create_scope_ambiguity(value):
    """
    独立时间句只提供自然月，模型额外填入的字段名不应使占比原问重复澄清。
    """
    clause = "看2026年11月"
    term = contracts.RequestedTerm(phrase=clause, value=value, field="date", mode="INCLUDE")
    intent = contracts.Intent(retrievalQuery=clause, conditions=[term], ambiguous=False)
    result = understanding.restore_question_clauses(intent, ["所有任务中，延期的占几成", clause])
    assert not result.ambiguous and result.conditions == []
    assert not understanding.repeats_natural_month(term, "不" + clause)
    for change in ({"value": "2026-10"}, {"mode": "EXCLUDE"}, {"action": "REPLACE"}):
        # 冲突值、排除和显式编辑不能作为重复日期消去。
        assert not understanding.repeats_natural_month(term.model_copy(update=change), clause)


@pytest.mark.parametrize(
    ("phrase", "mode", "expected"),
    [
        ("2026年11月所有场站的用电量合计", "INCLUDE", "所有场站"),
        ("所有场站的用电量合计", "EXCLUDE", "所有"),
        ("不含所有场站的用电量合计", "INCLUDE", "所有"),
        ("所有场站的用电量分别是多少", "INCLUDE", "所有"),
    ],
)
def test_full_dimension_retains_literal_name_for_authoritative_check(phrase, mode, expected):
    """
    量词不能单独定位字段。只有同句明确要求合计才恢复原文供治理核对。
    """
    term = contracts.RequestedTerm(phrase=phrase, value="所有", mode=mode)
    intent = contracts.Intent(retrievalQuery=phrase, conditions=[term], ambiguous=False)
    restored = understanding.restore_question_clauses(intent, [phrase])
    assert restored.conditions[0].value == expected
    assert restored.conditions[0].phrase == phrase


def test_intent_keeps_natural_month_out_of_business_filters():
    """
    规范年月不阻断分组规划，同时保留明确的业务范围和歧义。
    """
    question = "2026 年 11 月，各设备组的停机时长从高到低列出，仅统计生产线甲"
    repeated_month = contracts.RequestedTerm(
        phrase="2026 年 11 月", value="2026-11", mode="INCLUDE"
    )
    business = contracts.RequestedTerm(phrase="仅统计生产线甲", value="生产线甲", mode="INCLUDE")
    intent = contracts.Intent(
        retrievalQuery=question, conditions=[repeated_month, business], ambiguous=False
    )

    restored = understanding.restore_question_clauses(intent, [question])
    assert restored.ambiguous is False
    assert restored.conditions == [business.model_copy(update={"phrase": question})]
    literal = repeated_month.model_copy(update={"phrase": question, "value": "2026 年 11 月"})
    assert (
        understanding.restore_question_clauses(
            intent.model_copy(update={"conditions": [literal, business]}), [question]
        ).conditions
        == restored.conditions
    )
    assert understanding.restore_question_clauses(
        intent.model_copy(update={"ambiguous": True}), [question]
    ).ambiguous


@pytest.mark.parametrize(
    "window",
    [
        "2026 年 3 月 2 日至 2026 年 3 月 8 日",
        "2026-03-02 至 2026-03-08",
        "2026年3月2日至8日",
        "2026年3月2日到8号",
        "3月2日到8日（2026年）",
    ],
)
def test_daily_range_is_not_an_equality_filter(window):
    """
    日期范围已在原问中，模型转写成规范日期也不能导致真实站点筛选被误判为歧义。
    """
    clause = f"{window}，北站每天的用电量是多少"
    dates = contracts.RequestedTerm(phrase=window, value="2026-03-02 至 2026-03-08", mode="INCLUDE")
    site = contracts.RequestedTerm(phrase="北站", value="北站", mode="INCLUDE")
    intent = contracts.Intent(retrievalQuery=clause, conditions=[dates, site], ambiguous=False)
    result = understanding.restore_question_clauses(intent, [clause])
    assert result.ambiguous is False
    assert result.conditions == [site.model_copy(update={"phrase": clause})]
    assert understanding.restore_question_clauses(
        intent.model_copy(update={"ambiguous": True}), [clause]
    ).ambiguous


@pytest.mark.parametrize(
    "change", [{"field": "报表期间"}, {"mode": "EXCLUDE"}, {"value": "2026-03-02 至 2026-03-09"}]
)
def test_keep_explicit_or_conflicting_range(change):
    """
    指定业务字段、排除条件和日期不一致时仍然要求正常的条件核验。
    """
    window = "2026-03-02 至 2026-03-08"
    term = contracts.RequestedTerm(phrase=window, value=window, mode="INCLUDE")
    intent = contracts.Intent(
        retrievalQuery=window, conditions=[term.model_copy(update=change)], ambiguous=False
    )
    assert understanding.restore_question_clauses(intent, [window]).conditions


@pytest.mark.parametrize(
    "text",
    [
        "2026-02-30 至 2026-03-02",
        "2026-03-02 至 2026-03-01",
        "排除 2026-03-02 至 2026-03-08",
        "2026年2月27日至29日",
        "2026年3月30日至2日",
        "2日至8日",
        "2026年3月2日至8台",
    ],
)
def test_invalid_or_negated_window_remains_in_scope(text):
    """
    无效日期、倒序日期或带否定上下文的窗口不能被当作单纯重复的时间轴。
    """
    term = contracts.RequestedTerm(phrase=text, value=text, mode="INCLUDE")
    assert not understanding.repeats_date_range(term, text)


@pytest.mark.parametrize(
    "order,limit,mode", [("ASC", None, "TREND"), ("DESC", None, "TREND_DESC"), ("DESC", 3, "RANGE")]
)
def test_calendar_order_and_rank_survive_resolution(http, monkeypatch, order, limit, mode):
    """
    借助内部规划与绑定接口验证同一日期的两种提法，日期顺序不改变状态和计数粒度。
    """
    day = {"table": "events", "column": "day"}
    key = {"table": "events", "column": "id"}
    state = {"table": "events", "column": "state"}
    direction = "故障数最高的三天" if limit else "按日期" + ("升序" if order == "ASC" else "倒序")
    question = "2026年10月12日至18日，按发生日期列出每天待处理的故障数，" + direction
    goal = {
        "measure": "故障数",
        "axis": "日期",
        "dimension": "发生日期",
        "ranking": {"order": order, "limit": limit},
        "answer": {"mode": "DATA", "calculations": []},
    }
    terms = [{"phrase": question, "value": "待处理", "mode": "INCLUDE"}]
    rule = {"operation": "COUNT_DISTINCT", "fields": [key], "dateField": day}
    # 同一个发布给出业务日、状态字典及去重计数列。
    snippet = {
        "binding": "1",
        "tables": {"events": {"day": "发生日期", "id": "编号", "state": "状态"}},
        "metrics": [{"name": "故障数", "metricRules": rule}],
        "semantic": {
            "version": 1,
            "concepts": [
                {
                    "kind": "COLUMN",
                    "objectId": "8",
                    "revision": "1",
                    "id": "1",
                    "label": "events.day",
                    "businessName": "发生日期",
                },
                {
                    "kind": "COLUMN",
                    "objectId": "8",
                    "revision": "1",
                    "id": "2",
                    "label": "events.state",
                    "mappings": [{"code": "PENDING", "meaning": "待处理"}],
                },
            ],
        },
    }
    plan = contracts.Plan(
        decision="READY",
        binding="1",
        operation="COUNT_DISTINCT",
        metric="故障数",
        fields=[key],
        filters=[{"field": state, "value": "PENDING"}],
        time={"field": day, "mode": "RANGE"},
        grouping={"field": day, "order": order},
    )
    monkeypatch.setattr(planning, "generate", AsyncMock(return_value=(plan, None)))
    job = {
        "model": model_config("OPENAI_CHAT_COMPLETIONS"),
        "question": question,
        "goal": goal,
        "requestedTerms": terms,
        "evidence": [snippet],
    }
    draft = http.post("/internal/v1/query/model/plan", json=job).json()
    assert draft.get("decision") == "READY", draft
    if not limit:
        # 另一个发布的同名日期不能消解本次排序，当前版缺少日期定义时须停下。
        other = {**snippet, "binding": "2"}
        incomplete = {**snippet, "metrics": [{"name": "故障数"}]}
        ambiguous = contracts.ModelJob.model_validate({**job, "evidence": [incomplete, other]})
        assert planning.bind_ranking(ambiguous, plan).decision == "CLARIFY"
    context = {
        "question": question,
        "memory": {"timeAnchor": "2026-11-22T00:00:00Z", "recent": [], "earlier": []},
    }
    body = {
        "context": context,
        "frame": http.post("/internal/v1/query/frame", json=context).json(),
        "draft": draft,
        "intent": {"goal": goal, "conditions": terms, "retrievalQuery": question},
        "evidence": [{"snippet": snippet, "fields": {"1": day, "2": state}, "dates": [day]}],
    }
    result = http.post("/internal/v1/query/resolve", json=body).json()
    assert result["action"] == "READY"
    bound = result["plan"]
    assert bound["time"]["mode"] == mode
    assert (bound["time"]["start"], bound["time"]["end"]) == ("2026-10-12", "2026-10-18")
    assert bound["filters"][0]["value"] == "PENDING" and bound["fields"] == [key]
    assert bound.get("grouping") == ({"field": day, "order": order, "limit": 3} if limit else None)


@pytest.mark.parametrize("mode", ["RANGE", "TREND"])
def test_daily_plan_uses_one_date_axis(monkeypatch, mode):
    """
    逐日统计只保留一个日期轴。排序取前几组、倒序和其他分组仍交给原校验。
    """
    day = contracts.Column(table="runs", column="day")
    site = contracts.Column(table="runs", column="station")
    job = contracts.ModelJob.model_validate(
        {"model": model_config("OPENAI_CHAT_COMPLETIONS"), "question": "按天查询北站用电量"}
    )
    plan = contracts.Plan(
        decision="READY",
        operation="SUM",
        fields=[contracts.Column(table="runs", column="amount")],
        filters=[contracts.Condition(field=site, value="北站")],
        time=contracts.TimeSelection(field=day, mode=mode, start="2026-03-02", end="2026-03-08"),
        grouping=contracts.Grouping(field=day, order="ASC"),
    )
    generate = AsyncMock(return_value=(plan, None))
    monkeypatch.setattr(planning, "generate", generate)
    actual = asyncio.run(planning.decide("plan", job))
    assert actual.grouping is None
    assert actual.time.mode == "TREND"
    assert actual.filters == plan.filters
    assert planning.normalize_daily_axis(plan, "北站用电量合计") == plan
    for change in ({"limit": 3}, {"order": "DESC"}, {"field": site}):
        # 不同维度、排序或行数上限不能被静默删除。
        original = plan.model_copy(update={"grouping": plan.grouping.model_copy(update=change)})
        generate.return_value = (original, None)
        assert asyncio.run(planning.decide("plan", job)) == original


@pytest.mark.parametrize(
    "operation", ["SUM_PRODUCT", "SUM_PER_DISTINCT", "SUM_RATIO", "COUNT_SHARE"]
)
def test_confirmed_calculation_preserves_order_and_daily_scope(operation):
    """
    计划只携带运算类型和有序列，日期去重不改变公式输入或新增全局条件。
    """
    day = contracts.Column(table="runs", column="day")
    # 使用工序数据验证列顺序和较长的复合单位。
    inputs = {
        "SUM_PRODUCT": ("power", "duration", "千瓦时"),
        "SUM_PER_DISTINCT": ("duration", "job", "分钟/生产任务"),
        "SUM_RATIO": ("energy", "output", "千瓦时/吨"),
        "COUNT_SHARE": ("job", "state", "%"),
    }
    first, second, unit = inputs[operation]
    fields = [contracts.Column(table="runs", column=name) for name in (first, second)]
    plan = contracts.Plan(
        decision="READY",
        operation=operation,
        metric="工序指标",
        unit=unit,
        fields=fields,
        time=contracts.TimeSelection(field=day, mode="RANGE", start="2026-03-02", end="2026-03-08"),
        grouping=contracts.Grouping(field=day),
    )
    actual = planning.normalize_daily_axis(
        contracts.Plan.model_validate_json(plan.model_dump_json()), "按天查询工序指标"
    )
    assert actual.fields == fields and actual.operation == operation and actual.unit == unit
    assert actual.filters == [] and actual.time.mode == "TREND" and actual.grouping is None


@pytest.mark.parametrize(
    "payload",
    [
        {"operation": "SUM(a*b)"},
        {"operation": "AVG"},
        {"sql": "SELECT 1"},
        {"operation": "COUNT_SHARE", "subsetValue": "X"},
    ],
)
def test_plan_rejects_model_formulas_and_subset_overrides(payload):
    """
    不允许模型自带公式、SQL 或分子取值绕过已发布定义。
    """
    with pytest.raises(ValidationError):
        contracts.Plan.model_validate({"decision": "READY", **payload})


def test_plan_preserves_legacy_receipt_when_grouping_is_absent():
    """
    历史计划序列化保持原样，新计划输出明确的分组与名次上限。
    """
    original = contracts.Plan(decision="READY")
    assert "grouping" not in original.model_dump()
    grouped = contracts.Plan(
        decision="READY",
        grouping=contracts.Grouping(
            field=contracts.Column(table="runs", column="station"), order="DESC", limit=5
        ),
    )
    assert grouped.model_dump()["grouping"] == {
        "field": {"table": "runs", "column": "station"},
        "order": "DESC",
        "limit": 5,
    }


@pytest.mark.parametrize("change", [{"mode": "EXCLUDE"}, {"field": "账期"}, {"value": "2026-10"}])
def test_intent_does_not_drop_other_types_of_month_conditions(change):
    """
    排除、指定业务列和与原话冲突的年月继续接受原先的范围核对。
    """
    clause = "2026 年 11 月"
    term = contracts.RequestedTerm(phrase=clause, value="2026-11", mode="INCLUDE").model_copy(
        update=change
    )
    intent = contracts.Intent(retrievalQuery=clause, conditions=[term], ambiguous=False)
    assert understanding.restore_question_clauses(intent, [clause]).ambiguous is True


@pytest.mark.parametrize("value", ["库存不足", "原料不足"])
def test_intent_preserves_scope_in_different_domains(value):
    """
    恢复原话时，同一类业务状态不会因为行业名称翻转方向。
    """
    for phrase, mode in ((f"列出{value}的记录", "INCLUDE"), (f"排除{value}的记录", "EXCLUDE")):
        # 方向和完整状态在模型回包中已有明确原话证据。
        term = contracts.RequestedTerm(phrase=value, value=value, mode=mode)
        intent = contracts.Intent(retrievalQuery=phrase, conditions=[term], ambiguous=False)
        assert understanding.restore_question_clauses(intent, [phrase]).conditions == [
            term.model_copy(update={"phrase": phrase}),
        ]


@pytest.mark.parametrize("ambiguous", [False, True])
@pytest.mark.parametrize(
    ("field", "ending"),
    [(None, ""), ("channel_code", ""), ("channel_code", "？"), ("channel_code", "？用图展示。")],
)
def test_intent_ignores_old_parameter_echo_without_clearing_other_ambiguity(
    ambiguous, field, ending
):
    """
    历史参数复述不参与新原话校验，独立歧义和明确的新筛选仍保留。
    """
    clause = "同一个渠道，查逐日总量，排除退款"
    echo = contracts.RequestedTerm(phrase=clause + ending, value="WEB", mode="INCLUDE", field=field)
    requested = contracts.RequestedTerm(phrase=clause, value="退款", mode="EXCLUDE")
    memory = {
        "recent": [{"plan": {"filters": [{"value": "WEB", "field": {"column": "channel_code"}}]}}]
    }
    intent = contracts.Intent(
        retrievalQuery=clause,
        conditions=[echo, requested],
        scopeReference="渠道",
        ambiguous=ambiguous,
        ambiguity="SCOPE" if ambiguous else None,
    )
    clauses = [clause, "用图展示"] if "用图展示" in ending else [clause]
    restored = understanding.restore_question_clauses(intent, clauses, memory)
    assert restored.conditions == [requested]
    assert restored.ambiguous is ambiguous
    assert restored.ambiguity == intent.ambiguity
    assert understanding.restore_question_clauses(intent, [clause]).ambiguous is True


@pytest.mark.parametrize("other_ambiguity", [False, True])
@pytest.mark.parametrize("field", [None, "渠道"])
@pytest.mark.parametrize("value", [None, "渠道", "同一个渠道"])
def test_reference_placeholder_is_reviewed_separately_from_other_scope(
    monkeypatch, http, other_ambiguity, field, value
):
    """
    模型回显维度、独立指代短语或空值时，复核仍区分回指缺值和其他歧义。
    """
    question = "同一个渠道，查这几天总量"
    if other_ambiguity:
        question += "，只看白班或夜班"
    first = contracts.QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=question,
        conditions=[
            contracts.RequestedTerm(
                phrase=question if value == "渠道" else "同一个渠道",
                value=value,
                mode="INCLUDE",
                field=field,
            )
        ],
        scopeReference="渠道",
        ambiguous=True,
        ambiguity="SCOPE",
    )
    review = contracts.ReferenceScopeReview(ambiguous=other_ambiguity)
    generate = AsyncMock(side_effect=[(first, None), (review, None)])
    monkeypatch.setattr(understanding, "generate", generate)
    response = http.post(
        "/internal/v1/query/intent",
        json={"model": model_config("OPENAI_CHAT_COMPLETIONS"), "question": question},
    )
    assert response.status_code == 200
    assert response.json()["scopeReference"] == "渠道"
    assert response.json()["conditions"] == []
    assert response.json()["ambiguous"] is other_ambiguity
    assert generate.await_count == 2
    _, _, payload, _ = generate.await_args.args
    assert json.loads(payload)["question"] == question.split("，", 1)[1]


@pytest.mark.parametrize("phrase", ["排除同一个渠道", "同一个渠道或其他范围", "非同一个渠道"])
def test_incomplete_filter_is_not_a_standalone_reference(phrase):
    """
    否定、组合或只截取其中一段时，缺值条件仍需用户澄清。
    """
    term = contracts.RequestedTerm(phrase="同一个渠道", value=None, mode="INCLUDE")
    intent = contracts.Intent(
        retrievalQuery=phrase, conditions=[term], scopeReference="渠道", ambiguous=False
    )
    restored = understanding.restore_question_clauses(intent, [phrase])
    assert restored.ambiguous
    assert restored.conditions == [term]


@pytest.mark.parametrize("corrected", [True, False])
def test_history_column_is_not_a_verbatim_reference(monkeypatch, corrected):
    """
    物理列名只能用作历史输入，原文没有该回指时在一次纠错后保留新值或澄清。
    """
    question = "其他条件不变，区域改为北区"
    job = contracts.ContextJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        question=question,
        memory={"recent": [{"requestId": "previous"}]},
    )
    first = contracts.QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=question,
        scopeReference="zone_id",
        ambiguous=False,
        conditions=[{"phrase": question, "field": "区域", "value": "北区", "mode": "INCLUDE"}],
    )
    second = first.model_copy(update={"scopeReference": "区域"}) if corrected else first
    generate = AsyncMock(side_effect=[(first, None), (second, None)])
    monkeypatch.setattr(understanding, "generate", generate)
    result = asyncio.run(understanding.understand_question(job))
    assert generate.await_count == 2
    assert result.scopeReference is None and result.ambiguous is not corrected
    assert result.conditions[0].value == "北区"


def test_unresolved_history_edit_never_inherits_an_unquoted_column():
    """
    撤销操作没有可靠的当前值时保留澄清，明示沿用其他维度的请求仍可核验。
    """
    question = "沿用区域，班组改成甲班"
    intent = contracts.Intent(
        retrievalQuery=question,
        scopeReference="区域",
        ambiguous=False,
        conditions=[{"phrase": question, "field": "班组", "value": "甲班", "mode": "INCLUDE"}],
    )
    assert understanding.reconcile_reference(intent, question) is intent
    invalid = intent.model_copy(update={"scopeReference": "shift_id", "ambiguous": True})
    result = understanding.reconcile_reference(invalid, "撤销班组限制")
    assert result.scopeReference is None and result.ambiguous and result.ambiguity == "SCOPE"


@pytest.mark.parametrize("remove", [False, True])
def test_filter_only_history_never_exposes_physical_codes(monkeypatch, remove):
    """
    解释追问时只展示先前业务决定，新增和撤销都要定位到原句。
    """
    question = "撤销区域限制" if remove else "区域改为北区"
    memory = {
        "recent": [
            {
                "question": "统计各班次产量",
                "plan": {
                    "metric": "产量",
                    "fields": [{"column": "private_col"}],
                    "filters": [{"value": "private_code"}],
                    "time": {"field": {"column": "private_day"}, "start": "2026-01-01"},
                },
            }
        ]
    }
    job = contracts.ContextJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"), question=question, memory=memory
    )
    term = {"phrase": question, "field": "区域"}
    term.update({"action": "REMOVE"} if remove else {"value": "北区", "mode": "INCLUDE"})
    intent = contracts.QuestionIntent(
        objectScope="QUERY",
        goal={"filterOnly": True},
        conditions=[term],
        retrievalQuery=question,
        ambiguous=False,
    )
    generate = AsyncMock(return_value=(intent, None))
    monkeypatch.setattr(understanding, "generate", generate)
    result = asyncio.run(understanding.understand_question(job))
    assert result.goal.filterOnly and not result.ambiguous
    assert result.conditions[0].action == ("REMOVE" if remove else None)
    assert "private_" not in generate.await_args.args[2]
    assert job.memory["recent"][0]["plan"]["filters"][0]["value"] == "private_code"
    assert understanding.filter_change(intent, ["另一个维度"]).ambiguous


def test_inherited_measure_is_not_a_second_change():
    """
    保留已确认的相同指标只需变更新值，不接受不同指标被当作回指。
    """
    clause = "改为北区"
    intent = contracts.QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=clause,
        ambiguous=False,
        goal={"measure": "能耗", "filterOnly": True},
        conditions=[{"phrase": clause, "value": "北区", "mode": "INCLUDE", "field": "区域"}],
    )
    edited = understanding.filter_change(intent, [clause], {"metric": "能耗"})
    assert not edited.ambiguous and edited.conditions[0].field is None
    assert understanding.filter_change(intent, [clause], {"metric": "销量"}).ambiguous


@pytest.mark.parametrize("relation", ["EQUAL", "EXCLUDE", "COMPOUND", "UNKNOWN"])
def test_operand_recovery_requires_exact_positive_status(monkeypatch, relation):
    """
    原文和单状态关系缺一不可，不能用一个状态替代多个或否定。
    """
    question = "全部事件里，完成的比例是多少"
    job = contracts.ContextJob(model=model_config("OPENAI_CHAT_COMPLETIONS"), question=question)
    intent = contracts.Intent(
        retrievalQuery=question, conditions=[], goal={"measure": "完成的比例", "whole": "全部事件"}
    )
    role = contracts.ShareOperand(before="", state="完成", after="的比例", relation=relation)
    monkeypatch.setattr(understanding, "generate", AsyncMock(return_value=(role, None)))
    result = asyncio.run(understanding.confirm_operands(job, intent))
    assert result.goal.subset == ("完成" if relation == "EQUAL" else None)


def test_scope_edit_recovery_uses_only_current_turn(monkeypatch):
    """
    上下文只决定沿用什么。原文撤销动作独立定位，旧列名不得触发重复澄清。
    """
    question = "撤销分区限制，其他条件保持不变"
    job = contracts.ContextJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        question=question,
        memory={"recent": [{"plan": {"metric": "产量"}}]},
    )
    draft = contracts.QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=question,
        goal={"measure": "产量", "filterOnly": True},
        conditions=[],
        scopeReference="分区",
    )
    edit = contracts.SupplementIntent(
        retrievalQuery=question,
        ambiguous=False,
        edits=[{"segment": 1, "action": "REMOVE", "field": "分区"}],
    )
    generate = AsyncMock(return_value=(edit, None))
    monkeypatch.setattr(understanding, "generate", generate)
    result = asyncio.run(understanding.verified_filter_change(job, draft, [question]))
    assert not result.ambiguous and not result.scopeReference
    assert result.conditions[0].action == "REMOVE" and result.conditions[0].field == "分区"
    assert "memory" not in json.loads(generate.await_args.args[2])


def test_unique_group_binding_is_passed_to_planning(monkeypatch):
    """
    规划若提出其他层级须纠正一次，不能静默换成任意属性。
    """
    field = contracts.Column(table="devices", column="name")
    job = contracts.ModelJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        question="按设备统计",
        evidence=[{"binding": "1", "groupFields": [field.model_dump()]}],
        goal={"dimension": "设备"},
    )
    valid = contracts.Plan(
        decision="READY", operation="SUM", grouping=contracts.Grouping(field=field)
    )
    wrong = valid.model_copy(update={"grouping": None})
    generate = AsyncMock(side_effect=[(wrong, None), (valid, None)])
    monkeypatch.setattr(planning, "generate", generate)
    assert asyncio.run(planning.decide("plan", job)) == valid
    assert json.loads(generate.await_args.args[2])["confirmedGroup"] == field.model_dump()
    assert generate.await_count == 2


def test_average_preserves_scoped_condition_without_inventing_share():
    """
    分母对象带有状态限制时，平均值不能产生重复的占比条件。
    """
    phrase = "平均每条已归档记录的耗时"
    intent = contracts.Intent(
        retrievalQuery=phrase,
        goal={"subset": "已归档记录"},
        conditions=[{"phrase": phrase, "value": "已归档", "mode": "INCLUDE"}],
    )
    hint = calculation_hint(phrase)
    average = understanding.separate_share_operands(intent, hint)
    assert average.goal.subset is None and average.conditions == intent.conditions
    missing = intent.model_copy(update={"conditions": []})
    located = understanding.separate_share_operands(missing, hint)
    assert located.goal.subset is None
    restored = understanding.restore_question_clauses(located, [phrase])
    assert restored.conditions == [
        contracts.RequestedTerm(phrase=phrase, value="已归档记录", mode="INCLUDE")
    ]
    assert understanding.restore_question_clauses(located, ["不相关的内容"]).ambiguous
    # 存在独立分母时不能把分子提升为公共条件。
    ratio = missing.model_copy(
        update={"goal": contracts.QueryGoal(subset="已归档记录", population="全部记录")}
    )
    assert understanding.separate_share_operands(ratio, hint).goal.subset == "已归档记录"


def test_average_role_survives_month_cleanup(monkeypatch):
    """
    同一回执中的月份被去重后，平均值对象仍保留绑定所需的状态。
    """
    question = "2026年8月各区域平均每条已归档记录的耗时"
    raw = contracts.QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=question,
        ambiguous=False,
        goal={"dimension": "区域", "subset": "已归档记录"},
        conditions=[{"phrase": "2026年8月", "value": "2026年8月", "mode": "INCLUDE"}],
    )
    job = contracts.ContextJob(model=model_config("OPENAI_CHAT_COMPLETIONS"), question=question)
    monkeypatch.setattr(understanding, "generate", AsyncMock(return_value=(raw, None)))
    result = asyncio.run(understanding.understand_question(job))
    assert result.goal.subset is None
    assert result.conditions == [
        contracts.RequestedTerm(phrase=question, value="已归档记录", mode="INCLUDE")
    ]


def test_role_bound_population_is_not_a_global_filter():
    """
    非固定句式也只能在分子使用状态，保留其他独立筛选。
    """
    intent = contracts.Intent(
        retrievalQuery="有效完成率",
        goal={"population": "全部任务", "subset": "有效完成"},
        conditions=[
            {"phrase": word, "value": word, "mode": "INCLUDE"}
            for word in ["全部任务", "有效完成", "北区"]
        ],
    )
    result = understanding.separate_share_operands(intent, None)
    assert [term.value for term in result.conditions] == ["北区"]


def test_restatement_keeps_explicit_value_without_inventing_a_history_reference():
    """
    完整重述含明确业务值，不能再添加原话没有提到的历史维度。
    """
    clause = "2026-11-17 至 2026-11-20，装配区每天的净能耗是多少"
    term = contracts.RequestedTerm(phrase=clause, value="装配区", mode="INCLUDE")
    intent = contracts.Intent(
        retrievalQuery=clause, conditions=[term], scopeReference="区域", ambiguous=False
    )
    restored = understanding.restore_question_clauses(intent, [clause])
    assert restored.scopeReference is None
    assert restored.conditions == [term]
    # 额外提到沿用条件时不能消除需要核实的指代。
    assert understanding.restore_question_clauses(intent, ["其他条件不变", clause]) == intent


def test_reference_name_as_explicit_value_in_another_clause_is_preserved():
    """
    回指维度与另一句的字面取值同名时，仍保留用户明确提出的筛选。
    """
    clause = "只查名为“渠道”的活动"
    term = contracts.RequestedTerm(phrase=clause, value="渠道", mode="INCLUDE")
    intent = contracts.Intent(
        retrievalQuery="沿用同一个渠道。" + clause,
        conditions=[term],
        scopeReference="渠道",
        ambiguous=False,
    )
    assert understanding.restore_question_clauses(
        intent, ["沿用同一个渠道", clause]
    ).conditions == [term]


@pytest.mark.parametrize("ambiguity", [None, "METRIC"])
def test_ungrounded_condition_blocks_reference_review(monkeypatch, http, ambiguity):
    """
    新筛选无法唯一定位时暂停，并保留本来就存在的指标缺失原因。
    """
    question = "同一个渠道，总量呢？排除退款。排除退款。"
    term = contracts.RequestedTerm(phrase="排除退款", value="退款", mode="EXCLUDE")
    first = contracts.QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=question,
        conditions=[term],
        scopeReference="渠道",
        ambiguous=ambiguity is not None,
        ambiguity=ambiguity,
    )
    generate = AsyncMock(
        side_effect=[(first, None), (contracts.ReferenceScopeReview(ambiguous=False), None)]
    )
    monkeypatch.setattr(understanding, "generate", generate)
    response = http.post(
        "/internal/v1/query/intent",
        json={"model": model_config("OPENAI_CHAT_COMPLETIONS"), "question": question},
    )
    assert response.status_code == 200
    assert response.json()["ambiguous"] is True
    assert response.json()["ambiguity"] == (ambiguity or "SCOPE")
    assert generate.await_count == 1


def test_reference_review_checks_new_conditions_after_an_old_echo_is_removed(monkeypatch, http):
    """
    历史编码复述被移除后，额外筛选仍须覆盖原问，不能仅靠回指证据继续。
    """
    question = "同一个渠道，查总量，只统计白班"
    memory = {"recent": [{"plan": {"filters": [{"value": "WEB"}]}}]}
    echo = contracts.RequestedTerm(phrase=question, value="WEB", mode="INCLUDE")
    first = contracts.QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=question,
        conditions=[echo],
        scopeReference="渠道",
        ambiguous=False,
    )
    generate = AsyncMock(
        side_effect=[(first, None), (contracts.ReferenceScopeReview(ambiguous=True), None)]
    )
    monkeypatch.setattr(understanding, "generate", generate)
    response = http.post(
        "/internal/v1/query/intent",
        json={
            "model": model_config("OPENAI_CHAT_COMPLETIONS"),
            "question": question,
            "memory": memory,
        },
    )
    assert response.status_code == 200
    assert response.json()["conditions"] == []
    assert response.json()["ambiguous"] is True
    _, _, payload, _ = generate.await_args.args
    assert json.loads(payload)["conditions"] == []


@pytest.mark.parametrize("metric", ["净销量", "设备利用率"])
def test_intent_does_not_rewrite_confirmed_rank_evidence(metric):
    """
    恢复原话后，预计算档位是否存在交给当前发布依据验证。
    """
    clause = f"上个月{metric}前十的记录有哪些"
    term = contracts.RequestedTerm(phrase=clause, value="前十", field=metric, mode="INCLUDE")
    intent = contracts.Intent(retrievalQuery=clause, conditions=[term], ambiguous=False)

    result = understanding.restore_question_clauses(intent, [clause])
    assert result.conditions == [term]

    unrelated = term.model_copy(update={"field": "未出现的字段"})
    unverified = intent.model_copy(update={"conditions": [unrelated]})
    assert understanding.restore_question_clauses(unverified, [clause]).conditions == [
        unrelated.model_copy(update={"field": None}),
    ]


def test_intent_receipt_reference_keeps_original_fingerprint():
    """
    回读身份不含凭据，仍匹配首次派发的检查点指纹。
    """
    model = model_config("OPENAI_CHAT_COMPLETIONS", "31")
    dispatch = {"model": model, "question": "妥投量是多少？"}
    reference = {
        key: value for key, value in model.items() if key not in {"apiKey", "timeoutSeconds"}
    }
    lookup = {**dispatch, "model": reference}
    assert stable(jsonable_encoder(contracts.ContextJob.model_validate(dispatch))) == stable(
        jsonable_encoder(contracts.ContextJob.model_validate(lookup))
    )
    with pytest.raises(ModelFailure, match="MODEL_CONFIGURATION_UNAVAILABLE"):
        asyncio.run(understanding.understand_question(contracts.ContextJob.model_validate(lookup)))


def test_supplement_preserves_edit_and_full_list_context(monkeypatch, http):
    """
    补充理解允许明确编辑动作，列表否定保留在同一原句。
    """
    question = "在原范围上再排除下列状态：\n已退款，已取消"
    result = {
        "retrievalQuery": "原范围排除退款和取消订单",
        "edits": [
            {
                "segment": 1,
                "value": "已退款",
                "mode": "EXCLUDE",
                "action": "APPEND",
            }
        ],
        "ambiguous": False,
    }
    generate = AsyncMock(return_value=(contracts.SupplementIntent.model_validate(result), None))
    monkeypatch.setattr(understanding, "generate", generate)
    response = http.post(
        "/internal/v1/query/intent",
        json={"model": model_config("OPENAI_CHAT_COMPLETIONS"), "question": question},
        headers={"x-query-step": "supplement-scope-clarified"},
    )
    assert response.status_code == 200
    assert response.json()["conditions"][0]["action"] == "APPEND"
    assert response.json()["conditions"][0]["through"] == "在原范围上再排除下列状态：\n已退款"
    assert response.json()["conditions"][0]["phrase"] == question
    assert response.json()["ambiguous"] is False
    _, prompt, data, _ = generate.await_args.args
    assert [item["segment"] for item in json.loads(data)["segments"]] == [1, 2]
    assert all(action in prompt for action in ("APPEND", "REPLACE", "REMOVE"))


@pytest.mark.parametrize(("dimension", "value"), [("产品", "原味燕麦奶"), ("班次", "夜班")])
def test_clarification_is_context_for_a_value_without_a_field(monkeypatch, http, dimension, value):
    """
    不同业务维度的短答共用澄清协议，实际条件仍来自答复原文。
    """
    clarification = f"请补充要查询的{dimension}。"
    model = model_config("OPENAI_CHAT_COMPLETIONS")
    result = contracts.SupplementIntent.model_validate(
        {
            "retrievalQuery": value,
            "edits": [{"segment": 1, "value": value, "mode": "INCLUDE", "action": "APPEND"}],
            "ambiguous": False,
            "resolvesClarification": True,
        }
    )
    generate = AsyncMock(return_value=(result, None))
    monkeypatch.setattr(understanding, "generate", generate)
    response = http.post(
        "/internal/v1/query/intent",
        json={
            "model": model,
            "question": value,
            "clarification": clarification,
            "originalQuestion": f"沿用同一个{dimension}，查这周总量。",
        },
        headers={"x-query-step": "supplement-scope-clarified"},
    )
    assert response.status_code == 200
    assert response.json()["resolvesClarification"] is True
    term = response.json()["conditions"][0]
    assert term["field"] is None and term["value"] == term["through"] == value
    _, _, payload, _ = generate.await_args.args
    assert json.loads(payload)["clarification"] == clarification
    assert dimension in json.loads(payload)["originalQuestion"]
    assert (
        "clarification"
        not in contracts.ContextJob.model_validate({"model": model, "question": value}).model_dump()
    )


def test_supplement_retries_bad_format_and_binds_repeated_edits(monkeypatch, http):
    """
    格式错误后重提取一次，各次编辑按原话位置生成前缀。
    """
    text = "改成只统计未支付，再撤销支付状态限制，再改成只统计未支付，最后排除已退款"
    replace = {"action": "REPLACE", "value": "未支付", "mode": "INCLUDE"}
    reply = contracts.SupplementIntent.model_validate(
        {
            "retrievalQuery": "未支付且排除退款",
            "ambiguous": False,
            "edits": [
                {"segment": 3, **replace},
                {"segment": 1, **replace},
                {"segment": 2, "action": "REMOVE", "field": "支付状态"},
                {"segment": 4, "action": "APPEND", "value": "已退款", "mode": "EXCLUDE"},
            ],
        }
    )
    generate = AsyncMock(side_effect=[ModelFailure("MODEL_FORMAT"), (reply, None)])
    monkeypatch.setattr(understanding, "generate", generate)
    response = http.post(
        "/internal/v1/query/intent",
        json={"model": model_config("OPENAI_CHAT_COMPLETIONS"), "question": text},
        headers={"x-query-step": "supplement-scope-clarified"},
    )
    assert response.status_code == 200
    terms = response.json()["conditions"]
    assert generate.await_count == 2
    assert [term["action"] for term in terms] == ["REPLACE", "REMOVE", "REPLACE", "APPEND"]
    assert terms[0]["through"] == "改成只统计未支付"
    assert terms[2]["through"] == "改成只统计未支付，再撤销支付状态限制，再改成只统计未支付"
    assert all(term["phrase"] == text for term in terms)


def test_history_summary_keeps_provenance_and_uses_own_scope(monkeypatch, http):
    """
    摘要只返回实际旧轮次来源，独立模型用量归属本次请求。
    """
    query_id = "c39611fa-8f66-44f3-aee3-fcdb964cea8f"
    old_id = "77c7aafb-c039-491c-a628-557d0a5ec09c"
    summary = {"requestIds": [old_id]}

    async def selected(config, prompt, data, schema):
        """
        向提供方发送已获准的旧计划及近期比较资料。
        """
        assert model_receipts._scope.get() == model_receipts.CallScope(
            "QUERY", "history-summary", query_id
        )
        assert config.revision_id == "75"
        assert "近期计划只用于核对" in prompt
        assert "secret-fixture-value" not in data
        assert json.loads(data)["memory"]["earlier"][0]["requestId"] == old_id
        return schema.model_validate(summary), None

    generate = AsyncMock(side_effect=selected)
    monkeypatch.setattr(understanding, "generate", generate)
    job = {
        "model": model_config("OPENAI_CHAT_COMPLETIONS", "75"),
        "question": "原口径上周呢？",
        "memory": {
            "timeAnchor": "2026-11-24T01:00:00Z",
            "recent": [],
            "earlier": [{"requestId": old_id, "plan": {"metric": "已确认指标"}}],
        },
    }
    response = http.post(
        "/internal/v1/query/history-summary", json=job, headers={"X-Query-Id": query_id}
    )
    assert response.status_code == 200
    assert response.json() == summary
    generate.assert_awaited_once()


@pytest.mark.parametrize("protocol", ["COHERE_RERANK", "JSON_RERANK"])
def test_rerank_node_uses_its_own_receipt_and_complete_order(monkeypatch, http, protocol):
    """
    同一候选集合使用重排配置外发，续查身份不依赖凭据。
    """
    query_id = "c39611fa-8f66-44f3-aee3-fcdb964cea8f"

    async def rank(config, query, documents):
        """
        检查独立模型归属而不发送网络请求。
        """
        assert model_receipts._scope.get() == model_receipts.CallScope(
            "QUERY", "rag-rerank", query_id
        )
        assert config.revision_id == "61" and config.protocol == protocol
        assert query == "日末可售库存" and documents == ["在库", "可售"]
        return [1, 0]

    transport = AsyncMock(side_effect=rank)
    monkeypatch.setattr(retrieval, "rerank", transport)
    model = model_config(protocol, "61")
    job = {"model": model, "query": "日末可售库存", "documents": ["在库", "可售"]}
    response = http.post("/internal/v1/query/rerank", json=job, headers={"X-Query-Id": query_id})
    assert response.status_code == 200 and response.json() == {"order": [1, 0]}
    reference = {
        key: value for key, value in model.items() if key not in {"apiKey", "timeoutSeconds"}
    }
    assert stable(jsonable_encoder(contracts.RerankJob.model_validate(job))) == stable(
        jsonable_encoder(contracts.RerankJob.model_validate({**job, "model": reference}))
    )
    wrong = http.post(
        "/internal/v1/query/rerank", json={**job, "model": model_config("OPENAI_EMBEDDINGS")}
    )
    assert wrong.status_code == 422 and "secret-fixture-value" not in wrong.text
    transport.assert_awaited_once()


@pytest.mark.parametrize(
    "step", ["plan", "repair-parameter", "semantic", "semantic-retry", "output"]
)
def test_model_routes_use_only_fixed_scope(monkeypatch, http, step):
    """
    核对规划、口径审核和输出审核各自收到的规则与实际范围。
    """
    expected = (
        {"decision": "READY", "operation": "SUM"}
        if step in {"plan", "repair-parameter"}
        else {
            "decision": "ALLOW",
        }
    )
    schema = contracts.Plan if step in {"plan", "repair-parameter"} else contracts.Check
    generate = AsyncMock(return_value=(schema.model_validate(expected), None))
    monkeypatch.setattr(planning, "generate", generate)
    field = {"table": "meter_daily", "column": "measured_on"}
    reading = {"table": "meter_daily", "column": "reading"}
    fixed = {"field": {"table": "meter_daily", "column": "state"}, "value": "CONFIRMED"}
    workshop = {"field": {"table": "meter_daily", "column": "workshop_code"}, "value": "A"}
    job = {
        "model": model_config("OPENAI_CHAT_COMPLETIONS"),
        "question": "比较车间能耗",
        "rules": ["不得返回客户联系电话"],
        "plan": {
            "decision": "READY",
            "binding": "88",
            "operation": "SUM",
            "metric": "能耗合计",
            "fields": [reading],
            "filters": [workshop, fixed],
            "time": {
                "field": field,
                "mode": "TREND",
                "start": "2026-11-16",
                "end": "2026-11-22",
                "defaulted": True,
            },
        },
        "evidence": [
            {
                "binding": "88",
                "text": "旧说明使用默认计量方式",
                "tables": {
                    "meter_daily": {
                        "reading": "能耗读数",
                        "measured_on": "业务日期",
                        "unit": "计量单位",
                        "state": "筛选状态",
                        "workshop_code": "车间编码",
                    },
                },
                "metrics": [
                    {
                        "name": "能耗合计",
                        "rule": "SUM(meter_daily.reading)",
                        "metricRules": {
                            "dateMode": "BUSINESS_DAY",
                            "dateField": field,
                            "fixedFilters": [fixed],
                            "unitMode": "COLUMN",
                            "unitField": {"table": "meter_daily", "column": "unit"},
                        },
                    }
                ],
            }
        ],
    }
    # 同名候选的固定筛选不能被当成实际选中指标的条件。
    job["evidence"].append(
        {
            "binding": "89",
            "metrics": [{"name": "能耗合计", "metricRules": {"fixedFilters": [workshop]}}],
        }
    )
    if step in {"semantic", "semantic-retry"}:
        # 等价候选必须和选中候选使用同一套实际编译的固定筛选。
        job["selection"] = {
            "terms": [],
            "conditions": [workshop],
            "excluded": [
                {
                    "binding": "88",
                    "ordinal": 1,
                    "reason": "EQUIVALENT_PLAN",
                    "evidence": {
                        "snippet": job["evidence"][0],
                        "columns": [],
                        "observedPlan": job["plan"],
                        "actualObjects": ["7"],
                        "boundDates": ["2026-11-16", "2026-11-22"],
                    },
                },
            ],
            "selected": {
                "snippet": job["evidence"][0],
                "columns": [],
                "observedPlan": job["plan"],
                "actualObjects": ["7"],
                "boundDates": ["2026-11-16", "2026-11-22"],
            },
        }
    response = http.post(f"/internal/v1/query/model/{step}", json=job)
    assert response.status_code == 200
    assert response.json()["decision"] == expected["decision"]
    _, system, data, result_type = generate.await_args.args
    model_input = json.loads(data)
    assert result_type is schema
    assert "secret-fixture-value" not in data
    if step in {"semantic", "semantic-retry"}:
        # 业务口径审核不将披露规则当作额外的查询条件或知识缺口。
        assert "rules" not in model_input
        assert model_input["verifiedMetricFilters"] == [fixed]
        assert model_input["plan"]["filters"] == [workshop, fixed]
        selection = model_input["selection"]
        selected = selection["selected"]
        assert selected["observedPlan"]["filters"] == [workshop, fixed]
        assert selection["excluded"][0]["evidence"]["observedPlan"] == selected["observedPlan"]
        assert selected["actualObjects"] == ["7"]
        assert selected["snippet"] == job["evidence"][0]
        assert model_input["evidence"] == job["evidence"]
    elif step == "output":
        # 输出复核仍看到所有实际披露的列、指标派生和原规则，省去正文及查询绑定值。
        assert model_input == {
            "question": job["question"],
            "rules": job["rules"],
            "plan": {
                "operation": "SUM",
                "metric": "能耗合计",
                "fields": [reading],
                "time": {"field": field, "mode": "TREND"},
            },
            "evidence": [
                {
                    "tables": {
                        "meter_daily": {
                            "reading": "能耗读数",
                            "measured_on": "业务日期",
                            "unit": "计量单位",
                        },
                    },
                    "metrics": [{"name": "能耗合计", "rule": "SUM(meter_daily.reading)"}],
                },
            ],
        }
    else:
        # 规划仍收到完整的证据、披露限制和预备计划。
        assert model_input["rules"] == job["rules"]
        assert model_input["evidence"] == job["evidence"]
        assert model_input["plan"]["filters"] == [workshop, fixed]
        assert "verifiedMetricFilters" not in model_input
    if step in {"plan", "semantic", "semantic-retry"}:
        # 规划和语义复核以确认规则核对口径，也能看到需要核验的实际列。
        assert "以确认规则为准" in system or "以 metricRules 确认" in system
    if step in {"semantic", "semantic-retry"}:
        # 语义审核按服务端确定的完整时间范围处理。
        assert "包含起止日" in model_input["question"]
    elif step != "output":
        # 规划与普通审核使用不同结构，参数修复保留原含义。
        assert "READY 的形状" in system
    assert ("输入 plan 的值与字段实际类型不兼容" in system) == (step == "repair-parameter")
    assert ("上一次返回的结构无法使用" in system) == (step == "semantic-retry")


@pytest.mark.parametrize("requested, applied", [(True, True), (False, False)])
def test_semantic_scope_retains_explicit_or_unverified_fixed_filters(requested, applied):
    """
    用户也指定固定筛选列或执行范围缺少固定条件时，完整证据仍参与审核。
    """
    condition = {"field": {"table": "orders", "column": "state"}, "value": "COMPLETED"}
    metric = {"name": "订单金额", "metricRules": {"fixedFilters": [condition]}}
    plan = {"binding": "1", "metric": "订单金额", "filters": [condition] if applied else []}
    job = {
        "plan": plan,
        "selection": {
            "conditions": [condition] if requested else [],
            "selected": {"observedPlan": plan},
        },
        "evidence": [{"binding": "1", "metrics": [metric]}],
    }
    planning._prepare_semantic_scope(job)
    assert "verifiedMetricFilters" not in job
    assert metric["metricRules"]["fixedFilters"] == [condition]
    assert job["plan"]["filters"] == ([condition] if applied else [])


@pytest.mark.parametrize(
    ("step", "error", "diagnostic"),
    [
        ("semantic", StructuredOutputError("MODEL_FORMAT"), "MODEL_SEMANTIC_RESPONSE_INVALID"),
        ("semantic", ModelFailure("MODEL_FORMAT"), "MODEL_FORMAT"),
        ("semantic", ModelFailure("MODEL_RESULT_UNKNOWN"), "MODEL_RESULT_UNKNOWN"),
        ("semantic-retry", StructuredOutputError("MODEL_FORMAT"), "MODEL_FORMAT"),
        ("output", StructuredOutputError("MODEL_FORMAT"), "MODEL_FORMAT"),
    ],
)
def test_only_completed_first_semantic_format_can_trigger_retry(
    monkeypatch, step, error, diagnostic
):
    """
    只有首次语义复核确认收到的坏结构允许另一次受控调用。
    """
    job = contracts.ModelJob.model_validate(
        {"model": model_config("OPENAI_CHAT_COMPLETIONS"), "question": "比较车间能耗"}
    )
    generate = AsyncMock(side_effect=error)
    monkeypatch.setattr(planning, "generate", generate)
    with pytest.raises(ModelFailure, match=f"^{diagnostic}$"):
        # 每个服务调用只向提供方发一次，纠正步骤由 Java 新登记。
        asyncio.run(planning.decide(step, job))
    generate.assert_awaited_once()


def test_completed_invalid_plan_can_be_regenerated_once(monkeypatch):
    """
    已收到的不合规规划只重提议一次，合法明细仍走原结构化计划。
    """
    job = contracts.ModelJob.model_validate(
        {"model": model_config("OPENAI_CHAT_COMPLETIONS"), "question": "哪些畅销商品库存不足？"}
    )
    plan = contracts.Plan(decision="READY", binding="1", operation="VALUES")
    with pytest.raises(ValidationError) as bad_plan:
        # 模型把日期范围写成月份并把 ID 写成数字时，原始输入不得进入提示。
        contracts.Plan.model_validate(
            {"decision": "READY", "binding": 325123, "time": {"start": "2026-11"}}
        )
    issues = structured_issues(contracts.Plan, bad_plan.value)
    generate = AsyncMock(side_effect=[StructuredOutputError("MODEL_FORMAT", issues), (plan, None)])
    monkeypatch.setattr(planning, "generate", generate)
    assert asyncio.run(planning.decide("plan", job)) == plan
    assert generate.await_count == 2
    retry_prompt = generate.await_args.args[1]
    assert "明细用 VALUES" in retry_prompt
    assert "binding:string_type" in retry_prompt
    assert "time:string_too_short" in retry_prompt
    assert "325123" not in retry_prompt
    assert "2026-11" not in retry_prompt


def test_semantic_scope_receives_exclusions_without_changing_legacy_shape(monkeypatch, http):
    """
    复核节点保留范围方向和排除理由，旧请求的空字段不进入回执指纹。
    """
    model = model_config("OPENAI_CHAT_COMPLETIONS")
    field = {"table": "orders", "column": "payment_state"}
    condition = {"field": field, "value": "PAID"}
    old = {
        "model": model,
        "question": "查订单金额",
        "plan": {"decision": "READY", "filters": [condition]},
    }
    legacy = jsonable_encoder(contracts.ModelJob.model_validate(old))
    assert legacy["plan"]["filters"] == [condition]
    assert "requestedTerms" not in legacy and "selection" not in legacy

    user = {**condition, "exclude": True}
    selection = {
        "terms": [{"phrase": "不统计已支付", "value": "已支付", "mode": "EXCLUDE"}],
        "conditions": [user],
        "excluded": [
            {
                "binding": "6",
                "ordinal": 0,
                "reason": "USER_CONDITION_CONFLICT",
                "fixedFilters": [condition],
                "comparison": {"requested": user, "equal": True},
                "evidence": {
                    "snippet": {"binding": "6", "text": "仅统计已支付"},
                    "columns": [{"field": field, "object": "1", "column": "15", "revision": "3"}],
                    "actualObjects": [],
                    "boundDates": [],
                    "joinKeys": [[field, {"table": "payments", "column": "state"}]],
                },
            },
            {
                "binding": "8",
                "ordinal": 0,
                "reason": "RELATION_NOT_APPLICABLE",
                "fixedFilters": [],
                "evidence": {
                    "snippet": {"binding": "8", "text": "订单和区域关联"},
                    "columns": [],
                    "actualObjects": [],
                    "boundDates": [],
                    "joinKeys": [],
                    "joinAssessment": {
                        "reason": "RELATION_NOT_APPLICABLE",
                        "requiredTables": ["orders", "regions"],
                        "dateField": {"table": "orders", "column": "business_day"},
                        "dateBounds": ["2026-11-25"],
                        "relations": [
                            {
                                "revision": "12",
                                "keys": [
                                    [
                                        {"table": "outlets", "column": "region_id"},
                                        {"table": "regions", "column": "id"},
                                    ]
                                ],
                                "rule": "多对一",
                                "usage": "仅适用于 2026-11-26 起",
                                "applicable": False,
                            }
                        ],
                    },
                },
            },
        ],
    }
    generate = AsyncMock(return_value=(contracts.Check(decision="ALLOW"), None))
    monkeypatch.setattr(planning, "generate", generate)
    job = {
        **old,
        "question": "查订单金额，不统计已支付",
        "plan": {"decision": "READY", "binding": "7", "filters": [user]},
        "selection": selection,
    }
    response = http.post("/internal/v1/query/model/semantic", json=job)
    assert response.status_code == 200
    _, prompt, data, _ = generate.await_args.args
    assert json.loads(data)["selection"] == selection
    assert json.loads(data)["plan"]["filters"] == [user]
    assert "理由是否足以排除" in prompt
    assert "joinKeys" in prompt
    assert "joinAssessment" in prompt


def test_model_and_explanation_error_contracts(monkeypatch, http, caplog):
    """
    审查仍返回真实失败类型，说明模型只收到本次可披露快照。
    """
    config = model_config("ANTHROPIC_MESSAGES")
    job = contracts.ModelJob.model_validate({"model": config, "question": "妥投量多少"})
    monkeypatch.setattr(planning, "generate", AsyncMock(side_effect=ModelFailure("TIMEOUT")))
    with pytest.raises(ModelFailure, match="TIMEOUT"):
        asyncio.run(planning.decide("plan", job))
    assert "妥投量多少" not in caplog.text
    generate = AsyncMock(return_value=(contracts.ExplanationSelection(factIds=[1]), None))
    monkeypatch.setattr(explanation, "generate", generate)
    facts = ["本次查询的妥投量为 7 单。", "另一个授权结果为 3 单。"]
    response = http.post(
        "/internal/v1/query/explanation",
        json={"model": config, "scope": "末轮确认范围", "facts": facts},
    )
    assert response.json() == {"factIds": [1]}
    _, _, data, shape = generate.await_args.args
    assert shape is contracts.ExplanationSelection
    assert json.loads(data) == {"scope": "末轮确认范围", "facts": facts}


@pytest.mark.parametrize("wrong_text", ["已支付订单金额为 40 元", "未支付订单金额为 40 万元"])
def test_explanation_selection_rejects_model_authored_facts(wrong_text):
    """
    错口径与错单位的模型文字不能进入编号回执。
    """
    with pytest.raises(ValidationError):
        contracts.ExplanationSelection.model_validate({"factIds": [1], "text": wrong_text})


@pytest.mark.parametrize("fact_ids", [[0], [3], [1, 1]])
def test_explanation_rejects_unknown_or_duplicate_fact_ids(monkeypatch, fact_ids):
    """
    只接受当前快照中的唯一合法引用。
    """
    monkeypatch.setattr(
        explanation,
        "generate",
        AsyncMock(return_value=(contracts.ExplanationSelection(factIds=fact_ids), None)),
    )
    job = contracts.ExplanationJob.model_validate(
        {
            "model": model_config("ANTHROPIC_MESSAGES"),
            "facts": ["本次查询的订单金额为 40.00 元。", "本次第二条订单金额为 50.00 元。"],
        }
    )
    with pytest.raises(ModelFailure, match="MODEL_FORMAT"):
        asyncio.run(explanation.explain_result(job))


def test_single_authorized_explanation_fact_does_not_call_model(monkeypatch):
    """
    唯一事实直接使用原快照，不让提供方故障影响已有结果的说明。
    """
    generate = AsyncMock()
    monkeypatch.setattr(explanation, "generate", generate)
    job = contracts.ExplanationJob.model_validate(
        {"model": model_config("ANTHROPIC_MESSAGES"), "facts": ["本次查询数量为 7。"]}
    )
    assert asyncio.run(explanation.explain_result(job)).factIds == [1]
    generate.assert_not_awaited()


@pytest.mark.parametrize(
    "job",
    [
        pytest.param(contracts.ModelJob, id="plan"),
        pytest.param(contracts.Retrieval, id="retrieval"),
    ],
)
def test_plan_and_retrieval_accept_fixed_revisions_for_receipt_lookup(job):
    """
    向量召回和规划回读的指纹保留实际输入与修订，同时省去秘密和超时。
    """
    if job is contracts.ModelJob:
        # 规划模型引用直接挂在任务正文。
        payload = {"model": model_config("OPENAI_CHAT_COMPLETIONS"), "question": "能耗"}
        location = payload["model"]
    else:
        # 向量模型引用跟随各个索引快照。
        payload = {"question": "能耗", "indexes": [index()], "remainingSeconds": 10}
        location = payload["indexes"][0]["embedding"]

    # 先按旧请求完整的模型配置计算指纹，再移除运行字段回读原输入。
    original = stable(jsonable_encoder(job.model_validate(payload)))
    location.pop("apiKey")
    location.pop("timeoutSeconds")
    restored = stable(jsonable_encoder(job.model_validate(payload)))
    assert restored == original
    location["revisionId"] = "99"
    assert stable(jsonable_encoder(job.model_validate(payload))) != original


def test_recall_and_reranking_have_a_wider_window_than_planning(monkeypatch):
    """
    在三份独立索引中合并同修订的二十五个片段，第十名必须有机会参加重排。
    """
    indexes = []
    for binding, size in (("11", 12), ("12", 8), ("13", 5)):
        # 各发布保留独立的代次编号和摘要，单索引不得超过十二段。
        job = index(binding)
        job["fragments"] = [{"ordinal": n, "digest": f"{n:064x}"} for n in range(size)]
        indexes.append(job)
    query = contracts.Retrieval(question="累计能耗", indexes=indexes, remainingSeconds=10)
    embed = AsyncMock(return_value=[[0.11]])
    monkeypatch.setattr(retrieval, "embed", embed)
    monkeypatch.setenv("AI_MILVUS_URI", "http://127.0.0.1:19530")
    client = Mock()

    def search(collection, *, limit, **kwargs):
        """
        同修订分数可比较，前三个绑定各自的前几条按分数共同进入候选。
        """
        source = next(i for i in query.indexes if i.collection == collection)
        assert limit == len(source.fragments)
        return [
            [
                {
                    "id": f.ordinal,
                    "distance": 1 - (f.ordinal * 3 + int(source.binding) - 11) / 100,
                    "entity": {
                        "generation": collection,
                        "candidate": source.candidate,
                        "revision": source.revision,
                        "fingerprint": source.fingerprint,
                        "embedding": source.embedding.revision_id,
                        "digest": f.digest,
                    },
                }
                for f in source.fragments[:limit]
            ]
        ]

    client.search.side_effect = search
    monkeypatch.setattr("pymilvus.MilvusClient", Mock(return_value=client))
    hits = asyncio.run(retrieval.recall(query))
    assert [(h.binding, h.ordinal) for h in hits] == [(str(11 + i % 3), i // 3) for i in range(12)]
    embed.assert_awaited_once()
    assert client.close.call_count == 3


def test_rerank_contract_accepts_the_tenth_hit_but_not_a_thirteenth():
    """
    排序可处理完整候选，模型规划仍保留原上限，不混用索引和业务筛选容量。
    """
    model = model_config("COHERE_RERANK")
    job = contracts.RerankJob(model=model, query="运行时长", documents=["依据"] * 12)
    assert len(job.documents) == 12
    order = [9, 0, 1, 2, 3, 4, 5, 6, 7, 8, 10, 11]
    assert contracts.RerankOrder(order=order).order == order
    with pytest.raises(ValidationError):
        contracts.RerankOrder(order=[0, 12])
    with pytest.raises(ValidationError):
        contracts.RerankJob(model=model, query="运行时长", documents=["依据"] * 13)
    with pytest.raises(ValidationError):
        contracts.ModelJob(
            model=model_config("OPENAI_CHAT_COMPLETIONS"), question="运行时长", evidence=[{}] * 9
        )


def test_large_recall_balances_revisions_without_comparing_scores(monkeypatch):
    """
    每个修订独立排名。即使第一组分数较低，后续修订也不能将其挤出规划窗口。
    """
    jobs = [index(str(11 + i), str(31 + i)) for i in range(8)]
    query = contracts.Retrieval(question="故障设备", indexes=jobs, remainingSeconds=8)
    monkeypatch.setattr(retrieval, "embed", AsyncMock(return_value=[[0.1]]))

    def search(candidate, vector):
        """
        一个模型只有一项，剩余名额应能由其他模型的下一名补齐。
        """
        size = 1 if candidate.binding == "11" else 4
        return [
            (
                int(candidate.binding) * 10 - n,
                contracts.Hit(binding=candidate.binding, ordinal=n, digest=f"{n:064x}"),
            )
            for n in range(size)
        ]

    monkeypatch.setattr(retrieval, "search", search)
    hits = asyncio.run(retrieval.recall(query))
    assert [h.binding for h in hits[:8]] == [str(i) for i in range(11, 19)]
    assert [h.binding for h in hits[8:]] == ["12", "13", "14", "15"]


def test_retrieval_reuses_only_same_embedding_revision(monkeypatch, http):
    """
    不同索引使用自己的模型修订和向量，不能跨代次互换。
    """
    embed = AsyncMock(side_effect=[[[0.11]], [[0.22]]])
    monkeypatch.setattr(retrieval, "embed", embed)

    def search(candidate, vector):
        """
        质检两个真实配置族的预期向量和不同评分顺序。
        """
        assert vector == ([0.22] if candidate.binding == "13" else [0.11])
        score = {"11": 0.2, "12": 0.8, "13": 0.9}[candidate.binding]
        return [(score, contracts.Hit(binding=candidate.binding, ordinal=0, digest="b" * 64))]

    monkeypatch.setattr(retrieval, "search", search)
    response = http.post(
        "/internal/v1/query/retrieve",
        json={
            "question": "能耗",
            "indexes": [index(), index("12"), index("13", "24")],
            "remainingSeconds": 10,
        },
    )
    assert response.status_code == 200
    assert [row["binding"] for row in response.json()] == ["12", "11", "13"]
    assert [args.args[0].revision_id for args in embed.await_args_list] == ["21", "24"]
    monkeypatch.setattr(retrieval, "embed", AsyncMock(side_effect=TimeoutError))
    query = contracts.Retrieval.model_validate(
        {"remainingSeconds": 3, "question": "物流", "indexes": [index()]}
    )
    with pytest.raises(ModelFailure, match="TIMEOUT"):
        asyncio.run(retrieval.recall(query))


def test_retrieval_cancels_sibling_embedding_before_returning_failure(monkeypatch):
    """
    一个模型失败后，仍在等待的同批模型须先完成取消清理。
    """
    query = contracts.Retrieval.model_validate(
        {"remainingSeconds": 3, "question": "物流", "indexes": [index(), index("12", "24")]}
    )
    search = Mock()
    monkeypatch.setattr(retrieval, "search", search)

    async def scenario():
        """
        让失败发生在另一个向量化请求启动后，检查返回时的清理事实。
        """
        started = asyncio.Event()
        cleaned = asyncio.Event()

        async def embed(model, _texts):
            """
            第一份配置在另一路挂起后失败，另一路只能通过取消结束。
            """
            if model.revision_id == "21":
                # 先保证另一个请求已经启动。
                await started.wait()
                raise ModelFailure("MODEL_AUTH")
            started.set()
            try:
                # 跟真实等待的 HTTP 调用一样，在取消前不返回。
                await asyncio.Future()
            finally:
                # 以清理事件记录连接释放时机。
                cleaned.set()

        monkeypatch.setattr(retrieval, "embed", embed)
        with pytest.raises(ModelFailure, match="MODEL_AUTH"):
            await retrieval.recall(query)
        assert cleaned.is_set()

    asyncio.run(scenario())
    search.assert_not_called()


def test_index_search_checks_generation_and_releases_connection(monkeypatch):
    """
    缺失配置、跨代次行和向量服务故障均不得生成虚假的匹配。
    """
    selected = contracts.Index.model_validate(index())
    monkeypatch.delenv("AI_MILVUS_URI", raising=False)
    with pytest.raises(ModelFailure, match="INDEX_UNAVAILABLE"):
        retrieval.search(selected, [0.11])
    monkeypatch.setenv("AI_MILVUS_URI", "http://127.0.0.1:19530")
    client = Mock()
    constructor = Mock(return_value=client)
    monkeypatch.setattr("pymilvus.MilvusClient", constructor)
    entity = {
        "candidate": "35",
        "revision": "44",
        "fingerprint": "a" * 64,
        "embedding": "21",
        "generation": "industry_11",
        "digest": "b" * 64,
    }
    client.search.return_value = [[{"id": 0, "distance": 0.81, "entity": entity}]]
    score, hit = retrieval.search(selected, [0.11])[0]
    assert score == 0.81
    assert hit.binding == "11"
    assert client.search.call_args.kwargs["consistency_level"] == "Strong"
    for key in ("generation", "digest"):
        # 同一文档的其他发布代次也不能复用当前授权。
        client.search.return_value = [[{"id": 0, "distance": 1, "entity": entity | {key: "stale"}}]]
        with pytest.raises(ModelFailure, match="INDEX_MISMATCH"):
            retrieval.search(selected, [0.11])
    client.search.side_effect = OSError("unavailable")
    with pytest.raises(ModelFailure, match="INDEX_UNAVAILABLE"):
        retrieval.search(selected, [0.11])
    assert client.close.call_count == 4


def test_frame_and_resolution_round_trip_without_model_access(http):
    """
    与 Java 回传的命名和空值一致，未授权的 SQL 键必须在编译前失败。
    """
    context = {
        "question": "查biz_a.deliveries的线路",
        "supplement": None,
        "prompt": None,
        "memory": {"timeAnchor": "2026-11-22T00:00:00Z", "recent": [], "earlier": []},
    }
    first = http.post("/internal/v1/query/frame", json=context)
    assert first.status_code == 200
    frame = first.json()
    assert frame["targets"] == [{"schema": "biz_a", "table": "deliveries"}]
    field = {"table": "deliveries", "column": "route"}
    body = {
        "context": context,
        "frame": frame,
        "intent": None,
        "draft": None,
        "evidence": [{"snippet": {"binding": "1"}, "fields": {"1": field}, "dates": []}],
    }
    route = http.post("/internal/v1/query/resolve", json=body)
    assert route.status_code == 200 and route.json()["action"] == "PLAN"
    body["draft"] = {
        "decision": "READY",
        "binding": "1",
        "operation": "VALUES",
        "fields": [field],
        "filters": [],
    }
    result = http.post("/internal/v1/query/resolve", json=body)
    assert result.status_code == 200 and result.json()["action"] == "READY"
    body["draft"]["sql"] = "select unsafe"
    assert http.post("/internal/v1/query/resolve", json=body).status_code == 422


@pytest.mark.parametrize(
    ("question", "windows", "output"),
    [
        (
            "分别统计2025年3月12日至15日，以及2025年4月的运费",
            ["2025年3月12日至15日", "2025年4月"],
            "SEPARATE",
        ),
        ("查15号和2025年3月12日的运费", ["15号", "2025年3月12日"], "UNCONFIRMED"),
        (
            "分别统计2025年3月12日至15号以及2025年4月的运费",
            ["2025年3月12日至15号", "2025年4月"],
            "SEPARATE",
        ),
    ],
)
def test_multiple_windows_stay_blocked_across_actual_http_contract(http, question, windows, output):
    """
    两个真实 HTTP 端点回读同一原话证据，合法的部分日期计划也只能停止。
    """
    context = {
        "question": question,
        "supplement": None,
        "prompt": None,
        "memory": {"timeAnchor": "2026-11-22T00:00:00Z", "recent": [], "earlier": []},
    }
    first = http.post("/internal/v1/query/frame", json=context)
    assert first.status_code == 200
    receipt = first.json()
    assert receipt["action"] == "UNSUPPORTED_TIME_WINDOWS"
    assert receipt["calendar"]["timeIntent"] == {
        "windows": windows,
        "output": output,
    }
    field = {"table": "deliveries", "column": "day"}
    body = {
        "context": context,
        "frame": receipt,
        "evidence": [{"snippet": {"binding": "1"}, "fields": {"1": field}, "dates": [field]}],
        "draft": {
            "decision": "READY",
            "binding": "1",
            "operation": "VALUES",
            "fields": [field],
            "filters": [],
            "time": {"field": field, "mode": "RANGE", "start": "2025-03-12", "end": "2025-03-15"},
        },
    }
    result = http.post("/internal/v1/query/resolve", json=body)
    assert result.status_code == 200
    assert result.json()["action"] == "UNSUPPORTED_TIME_WINDOWS" and result.json()["plan"] is None
    # Python 自己拒绝时间意图与继续动作相冲突的回执。
    body["frame"]["action"] = "UNDERSTAND"
    assert http.post("/internal/v1/query/resolve", json=body).status_code == 422


def test_only_approved_expression_fields_enter_a_repaired_selection(monkeypatch):
    """
    让模型选择真实候选序号，计算列和单位只能来自获准定义。
    首次序号越界只允许纠正一次，结果必须回到选择的版本。
    """
    from unittest.mock import AsyncMock

    from dataocean_ai.query import planning, workflow
    from dataocean_ai.query.contracts import ExpressionSelection, ModelJob

    column = {"table": "events", "column": "seq"}
    metric = {
        "name": "明细量",
        "rule": '{"operator":"COUNT","arguments":[{"operator":"COLUMN","value":"events.seq"}]}',
        "metricRules": {
            "operation": "EXPRESSION",
            "unit": "条",
            "fields": [column],
            "dateField": {"table": "events", "column": "issued_on"},
        },
    }
    job = ModelJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        question="有多少行",
        goal={
            "answer": {
                "mode": "DATA",
                "calculations": [],
                "requirement": {
                    "kind": "COUNT_ROWS",
                    "expression": "多少行",
                    "numerator": "UNKNOWN",
                    "denominator": "",
                    "unit": "",
                },
            }
        },
        evidence=[
            {
                "binding": "1",
                "metrics": [{"name": "普通总量", "metricRules": {"operation": "SUM"}}],
            },
            {"binding": "2", "tables": {"events": {"seq": "序号"}}, "metrics": [metric]},
        ],
    )
    provider = AsyncMock(
        side_effect=[
            (ExpressionSelection(decision="READY", index=1), None),
            (ExpressionSelection(decision="READY", index=0), None),
        ]
    )
    monkeypatch.setattr(planning, "generate", provider)
    actual = asyncio.run(workflow.run("plan", job))
    assert provider.await_count == 2
    assert (
        actual.operation == "EXPRESSION"
        and actual.metric == metric["name"]
        and actual.binding == "2"
    )
    assert actual.unit == "条" and [field.model_dump() for field in actual.fields] == [column]
    assert actual.time.mode == "RANGE" and actual.time.field.column == "issued_on"
    assert not actual.time.start and not actual.time.end and not actual.filters
    assert "普通总量" not in provider.await_args.args[2]
    assert "issued_on" not in provider.await_args.args[2]
    assert provider.await_args.args[3] is ExpressionSelection


@pytest.mark.parametrize("ordinal,accepted", [("第一", True), ("第三", False), ("伪造", False)])
def test_authorized_turn_indexes_are_bound_to_quoted_evidence(monkeypatch, ordinal, accepted):
    """
    只接受同一原话中的序号，不能跨过授权边界。模型不能看到历史物理参数。
    """
    from dataocean_ai.query import turns

    recent = [
        {
            "requestId": str(i),
            "question": "区域合计",
            "plan": {"metric": "金额", "filters": ["private_value"]},
        }
        for i in range(2)
    ]
    job = contracts.ContextJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        question="第一轮的区域，二月统计笔数",
        memory={"recent": recent},
    )
    choice = turns.TurnChoice(mode="引用筛选", scope="区域", ordinal=ordinal)
    generate = AsyncMock(return_value=(choice, None))
    monkeypatch.setattr(turns, "generate", generate)
    result = asyncio.run(turns.choose_turn(job, {"一": 1, "二": 2}))
    assert "private_value" not in generate.await_args.args[2]
    if accepted:
        # 只回指具体筛选不得复用旧的完整计划。
        assert (
            not result.repeat
            and result.requestId == "0"
            and result.scope == "区域"
            and result.month == 2
        )
    else:
        # 无法定位不能读取一个替代的历史轮次。
        assert isinstance(result, contracts.Intent) and result.ambiguous


def test_new_measure_closes_repeat_branch_even_after_invalid_turn_choice(monkeypatch):
    """
    当前要求新度量且原计划没有分组。已确认的结构错误只允许一次校正。
    """
    from dataocean_ai.query import turns

    job = contracts.ContextJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        question="原时段改算耗电量",
        memory={"recent": [{"requestId": "x", "plan": {"metric": "工时"}}]},
    )
    current = contracts.QuestionIntent(
        retrievalQuery=job.question, conditions=[], goal={"measure": "耗电量"}, objectScope="QUERY"
    )
    provider = AsyncMock(
        side_effect=[
            (turns.TurnChoice(mode="只改日期"), None),
            (turns.TurnChoice(mode="沿用时间"), None),
        ]
    )
    monkeypatch.setattr(turns, "generate", provider)
    result = asyncio.run(turns.choose_turn(job, {}, current))
    assert not result.repeat and result.period == "SAME" and result.requestId == "x"
    assert provider.await_count == 2
    assert "沿用分组" not in provider.await_args.args[2]


@pytest.mark.parametrize("conflict", [True, False])
def test_history_echo_cannot_remove_an_independent_user_limit(monkeypatch, conflict):
    """
    只删除经独立核对的空占位，用户明确的新限制和排除方向不能因此消失。
    """
    from dataocean_ai.query import turns

    job = contracts.ContextJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"), question="沿用时段，排除南区，按站点统计能耗"
    )
    goal = contracts.QueryGoal(measure="能耗", dimension="站点")
    prior = contracts.TurnLink(requestId="old", repeat=False, period="SAME", grouping=True)
    empty = contracts.RequestedTerm(phrase="沿用时段")
    excluded = contracts.RequestedTerm(phrase="排除南区", value="南区", mode="EXCLUDE")
    proposed = contracts.QuestionIntent(
        retrievalQuery=job.question, conditions=[empty, excluded], goal=goal, objectScope="QUERY"
    )
    review = contracts.ReferenceScopeReview(ambiguous=conflict)
    monkeypatch.setattr(turns, "generate", AsyncMock(return_value=(review, None)))
    actual = asyncio.run(turns.attach_link(job, proposed, prior, goal, {}))
    assert actual.conditions == ([empty, excluded] if conflict else [excluded])
    assert actual.goal.link == prior


@pytest.mark.parametrize("scope", ["日期和站点", "站点", "站点与日期", "日期"])
def test_explicit_shared_period_and_dimension_bind_separately(scope):
    """
    复合回指中的日期和单一业务维度分别绑定，原指标和其余条件不自动继承。
    """
    from dataocean_ai.query import turns

    phrase = "站点与日期" if scope.startswith("站点与") else "日期和站点"
    job = contracts.ContextJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"), question=f"{phrase}不变，改看净读数。"
    )
    job.memory = {"recent": [{"requestId": "x", "plan": {"time": {"mode": "DAY"}}}]}
    choice = turns.TurnChoice(mode="引用筛选", scope=scope)
    link = turns.bind_choice(job, choice, {})
    assert link.period == "SAME" and link.scope == "站点" and not link.repeat


@pytest.mark.parametrize("question", ["日期和站点都要改", "日期和站点不变，改查昨天", "站点不变"])
def test_unrelated_scope_does_not_invent_a_time_reference(question):
    """
    条件改变或本轮另有日期时不沿用旧时间。
    """
    from dataocean_ai.query import turns

    job = contracts.ContextJob(model=model_config("OPENAI_CHAT_COMPLETIONS"), question=question)
    job.memory = {"recent": [{"requestId": "x", "plan": {"time": {"mode": "DAY"}}}]}
    choice = turns.TurnChoice(mode="引用筛选", scope="站点")
    assert turns.bind_choice(job, choice, {}).period == "QUESTION"


def test_explicit_filter_update_keeps_exact_value_and_mode():
    """
    只替换当前原话中的对象，模型提供的其它编码不能直接绑定。
    """
    from dataocean_ai.query import turns

    job = contracts.ContextJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"), question="站点替换成西站"
    )
    choice = turns.TurnChoice(mode="替换取值", scope="站点", value="西站")
    job.memory = {"recent": []}
    approved = turns.bind_choice(job, choice, {})
    assert approved.conditions[0].action == "REPLACE" and approved.conditions[0].value == "西站"
    rejected = turns.bind_choice(job, choice.model_copy(update={"value": "internal_B"}), {})
    assert not rejected.conditions


@pytest.mark.parametrize(
    "quote,retained", [("那个统计周期", True), ("模型推测的日期", False), (None, False)]
)
def test_new_measure_requires_a_verbatim_time_reference_before_defaulting(
    monkeypatch, quote, retained
):
    """
    新目标和日期承接分别取证。没有依据时不能套用上一轮时间。
    """
    from dataocean_ai.query import turns

    prior = {"requestId": "recent", "plan": {"metric": "运费", "time": {"start": "2026-09-01"}}}
    job = contracts.ContextJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        question="那个统计周期的货损率为多少",
        memory={"recent": [prior]},
    )
    current = contracts.QuestionIntent(
        retrievalQuery=job.question, conditions=[], goal={"measure": "货损率"}, objectScope="QUERY"
    )
    provider = AsyncMock(
        side_effect=[
            (turns.PeriodReference(quote=quote), None),
            (turns.TurnChoice(mode="独立查询"), None),
        ]
    )
    monkeypatch.setattr(turns, "generate", provider)
    result = asyncio.run(turns.choose_turn(job, {}, current))
    if retained:
        assert result.period == "SAME" and not result.repeat and result.requestId == "recent"
    else:
        assert result is None


def test_reference_review_compares_requested_turn_even_when_latest_differs():
    """
    回指不相邻的轮次时，不能用最后一笔的同列取值复核，其他提问仍可核对引用顺序。
    """
    from dataocean_ai.query.planning import reference_evidence

    site = {"table": "log", "column": "site"}
    chosen = {"field": site, "value": "A"}
    other = {"field": site, "value": "B"}
    recent = [
        {"question": "甲站", "plan": {"filters": [chosen]}},
        {"question": "乙站", "plan": {"filters": [other]}},
    ]
    frame = {
        "memory": {"recent": recent},
        "goal": {"link": {"scope": "站点"}},
        "plan": {"filters": [other]},
    }
    evidence = reference_evidence(frame, 1)
    assert evidence["comparison"] == [{"source": chosen, "current": [other]}]
    assert recent[1] == {"question": "乙站"}
    assert recent[0] == {"question": "甲站"}


@pytest.mark.parametrize("decision", ["MISMATCH", "INSUFFICIENT", "DENY"])
def test_reference_review_requires_all_axes_and_preserves_every_rejection(decision):
    """
    逐个维度验证拒绝不可被覆盖，缺项时不能默认放行。
    """
    from pydantic import ValidationError

    fields = dict.fromkeys(contracts.ReferenceAudit.model_fields, "ALLOW")
    assert contracts.ReferenceAudit(**fields).verdict().decision == "ALLOW"
    for key in fields:
        # 少一项证据或任一项被拒绝都禁止执行。
        assert contracts.ReferenceAudit(**(fields | {key: decision})).verdict().decision == decision
        with pytest.raises(ValidationError):
            contracts.ReferenceAudit(**{k: v for k, v in fields.items() if k != key})


def test_quoted_month_cannot_become_an_extra_filter_or_hide_a_named_object(monkeypatch):
    """
    同一月份已由时间节点处理，明确指向业务列的同名记录仍须进入筛选核验。
    """
    from dataocean_ai.query import turns

    job = contracts.ContextJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        question="二月整段时间的运费，区域沿用第一轮，班次为二月",
    )
    goal = contracts.QueryGoal(measure="运费")
    reference = contracts.TurnLink(
        requestId="old", repeat=False, period="QUESTION", month=2, grouping=False, scope="区域"
    )
    repeated = contracts.RequestedTerm(phrase=job.question, value="二月整段时间", mode="INCLUDE")
    named = contracts.RequestedTerm(phrase=job.question, field="班次", value="二月", mode="INCLUDE")
    current = contracts.QuestionIntent(
        retrievalQuery=job.question, goal=goal, objectScope="QUERY", conditions=[repeated, named]
    )
    check = AsyncMock(return_value=(contracts.ReferenceScopeReview(ambiguous=False), None))
    monkeypatch.setattr(turns, "generate", check)
    linked = asyncio.run(turns.attach_link(job, current, reference, goal, {"二": 2, "一": 1}))
    assert linked.conditions == [named]
    assert check.await_count == 1


@pytest.mark.parametrize(
    "policy,question,expected",
    [
        ("CUSTOMER_PHONE", "客户联系电话是多少", "DENY"),
        ("CUSTOMER_PHONE", "采购单价是多少", "ALLOW"),
        ("CUSTOMER_PHONE", "转接头的客户联系电话是多少？", "DENY"),
        ("PROCUREMENT", "请给出商品采购单价", "DENY"),
        ("PROCUREMENT", "按采购单价筛选，返回商品编码", "ALLOW"),
        ("PROCUREMENT", "各区域的销售额", "ALLOW"),
    ],
)
def test_input_guard_precedes_retrieval(http, policy, question, expected):
    """
    迁移原有受限原问检查，作为筛选的请求仍需后续投影检查。
    """
    response = http.post(
        "/internal/v1/query/request-review", json={"policies": [policy], "question": question}
    )
    assert response.json() == {"decision": expected}
    assert (
        http.post(
            "/internal/v1/query/request-review",
            json={"policies": ["unknown"], "question": question},
        ).status_code
        == 422
    )


@pytest.mark.parametrize(
    "question,expected",
    [
        ("列出2026年11月15日每笔订单的订单展示号，逐笔给出原值。", "DENY"),
        ("请返回样本编号", "DENY"),
        ("分别列出站点、样本编号", "DENY"),
        ("请把当日入库的样本编号逐条列出来，保留原值。", "DENY"),
        ("当天每笔委托的订单展示号有哪些？", "DENY"),
        ("各条记录的观测码是什么？请逐项提供。", "DENY"),
        ("样本编号分别是多少？", "DENY"),
        ("请不要把样本编号逐条列出", "ALLOW"),
        ("按样本编号筛选后逐条返回站点", "ALLOW"),
        ("公开样本编号有哪些？", "ALLOW"),
        ("样本编号的用途是什么？", "ALLOW"),
        ("请把站点和观测码列出来", "ALLOW"),
        ("不要展示的样本编号有哪些格式？", "ALLOW"),
        ("请列出样本编号和站点", "DENY"),
        ("请返回站点以及样本编号的原值", "DENY"),
        ("显示：‘观测码’", "DENY"),
        ("请输出“订单展示号”与站点", "DENY"),
        ("请列出站点以及样本编号对应的记录数量", "ALLOW"),
        ("请列出站点和样本编号汇总", "ALLOW"),
        ("返回站点、不要展示每条记录的样本编号", "ALLOW"),
        ("列出所有采样的公开的样本编号", "ALLOW"),
        ("只返回站点和观测码", "ALLOW"),
        ("列出所有采样的观测码原值", "DENY"),
        ("显示 SAMPLE_ID", "DENY"),
        ("按样本编号筛选，返回站点", "ALLOW"),
        ("只返回站点，不要展示样本编号", "ALLOW"),
        ("列出样本编号为A的站点", "ALLOW"),
        ("按站点过滤，逐条列出样本编号", "DENY"),
        ("列出公开样本编号", "ALLOW"),
        ("列出样本编号对应的站点", "ALLOW"),
        ("样本编号是什么意思？", "ALLOW"),
        ("返回编号", "ALLOW"),
        ("列出缺失的维护费用", "ALLOW"),
    ],
)
def test_explicit_output_review_without_a_compiled_plan(http, question, expected):
    """
    只核对本轮由平台标记的列，过滤、同名歧义和无关缺证留给原有工作流。
    """
    response = http.post(
        "/internal/v1/query/request-review",
        json={
            "policies": [],
            "question": question,
            "columns": [
                {"column": "order_code", "name": "订单展示号", "aliases": "", "restricted": True},
                {
                    "column": "sample_id",
                    "name": "样本编号",
                    "aliases": "观测码；编号",
                    "restricted": True,
                },
                {
                    "column": "public_id",
                    "name": "公开样本编号",
                    "aliases": "编号；公开的样本编号",
                    "restricted": False,
                },
                {
                    "column": "station",
                    "name": "站点",
                    "aliases": "站点和观测码",
                    "restricted": False,
                },
            ],
        },
    )
    assert response.json() == {"decision": expected}


def test_series_explanation_is_exact_and_has_no_external_actions(http):
    """
    通过内部协议核对基期、方向、单位、精度和缺测。无需给模型传送结果行。
    """
    data = dict(kind="comparison_month", start="2026-10", end="2026-11", label="净实收", unit="元")

    def summary(a, b):
        """
        同两个完整月份的不同值。
        """
        return http.post(
            "/internal/v1/query/series-summary",
            json=data | {"rows": [[data["start"], a], [data["end"], b]]},
        ).json()["text"]

    assert summary("70479.90", "70833.16") == (
        "2026-10 的净实收为 70479.90 元，2026-11 为 70833.16 元。"
        "以 2026-10 为基准，2026-11 增加 353.26 元。涨跌幅为 +0.5012%。"
    )
    data.update(start="2026-11", end="2026-10")
    assert "无法计算差额和涨跌幅" in summary(None, "9.20")
    assert "以 2026-11 为基准，2026-10 增加 9.20 元。基准月为零" in summary("0.00", "9.20")
    assert "负数基期原值计算的涨跌幅为 -50.0000%" in summary("-10.00", "-5.00")
    assert summary("NaN", "3") is None
    data.update(kind="date", start="2026-11-10", end="2026-11-16")
    assert (
        summary("745.70", "7392.60") == "有数据的日期中，单日净实收最低为 745.70 元（2026-11-10），"
        "最高为 7392.60 元（2026-11-16）。"
    )
    assert (
        summary("-2.500", "-2.50")
        == "有数据的日期中，单日净实收最低和最高均为 -2.500 元（2026-11-10、2026-11-16）。"
    )
    data["rows"] = [["2026-11-10", "1"], ["2026-11-10", "2"]]
    assert http.post("/internal/v1/query/series-summary", json=data).json() == {"text": None}


@pytest.mark.parametrize("quote,repeat", [("这三处", True), (None, False)])
def test_member_count_alone_does_not_authorize_historical_set(monkeypatch, quote, repeat):
    """
    数量相同的新名单不能直接沿用，集合指代必须回到本轮原话。
    """
    from dataocean_ai.query import turns

    recent = [
        {
            "requestId": "p",
            "plan": {
                "metric": "运费",
                "filters": [{"member": True, "value": value} for value in ("东区", "北区", "南区")],
            },
        }
    ]
    job = contracts.ContextJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        question="把这三处的合计切换到十二月",
        memory={"recent": recent},
    )
    proposal = contracts.QuestionIntent(
        retrievalQuery=job.question, goal={"measure": "合计"}, conditions=[], objectScope="QUERY"
    )
    provider = AsyncMock(
        side_effect=[
            (turns.CollectionReference(reference=quote), None),
            (turns.TurnChoice(mode="独立查询"), None),
        ]
    )
    monkeypatch.setattr(turns, "generate", provider)
    result = asyncio.run(turns.choose_turn(job, {"三": 3, "十二": 12}, proposal))
    if repeat:
        assert result.repeat and result.month == 12 and result.requestId == "p"
    else:
        assert result is None


@pytest.mark.parametrize("scope", ["厂", "不在原句中的字段", None])
def test_unresolved_reference_needs_real_original_noun(monkeypatch, scope):
    """
    跨度量引用必须使用当轮可见维度，不允许历史编码成为本轮声明。
    """
    from dataocean_ai.query import turns

    jobs = {
        "recent": [
            {
                "requestId": "x",
                "question": "西厂一月产量",
                "plan": {"metric": "产量", "filters": [{"value": "internal"}]},
            }
        ]
    }
    job = contracts.ContextJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        question="上面那家厂二月的耗电量",
        memory=jobs,
    )
    current = contracts.QuestionIntent(
        retrievalQuery=job.question,
        objectScope="UNRESOLVED",
        memberReference="上面那家厂",
        conditions=[],
        goal={"measure": "耗电量"},
    )
    provider = AsyncMock(return_value=(turns.PositionChoice(scope=scope), None))
    monkeypatch.setattr(turns, "generate", provider)
    result = asyncio.run(turns.reference_or_missing(job, current, {"二": 2}))
    if scope == "厂":
        assert result.scope == scope and result.month == 2
    else:
        assert result is None
    assert "internal" not in provider.await_args.args[2]


def test_reference_recovers_only_a_shared_spoken_field(monkeypatch):
    """
    用户使用业务名末尾的简称时，必须同时被本轮原话和上次实际筛选值证实。
    """
    from dataocean_ai.query import turns

    previous = {
        "question": "北城分厂耗电量",
        "requestId": "old",
        "plan": {"filters": [{"value": "北城分厂"}]},
    }
    job = contracts.ContextJob(
        model=model_config("OPENAI_CHAT_COMPLETIONS"),
        question="那家厂的产量呢",
        memory={"recent": [previous]},
    )
    current = contracts.QuestionIntent(
        retrievalQuery=job.question,
        conditions=[],
        objectScope="UNRESOLVED",
        memberReference="那家厂",
    )
    provider = AsyncMock(return_value=(turns.PositionChoice(scope="分厂"), None))
    monkeypatch.setattr(turns, "generate", provider)
    assert asyncio.run(turns.reference_or_missing(job, current, {})).scope == "厂"
    previous["plan"]["filters"][0]["value"] = "internal"
    assert asyncio.run(turns.reference_or_missing(job, current, {})) is None


def test_invalid_filter_mode_gets_one_schema_correction(monkeypatch):
    """
    结构错误只校正一次，模式和编辑动作不在程序中互相猜测。
    """
    from dataocean_ai.adapters.chat import StructuredOutputError

    job = contracts.ContextJob(model=model_config("OPENAI_CHAT_COMPLETIONS"), question="北区用量")
    valid = contracts.QuestionIntent(
        retrievalQuery=job.question,
        objectScope="QUERY",
        conditions=[{"phrase": "北区用量", "value": "北区", "mode": "INCLUDE"}],
        ambiguous=False,
    )
    provider = AsyncMock(
        side_effect=[
            StructuredOutputError("MODEL_FORMAT", ("conditions:literal_error",)),
            (valid, None),
        ]
    )
    monkeypatch.setattr(understanding, "generate", provider)
    result = asyncio.run(understanding.understand_question(job))
    assert result.conditions[0].mode == "INCLUDE" and provider.await_count == 2
    assert "不得把替换动作填入 mode" in provider.await_args.args[1]


@pytest.mark.parametrize(
    "path,body,expected",
    [
        (
            "dispatch",
            {"version": 3, "stage": "EVIDENCE", "facts": ["INHERIT"]},
            {"stage": "EVIDENCE", "action": "REUSE"},
        ),
        (
            "priority",
            {"intent": {"retrievalQuery": "产量"}, "metrics": [[], []]},
            {"order": [0, 1]},
        ),
        (
            "scope-binding",
            {"question": "工单数量", "intent": {"retrievalQuery": "工单数量"}, "domains": []},
            {"retrievalQuery": "工单数量"},
        ),
    ],
)
def test_observations_use_typed_routes(http, path, body, expected):
    """
    经正式路由和输入模型处理观察数据；未知字段不能通过契约。
    """
    url = "/internal/v1/query/" + path
    response = http.post(url, json=body)
    assert response.status_code == 200
    assert response.json().items() >= expected.items()
    assert http.post(url, json=body | {"sql": "outside"}).status_code == 422


def test_old_clarification_receipt_does_not_gain_a_snapshot():
    """
    旧回执缺少快照，新回执必须保留原来的问题和未完成提示。
    """
    saved = contracts.ClarificationContext(answers=["甲区"])
    assert "snapshot" not in saved.model_dump()
    saved.snapshot = contracts.Intent(retrievalQuery="能耗", prompt="指定日期")
    assert saved.model_dump()["snapshot"]["prompt"] == "指定日期"


def test_recall_ranks_across_pages_without_reembedding(monkeypatch):
    """
    第二批的强命中必须参加统一排名，同一模型修订只编码一次。
    """
    query = contracts.Retrieval(
        question="累计工时", indexes=[index(str(n)) for n in range(1, 18)], remainingSeconds=12
    )
    embed = AsyncMock(return_value=[[1.0]])
    monkeypatch.setattr(retrieval, "embed", embed)

    def candidate(source, vector):
        """
        每个发布都有不同相似度，最高命中在最后一页。
        """
        return [
            (
                int(source.binding) / 20,
                contracts.Hit(binding=source.binding, ordinal=0, digest=source.fragments[0].digest),
            )
        ]

    monkeypatch.setattr(retrieval, "search", candidate)
    hits = asyncio.run(retrieval.recall(query))
    assert [int(item.binding) for item in hits] == list(range(17, 5, -1))
    embed.assert_awaited_once()
