"""
不同行业的计量对象、全量与排除不能相互替代。
"""

import pytest

from dataocean_ai.query.contracts import Intent, ModelJob, QueryGoal, RequestedTerm
from dataocean_ai.query.roles import RoleProof, apply_proof, unavailable


def request(text, value):
    """
    同一句出现对象和条件时，原话和角色必须同时保留。
    """
    return Intent(
        retrievalQuery=text,
        conditions=[RequestedTerm(phrase=text, value=value, mode="INCLUDE")],
        goal=QueryGoal(subset=value, answer={"mode": "DATA", "calculations": []}),
    )


def test_count_predicate_keeps_exclusion_direction():
    """
    明确排除不允许退化成另一个正向状态。
    """
    text = "未停运的线路有多少条"
    proof = RoleProof(kind="COUNT_KEYS", expression="线路", role="EXCLUDE", value="停运")
    result = apply_proof(request(text, "未停运的"), text, proof, None)
    assert result.goal.subset is None
    # 未取得本轮实际值域前，不能假定“未停运”不是另一个独立状态。
    assert result.conditions[0].value == "未停运的"
    invalid = apply_proof(
        request(text, "未停运的"), text, proof.model_copy(update={"value": "运行"}), None
    )
    assert invalid.conditions[0].value == "未停运的"


def test_all_is_a_role_not_an_implicit_filter_removal():
    """
    同名业务值的最终确认仍由平台依据目录完成。
    """
    text = "所有工种都参加统计"
    proof = RoleProof(
        kind="COUNT_KEYS", expression="统计", role="ALL", value="所有工种", operator="所有"
    )
    result = apply_proof(request(text, "所有工种"), text, proof, None)
    assert result.goal.whole == "所有工种"
    assert result.conditions[0].value == "所有工种"


@pytest.mark.parametrize(
    ("role", "reason"), [("EXCLUDE", "MISSING_SHARE_EXCLUSION"), ("UNION", "MISSING_SHARE_UNION")]
)
def test_share_set_does_not_become_a_single_positive_value(role, reason):
    """
    硬约束不依赖模型是否错误地选择某个等式公式。
    """
    text = "未达标设备占全体设备的百分之几"
    proof = RoleProof(
        kind="SHARE", expression="未达标设备", role="NUMERATOR", value="达标", numerator=role
    )
    result = apply_proof(request(text, "未达标"), text, proof, {"operation": "share"})
    job = ModelJob.model_construct(question=text, evidence=[{}], goal=result.goal)
    assert unavailable(job).decision == reason
    assert result.goal.subset == "未达标"


def test_scope_uses_only_unique_proven_values():
    """
    两个相同字段、完整命名值或多重否定不得被隐式改写。
    """
    import asyncio

    from dataocean_ai.query.roles import ScopeInput, align_scope

    domain = dict(
        kind="COLUMN",
        objectId="2",
        id="3",
        revision="7",
        label="rail.state",
        businessName="线路状态",
        mappings=[{"code": "X", "meaning": "停运"}],
    )

    def choice(raw, *domains):
        """
        只给定实际结构，不使用试题身份。
        """
        job = ScopeInput(
            term={"phrase": raw, "value": raw, "source": "QUESTION", "mode": "INCLUDE"},
            domains=domains,
        )
        return asyncio.run(align_scope(job))

    assert choice("未停运的", domain).value == "停运"
    assert choice("未停运", domain).role == "EXCLUDE"
    assert choice("所有状态", domain).role == "ALL"
    assert choice("所有班次", domain).role == "KEEP"
    assert choice("所有状态", domain, domain | {"id": "5"}).role == "KEEP"
    assert choice("并非未停运", domain).role == "KEEP"
    assert (
        choice(
            "未停运",
            domain | {"mappings": [*domain["mappings"], {"code": "O", "meaning": "未停运"}]},
        ).role
        == "KEEP"
    )


def test_period_and_unfilled_coverage_are_not_two_filters():
    """
    独立全量分句前的自然月不能占用一个待填条件。
    """
    from dataocean_ai.query.contracts import QuestionIntent
    from dataocean_ai.query.understanding import normalize_roles

    clauses = ["2025年4月任务总数", "所有阶段都统计"]
    result = QuestionIntent(
        retrievalQuery="任务",
        objectScope="QUERY",
        ambiguous=True,
        ambiguity="SCOPE",
        conditions=[
            {"phrase": clauses[0], "value": "2025年4月", "mode": "INCLUDE"},
            {"phrase": clauses[1]},
        ],
        goal=QueryGoal(whole="2025年4月", answer={"mode": "DATA", "calculations": []}),
    )
    fixed = normalize_roles(result, clauses, "。".join(clauses))
    assert fixed.goal.whole is None and len(fixed.conditions) == 1
    assert fixed.conditions[0].phrase == clauses[1]


def test_predicate_only_count_preserves_user_condition():
    """
    没有分母时也不能把原话中确切的计数谓词遗失。
    """
    text = "归档的工单有多少"
    intent = request(text, "归档的工单").model_copy(update={"conditions": []})
    result = apply_proof(
        intent,
        text,
        RoleProof(kind="COUNT_KEYS", expression="工单", role="FILTER", value="归档"),
        None,
    )
    assert result.conditions[0].value == "归档" and result.goal.subset is None


def test_aggregation_is_not_a_keyed_sum_without_separate_grain():
    """
    分组和指标的重复描述不能成为独立去重键。
    """
    text = "按区域汇总用电量"
    intent = Intent(
        retrievalQuery=text,
        conditions=[],
        goal=QueryGoal(
            measure="用电量", dimension="区域", answer={"mode": "DATA", "calculations": []}
        ),
    )
    proof = RoleProof(
        kind="SUM_ONCE", expression=text, role="NONE", value="", multiplicity="按区域汇总"
    )
    assert apply_proof(intent, text, proof, None).goal.answer.requirement.kind == "MEASURE"


@pytest.mark.parametrize(
    ("question", "mode"),
    [
        ("说明用水量的定义，同时查2026年5月3日的实际数值", "MIXED"),
        ("给出用水量的口径和2026年5月3日的实际用水量", "MIXED"),
        ("说明用水量的口径，2026年5月3日不用查询实际数值", "KNOWLEDGE"),
        ("解释用水量的定义和实际数值的区别", "KNOWLEDGE"),
    ],
)
def test_answer_mode_requires_explicit_realtime_request(question, mode):
    """
    同句要求定义及实查仍须完整交付，否定查询和术语说明不能触发取数。
    """
    from dataocean_ai.query.contracts import QuestionIntent
    from dataocean_ai.query.understanding import normalize_roles

    intent = QuestionIntent(
        retrievalQuery=question,
        objectScope="QUERY",
        conditions=[],
        goal=QueryGoal(measure="用水量", answer={"mode": "KNOWLEDGE", "calculations": []}),
    )
    assert normalize_roles(intent, [question], question).goal.answer.mode == mode


@pytest.mark.parametrize(
    "suffix",
    ["不包括甲区吗？", "不包含甲区和乙区", "不是不含甲区", "排除甲区的占比", "不含甲区或乙区"],
)
def test_exclusion_fragment_cannot_override_a_question_or_a_list(suffix):
    """
    不把边界询问、复合范围或计算要求当作独立单值排除。
    """
    from dataocean_ai.query.contracts import QuestionIntent
    from dataocean_ai.query.understanding import normalize_roles

    text = "统计流量，" + suffix
    ask = QuestionIntent(
        retrievalQuery=text,
        objectScope="QUERY",
        conditions=[],
        goal=QueryGoal(measure="流量", answer={"mode": "DATA", "calculations": []}),
    )
    assert not normalize_roles(ask, [text], text).conditions


def test_rank_role_proof_receives_grounded_measure_not_result_count(monkeypatch):
    """
    理解阶段角色核对复用已定位排序度量，完整原问仍可独立核对范围。
    """
    import asyncio
    import json
    from unittest.mock import AsyncMock

    from dataocean_ai.query import roles
    from dataocean_ai.query.contracts import ContextJob

    text = "按累计发电量列前三个电站"
    target = QueryGoal(
        measure="累计发电量",
        dimension="电站",
        ranking={"order": "DESC", "limit": 3},
        answer={"mode": "DATA", "calculations": []},
    )
    job = ContextJob(
        question=text,
        workflowVersion=4,
        model={
            "protocol": "OPENAI_CHAT_COMPLETIONS",
            "revisionId": "21",
            "endpoint": "https://provider.invalid/v1",
            "modelName": "test",
            "timeoutSeconds": 8,
            "apiKey": "synthetic",
        },
    )
    # 模拟已批准的模型调用，角色必须根据度量原词而不是结果组数给出证据。
    result = Intent(retrievalQuery=text, goal=target, conditions=[])
    proof = RoleProof(kind="MEASURE", expression="累计发电量", role="NONE", value="")
    call = AsyncMock(return_value=(proof, None))
    monkeypatch.setattr(roles, "generate", call)
    verified = asyncio.run(roles.verify_roles(job, result, None))
    payload = json.loads(call.await_args.args[2])
    assert payload["rankedMeasure"] == "累计发电量"
    assert payload["statement"] == text
    assert verified.goal.answer.requirement.kind == "MEASURE"
    assert verified.goal.ranking.limit == 3
    assert roles.ranked_measure(target.model_copy(update={"measure": "虚构名"}), text) == ""
