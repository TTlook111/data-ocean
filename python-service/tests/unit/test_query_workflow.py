"""
工作流在真实节点之间保留已解决的目标，不进入下一次模型调用。
"""

import asyncio

import pytest

from dataocean_ai.adapters.chat import ModelFailure
from dataocean_ai.query import workflow
from dataocean_ai.query.contracts import ContextJob, Intent, ModelJob, Plan, QueryGoal


def test_clarification_composes_previous_answers(monkeypatch):
    """
    回答度量不删除已有维度，追问中出现的其它度量不能当作答复。
    """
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
        """
        只对本次补充执行一次原话抽取。
        """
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
    """
    结构不一致与用户未回答分开处理，旧任务仍可真正追问。
    """

    async def repeat(phase, job):
        """
        模拟已耗尽节点内纠正额度。
        """
        return Plan(decision="CLARIFY", clarification="请再说一次")

    monkeypatch.setattr(workflow, "decide", repeat)
    job = ModelJob.model_construct(resolvedClarification=True)
    with pytest.raises(ModelFailure, match="QUERY_BINDING_CONFLICT"):
        asyncio.run(workflow.run("plan", job))
    old = job.model_copy(update={"resolvedClarification": None})
    assert asyncio.run(workflow.run("plan", old)).decision == "CLARIFY"


@pytest.mark.parametrize("section", [0, 1])
def test_knowledge_selection_is_bound_to_verified_section(monkeypatch, section):
    """
    引用必须来自本轮同版片段，序号零是合法章节。
    """

    async def select(phase, job):
        """
        模型只能选择身份。
        """
        return Plan(decision="KNOWLEDGE", binding="8", section=section)

    monkeypatch.setattr(workflow, "decide", select)
    job = ModelJob.model_construct(evidence=[{"binding": "8", "section": 0, "text": "业务日定义"}])
    if section == 0:
        assert asyncio.run(workflow.run("plan", job)).decision == "KNOWLEDGE"
    else:
        with pytest.raises(ModelFailure, match="QUERY_PLAN_INVALID"):
            asyncio.run(workflow.run("plan", job))


def test_provider_failure_uses_structured_codes_only():
    """
    余额、限流及格式异常分别记账，正文不能冒充状态码。
    """
    from dataocean_ai.adapters.model_receipts import provider_failure

    assert provider_failure(400, {"error": {"code": "insufficient_quota"}}) == "MODEL_QUOTA"
    assert provider_failure(429, {"type": "insufficient_quota"}) == "MODEL_QUOTA"
    assert provider_failure(429, {"message": "insufficient_quota"}) == "MODEL_RATE_LIMIT"
    assert provider_failure(400, {"type": "Arrearage", "code": "Arrearage"}) == "MODEL_QUOTA"
    assert provider_failure(400, {"error": {"code": "Arrearage"}}) == "MODEL_QUOTA"
    assert provider_failure(400, {"message": "Arrearage"}) == "MODEL_FORMAT"
    assert provider_failure(402) == "MODEL_QUOTA"
    assert provider_failure(400, {"error": []}) == "MODEL_FORMAT"


def test_knowledge_and_mixed_routes(monkeypatch):
    """
    纯定义只选择章节，混合答复必须保留实查计划。
    """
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
        """
        知识分支没有 SQL 操作值可选。
        """
        calls.append(schema)
        return ChapterChoice(index=0), None

    async def plan(phase, job):
        """
        数据分支仍需验证结构化计划。
        """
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
    """
    运行实际理解和图路由，只代替外部提供方。
    """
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
        """
        定义问答不应在规划前丢失目标。
        """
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


def test_v3_output_roles_and_calendar_evidence():
    """
    不同领域都不能把时间值当成业务过滤，排除条件必须保留。
    """
    from dataocean_ai.query.contracts import QuestionIntent
    from dataocean_ai.query.understanding import normalize_roles

    clauses = ["2024 年 2 月 29 日每天的故障数", "列出算法"]
    term = {"phrase": clauses[0], "value": "2024 年 2 月 29 日", "mode": "INCLUDE"}
    raw = QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=clauses[0],
        ambiguous=False,
        conditions=[term, term | {"mode": "EXCLUDE"}],
        outputs=["DATA", "KNOWLEDGE"],
        goal={
            "measure": "故障数",
            "dimension": "每天",
            "whole": "每天",
            "answer": {"mode": "DATA", "calculations": ["DIVISION"]},
        },
    )
    fixed = normalize_roles(raw, clauses, "。".join(clauses))
    assert fixed.goal.answer.mode == "MIXED"
    assert fixed.goal.axis == "每天" and fixed.goal.dimension is None and fixed.goal.whole is None
    assert [term.mode for term in fixed.conditions] == ["EXCLUDE"]
    job = ContextJob.model_construct(question=clauses[0], workflowVersion=3)
    from types import SimpleNamespace

    answer = workflow.freeze_answer({"result": fixed}, SimpleNamespace(context={"job": job}))
    assert answer["result"].goal.answer.calculations == []


def test_question_about_inclusion_requires_same_version_explanation():
    """
    多句中询问计算边界要同时交付依据，明确要求筛选时仍只读数据。
    """
    from dataocean_ai.query.contracts import QuestionIntent
    from dataocean_ai.query.understanding import normalize_roles

    statement = "昨日各站点运行时长是多少"
    raw = QuestionIntent(
        objectScope="QUERY",
        retrievalQuery=statement,
        conditions=[],
        ambiguous=False,
        outputs=["DATA", "CONTEXT"],
        goal={"answer": {"mode": "DATA", "calculations": []}},
    )
    for tail, expected in [
        ("停机时间算进去吗", "MIXED"),
        ("调试也计入了吗", "MIXED"),
        ("只统计夜班", "DATA"),
    ]:
        result = normalize_roles(raw, [statement, tail], statement + "？" + tail + "？")
        assert result.goal.answer.mode == expected and not result.conditions


def test_v3_month_reply_is_not_reinterpreted_as_a_filter():
    """
    已补齐明确月份后不重复申请模型凭据或产生第二个未绑定条件。
    """
    from dataocean_ai.query.contracts import ClarificationContext

    prior = ClarificationContext(
        answers=[], goal={"measure": "能耗", "answer": {"mode": "DATA", "calculations": []}}
    )
    job = ContextJob.model_construct(
        question="2024年2月", originalQuestion="29号的能耗", workflowVersion=3, prior=prior
    )
    result = asyncio.run(workflow.run("amend", job))
    assert result.resolvesClarification and not result.conditions and result.goal.measure == "能耗"


@pytest.mark.parametrize(
    "original,reply",
    [
        ("2月29日北站的读数是多少？", "2024年2月"),
        ("北站3月12日至15日的读数", "2026-03"),
    ],
)
def test_clarified_calendar_does_not_replace_a_business_member(original, reply):
    """
    补齐年份后保留用户明示的站点，不再把年月送给模型当作替换筛选。
    """
    from dataocean_ai.query.contracts import ClarificationContext

    previous = Intent(
        retrievalQuery=original,
        conditions=[{"phrase": original, "value": "北站", "mode": "INCLUDE"}],
        goal=QueryGoal(measure="读数", answer={"mode": "DATA", "calculations": []}),
        ambiguous=False,
    )
    prior = ClarificationContext(answers=[], goal=previous.goal, snapshot=previous)
    job = ContextJob.model_construct(
        question=reply,
        originalQuestion=original,
        workflowVersion=3,
        prior=prior,
        clarification="请确认要查询的完整年月。",
    )
    result = asyncio.run(workflow.run("amend", job))
    assert result.resolvesClarification and not result.ambiguous
    assert [(item.value, item.source) for item in result.conditions] == [("北站", "QUESTION")]


def test_intent_contract_matches_multiple_clause_requirements():
    """
    每个分句只分配一次答复角色，单句仍由完整目标决定。
    """
    import json

    from dataocean_ai.query.contracts import QuestionIntent
    from dataocean_ai.query.understanding import schema_prompt

    prompt = schema_prompt(QuestionIntent, output_count=2)
    shape = json.loads(prompt[prompt.index("{") :])
    assert "outputs" in shape["required"]
    assert (
        shape["properties"]["outputs"]["minItems"]
        == shape["properties"]["outputs"]["maxItems"]
        == 2
    )
    assert "answer" in shape["$defs"]["QueryGoal"]["required"]


@pytest.mark.parametrize("subset,expected", [(None, []), ("合格", ["PERCENT"])])
def test_period_change_and_subset_percentage_are_independent(monkeypatch, subset, expected):
    """
    没有分子条件的两期对比不能被误当作占比，真实子集仍保留该约束。
    """
    job = ContextJob.model_construct(
        question="比较2024年3月和4月的工单数",
        workflowVersion=3,
        memory={"timeAnchor": "2026-12-01T00:00:00Z"},
    )

    async def classify(job, amendment):
        """
        模拟把后续涨跌幅一起标进指标的理解回包。
        """
        return Intent(
            retrievalQuery="工单",
            conditions=[],
            goal=QueryGoal(subset=subset, answer={"mode": "DATA", "calculations": ["PERCENT"]}),
        )

    monkeypatch.setattr(workflow, "understand_question", classify)
    result = asyncio.run(workflow.run("intent", job))
    assert result.goal.answer.calculations == expected


def test_provider_aggregation_cannot_override_the_bound_operation():
    """
    提供方将基础汇总放入附加运算时仅在模型输入边界归一。
    原始数据、其他运算及正式传输契约都不能被改写或放宽。
    """
    import pytest
    from pydantic import ValidationError

    from dataocean_ai.query.contracts import Intent, QuestionIntent, SupplementIntent

    goal = {"measure": "用量", "answer": {"mode": "DATA", "calculations": ["SUM"]}}
    reply = {"goal": goal, "retrievalQuery": "用量", "ambiguous": False}
    assert QuestionIntent(**reply, objectScope="QUERY").goal.answer.calculations == []
    assert SupplementIntent(**reply, edits=[]).goal.answer.calculations == []
    assert goal["answer"]["calculations"] == ["SUM"]
    with pytest.raises(ValidationError):
        # 持久化回执不能接受非协议值。
        Intent(**reply)
    for invalid in (["SUM", "DIVISION"], ["UNKNOWN"]):
        # 不允许通过删除无效项把复合运算降级成一个数量。
        with pytest.raises(ValidationError):
            QuestionIntent(
                **{**reply, "goal": {"answer": {"mode": "DATA", "calculations": invalid}}},
                objectScope="QUERY",
            )


def test_new_question_cannot_claim_a_clarification_receipt():
    """
    同一会话的历史回指仍是新问题，只有原轮补答可以确认已解决。
    """
    from dataocean_ai.query.contracts import QuestionIntent, SupplementIntent

    assert "resolvesClarification" not in QuestionIntent.model_json_schema()["properties"]
    assert "resolvesClarification" in SupplementIntent.model_json_schema()["properties"]
    for flag in [True, False]:
        # 服务端不能收到会使 Java 拒绝新请求的补答凭据。
        reply = QuestionIntent(
            objectScope="QUERY",
            retrievalQuery="同一站点",
            scopeReference="站点",
            goal={"answer": {"mode": "DATA", "calculations": []}},
            conditions=[],
            resolvesClarification=flag,
        )
        assert reply.scopeReference == "站点" and reply.resolvesClarification is None
        assert "resolvesClarification" not in reply.model_dump()


@pytest.mark.parametrize(
    "version,structured,scoped",
    [(None, False, False), (2, True, False), (3, True, True), (4, True, True)],
)
def test_frozen_intent_protocol_keeps_scope_semantics(version, structured, scoped):
    """
    新旧请求版本具有明确且一致的答复、范围能力，不改变旧输入序列化形状。
    """
    item = ContextJob(
        question="查询已确认净额",
        model={
            "revisionId": "1",
            "protocol": "OPENAI_CHAT_COMPLETIONS",
            "modelName": "local",
            "endpoint": "local",
        },
        workflowVersion=version,
    )
    assert item.structured_answer is structured
    assert item.scoped_workflow is scoped
    assert item.model_dump().get("workflowVersion") == version
    assert "structured_answer" not in item.model_dump()
    assert "scoped_workflow" not in item.model_dump()
