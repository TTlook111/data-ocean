"""
用有界建连恢复与可选连接池承载 OpenAI 兼容请求。
"""

from collections.abc import Iterator
from contextlib import contextmanager
from contextvars import ContextVar
from functools import lru_cache
from ssl import SSLContext
from typing import override

import httpx

# API 将当前应用实例的连接池传给各异步请求。独立工作进程仍可创建私有传输。
_pool: ContextVar[httpx.AsyncHTTPTransport | None] = ContextVar(
    "model_transport_pool", default=None
)


class BorrowedTransport(httpx.AsyncBaseTransport):
    """
    只借用底层传输，单次客户端关闭时由应用继续管理连接池。
    """

    def __init__(self, pool: httpx.AsyncHTTPTransport) -> None:
        """
        保存唯一的传输所有者，客户端仍持有各自的鉴权和 Cookie 状态。
        """
        self._pool = pool

    @override
    async def handle_async_request(self, request: httpx.Request) -> httpx.Response:
        """
        使用已验证的协议、目标和请求预算调用底层传输。
        """
        return await self._pool.handle_async_request(request)


@lru_cache(maxsize=1)
def model_ssl_context() -> SSLContext:
    """
    复用 HTTPX 的默认可信证书集合，调用仍执行证书及主机名校验。
    """
    return httpx.create_ssl_context(trust_env=False)


def new_model_transport() -> httpx.AsyncHTTPTransport:
    """
    为 TCP/TLS 建连提供至多两次额外尝试，整个请求仍受节点时限约束。
    """
    return httpx.AsyncHTTPTransport(
        retries=2,
        trust_env=False,
        verify=model_ssl_context(),
        # 仅限制空闲连接；在途容量由现有工作队列和节点配置管理。
        limits=httpx.Limits(max_connections=None, max_keepalive_connections=20),
    )


@contextmanager
def model_transport_scope(pool: httpx.AsyncHTTPTransport | None) -> Iterator[None]:
    """
    在当前应用请求内借用连接池，结束时还原请求上下文。
    """
    token = _pool.set(pool)
    try:
        # 业务方法和子任务继承本次应用请求的传输。
        yield
    finally:
        # 测试和其他应用实例不会接到已经关闭的连接池。
        _pool.reset(token)


def model_transport() -> httpx.AsyncBaseTransport:
    """
    API 请求复用连接。独立调用自行拥有并关闭传输。
    """
    pool = _pool.get()
    return new_model_transport() if pool is None else BorrowedTransport(pool)
