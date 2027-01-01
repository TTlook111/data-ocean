"""
验证治理建议的按需取证与逐轮资格核对。
"""

import asyncio
import json
from contextlib import asynccontextmanager
from types import SimpleNamespace

import httpx
import pytest
from langchain_core.language_models.fake_chat_models import FakeMessagesListChatModel
from langchain_core.messages import AIMessage
from pydantic import Field

from dataocean_ai.adapters.chat import (
    CallReceipt,
    ChatConfiguration,
    ModelFailure,
    StructuredOutputError,
)
from dataocean_ai.governance import suggestion_agent, table_description
from dataocean_ai.governance.table_description import ModelAnswer


class FixtureModel(FakeMessagesListChatModel):
    """
    以预设模型回复驱动正式 Agent 的工具和结果节点。
    """

    # 保留各轮实际绑定的工具名称，核对工具退场后的模型调用。
    tools_by_call: list[set[str]] = Field(default_factory=list)

    def bind_tools(self, tools, **kwargs):
        """
        由固定的测试回复决定工具调用。
        """
        self.tools_by_call.append({getattr(tool, "name", "") for tool in tools})
        return self


@pytest.mark.parametrize("revoked", [False, True])
@pytest.mark.parametrize("batch", [False, True])
def test_agent_reads_current_task_evidence_and_rechecks(
    monkeypatch, revoked: bool, batch: bool
) -> None:
    """
    模型要求补取样本时取证，第二轮之前撤权则阻止生成。
    """
    calls = 0
    # 同一批工具调用也要逐个核对范围。越界字段不占轮次，唯一目标允许省略字段名。
    fields = ["unrelated", None, None] if batch else ["status"]
    reads = []
    model = FixtureModel(
        responses=[
            AIMessage(
                content="",
                tool_calls=[
                    {
                        "name": "read_field_values",
                        "args": {"reason": "MEANING", "field": field},
                        "id": f"read{i}",
                    }
                    for i, field in enumerate(fields)
                ],
            ),
            AIMessage(
                content="",
                tool_calls=[
                    {
                        "name": "ModelAnswer",
                        "args": {
                            "fields": [
                                {"field": "meaning", "value": "销售订单状态", "citations": ["E1"]}
                            ]
                        },
                        "id": "answer",
                    },
                ],
            ),
        ]
    )

    @asynccontextmanager
    async def session(_config):
        """
        用合成模型替换提供方网络，保留 Agent 的执行循环。
        """
        yield model

    async def recheck():
        """
        模拟第二次发送前的平台复查结果。
        """
        nonlocal calls
        calls += 1
        if revoked and calls == 2:
            # 任务失效时不能继续发送工具回执。
            raise ModelFailure("STALE_INPUT")

    monkeypatch.setattr(suggestion_agent, "model_session", session)
    settings = ChatConfiguration.model_validate(
        {
            "revisionId": "17",
            "protocol": "OPENAI_CHAT_COMPLETIONS",
            "endpoint": "https://model.example.invalid",
            "modelName": "test",
            "timeoutSeconds": 15,
            "apiKey": "fixture-only",
        }
    )
    prompt = json.dumps(
        {
            "targetColumn": {"name": "status"},
            "allowedFields": ["meaning"],
            "columns": [],
            "sourceExcerpts": [{"id": "E1", "text": "status 表示销售订单状态"}],
        }
    )

    async def sample(_round, _reason, _field):
        """
        样本工具只供首次调用，下一次生成必须重新核权。
        """
        reads.append((_round, _field))
        return {"status": "SUCCEEDED", "values": ["A"], "remaining": 0 if batch else 1}

    operation = suggestion_agent.generate_with_evidence(
        settings, prompt, ModelAnswer, recheck, sample
    )
    if revoked:
        # 确认第二次调用没有因为工具选择而绕过权限。
        with pytest.raises(ModelFailure, match="STALE_INPUT"):
            asyncio.run(operation)
        assert model.i == 1
    else:
        # 只有真实取用的备注和固定修订才进入回执。
        answer, receipt = asyncio.run(operation)
        assert receipt.revision_id == "17"
        assert answer.fields[0].citations == ["E1"]
    assert calls == 2 and reads == [(1, "status")]


@pytest.mark.parametrize(
    ("kind", "native_final"),
    [("TABLE", False), ("COLUMN", False), ("RELATION", False), ("METRIC", False), ("METRIC", True)],
)
def test_all_governance_nodes_can_request_a_sample(
    monkeypatch, kind: str, native_final: bool
) -> None:
    """
    四种建议都能按需取值，工作者请求绑定原任务且每轮外发前复核。
    """
    requests = []
    answer_schema = "DiscoveryAnswer" if kind in {"RELATION", "METRIC"} else "ModelAnswer"
    answer = {"candidates": []} if answer_schema == "DiscoveryAnswer" else {"fields": []}
    final_message = (
        AIMessage(content="未返回候选结构" if native_final else json.dumps(answer))
        if kind == "METRIC"
        else AIMessage(
            content="", tool_calls=[{"name": answer_schema, "args": answer, "id": "answer"}]
        )
    )
    fixture = FixtureModel(
        responses=[
            AIMessage(
                content="",
                tool_calls=[
                    {
                        "name": "read_field_values",
                        "args": {"field": "status", "reason": "MEANING"},
                        "id": "read",
                    }
                ],
            ),
            final_message,
        ]
    )

    @asynccontextmanager
    async def session(_config):
        """
        用固定模型响应运行正式取证 Agent。
        """
        yield fixture

    async def finish_candidate(config, _system, prompt, schema):
        """
        原结构化协议复用已获准样本和同一模型修订。
        """
        assert native_final
        assert requests[-1][0] == "recheck"
        assert json.loads(prompt)["sampleExcerpts"] == [{"field": "status", "values": ["已收货"]}]
        return schema.model_validate(answer), CallReceipt(
            revision_id=config.revision_id,
            model_name="test",
            provider_call_id="fixture-result",
            elapsed_ms=2,
            input_tokens=6,
            output_tokens=2,
        )

    def handle(request: httpx.Request) -> httpx.Response:
        """
        记录内部 API 调用并只返回合成依据。
        """
        requests.append((request.url.path.rsplit("/", 1)[-1], dict(request.url.params)))
        if request.url.path.endswith("/model"):
            # 模拟当前任务领取到的模型配置。
            return httpx.Response(
                200,
                json={
                    "data": {
                        "revisionId": "17",
                        "protocol": "OPENAI_CHAT_COMPLETIONS",
                        "endpoint": "https://model.example.invalid",
                        "modelName": "test",
                        "timeoutSeconds": 15,
                        "apiKey": "fixture-only",
                    }
                },
            )
        if request.url.path.endswith("/samples"):
            # 字段名从正文送到 Java，额度用完后应撤下工具。
            assert json.loads(request.content) == {"field": "status"}
            return httpx.Response(
                200, json={"data": {"status": "SUCCEEDED", "values": ["已收货"], "remaining": 0}}
            )
        return httpx.Response(200, json={"data": True})

    async def verify_node() -> None:
        """
        每个节点沿用自己的模型输出契约。
        """
        column = {"name": "status", "type": "VARCHAR", "comment": None}
        discovery = (
            {
                "kind": kind,
                "anchor": "1",
                "tables": [
                    {
                        "id": "1",
                        "name": "orders",
                        "fields": [{**column, "id": "11", "primary": False}],
                        "foreignKeys": [],
                    }
                ],
            }
            if kind in {"RELATION", "METRIC"}
            else None
        )
        context = table_description.SourceContext.model_validate(
            {
                "objectName": "orders",
                "sourceComment": "",
                "columns": [column],
                "contentPaths": ["meaning" if kind == "COLUMN" else "purpose"],
                "notes": [],
                "targetColumn": column if kind == "COLUMN" else None,
                "discovery": discovery,
                "sampleAvailable": True,
            }
        )
        state = {"context": context}
        state.update(table_description.prepare(state))
        async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
            # 各建议通过相同的受认证内部接口完成取证。
            task = {"java_url": "https://fixture.invalid", "request_id": "test", "run_version": 2}
            result = await table_description.invoke_model(
                state, SimpleNamespace(context={**task, "client": client})
            )
        key = "discovered" if discovery else "answer"
        # 定义任务同时返回独立的审核缺口，发现任务沿用原候选结构。
        assert result[key].model_dump() == (answer if discovery else {**answer, "issues": {}})

    monkeypatch.setattr(suggestion_agent, "model_session", session)
    monkeypatch.setattr(suggestion_agent, "generate", finish_candidate)
    monkeypatch.setattr(table_description, "worker_token", lambda: "fixture-token")
    asyncio.run(verify_node())
    assert requests == [
        ("model", {"runVersion": "2"}),
        ("recheck", {"runVersion": "2"}),
        ("samples", {"runVersion": "2", "round": "1", "reason": "MEANING"}),
        ("recheck", {"runVersion": "2"}),
    ] + ([("recheck", {"runVersion": "2"})] if native_final else [])
    assert "read_field_values" in fixture.tools_by_call[0]
    assert "read_field_values" not in fixture.tools_by_call[-1]


@pytest.mark.parametrize(
    "scenario", ["valid", "foreign", "repeated", "expired", "format", "unknown"]
)
@pytest.mark.parametrize("kind", ["METRIC", "RELATION"])
def test_discovery_rechecks_invalid_references_once(monkeypatch, scenario, kind):
    """
    仅凭已完成回执对错用物理列名的建议发起一次纠正。不能重放未知结果或扩大读取。
    """
    from unittest.mock import AsyncMock

    table = {"id": "9", "fields": [{"id": "42", "name": "duration"}]}
    prompt = json.dumps({"scope": {"kind": kind, "tables": [table]}})
    config = SimpleNamespace(revision_id="17")
    receipt = CallReceipt(
        revision_id="17",
        model_name="test",
        provider_call_id=None,
        elapsed_ms=15,
        input_tokens=8,
        output_tokens=3,
    )
    candidate = {
        "name": "操作用时",
        "meaning": "汇总各次用时",
        "rule": "SUM(log.duration)",
        "usage": "",
        "fields": ["42"],
        "pairs": [],
        "citations": [],
    }
    valid = table_description.DiscoveryAnswer(candidates=[candidate])
    invalid = table_description.DiscoveryAnswer(
        candidates=[{**candidate, "metricRules": {"dimensionFieldIds": ["log.channel"]}}]
    )
    if kind == "RELATION":
        # 物理列名不能充当编号。缺少独立依据时允许纠正为空候选。
        valid = table_description.DiscoveryAnswer(candidates=[])
        invalid = table_description.DiscoveryAnswer(
            candidates=[
                {**candidate, "fields": [], "pairs": [{"left": "42", "right": "log.channel"}]}
            ]
        )
    # 未知状态没有可确认的上次回执，不能进入补发。
    first = (valid if scenario == "valid" else invalid, receipt)
    if scenario in {"format", "unknown"}:
        first = StructuredOutputError(
            "MODEL_FORMAT", receipt=receipt if scenario == "format" else None
        )
    provider = AsyncMock(
        side_effect=[first, (invalid if scenario == "repeated" else valid, receipt)]
    )
    monkeypatch.setattr(table_description, "generate", provider)
    check = AsyncMock(side_effect=ModelFailure("STALE_INPUT") if scenario == "expired" else None)
    action = table_description.propose_discovery(config, prompt, check, None)
    if scenario in {"repeated", "expired", "unknown"}:
        # 二次越界不能靠过滤错误引用继续交付，失去资格时保持原异常。
        with pytest.raises(
            ModelFailure, match="STALE_INPUT" if scenario == "expired" else "MODEL_FORMAT"
        ):
            asyncio.run(action)
    else:
        # 有效回执按实际调用合计，成功首轮直接沿用。
        result, combined = asyncio.run(action)
        assert result == valid
        assert combined.input_tokens == (8 if scenario == "valid" else 16)
    assert provider.await_count == (2 if scenario in {"foreign", "format", "repeated"} else 1)
    assert check.await_count == int(scenario not in {"valid", "unknown"})
    assert all(call.args[2] == prompt for call in provider.await_args_list)


@pytest.mark.parametrize("state", ["repair", "revoked", "unknown", "twice"])
def test_column_format_retry_keeps_budget_and_requires_confirmed_receipt(monkeypatch, state):
    """
    只对已确认的结构问题收尾一次。未知结果和失去授权都不补发，不增加样本读取。
    """
    from unittest.mock import AsyncMock

    config = SimpleNamespace(revision_id="local")
    prompt = json.dumps(
        dict(targetColumn=dict(name="stage"), sourceExcerpts=[dict(id="E1", text="stage 表示工段")])
    )
    receipt = CallReceipt(
        revision_id="local",
        model_name="test",
        provider_call_id=None,
        elapsed_ms=2,
        input_tokens=3,
        output_tokens=4,
    )
    failed = StructuredOutputError("MODEL_FORMAT", ("fields",), receipt)
    first = ModelFailure("MODEL_RESULT_UNKNOWN") if state == "unknown" else failed
    second = failed if state == "twice" else (ModelAnswer(fields=[]), receipt)
    provider = AsyncMock(side_effect=[first, second])
    monkeypatch.setattr(table_description, "generate", provider)
    check = AsyncMock(
        side_effect=[None, ModelFailure("STALE_INPUT") if state == "revoked" else None]
    )
    samples = AsyncMock()
    action = table_description.propose_column(config, prompt, check, samples)
    # 成功时同时核对两次调用的累计消耗。
    if state == "repair":
        _, call = asyncio.run(action)
        assert call.input_tokens == 6 and call.output_tokens == 8 and call.elapsed_ms == 4
        assert provider.await_args.args[-1] is ModelAnswer
    else:
        expected = {
            "unknown": "MODEL_RESULT_UNKNOWN",
            "revoked": "STALE_INPUT",
            "twice": "MODEL_FORMAT",
        }
        # 失败时保留原分类，不能用空结果代替。
        with pytest.raises(ModelFailure, match=expected[state]):
            asyncio.run(action)
    assert provider.await_count == (1 if state in ("revoked", "unknown") else 2)
    assert check.await_count == (1 if state == "unknown" else 2)
    samples.assert_not_awaited()


@pytest.mark.parametrize("sample_case", ["normal", "revoked", "empty", "oversized"])
def test_field_document_first_rechecks_before_any_additional_sample_call(monkeypatch, sample_case):
    """
    目标资料首轮可见。真实值按需读取且不扩大范围，再次调用前的撤权不能绕过。
    """
    from unittest.mock import AsyncMock

    prompt = json.dumps(
        {
            "targetColumn": {"name": "stage"},
            "sourceExcerpts": [{"id": "E1", "text": "stage 表示工段"}],
        }
    )
    config = SimpleNamespace(revision_id="local")
    receipt = CallReceipt(
        revision_id="local",
        model_name="test",
        provider_call_id=None,
        elapsed_ms=2,
        input_tokens=3,
        output_tokens=4,
    )
    initial = table_description.FieldProposal(fields=[], sampleReason="VALUE_FORMAT")
    final = ModelAnswer(fields=[{"field": "format", "value": "两位编码", "citations": []}])
    provider = AsyncMock(side_effect=[(initial, receipt), (final, receipt)])
    monkeypatch.setattr(table_description, "generate", provider)
    revoke = sample_case == "revoked"
    check = AsyncMock(side_effect=[None, ModelFailure("STALE_INPUT") if revoke else None])
    values = {"empty": [], "oversized": ["字" * table_description.MAX_PROMPT_BYTES]}.get(
        sample_case, ["01"]
    )
    sample = AsyncMock(return_value={"values": values, "remaining": 0})
    task = table_description.propose_column(config, prompt, check, sample)
    if sample_case in {"empty", "oversized"}:
        answer, used = asyncio.run(task)
        assert answer.fields == initial.fields and used == receipt
        provider.assert_awaited_once()
        check.assert_awaited_once()
        sample.assert_awaited_once()
        return
    if revoke:
        # 补充资料不能在权限收回后继续外发。
        with pytest.raises(ModelFailure, match="STALE_INPUT"):
            asyncio.run(task)
        assert provider.await_count == 1
    else:
        answer, used = asyncio.run(task)
        assert answer == final and used.input_tokens == 6 and used.output_tokens == 8
        assert provider.await_args.args[-1] is ModelAnswer
    sample.assert_awaited_once_with(1, "VALUE_FORMAT", "stage")
    assert check.await_count == 2


def test_optional_evidence_format_error_preserves_first_pass_and_usage(monkeypatch):
    """
    可选补查的格式异常不得丢掉首轮有效建议，传输未核查等异常仍须阻断。
    """
    from unittest.mock import AsyncMock

    payload = {
        "targetColumn": {"name": "channel"},
        "allowedFields": ["meaning", "valueMappings", "usageRule"],
        "sourceExcerpts": [{"id": "E1", "text": "channel 编码 A 到达、B 离开。"}],
    }
    first = ModelAnswer(fields=[{"field": "meaning", "value": "通道", "citations": ["E1"]}])
    bad = StructuredOutputError("MODEL_FORMAT")
    bad.receipt = CallReceipt(
        revision_id="local",
        model_name="test",
        provider_call_id=None,
        elapsed_ms=10,
        input_tokens=8,
        output_tokens=4,
    )
    provider = AsyncMock(side_effect=[bad, ModelFailure("MODEL_RESULT_UNKNOWN")])
    monkeypatch.setattr(table_description, "generate", provider)
    check = AsyncMock()
    result, cost = asyncio.run(
        table_description.complete_mappings(SimpleNamespace(), payload, first, check)
    )
    assert result == first and cost == bad.receipt
    with pytest.raises(ModelFailure, match="MODEL_RESULT_UNKNOWN"):
        # 结果未知不能当作已知的结构错误处理。
        asyncio.run(table_description.complete_mappings(SimpleNamespace(), payload, first, check))
    assert check.await_count == 2


def test_explicit_mapping_evidence_can_complete_partial_field_answer(monkeypatch):
    """
    有明确编码原文但首轮缺失时，补查仍沿用真实出处及权限复核。
    """
    from unittest.mock import AsyncMock

    payload = {
        "targetColumn": {"name": "stage"},
        "allowedFields": ["meaning", "valueMappings", "usageRule"],
        "sourceExcerpts": [{"id": "E1", "text": "stage 编码 A 到达、B 离开。仅 A 参与统计。"}],
    }
    answer = ModelAnswer(fields=[], issues={"valueMappings": "MISSING_EVIDENCE"})
    proposal = table_description.MappingProposal(
        mappings=[{"code": "A", "meaning": "到达"}, {"code": "B", "meaning": "离开"}],
        citations=["E1"],
        usageRule="仅 A 参与统计。",
        usageCitations=["E1"],
    )
    receipt = CallReceipt(
        revision_id="local",
        model_name="test",
        provider_call_id=None,
        elapsed_ms=2,
        input_tokens=3,
        output_tokens=4,
    )
    provider = AsyncMock(return_value=(proposal, receipt))
    check = AsyncMock()
    monkeypatch.setattr(table_description, "generate", provider)
    completed, used = asyncio.run(
        table_description.complete_mappings(SimpleNamespace(), payload, answer, check)
    )
    assert completed.fields[0].value == proposal.mappings and not completed.issues
    assert completed.fields[1].value == "仅 A 参与统计。"
    assert used == receipt
    check.assert_awaited_once()
    proposal.mappings[0].meaning = "未发生的含义"
    proposal.usageRule = "A、B 均参与统计。"
    invalid, _ = asyncio.run(
        table_description.complete_mappings(SimpleNamespace(), payload, answer, check)
    )
    assert invalid == answer


def test_supplemented_usage_retains_the_complete_source_sentence():
    """
    补查结果只可定位完整原句，局部词语不能抹掉前置使用条件。
    """
    from dataocean_ai.governance.table_description import complete_usage_sentence

    text = "未完成不得计入，完成后才允许计入。"
    assert complete_usage_sentence("允许计入", [text]) == text
    # 多处不同原句中的同一局部短语不能被任意选作证据。
    assert complete_usage_sentence("允许计入", [text, "仅经确认的记录允许计入。"]) is None


@pytest.mark.parametrize(
    "node,status,body,reason",
    [
        ("context", 403, {}, "STALE_INPUT"),
        ("context", 503, {}, "CONTEXT_UNAVAILABLE"),
        ("context", 200, [], "CONTEXT_UNAVAILABLE"),
        ("model", 409, {"code": 409005}, "MODEL_UNAVAILABLE"),
        ("model", 409, {"code": 409403}, "MODEL_RESULT_UNKNOWN"),
        ("model", 409, {}, "STALE_INPUT"),
        ("model", 500, {}, "MODEL_RESULT_UNKNOWN"),
        ("model", 200, {"data": None}, "MODEL_RESULT_UNKNOWN"),
        ("model", 409, [], "MODEL_RESULT_UNKNOWN"),
        ("recheck", 404, {}, "STALE_INPUT"),
        ("recheck", 503, {}, "MODEL_UNAVAILABLE"),
        ("recheck", 0, {}, "MODEL_UNAVAILABLE"),
        ("samples", 403, {}, None),
        ("samples", 200, {"data": []}, None),
        ("samples", 200, None, None),
    ],
)
def test_governance_transport_errors_are_stable(monkeypatch, node, status, body, reason):
    """
    正式内部接口的撤权、无法确认外发和不可用样本必须分开处理。
    """
    monkeypatch.setattr(table_description, "worker_token", lambda: "fixture")

    def handle(request):
        """
        每次调用绑定相同任务和代次，不允许重复领取模型。
        """
        assert request.url.path.endswith("/" + node)
        assert request.url.params["runVersion"] == "2"
        if not status:
            raise httpx.ConnectError("offline")
        return httpx.Response(status, json=body)

    async def call():
        """
        保留实际序列化和响应处理。
        """
        async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
            task = {
                "client": client,
                "java_url": "https://fixture.invalid",
                "request_id": "test",
                "run_version": 2,
            }
            runtime = SimpleNamespace(context=task)
            if node == "context":
                return await table_description.load_context({}, runtime)
            if node == "model":
                return await table_description.invoke_model({}, runtime)
            if node == "recheck":
                return await table_description.recheck_model(task)
            return await table_description.read_sample(task, 1, "MEANING", "field")

    if reason:
        with pytest.raises(ModelFailure, match=reason):
            asyncio.run(call())
    else:
        assert asyncio.run(call()) == {"status": "UNAVAILABLE", "values": [], "remaining": 0}


def test_structure_only_graph_uses_no_sampling(monkeypatch):
    """
    只有表结构时，完整图只读取获准上下文并领取一次配置。
    """
    paths = []

    def handle(request):
        """
        不具备取样权限时不允许任何样本请求。
        """
        node = request.url.path.split("/")[-1]
        paths.append(node)
        if node == "context":
            return httpx.Response(
                200,
                json={
                    "data": {
                        "objectName": "events",
                        "sourceComment": "",
                        "columns": [{"name": "id", "type": "int", "comment": None}],
                        "contentPaths": ["rowGrain"],
                        "notes": [],
                        "sampleAvailable": False,
                    }
                },
            )
        assert node == "model"
        return httpx.Response(
            200,
            json={
                "data": {
                    "revisionId": "17",
                    "protocol": "OPENAI_CHAT_COMPLETIONS",
                    "endpoint": "https://model.invalid",
                    "modelName": "test",
                    "timeoutSeconds": 15,
                    "apiKey": "fixture",
                }
            },
        )

    async def answer(config, system, prompt, schema):
        """
        仅使用当前表结构生成行粒度。
        """
        assert schema is ModelAnswer and "events" in prompt
        return ModelAnswer(
            fields=[{"field": "rowGrain", "value": "每行一条事件记录", "citations": []}]
        ), CallReceipt(
            revision_id="17",
            model_name="test",
            provider_call_id=None,
            elapsed_ms=1,
            input_tokens=None,
            output_tokens=None,
        )

    async def run():
        """
        按正式节点顺序完成图执行。
        """
        async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
            task = {
                "client": client,
                "java_url": "https://fixture.invalid",
                "request_id": "test",
                "run_version": 2,
            }
            return await table_description.graph().ainvoke({}, context=task)

    monkeypatch.setattr(table_description, "worker_token", lambda: "fixture")
    monkeypatch.setattr(table_description, "generate", answer)
    state = asyncio.run(run())
    assert state["result"].content == {"rowGrain": "每行一条事件记录"}
    assert paths == ["context", "model"]


@pytest.mark.parametrize("mode", ["refusal", "content_filter", "block", "invalid"])
def test_no_sample_or_retry_after_provider_refusal(monkeypatch, mode):
    """
    无样本授权时隐藏取证工具，拒答或内容限制不能转另一模型再问。
    """
    from unittest.mock import AsyncMock

    message = AIMessage(
        content=[{"type": "refusal", "refusal": "restricted"}] if mode == "block" else "无法生成",
        additional_kwargs={"refusal": "restricted"} if mode == "refusal" else {},
        response_metadata={"finish_reason": mode},
    )
    fixture = FixtureModel(responses=[message])

    @asynccontextmanager
    async def session(_config):
        """
        仅替换外部会话，保留实际工具绑定与结构校验。
        """
        yield fixture

    retry = AsyncMock()
    monkeypatch.setattr(suggestion_agent, "model_session", session)
    monkeypatch.setattr(suggestion_agent, "generate", retry)
    config = ChatConfiguration.model_validate(
        {
            "revisionId": "17",
            "protocol": "OPENAI_CHAT_COMPLETIONS",
            "endpoint": "https://model.invalid",
            "modelName": "test",
            "timeoutSeconds": 15,
            "apiKey": "fixture",
        }
    )
    check = AsyncMock()
    # 普通无效输出受调用上限约束，明确拒答则必须在首轮结束。
    expected = "MODEL_CALL_LIMIT" if mode == "invalid" else "MODEL_FORMAT"
    with pytest.raises(ModelFailure, match=expected):
        asyncio.run(
            suggestion_agent.generate_with_evidence(
                config, "{}", ModelAnswer, check, native_final=mode != "invalid"
            )
        )
    if mode != "invalid":
        check.assert_awaited_once()
    retry.assert_not_awaited()
    assert fixture.tools_by_call and all(
        "read_field_values" not in names for names in fixture.tools_by_call
    )
