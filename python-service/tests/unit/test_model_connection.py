"""
用合成模型响应验证模型接入协议与内部权限边界。
"""

import asyncio
import json
from pathlib import Path
from ssl import CERT_REQUIRED
from unittest.mock import AsyncMock

import httpcore
import httpx
import httpx2
import pytest
from fastapi.testclient import TestClient

from dataocean_ai.adapters import model_receipts
from dataocean_ai.adapters.chat import ChatConfiguration, ModelConfiguration, ModelFailure, generate
from dataocean_ai.adapters.embedding import embed
from dataocean_ai.adapters.model_receipts import model_call_scope
from dataocean_ai.adapters.model_transport import (
    model_ssl_context,
    model_transport_scope,
    new_model_transport,
)
from dataocean_ai.adapters.probe import ProbeAnswer
from dataocean_ai.api.app import create_app
from dataocean_ai.core.config import GovernanceSettings
from dataocean_ai.governance.security import verify_java


@pytest.mark.parametrize(
    ("protocol", "endpoint", "request_path"),
    [
        ("OPENAI_CHAT_COMPLETIONS", "https://model.example/v1", "/v1/chat/completions"),
        ("ANTHROPIC_MESSAGES", "https://model.example", "/v1/messages"),
        ("OPENAI_EMBEDDINGS", "https://model.example/v1", "/v1/embeddings"),
        ("COHERE_RERANK", "https://model.example/v2", "/v2/rerank"),
        (
            "JSON_RERANK",
            "https://model.example/compatible-api/v1/reranks/",
            "/compatible-api/v1/reranks/",
        ),
    ],
)
def test_connection_uses_protocol_adapter(
    monkeypatch: pytest.MonkeyPatch, protocol: str, endpoint: str, request_path: str
) -> None:
    """
    走与正式调用相同的 SDK，从合成服务验证消息格式和响应解析。
    """
    transport_module = httpx2 if protocol == "ANTHROPIC_MESSAGES" else httpx
    base_client = transport_module.AsyncClient
    calls: list[str] = []

    def handle(request):
        """
        模拟提供方的真实协议响应，截断所有实际外发。
        """
        calls.append(request.url.path)
        if protocol == "OPENAI_EMBEDDINGS":
            # 向量值符合 OpenAI 返回格式，可由现用 SDK 直接解析。
            return httpx.Response(200, json={"data": [{"index": 0, "embedding": [0.1, 0.6]}]})
        if protocol in {"COHERE_RERANK", "JSON_RERANK"}:
            # 连接测试和真实调用都核对完整候选序号。
            return httpx.Response(
                200,
                json={
                    "results": [
                        {"index": 0, "relevance_score": 0.9},
                        {"index": 1, "relevance_score": 0.3},
                    ]
                },
            )
        if protocol == "OPENAI_CHAT_COMPLETIONS":
            # Chat Completions 返回 assistant 消息和已知用量。
            return httpx.Response(
                200,
                json={
                    "id": "fixture-call",
                    "object": "chat.completion",
                    "created": 1,
                    "model": "fixture",
                    "choices": [
                        {
                            "index": 0,
                            "message": {"role": "assistant", "content": '{"check":"ok"}'},
                            "finish_reason": "stop",
                        }
                    ],
                },
            )
        # Messages 返回文本块，结构化结果仍由正式适配器解析。
        return httpx2.Response(
            200,
            json={
                "id": "msg_fixture",
                "type": "message",
                "role": "assistant",
                "model": "fixture",
                "content": [{"type": "text", "text": '{"check":"ok"}'}],
                "stop_reason": "end_turn",
                "usage": {"input_tokens": 10, "output_tokens": 5},
            },
        )

    class SimulatedClient(base_client):
        """
        保留 SDK 所需的客户端类型，仅替换测试传输。
        """

        def __init__(self, **kwargs):
            """
            挂载目标协议的内存响应。
            """
            kwargs["transport"] = transport_module.MockTransport(handle)
            super().__init__(**kwargs)

    def authenticated_java():
        """
        仅在合成协议测试中替代真实服务身份。
        """

    monkeypatch.setattr(transport_module, "AsyncClient", SimulatedClient)
    if protocol in {"OPENAI_CHAT_COMPLETIONS", "OPENAI_EMBEDDINGS"}:
        # LangChain 会同时初始化同步 SDK。测试也为它固定内存传输，避免读取系统证书。
        sync_client = httpx.Client

        class SimulatedSyncClient(sync_client):
            """
            在无需网络的单测中承接 SDK 的同步客户端初始化。
            """

            def __init__(self, **kwargs):
                """
                使用相同的合成响应，无外部地址访问。
                """
                kwargs.setdefault("transport", httpx.MockTransport(handle))
                super().__init__(**kwargs)

        monkeypatch.setattr(httpx, "Client", SimulatedSyncClient)
    app = create_app()
    app.dependency_overrides[verify_java] = authenticated_java
    with TestClient(app) as api:
        # 真实内部路由使用当次配置选择适配器，凭据是测试字符串。
        response = api.post(
            "/internal/v1/models/connection-test",
            json={
                "revisionId": "1",
                "protocol": protocol,
                "endpoint": endpoint,
                "modelName": "fixture",
                # 给首次导入 SDK 和结构化模块预留时间，HTTP 仍由内存传输截获。
                "timeoutSeconds": 120,
                "apiKey": "fixture",
            },
        )
    assert response.status_code == 200
    assert calls == [request_path]
    assert response.json() == {"passed": True, "failureCode": None}


@pytest.mark.parametrize("capability", ["chat", "embedding"])
@pytest.mark.parametrize("failed_stage", ["tls", "tls-exhausted", "read"])
def test_reconnect_only_before_model_request(monkeypatch, capability, failed_stage):
    """
    接入真实 SDK 与 HTTP 传输，验证握手可以重建，已发出的请求不可重放。
    """
    connections = []
    ledger = []
    # 模型未返回时也必须按同一编号结算为可核查的未知结果。
    outcomes = []
    sent = []
    response = {
        "id": "fixture",
        "model": "fixture",
        "choices": [
            {
                "index": 0,
                "message": {"role": "assistant", "content": '{"check":"ok"}'},
                "finish_reason": "stop",
            }
        ],
        "data": [{"index": 0, "embedding": [0.1, 0.6]}],
    }
    body = json.dumps(response).encode()

    class ProviderStream(httpcore.AsyncNetworkStream):
        """
        替换网络字节，保留 HTTPX 在 TLS 和响应阶段的真实重试边界。
        """

        async def start_tls(self, *_args, **_kwargs):
            """
            TLS 握手可以在发送任意 HTTP 请求前连续断开。
            """
            if failed_stage == "tls-exhausted" or (failed_stage == "tls" and len(connections) <= 2):
                # 模拟已连通的 TCP 在握手期间被中断。
                raise httpcore.ConnectError()
            return self

        async def write(self, buffer, *_args, **_kwargs):
            """
            每次收到完整的 HTTP 请求头时计一次实际请求。
            """
            if buffer.startswith(b"POST "):
                # 不依赖 SDK 方法计数，直接观察传输层。
                assert b"\r\ncookie:" not in buffer.lower()
                sent.append(buffer.splitlines()[0])

        async def read(self, *_args, **_kwargs):
            """
            模拟已经发完请求后丢失响应，或正常返回供 SDK 解析的结果。
            """
            if failed_stage == "read":
                # 上游可能已处理请求，客户端不可再发送。
                raise httpcore.ReadTimeout()
            return (
                b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                b"Set-Cookie: fixture_only=1; Path=/\r\n"
                + f"Content-Length: {len(body)}\r\n\r\n".encode()
                + body
            )

        async def aclose(self):
            """
            合成连接没有真实套接字需要归还。
            """

    async def connect(_backend, _host, _port, **_options):
        """
        所有连接尝试都使用合成传输，不访问外部网络。
        """
        connections.append(len(connections) + 1)
        return ProviderStream()

    async def capture(identity, action, payload):
        """
        观察平台调用台账，同一模型请求和连接恢复共用同一个编号。
        """
        ledger.append((identity, action))
        if action == "finish":
            # 不记录合成请求内容或认证信息。
            outcomes.append(payload.get("failureCode"))
        return True

    async def invoke():
        """
        用正式生成或向量适配器调用合成提供方。
        """
        common = {
            "revisionId": "1",
            "endpoint": "https://provider.invalid/v1",
            "modelName": "fixture",
            "timeoutSeconds": 20,
            "apiKey": "fixture",
        }
        with model_call_scope("QUERY", "intent", "fixture"):
            # 模拟实际业务节点发出的模型调用。
            if capability == "chat":
                # 结构化解析也走实际 LangChain 路径。
                config = ChatConfiguration(protocol="OPENAI_CHAT_COMPLETIONS", **common)
                answer, _ = await generate(config, "合成系统提示", "合成请求", ProbeAnswer)
                return answer.check
            config = ModelConfiguration(protocol="OPENAI_EMBEDDINGS", **common)
            return await embed(config, ["合成请求"])

    async def invoke_with_pool():
        """
        两次业务调用各自关闭客户端，但共用 API 生命周期的连接。
        """
        async with new_model_transport() as pool:
            # 第二次调用只能复用连接，不能带上前一次的提供方 Cookie。
            with model_transport_scope(pool):
                return [await invoke(), await invoke()]

    monkeypatch.setattr(httpcore.AnyIOBackend, "connect_tcp", connect)
    monkeypatch.setattr(model_receipts, "_write", capture)
    if failed_stage == "tls":
        # 前两次握手失败，第三条连接承载两次独立的业务调用。
        expected = "ok" if capability == "chat" else [[0.1, 0.6]]
        assert asyncio.run(invoke_with_pool()) == [expected, expected]
        assert len(connections) == 3
        assert [action for _, action in ledger] == ["start", "finish", "start", "finish"]
        assert ledger[0][0] == ledger[1][0] != ledger[2][0] == ledger[3][0]
        assert len(sent) == 2
    elif failed_stage == "tls-exhausted":
        # 三次连接均失败就结束，未发送业务请求。
        with pytest.raises(ModelFailure, match="^MODEL_RESULT_UNKNOWN$"):
            asyncio.run(invoke())
        assert len(connections) == 3
        assert [action for _, action in ledger] == ["start", "finish"]
        assert ledger[0][0] == ledger[1][0]
        assert outcomes == ["MODEL_RESULT_UNKNOWN"]
        assert not sent
    else:
        # 已发出后发生读超时，原结果未知且不产生第二次连接和发送。
        with pytest.raises(ModelFailure, match="^MODEL_RESULT_UNKNOWN$"):
            asyncio.run(invoke())
        assert len(connections) == 1
        assert [action for _, action in ledger] == ["start", "finish"]
        assert ledger[0][0] == ledger[1][0]
        assert outcomes == ["MODEL_RESULT_UNKNOWN"]
        assert len(sent) == 1


def test_model_ssl_context_reuses_trusted_ca_configuration():
    """
    复用证书设置仍检查服务身份与主机名。
    """
    context = model_ssl_context()
    assert context is model_ssl_context()
    assert context.verify_mode == CERT_REQUIRED
    assert context.check_hostname
    assert context.cert_store_stats()["x509_ca"] > 0


def test_model_receipts_borrow_a_separate_pool_without_sharing_request_state(monkeypatch):
    """
    同一应用共用台账连接池，各次写入仍单独签名且不传播上次响应的 Cookie。
    """
    monkeypatch.setenv("AI_JAVA_URL", "http://127.0.0.1:18085")
    identities = iter(["fixture-start", "fixture-finish"])
    monkeypatch.setattr(model_receipts, "worker_token", lambda: next(identities))
    seen = []

    def accept(request):
        """
        模拟 Java 确认写入，记录固定测试身份及连接终点。
        """
        seen.append(
            (request.url.path, request.headers["authorization"], request.headers.get("cookie"))
        )
        return httpx.Response(
            200, json={"code": 200, "data": True}, headers={"Set-Cookie": "fixture=unused"}
        )

    async def run():
        """
        单次回执退出时不关闭生命周期所属的池。
        """
        transport = httpx.MockTransport(accept)
        transport.aclose = AsyncMock()
        async with transport:
            with model_receipts.receipt_transport_scope(transport):
                # 实际开始与结束仍由同一回执编号成对写入。
                assert await model_receipts._write("fixture", "start", {})
                assert await model_receipts._write("fixture", "finish", {})
            transport.aclose.assert_not_awaited()
        transport.aclose.assert_awaited_once()

    asyncio.run(run())
    assert seen == [
        ("/internal/v1/model-calls/fixture/start", "Bearer fixture-start", None),
        ("/internal/v1/model-calls/fixture/finish", "Bearer fixture-finish", None),
    ]


def test_unconfigured_identity_blocks_probe(monkeypatch: pytest.MonkeyPatch) -> None:
    """
    未配置机器身份时，在解析可能含秘密的请求体前停止。
    """
    monkeypatch.delenv("AI_JAVA_PUBLIC_KEY", raising=False)
    monkeypatch.delenv("DATAOCEAN_AI_JAVA_PUBLIC_KEY_FILE", raising=False)
    with TestClient(create_app()) as api:
        # 缺少服务身份的调用不能取得探测能力。
        response = api.post("/internal/v1/models/connection-test", json={"apiKey": "fixture"})
    assert response.status_code == 503
    assert "fixture" not in response.text


def test_complete_startup_template(monkeypatch: pytest.MonkeyPatch) -> None:
    """
    模板可整份加载，涵盖启动参数和注明用途的基础设施示例。
    """
    path = Path(__file__).resolve().parents[2] / ".env.example"
    entries = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        # 注释和空行不参与环境配置。
        if line and not line.startswith("#"):
            name, value = line.split("=", 1)
            entries[name] = value
            monkeypatch.setenv(name, value)
    assert set(entries) == {
        "AI_HOST",
        "AI_PORT",
        "AI_LOG_LEVEL",
        "AI_LOG_OUTPUT",
        "AI_QUEUE_URL",
        "AI_QUEUE_PREFIX",
        "AI_JAVA_PUBLIC_KEY",
        "AI_JAVA_URL",
        "AI_WORKER_PRIVATE_KEY",
        "AI_CHECKPOINT_URL",
        "AI_MILVUS_URI",
        "AI_MILVUS_TOKEN",
    }
    settings = GovernanceSettings.from_environment()
    assert settings.java_url and settings.redis_url
    assert settings.java_public_key and settings.worker_private_key
