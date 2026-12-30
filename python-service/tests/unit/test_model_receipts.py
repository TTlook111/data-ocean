"""
以实际 HTTP 事件验证单次模型请求的记录、拒绝及用量口径。
"""

import asyncio
from types import SimpleNamespace

import httpx
import httpx2
import pytest

from dataocean_ai.adapters import model_receipts
from dataocean_ai.adapters.model_receipts import (
    ModelRecordingError,
    model_call_hooks,
    model_call_scope,
)


@pytest.mark.parametrize(
    ("library", "protocol", "body", "input_tokens", "output_tokens"),
    [
        (httpx, "OPENAI_CHAT_COMPLETIONS", {"prompt_tokens": 12, "completion_tokens": 4}, 12, 4),
        (
            httpx2,
            "ANTHROPIC_MESSAGES",
            {
                "input_tokens": 12,
                "output_tokens": 4,
                "cache_read_input_tokens": 7,
                "cache_creation_input_tokens": 1,
            },
            20,
            4,
        ),
        (httpx, "OPENAI_EMBEDDINGS", {"total_tokens": 9}, 9, 0),
    ],
)
def test_each_provider_request_preserves_only_allowed_metadata(
    monkeypatch, library, protocol, body, input_tokens, output_tokens
):
    """
    每轮请求写独立回执，调用内容和鉴权头不进入平台诊断。
    """
    writes = []

    async def write(identity, action, payload):
        """
        捕获诊断元数据，替代本机平台网络边界。
        """
        writes.append((identity, action, payload))
        return True

    def provider(request):
        """
        模拟协议响应，应用仍可正常读取原始 JSON。
        """
        assert writes[-1][1] == "start"
        return library.Response(200, json={"model": "provider-model", "usage": body})

    monkeypatch.setattr(model_receipts, "_write", write)
    config = SimpleNamespace(revision_id="8", protocol=protocol)

    async def request_twice():
        """
        用同一业务归属发出两个请求。
        """
        with model_call_scope("QUERY", "sql-generate", "query-1"):
            async with (
                model_call_hooks(config) as hooks,
                library.AsyncClient(
                    transport=library.MockTransport(provider), event_hooks=hooks
                ) as client,
            ):
                # 完整响应按实际状态结算一次。
                for _ in range(2):
                    # 同一业务范围内的两次外发仍是两个调用。
                    response = await client.post(
                        "https://provider.invalid/model", json={"question": "private"}
                    )
                    assert response.json()["model"] == "provider-model"

    asyncio.run(request_twice())

    assert [item[1] for item in writes] == ["start", "finish", "start", "finish"]
    assert writes[0][0] == writes[1][0] != writes[2][0] == writes[3][0]
    for _, action, payload in writes:
        if action == "start":
            # 调用归属及配置修订均固定于实际任务。
            assert payload == {
                "module": "QUERY",
                "originId": "query-1",
                "nodeCode": "sql-generate",
                "revisionId": "8",
            }
        else:
            assert payload.keys() == {
                "failureCode",
                "modelName",
                "elapsedMs",
                "inputTokens",
                "outputTokens",
            }
            assert payload["inputTokens"] == input_tokens
            assert payload["outputTokens"] == output_tokens
            assert payload["modelName"] == "provider-model"
            assert payload["failureCode"] is None

    async def no_business_scope():
        """
        合成探测不应被记为业务模型调用。
        """
        async with model_call_hooks(config) as hooks:
            # 业务上下文退出后不再向台账登记。
            assert hooks is None

    asyncio.run(no_business_scope())


def test_no_provider_request_when_registration_failed(monkeypatch):
    """
    开始回执不可用时，在外发边界阻止产生未记录的请求。
    """

    async def unavailable(*_):
        """
        模拟平台写入临时失败。
        """
        return False

    def provider(_):
        """
        任何触达提供方都应令用例失败。
        """
        pytest.fail("未登记即发出了请求")

    monkeypatch.setattr(model_receipts, "_write", unavailable)
    config = SimpleNamespace(revision_id="8", protocol="OPENAI_EMBEDDINGS")

    async def send():
        """
        模拟正式知识节点开始向量化。
        """
        with model_call_scope("KNOWLEDGE", "rag-embedding", "build-1"):
            async with (
                model_call_hooks(config) as hooks,
                httpx.AsyncClient(
                    transport=httpx.MockTransport(provider), event_hooks=hooks
                ) as client,
            ):
                # 登记失败没有待结算的提供方请求。
                with pytest.raises(ModelRecordingError):
                    # 前置失败不得透传任何请求内容。
                    await client.post("https://provider.invalid/embeddings")

    asyncio.run(send())


@pytest.mark.parametrize("library", [httpx, httpx2])
@pytest.mark.parametrize("cancel", [True, False])
def test_missing_response_settles_the_registered_call(monkeypatch, library, cancel):
    """
    请求发出后无响应或被取消时只结算一次未知，保留原异常和未知用量。
    """
    writes = []

    async def record(identity, phase, payload):
        """
        模拟可用的 Java 台账。
        """
        writes.append((identity, phase, payload))
        return True

    def provider(_request):
        """
        传输中断不会产生响应钩子。
        """
        if cancel:
            # 保留任务取消语义。
            raise asyncio.CancelledError()
        raise library.ConnectTimeout("private endpoint")

    async def send():
        """
        使用对应 SDK 的 HTTP 客户端，网络边界由合成传输代替。
        """
        config = SimpleNamespace(revision_id="8", protocol="OPENAI_CHAT_COMPLETIONS")
        with model_call_scope("QUERY", "intent", "query-1"):
            # 业务作用域与客户端生命周期分别保持隔离。
            async with (
                model_call_hooks(config) as hooks,
                library.AsyncClient(
                    transport=library.MockTransport(provider), event_hooks=hooks
                ) as client,
            ):
                # 合成请求内容不得进入诊断。
                await client.post("https://provider.invalid/model", json={"question": "private"})

    monkeypatch.setattr(model_receipts, "_write", record)
    with pytest.raises(asyncio.CancelledError if cancel else library.ConnectTimeout):
        # 核对失败不会被记账操作吞掉。
        asyncio.run(send())
    assert [item[1] for item in writes] == ["start", "finish"]
    assert writes[0][0] == writes[1][0]
    assert writes[1][2]["failureCode"] == "MODEL_RESULT_UNKNOWN"
    assert writes[1][2]["elapsedMs"] >= 0
    assert writes[1][2]["inputTokens"] is writes[1][2]["outputTokens"] is None
    assert "private" not in str(writes)


@pytest.mark.parametrize(
    ("response", "accepted"),
    [
        ({"code": 200, "data": True}, True),
        ({"code": 500001, "data": True}, False),
        ({"code": 200, "data": 1}, False),
        ({"code": "200", "data": True}, False),
        ({"code": 200.0, "data": True}, False),
        ({"data": True}, False),
        ([], False),
    ],
)
def test_receipt_requires_successful_business_envelope(monkeypatch, response, accepted):
    """送达内部服务不代表业务登记成功，异常回执不得放行模型外发。"""
    monkeypatch.setenv("AI_JAVA_URL", "http://127.0.0.1:18085")
    monkeypatch.setattr(model_receipts, "worker_token", lambda: "fixture")
    dispatched = []

    def provider(request):
        """只有成功登记后才能到达模拟的模型服务。"""
        dispatched.append(request.url.path)
        return httpx.Response(200, json={"model": "fixture"})

    async def invoke():
        """保持实际请求钩子和 Java 回执解析，隔离两侧传输。"""
        config = SimpleNamespace(revision_id="21", protocol="OPENAI_CHAT_COMPLETIONS")
        async with httpx.MockTransport(
            lambda request: httpx.Response(200, json=response)
        ) as receipts:
            with (
                model_receipts.receipt_transport_scope(receipts),
                model_call_scope("QUERY", "sql-generate", "request"),
            ):
                async with (
                    model_call_hooks(config) as hooks,
                    httpx.AsyncClient(
                        transport=httpx.MockTransport(provider), event_hooks=hooks
                    ) as client,
                ):
                    await client.post("https://provider.invalid/model")

    if accepted:
        asyncio.run(invoke())
        assert dispatched == ["/model"]
    else:
        with pytest.raises(ModelRecordingError):
            asyncio.run(invoke())
        assert not dispatched


@pytest.mark.parametrize("failure", ["timeout", "unavailable", "rejected", "persistent"])
def test_receipt_recovery_never_changes_identity(monkeypatch, failure):
    """确认丢失时有限重传同一登记，不重试明确拒绝的调用。"""
    monkeypatch.setenv("AI_JAVA_URL", "http://127.0.0.1:18085")
    monkeypatch.setattr(model_receipts, "worker_token", lambda: "fixture")
    attempts = []

    def receipt(request):
        """模拟首次响应丢失，校验原请求的路径和内容未被重新生成。"""
        attempts.append((request.url.path, request.content))
        if failure == "rejected":
            return httpx.Response(403)
        if failure == "persistent" or (failure == "timeout" and len(attempts) == 1):
            raise httpx.ReadTimeout("fixture")
        if len(attempts) == 1:
            return httpx.Response(503)
        return httpx.Response(200, json={"code": 200, "data": True})

    async def register():
        """重试和首次登记使用同一 HTTP 目标。"""
        async with httpx.MockTransport(receipt) as transport:
            with model_receipts.receipt_transport_scope(transport):
                return await model_receipts._write("same-call", "start", {"revisionId": "8"})

    assert asyncio.run(register()) is (failure in ("timeout", "unavailable"))
    assert len(attempts) == (1 if failure == "rejected" else 2)
    assert len(set(attempts)) == 1
    assert attempts[0][0] == "/internal/v1/model-calls/same-call/start"


@pytest.mark.parametrize(
    ("status", "body", "failure", "expected"),
    [
        (200, {"meta": {"tokens": {"input_tokens": 20, "output_tokens": 0}}}, None, (20, 0)),
        (200, {"meta": {"billed_units": {"search_units": 1}}}, None, (None, None)),
        (
            200,
            {"meta": {"billed_units": {"input_tokens": -1, "output_tokens": True}}},
            None,
            (None, None),
        ),
        (200, {"unexpected": 1}, "MODEL_FORMAT", (None, None)),
        (200, {"error": {"detail": "private"}}, "MODEL_FORMAT", (None, None)),
        (402, {"error": "private"}, "MODEL_QUOTA", (None, None)),
        (429, {"error": {"code": "insufficient_balance"}}, "MODEL_QUOTA", (None, None)),
        (429, b"unavailable", "MODEL_RATE_LIMIT", (None, None)),
        (200, b"invalid-response", "MODEL_FORMAT", (None, None)),
    ],
)
def test_rerank_receipt_does_not_invent_usage(monkeypatch, status, body, failure, expected):
    """真实零值与未知用量分开，限额、限流及响应异常不能记作成功。"""
    written = []

    async def record(call, action, payload):
        """只保留本次测试中实际准备发送的诊断字段。"""
        written.append((call, action, payload))
        return True

    def remote(request):
        """模拟提供方原始响应，包含不可向台账转交的诊断文本。"""
        if isinstance(body, bytes):
            return httpx.Response(status, content=body)
        return httpx.Response(status, json=body)

    async def invoke():
        """从 HTTP 响应钩子进入生产解析与结算边界。"""
        config = SimpleNamespace(revision_id="15", protocol="COHERE_RERANK")
        with model_call_scope("QUERY", "rag-rerank", "sample"):
            async with (
                model_call_hooks(config, lambda payload: "meta" in payload) as hooks,
                httpx.AsyncClient(
                    transport=httpx.MockTransport(remote), event_hooks=hooks
                ) as client,
            ):
                await client.post("https://provider.invalid/rerank")

    monkeypatch.setattr(model_receipts, "_write", record)
    asyncio.run(invoke())
    assert [row[1] for row in written] == ["start", "finish"]
    assert written[0][0] == written[1][0]
    result = written[1][2]
    assert result["failureCode"] == failure
    assert (result["inputTokens"], result["outputTokens"]) == expected
    assert "private" not in repr(result)
