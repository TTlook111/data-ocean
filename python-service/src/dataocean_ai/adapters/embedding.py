"""
使用受控配置和单次请求预算生成向量。
"""

import asyncio
import logging
import math
import re
from contextlib import AsyncExitStack

import httpx
from langchain_openai import OpenAIEmbeddings
from openai import APIError

from dataocean_ai.adapters.chat import ModelConfiguration, ModelFailure
from dataocean_ai.adapters.model_receipts import ModelRecordingError, model_call_hooks
from dataocean_ai.adapters.model_transport import model_ssl_context, model_transport

logger = logging.getLogger(__name__)


async def embed(config: ModelConfiguration, texts: list[str]) -> list[list[float]]:
    """
    在相同模型配置下向量化完整文本，拒绝不一致的结果。
    """
    if config.protocol != "OPENAI_EMBEDDINGS" or not texts:
        # 调用入口自己核对协议和业务输入。
        raise ModelFailure("MODEL_FORMAT")
    try:
        # 由调用者控制批量。SDK 的默认重复调用、截断和代理回退不参与构建。
        async with (
            model_call_hooks(config) as hooks,
            asyncio.timeout(config.timeout),
            httpx.AsyncClient(
                follow_redirects=False,
                trust_env=False,
                timeout=config.timeout,
                # 和生成适配器共用连接恢复与复用策略。
                transport=model_transport(),
                event_hooks=hooks,
            ) as client,
            AsyncExitStack() as clients,
        ):
            model = OpenAIEmbeddings(
                model=config.model_name,
                base_url=config.endpoint,
                api_key=config.api_key,
                timeout=config.timeout,
                max_retries=0,
                check_embedding_ctx_length=False,
                chunk_size=len(texts),
                # SDK 同时构造同步客户端，复用信任配置并随本次调用释放。
                http_client=clients.enter_context(
                    httpx.Client(
                        follow_redirects=False, trust_env=False, verify=model_ssl_context()
                    )
                ),
                http_async_client=client,
            )
            rows = await model.aembed_documents(texts)
    except ModelRecordingError:
        # 未登记前拒绝发出向量请求。
        raise ModelFailure("MODEL_RECORD_UNAVAILABLE") from None
    except APIError as error:
        # 诊断只披露服务故障的安全分类，不保存上游正文或凭据。
        if isinstance(error.__cause__, ModelRecordingError):
            raise ModelFailure("MODEL_RECORD_UNAVAILABLE") from None
        provider_code = getattr(error, "code", None)
        if (
            not isinstance(provider_code, str)
            or re.fullmatch(r"[A-Za-z0-9_.-]{1,80}", provider_code) is None
        ):
            provider_code = "-"
        logger.info(
            "向量服务调用失败，revision=%s，http=%s，provider_code=%s，transport=%s",
            config.revision_id,
            getattr(error, "status_code", None),
            provider_code,
            type(error.__cause__).__name__,
        )
        codes = {400: "MODEL_FORMAT", 401: "MODEL_AUTH", 403: "MODEL_AUTH", 429: "MODEL_RATE_LIMIT"}
        raise ModelFailure(
            codes.get(getattr(error, "status_code", None), "MODEL_RESULT_UNKNOWN")
        ) from None
    except (httpx.RequestError, TimeoutError):
        # 回包无法核实，不自动以另一模型或另一请求重发。
        raise ModelFailure("MODEL_RESULT_UNKNOWN") from None
    except (TypeError, ValueError, IndexError):
        # 响应结构异常时不把提供方原文交给业务层。
        raise ModelFailure("MODEL_FORMAT") from None
    if not rows or len(rows) != len(texts) or not rows[0]:
        # 完整片段必须逐条有可用向量。
        raise ModelFailure("MODEL_FORMAT")
    dimension = len(rows[0])
    if dimension > 32768 or any(
        len(row) != dimension or not all(math.isfinite(value) for value in row) or not any(row)
        for row in rows
    ):
        # 余弦索引拒绝零向量、非有限数和混合维度。
        raise ModelFailure("MODEL_FORMAT")
    return rows
