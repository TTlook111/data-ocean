"""
把实际提供方 HTTP 请求记入平台库，不记录输入、响应正文或凭据。
"""

import asyncio
import logging
import time
from collections.abc import Callable, Iterator
from contextlib import asynccontextmanager, contextmanager
from contextvars import ContextVar
from dataclasses import dataclass
from typing import TYPE_CHECKING
from uuid import uuid4

import httpx
import httpx2

from dataocean_ai.adapters.model_transport import BorrowedTransport, model_ssl_context
from dataocean_ai.core.config import GovernanceSettings
from dataocean_ai.governance.security import worker_token

if TYPE_CHECKING:
    from dataocean_ai.adapters.chat import ModelConfiguration

logger = logging.getLogger(__name__)
_EXTENSION = "dataocean_call_receipt"
_COUNTER_MAX = 2**31 - 1


@dataclass(frozen=True)
class CallScope:
    """
    在当前异步业务流程内固定诊断归属。
    """

    # 发起调用的模块。
    module: str
    # 模型目录中的实际业务节点。
    node: str
    # 原任务编号，仅用于归属和历史去重。
    origin: str


_scope: ContextVar[CallScope | None] = ContextVar("model_call_scope", default=None)
_transport: ContextVar[httpx.AsyncHTTPTransport | None] = ContextVar(
    "model_receipt_transport", default=None
)


class ModelRecordingError(Exception):
    """
    尚未确认写入开始回执，提供方请求未发送。
    """


@contextmanager
def model_call_scope(module: str, node: str, origin: str) -> Iterator[None]:
    """
    让单轮、多轮及并行批次的实际请求继承同一业务身份。
    """
    token = _scope.set(CallScope(module, node, origin))
    try:
        yield
    finally:
        # 同一工作者下一条任务不能继承上一条的节点或任务编号。
        _scope.reset(token)


def new_receipt_transport() -> httpx.AsyncHTTPTransport:
    """
    使用独立连接池承载 Python 到 Java 的台账请求。
    """
    return httpx.AsyncHTTPTransport(
        trust_env=False,
        verify=model_ssl_context(),
        limits=httpx.Limits(max_connections=None, max_keepalive_connections=32),
    )


@contextmanager
def receipt_transport_scope(pool: httpx.AsyncHTTPTransport | None) -> Iterator[None]:
    """
    只在当前 API 请求内借用台账连接，离开后还原原上下文。
    """
    token = _transport.set(pool)
    try:
        yield
    finally:
        # 进程外调用和测试不应借到已关闭的池。
        _transport.reset(token)


async def _write(call: str, action: str, payload: dict) -> bool:
    """
    在固定内部服务上有界重试同一幂等动作。
    """
    base = GovernanceSettings.from_environment().java_url
    if not base:
        return False
    try:
        # 内部身份不随提供方客户端转发，关闭代理和重定向。
        bearer = {"Authorization": "Bearer " + worker_token()}
        pool = _transport.get()
        transport = new_receipt_transport() if pool is None else BorrowedTransport(pool)
        async with httpx.AsyncClient(
            timeout=2, trust_env=False, follow_redirects=False, transport=transport
        ) as client:
            for _ in range(2):
                # 传输中断后保留原调用标识，最多再核对一次写入。
                try:
                    response = await client.put(
                        f"{base.rstrip('/')}/internal/v1/model-calls/{call}/{action}",
                        headers=bearer,
                        json=payload,
                    )
                except httpx.RequestError:
                    continue
                if response.is_success:
                    # HTTP 成功仅表示收到响应。业务登记必须同时返回整数成功码和明确的布尔确认。
                    receipt = response.json()
                    return (
                        isinstance(receipt, dict)
                        and type(receipt.get("code")) is int
                        and receipt["code"] == 200
                        and receipt.get("data") is True
                    )
                if response.status_code < 500:
                    # 身份、参数或原记录不匹配时不重复提交。
                    return False
    except (OSError, KeyError, ValueError, AttributeError):
        # 只将安全分类交回模型适配器，禁止披露密钥、地址或响应内容。
        return False
    return False


def provider_failure(status: int | None, body: object = None) -> str:
    """
    只使用 HTTP 状态和提供方的结构化错误码，不匹配异常文案或保存原文。
    """
    error = body.get("error", body) if isinstance(body, dict) else None
    if status == 402:
        return "MODEL_QUOTA"
    if status in (400, 403, 429) and isinstance(error, dict):
        # SDK 可能只保留内层错误对象，限流与额度不足必须可区分。
        for key in ("code", "type"):
            if error.get(key) in (
                "insufficient_quota",
                "billing_hard_limit_reached",
                "insufficient_balance",
                "Arrearage",
            ):
                return "MODEL_QUOTA"
    codes = {400: "MODEL_FORMAT", 401: "MODEL_AUTH", 403: "MODEL_AUTH", 429: "MODEL_RATE_LIMIT"}
    return codes.get(status, "MODEL_RESULT_UNKNOWN")


def response_failure(response) -> str:
    """
    只读取已缓存的错误响应，非 JSON 保留状态分类。
    """
    try:
        return provider_failure(response.status_code, response.json())
    except (ValueError, UnicodeError):
        return provider_failure(response.status_code)


def _counter(value: object) -> int | None:
    """
    只采纳提供方报告的合法用量计数。
    """
    return value if type(value) is int and 0 <= value <= _COUNTER_MAX else None


def _usage(payload: dict, protocol: str) -> tuple[int | None, int | None]:
    """
    按不同能力的实际回执字段读取已报告的 Token。
    """
    if protocol == "COHERE_RERANK":
        # 计费搜索次数不能换算成 Token，仅采纳提供方实际报告的 Token 数。
        meta = payload.get("meta")
        if not isinstance(meta, dict):
            return None, None
        tokens = meta.get("tokens")
        billed = meta.get("billed_units")
        counts = tokens if isinstance(tokens, dict) else billed
        if isinstance(counts, dict):
            return _counter(counts.get("input_tokens")), _counter(counts.get("output_tokens"))
        return None, None
    usage = payload.get("usage")
    if not isinstance(usage, dict):
        return None, None
    if protocol == "ANTHROPIC_MESSAGES":
        # Messages 的缓存读取与写入属于实际输入，缺少输入主体数时仍展示未知。
        input_tokens = _counter(usage.get("input_tokens"))
        if input_tokens is not None:
            input_tokens = _counter(
                input_tokens
                + (_counter(usage.get("cache_creation_input_tokens")) or 0)
                + (_counter(usage.get("cache_read_input_tokens")) or 0)
            )
        return input_tokens, _counter(usage.get("output_tokens"))
    input_tokens = _counter(usage.get("prompt_tokens"))
    if protocol == "OPENAI_EMBEDDINGS":
        # 向量回执中的总 Token 等同于输入，没有生成输出 Token。
        return input_tokens if input_tokens is not None else _counter(usage.get("total_tokens")), 0
    return input_tokens, _counter(usage.get("completion_tokens"))


@asynccontextmanager
async def model_call_hooks(
    config: "ModelConfiguration", validate: Callable[[dict], bool] | None = None
):
    """
    以一次客户端调用为边界核对已登记的请求，传输中断或超时也结算原编号。
    """
    scope = _scope.get()
    if scope is None:
        # 合成连接测试以及独立的适配器探针没有业务节点归属。
        yield None
        return

    # 每次调用独立追踪。网络异常不会触发响应钩子，不能只靠响应写回。
    pending: dict[str, float] = {}

    async def start(request) -> None:
        """
        开始回执确认后才允许模型请求进入网络。
        """
        identity = str(uuid4())
        written = await _write(
            identity,
            "start",
            {
                "module": scope.module,
                "originId": scope.origin,
                "nodeCode": scope.node,
                "revisionId": config.revision_id,
            },
        )
        if not written:
            raise ModelRecordingError()
        pending[identity] = time.monotonic()
        request.extensions[_EXTENSION] = identity

    async def finish(response) -> None:
        """
        已返回的提供方响应只提取状态、型号、用量和耗时。
        """
        identity = response.request.extensions[_EXTENSION]
        started = pending[identity]
        failure = None
        if not response.is_success:
            # 一次读取后仍由 SDK 获取同一份响应，回执不保存正文。
            await response.aread()
            failure = response_failure(response)
        payload: dict = {}
        if response.is_success:
            # 读取并缓存已有响应供 SDK 继续解析，保持原模型业务返回与异常处理。
            try:
                await response.aread()
                body = response.json()
                if isinstance(body, dict) and body.get("error") is None:
                    payload = body
                else:
                    failure = "MODEL_FORMAT"
            except (httpx.HTTPError, httpx2.HTTPError):
                # 提供方已经收到请求，无法取得完整回包时保留待核查事实。
                raise
            except (UnicodeError, ValueError):
                failure = "MODEL_FORMAT"
        if failure is None and validate is not None and not validate(payload):
            # HTTP 成功但排序结果不完整时，也把可核实的格式故障记入概览。
            failure = "MODEL_FORMAT"
        input_tokens, output_tokens = _usage(payload, config.protocol)
        name = payload.get("model")
        if not await _write(
            identity,
            "finish",
            {
                "modelName": name[:120] if isinstance(name, str) else None,
                "failureCode": failure,
                "elapsedMs": max(0, int((time.monotonic() - started) * 1000)),
                "inputTokens": input_tokens,
                "outputTokens": output_tokens,
            },
        ):
            # 已经登记的请求会在截止后列入待核查。结果记录失败不覆盖真实业务回包。
            logger.warning("模型结果记录未确认，call=%s", identity)
        # 已按真实结果写回的请求不能在退出时被改判为未知。
        pending.pop(identity)

    try:
        # 客户端及 SDK 在此范围内使用同一对钩子，不改变请求和重试策略。
        yield {"request": [start], "response": [finish]}
    finally:
        # 缺少完整响应时不能猜测调用是否计费，也不能重发提供方请求。
        for identity, started in pending.items():
            # 仅重传原台账事件，保留原网络异常及任务取消语义。
            confirmed = False
            try:
                async with asyncio.timeout(2):
                    # 失败路径单独限制收尾等待时间，未知用量留空。
                    confirmed = await _write(
                        identity,
                        "finish",
                        {
                            "modelName": None,
                            "failureCode": "MODEL_RESULT_UNKNOWN",
                            "elapsedMs": max(0, int((time.monotonic() - started) * 1000)),
                            "inputTokens": None,
                            "outputTokens": None,
                        },
                    )
            except TimeoutError:
                # 平台未确认时仍由原台账的截止时间收口。
                confirmed = False
            if not confirmed:
                # 不输出地址、凭据、业务输入和异常原文。
                logger.warning("模型未知结果记录未确认，call=%s", identity)
