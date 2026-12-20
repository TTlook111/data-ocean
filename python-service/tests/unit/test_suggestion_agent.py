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

from dataocean_ai.adapters.chat import CallReceipt, ChatConfiguration, ModelFailure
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
def test_agent_reads_current_task_evidence_and_rechecks(monkeypatch, revoked: bool) -> None:
    """
    模型要求读资料时取证，第二轮之前撤权则阻止生成。
    """
    calls = 0
    model = FixtureModel(
        responses=[
            AIMessage(
                content="",
                tool_calls=[
                    {"name": "read_business_notes", "args": {}, "id": "read"},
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
    operation = suggestion_agent.generate_with_evidence(settings, prompt, ModelAnswer, recheck)
    if revoked:
        # 确认第二次调用没有因为工具选择而绕过权限。
        with pytest.raises(ModelFailure, match="STALE_INPUT"):
            asyncio.run(operation)
        assert model.i == 1
    else:
        # 只有真实取用的备注和固定修订才进入回执。
        answer, receipt, read_notes = asyncio.run(operation)
        assert receipt.revision_id == "17"
        assert read_notes
        assert answer.fields[0].citations == ["E1"]
    assert calls == 2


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
