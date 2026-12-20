"""工作流在真实节点之间保留已解决的目标，不进入下一次模型调用。"""

import asyncio

import pytest

from dataocean_ai.adapters.chat import ModelFailure
from dataocean_ai.query import workflow
from dataocean_ai.query.contracts import ContextJob, Intent, ModelJob, Plan, QueryGoal


def test_clarification_composes_previous_answers(monkeypatch):
    """回答度量不删除已有维度，追问中出现的其它度量不能当作答复。"""
    job = ContextJob.model_validate(
        {
            "model": {
                "revisionId": "1",
                "protocol": "OPENAI_CHAT_COMPLETIONS",
                "endpoint": "https://fixture.invalid",
                "modelName": "fixture",
            },
            "question": "净能耗",
            "originalQuestion": "按车间统计能耗",
            "clarification": "净能耗还是总能耗？",
            "prior": {"answers": ["只看甲厂"], "goal": {"dimension": "车间", "measure": "能耗"}},
        }
    )

    async def amend(current, amendment):
        """只对本次补充执行一次原话抽取。"""
        assert current is job and amendment
        return Intent(
            retrievalQuery="统计净能耗",
            conditions=[],
            ambiguous=False,
            resolvesClarification=True,
            goal=QueryGoal(measure="净能耗"),
        )

    monkeypatch.setattr(workflow, "understand_question", amend)
    merged = asyncio.run(workflow.run("amend", job))
    assert merged.goal.measure == "净能耗" and merged.goal.dimension == "车间"
    assert merged.resolvesClarification
    invalid = merged.model_copy(update={"goal": QueryGoal(measure="总能耗")})
    assert workflow.merge_goal(job, invalid).ambiguous


def test_resolved_slot_cannot_be_asked_again(monkeypatch):
    """结构不一致与用户未回答分开处理，旧任务仍可真正追问。"""

    async def repeat(phase, job):
        """模拟已耗尽节点内纠正额度。"""
        return Plan(decision="CLARIFY", clarification="请再说一次")

    monkeypatch.setattr(workflow, "decide", repeat)
    job = ModelJob.model_construct(resolvedClarification=True)
    with pytest.raises(ModelFailure, match="QUERY_BINDING_CONFLICT"):
        asyncio.run(workflow.run("plan", job))
    old = job.model_copy(update={"resolvedClarification": None})
    assert asyncio.run(workflow.run("plan", old)).decision == "CLARIFY"


@pytest.mark.parametrize("section", [0, 1])
def test_knowledge_selection_is_bound_to_verified_section(monkeypatch, section):
    """引用必须来自本轮同版片段，序号零是合法章节。"""

    async def select(phase, job):
        """模型只能选择身份。"""
        return Plan(decision="KNOWLEDGE", binding="8", section=section)

    monkeypatch.setattr(workflow, "decide", select)
    job = ModelJob.model_construct(evidence=[{"binding": "8", "section": 0, "text": "业务日定义"}])
    if section == 0:
        assert asyncio.run(workflow.run("plan", job)).decision == "KNOWLEDGE"
    else:
        with pytest.raises(ModelFailure, match="QUERY_PLAN_INVALID"):
            asyncio.run(workflow.run("plan", job))


def test_provider_failure_uses_structured_codes_only():
    """余额、限流及格式异常分别记账，正文不能冒充状态码。"""
    from dataocean_ai.adapters.model_receipts import provider_failure

    assert provider_failure(400, {"error": {"code": "insufficient_quota"}}) == "MODEL_QUOTA"
    assert provider_failure(429, {"type": "insufficient_quota"}) == "MODEL_QUOTA"
    assert provider_failure(429, {"message": "insufficient_quota"}) == "MODEL_RATE_LIMIT"
    assert provider_failure(402) == "MODEL_QUOTA"
    assert provider_failure(400, {"error": []}) == "MODEL_FORMAT"
