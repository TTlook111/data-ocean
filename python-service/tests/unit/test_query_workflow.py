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


def test_knowledge_and_mixed_routes(monkeypatch):
    """纯定义只选择章节，混合答复必须保留实查计划。"""
    from dataocean_ai.query.contracts import AnswerIntent, ChapterChoice

    model = {
        "revisionId": "1",
        "protocol": "OPENAI_CHAT_COMPLETIONS",
        "endpoint": "https://fixture.invalid",
        "modelName": "fixture",
        "timeoutSeconds": 10,
        "apiKey": "fixture",
    }
    goal = QueryGoal(answer=AnswerIntent(mode="KNOWLEDGE", calculations=[]))
    job = ModelJob(
        model=model,
        question="服务完成日如何界定",
        goal=goal,
        evidence=[{"binding": "4", "section": 0, "text": "服务完成时刻归属的业务日"}],
    )
    calls = []

    async def choose(model, system, payload, schema):
        """知识分支没有 SQL 操作值可选。"""
        calls.append(schema)
        return ChapterChoice(index=0), None

    async def plan(phase, job):
        """数据分支仍需验证结构化计划。"""
        calls.append(phase)
        return Plan(decision="READY", binding="4", operation="SUM")

    monkeypatch.setattr(workflow, "generate", choose)
    monkeypatch.setattr(workflow, "decide", plan)
    selected = asyncio.run(workflow.run("plan", job))
    assert selected.decision == "KNOWLEDGE" and selected.section == 0
    mixed = QueryGoal(answer=AnswerIntent(mode="MIXED", calculations=[]))
    assert (
        asyncio.run(workflow.run("plan", job.model_copy(update={"goal": mixed}))).decision
        == "READY"
    )
    assert calls == [ChapterChoice, "plan"]


def test_v2_intent_bound_before_planning(monkeypatch):
    """运行实际理解和图路由，只代替外部提供方。"""
    from dataocean_ai.query import understanding
    from dataocean_ai.query.contracts import QuestionIntent

    model = {
        "revisionId": "1",
        "protocol": "OPENAI_CHAT_COMPLETIONS",
        "endpoint": "https://fixture.invalid",
        "modelName": "fixture",
        "timeoutSeconds": 10,
        "apiKey": "fixture",
    }
    job = ContextJob(model=model, question="合格率的分母如何定义", workflowVersion=2)

    async def classify(model, prompt, text, schema):
        """定义问答不应在规划前丢失目标。"""
        assert schema is QuestionIntent and "KNOWLEDGE" in prompt
        return QuestionIntent(
            retrievalQuery=job.question,
            objectScope="QUERY",
            conditions=[],
            ambiguous=False,
            goal={"measure": "合格率", "answer": {"mode": "KNOWLEDGE", "calculations": []}},
        ), None

    monkeypatch.setattr(understanding, "generate", classify)
    result = asyncio.run(workflow.run("intent", job))
    assert result.goal.answer.mode == "KNOWLEDGE"
    assert result.goal.measure == "合格率"
