"""
按任务配置的协议调用 LangChain，规范化模型结果与诊断信息。
"""

import asyncio
import logging
import time
from collections.abc import AsyncIterator
from contextlib import AsyncExitStack, asynccontextmanager
from functools import cached_property
from typing import Literal, override
from urllib.parse import urlsplit

import httpx
import httpx2
from anthropic import APIError as AnthropicAPIError
from anthropic import AsyncAnthropic
from langchain_anthropic import ChatAnthropic
from langchain_core.language_models.chat_models import BaseChatModel
from langchain_core.messages import AIMessage, HumanMessage, SystemMessage
from langchain_openai import ChatOpenAI
from langsmith import tracing_context
from openai import APIError as OpenAIAPIError
from pydantic import BaseModel, ConfigDict, Field, PrivateAttr, SecretStr, ValidationError

from dataocean_ai.adapters.model_receipts import (
    ModelRecordingError,
    model_call_hooks,
    provider_failure,
)
from dataocean_ai.adapters.model_transport import model_ssl_context, model_transport

logger = logging.getLogger(__name__)

# 业务重排和回执接口共用相同的协议约束。
RerankProtocol = Literal["COHERE_RERANK", "JSON_RERANK"]


class ModelConfiguration(BaseModel):
    """
    Java 在外发前签发的单次模型配置。
    """

    # 内部接口字段使用 Java 端同名别名。
    model_config = ConfigDict(hide_input_in_errors=True)

    # 当次固定的配置修订，不随改绑变化。
    revision_id: str = Field(alias="revisionId")
    # 明确声明的可连接协议。
    protocol: Literal[
        "OPENAI_CHAT_COMPLETIONS", "ANTHROPIC_MESSAGES", "OPENAI_EMBEDDINGS", RerankProtocol
    ]
    # 已校验的服务基址或通用重排的完整接口地址。
    endpoint: str
    # 发送给服务的模型标识。
    model_name: str = Field(alias="modelName")
    # 当次请求可用秒数。
    timeout: int = Field(alias="timeoutSeconds", ge=1, le=120)
    # 仅在适配器持有的访问凭据。
    api_key: SecretStr = Field(alias="apiKey")


class ChatConfiguration(ModelConfiguration):
    """
    治理执行上下文只接受已支持的生成协议。
    """

    # 向量和重排测试不能进入生成适配器。
    protocol: Literal["OPENAI_CHAT_COMPLETIONS", "ANTHROPIC_MESSAGES"]


class CallReceipt(BaseModel):
    """
    只记录可审计诊断值，输入与原始响应不进入回执。
    """

    # 实际使用的不可变配置修订。
    revision_id: str = Field(serialization_alias="revisionId")
    # 提供方报告的模型型号，未知时为空。
    model_name: str | None = Field(serialization_alias="modelName")
    # 提供方调用 ID，框架内部 ID 不冒充提供方回执。
    provider_call_id: str | None = Field(serialization_alias="providerCallId")
    # 模型调用耗时，毫秒。
    elapsed_ms: int = Field(serialization_alias="elapsedMs")
    # 提供方输入 token 数，未知时为空。
    input_tokens: int | None = Field(serialization_alias="inputTokens")
    # 提供方输出 token 数，未知时为空。
    output_tokens: int | None = Field(serialization_alias="outputTokens")


class ModelFailure(Exception):
    """
    跨 LangChain 和两个 SDK 的稳定诊断状态。
    """


class StructuredOutputError(ModelFailure):
    """
    提供方已经完成返回，但无法解析为本节点要求的业务结构。
    """

    def __init__(
        self, code: str, issues: tuple[str, ...] = (), receipt: CallReceipt | None = None
    ) -> None:
        """
        额外保留 Schema 字段名和错误类型，异常消息本身仍只有稳定代码。
        """
        super().__init__(code)
        self.issues = issues
        # 即使结构不可用，已经完成的调用也须计入预算，异常不携带模型正文。
        self.receipt = receipt


def structured_issues(schema: type[BaseModel], error: object) -> tuple[str, ...]:
    """
    只读 Schema 声明的顶层字段及校验类型，排除业务原文、未知键和原始异常。
    """
    invalid = error if isinstance(error, ValidationError) else getattr(error, "__cause__", None)
    if not isinstance(invalid, ValidationError):
        # JSON 未能解析时没有可信的字段位置。
        return ()
    issues = []
    for entry in invalid.errors(include_input=False, include_context=False, include_url=False)[:8]:
        # 嵌套的未知键也可能源自输入，只使用 Schema 声明的顶层属性。
        loc, kind = entry["loc"], entry["type"]
        if loc and loc[0] in schema.model_fields and kind.isascii() and kind.isidentifier():
            issues.append(f"{loc[0]}:{kind}")
    return tuple(dict.fromkeys(issues))


class _ControlledAnthropic(ChatAnthropic):
    """
    使当前锁定的 Anthropic 集成使用受控 HTTP 连接。
    """

    # 与 OpenAI 适配器共享同一出站安全约束和连接生命周期。
    _transport: httpx2.AsyncClient = PrivateAttr()

    @cached_property
    @override
    def _async_client(self) -> AsyncAnthropic:
        """
        沿用 LangChain 的消息及结构化处理，固定 SDK 出站传输。
        """
        return AsyncAnthropic(
            api_key=self.anthropic_api_key.get_secret_value(),
            base_url=self.anthropic_api_url,
            timeout=self.default_request_timeout,
            max_retries=0,
            http_client=self._transport,
        )


@asynccontextmanager
async def model_session(config: ChatConfiguration) -> AsyncIterator[BaseChatModel]:
    """
    按同一配置打开受控模型，模型与工具循环共享总时限。
    """
    settings = {
        "model": config.model_name,
        "base_url": config.endpoint,
        "api_key": config.api_key.get_secret_value(),
        "timeout": config.timeout,
        "max_tokens": 1400,
        "max_retries": 0,
    }
    # 各 SDK 使用各自版本的客户端，共用禁止代理和重定向的传输策略。
    openai = config.protocol == "OPENAI_CHAT_COMPLETIONS"
    client_type = httpx.AsyncClient if openai else httpx2.AsyncClient
    try:
        # 私有业务原文只送达当次准入服务，禁止外部追踪和 HTTP 重定向。
        async with (
            model_call_hooks(config) as hooks,
            asyncio.timeout(config.timeout),
            client_type(
                follow_redirects=False,
                trust_env=False,
                # 同一 API 生命周期的底层连接可以复用，鉴权和回执仍属于本次调用。
                transport=model_transport() if openai else None,
                event_hooks=hooks,
            ) as transport,
            AsyncExitStack() as clients,
        ):
            if openai:
                # 千问已验证的模型使用非思考 JSON 模式。
                host = urlsplit(config.endpoint).hostname or ""
                hosts = {"dashscope.aliyuncs.com", "maas.qianwenaiapi.com"}
                qwen = host in hosts and config.model_name in {
                    "qwen-plus",
                    "qwen-plus-latest",
                    "qwen-flash",
                }
                model = ChatOpenAI(
                    **settings,
                    # LangChain 同时构造同步 SDK，确保其也使用相同出站策略。
                    http_client=clients.enter_context(
                        httpx.Client(
                            follow_redirects=False, trust_env=False, verify=model_ssl_context()
                        )
                    ),
                    http_async_client=transport,
                    use_responses_api=False,
                    extra_body={"enable_thinking": False} if qwen else None,
                )
            else:
                # Messages 使用原生 Schema，传输模型只包含已声明的字段。
                model = _ControlledAnthropic(**settings)
                model._transport = transport
            with tracing_context(enabled=False):
                # 工作流只在受控传输存活时向提供方发送消息。
                yield model
    except ModelRecordingError:
        # 外发前未能登记时拒绝开始，避免业务调用脱离统计。
        raise ModelFailure("MODEL_RECORD_UNAVAILABLE") from None
    except TimeoutError:
        # 读超时后服务端仍可能已收到请求，保留待核实事实。
        raise ModelFailure("MODEL_RESULT_UNKNOWN") from None
    except (AnthropicAPIError, OpenAIAPIError) as error:
        # 只在 SDK 边界转换提供方异常，避免把内部错误误报为外发结果未知。
        if isinstance(error.__cause__, ModelRecordingError):
            raise ModelFailure("MODEL_RECORD_UNAVAILABLE") from None
        if isinstance(error.__cause__, (httpx.RequestError, httpx2.RequestError)):
            # 只记录传输类别，避免错误正文携带地址或凭据。
            logger.info(
                "生成模型传输失败，revision=%s，transport=%s",
                config.revision_id,
                type(error.__cause__).__name__,
            )
        status = getattr(error, "status_code", None)
        raise ModelFailure(provider_failure(status, getattr(error, "body", None))) from None


async def generate[Answer: BaseModel](
    config: ChatConfiguration, system: str, prompt: str, schema: type[Answer]
) -> tuple[Answer, CallReceipt]:
    """
    进行一次结构化非 Agent 调用。
    """
    started = time.monotonic()
    async with model_session(config) as model:
        # 两种已验收协议各用自己的结构化模式。
        method = "json_mode" if config.protocol == "OPENAI_CHAT_COMPLETIONS" else "json_schema"
        runner = model.with_structured_output(schema, method=method, include_raw=True)
        result = await runner.ainvoke([SystemMessage(system), HumanMessage(prompt)])
    answer = result["parsed"]
    raw = result["raw"]
    if not isinstance(answer, schema):
        # 已完成的结构不符与拒绝、内容过滤和传输失败分开。
        if (
            isinstance(raw, AIMessage)
            and not raw.additional_kwargs.get("refusal")
            and (
                raw.response_metadata.get("finish_reason") in {"stop", "length"}
                or raw.response_metadata.get("stop_reason") in {"end_turn", "max_tokens"}
            )
        ):
            # 业务节点可以决定是否给这次已确认回包一次纠正机会。
            raise StructuredOutputError(
                "MODEL_FORMAT",
                structured_issues(schema, result.get("parsing_error")),
                call_receipt(config, [raw], started),
            )
        raise ModelFailure("MODEL_FORMAT")
    return answer, call_receipt(config, [raw], started)


def call_receipt(
    config: ChatConfiguration, replies: list[AIMessage], started: float
) -> CallReceipt:
    """
    一轮或多轮响应均以当次固定修订生成诊断，累计已知用量。
    """
    metadata = replies[-1].response_metadata if replies else {}
    model_name = metadata.get("model_name") or metadata.get("model")
    provider_id = metadata.get("id")

    def total(key: str) -> int | None:
        """
        只在各轮都提供计数时返回完整用量。
        """
        values = [(message.usage_metadata or {}).get(key) for message in replies]
        if not values or any(value is None for value in values):
            # 避免把缺失轮次当作零用量。
            return None
        return sum(value for value in values if value is not None)

    return CallReceipt(
        revision_id=config.revision_id,
        model_name=str(model_name)[:120] if model_name else None,
        provider_call_id=str(provider_id)[:160] if provider_id else None,
        elapsed_ms=int((time.monotonic() - started) * 1000),
        input_tokens=total("input_tokens"),
        output_tokens=total("output_tokens"),
    )
