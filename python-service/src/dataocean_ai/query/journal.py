"""
用 Redis 持久化问数节点的外发动作与实际回执。
"""

import asyncio
import hashlib
import json
import logging
import operator
import os
import re
from collections.abc import AsyncIterator, Awaitable, Callable
from contextlib import asynccontextmanager, suppress
from typing import Annotated, Any, TypedDict, override
from uuid import UUID

from fastapi import HTTPException, Request
from fastapi.encoders import jsonable_encoder
from langgraph.checkpoint.redis.aio import AsyncRedisSaver
from langgraph.graph import END, START, StateGraph
from langgraph.graph.state import CompiledStateGraph
from langgraph.runtime import Runtime
from redis.asyncio import Redis
from redis.exceptions import RedisError, ResponseError
from redisvl.exceptions import RedisSearchError, RedisVLError

from dataocean_ai.adapters.chat import ModelFailure

logger = logging.getLogger(__name__)
_STORAGE_ERRORS = (RedisError, RedisVLError, OSError, TimeoutError)

# 分开约束外部调用与同步写入；后到的并发回执可以等前一次完整租期。
_NODE_SECONDS = 45
_CHECKPOINT_WRITE_SECONDS = 20
_CHECKPOINT_WRITE_LEASE_SECONDS = _CHECKPOINT_WRITE_SECONDS + 12
# 活动标记覆盖外部调用、等待前一个写入者，以及本次租期内的落盘和释放。
_ACTIVE_STEP_SECONDS = _NODE_SECONDS + 2 * _CHECKPOINT_WRITE_LEASE_SECONDS

# 失败回执可能来自旧检查点，只允许已知诊断进入服务间响应。
_RECEIPT_DIAGNOSTICS = frozenset(
    {
        "TIMEOUT",
        "MODEL_AUTH",
        "MODEL_RATE_LIMIT",
        "MODEL_QUOTA",
        "MODEL_FORMAT",
        "MODEL_INVALID_RESPONSE",
        "MODEL_SEMANTIC_RESPONSE_INVALID",
        "QUERY_PLAN_INVALID",
        "QUERY_BINDING_CONFLICT",
        "MODEL_RESULT_UNKNOWN",
        "MODEL_RECORD_UNAVAILABLE",
        "MODEL_CONFIGURATION_UNAVAILABLE",
    }
)


class QueryStepError(HTTPException):
    """
    供已认证的问数路由返回固定回执诊断，支持 Java 核实原轮。
    """


class QueryRedisSaver(AsyncRedisSaver):
    """
    RedisVL 在检查索引存在后才创建索引，多个冷请求可同时经过检查。
    """

    @override
    async def asetup(self) -> None:
        """
        已有索引由 LangGraph 验证和使用，冷初始化时容纳两个索引各自的重名竞争。
        """
        for attempt in range(3):
            # 使用已安装 LangGraph 的完整初始化，包括连接及键注册器。
            try:
                await super().asetup()
                return
            except RedisSearchError as error:
                cause = error.__cause__
                if (
                    attempt == 2
                    or not isinstance(cause, ResponseError)
                    or str(cause)
                    not in {"Index already exists", "SEARCH_INDEX_EXISTS Index already exists"}
                ):
                    # 除了 Redis 确认的同名索引之外，其余错误交给原恢复边界。
                    raise


class Saved(TypedDict):
    """
    结果或失败分类关联同一份授权输入摘要。
    """

    # 本次操作固定输入的摘要。
    digest: str
    # 已经确认可重用的节点结果。
    value: Any
    # 已知失败的受控诊断编码。
    error: str | None


class JournalState(TypedDict, total=False):
    """
    每个请求的 thread 保留已收到的有限节点回执。
    """

    # 当前需要核实的节点步骤。
    step: str
    # 标识该步骤实际输入的摘要。
    digest: str
    # 按调用身份合并的已确认回执。
    receipts: Annotated[dict[str, Saved], operator.or_]


class Invocation(TypedDict):
    """
    模型响应在提交前只保留于当前进程。
    """

    # 当前调用待持久化的结果或已知失败。
    saved: Saved


async def complete(state: JournalState, runtime: Runtime[Invocation]) -> JournalState:
    """
    将本次实际回包合并到当前线程上一份检查点。
    """
    return {"receipts": {state["step"]: runtime.context["saved"]}}


async def invoke_step(invoke: Callable[[], Awaitable[Any]], digest: str) -> Saved:
    """
    已持久登记的外部调用独立完成，等待上游期间不占用写锁。
    """
    try:
        async with asyncio.timeout(_NODE_SECONDS):
            # 节点内部仍使用自己较短的提供方预算。
            value = jsonable_encoder(await invoke())
        return Saved(digest=digest, value=value, error=None)
    except ModelFailure as failure:
        # 不记录提供方正文，不让恢复把失败当成尚未外发。
        return Saved(digest=digest, value=None, error=str(failure))
    except TimeoutError:
        # 超出整个节点的处理上限，记录已结束的超时回执。
        return Saved(digest=digest, value=None, error="TIMEOUT")


def build(saver: AsyncRedisSaver):
    """
    用固定节点封装外发回执的持久化边界。
    """
    graph = StateGraph(JournalState, context_schema=Invocation)
    graph.add_node("complete", complete)
    graph.add_edge(START, "complete")
    graph.add_edge("complete", END)
    return graph.compile(checkpointer=saver)


def query_saver(client: Redis, prefix: str) -> QueryRedisSaver:
    """
    继续使用现有键、索引及 TTL，已存检查点可直接回读。
    """
    return QueryRedisSaver(
        redis_client=client,
        checkpoint_prefix=prefix + ":checkpoint",
        checkpoint_write_prefix=prefix + ":write",
        ttl={"default_ttl": 1440, "refresh_on_read": False},
    )


type CheckpointConnection = tuple[Redis, CompiledStateGraph]


class QueryCheckpoints:
    """
    由 API 事件循环管理共享 Redis 连接和按需初始化的问数图。
    """

    def __init__(self, url: str, prefix: str) -> None:
        """
        保留实例配置，实际 Redis 访问由首个问数节点触发。
        """
        self.url = url
        self.prefix = prefix
        self._client: Redis | None = None
        self._ready: asyncio.Task[CheckpointConnection] | None = None

    async def _initialize(self) -> CheckpointConnection:
        """
        确认索引和 Redis 环境可用后，发布已编译的无请求状态图。
        """
        if self._client is None:
            # 初始化失败后继续复用该线程的连接池，过期连接由 Redis 客户端重连。
            self._client = Redis.from_url(self.url, socket_timeout=3, socket_connect_timeout=2)
        saver = query_saver(self._client, self.prefix)
        await saver.asetup()
        await saver.aset_client_info()
        return self._client, build(saver)

    def ready(self) -> asyncio.Task[CheckpointConnection]:
        """
        同批冷请求共用一次初始化尝试，失败时各自收到原异常。
        """
        if self._ready is None:
            # 事件循环中只有一次任务登记发生在首个 await 前。
            self._ready = asyncio.create_task(self._initialize())
            self._ready.add_done_callback(self._forget_failure)
        return self._ready

    def _forget_failure(self, task: asyncio.Task[CheckpointConnection]) -> None:
        """
        初始化失败后允许下一批重试，同时回收无人等待的失败结果。
        """
        if task.cancelled() or task.exception() is not None:
            # 只有当前这一代初始化失败才影响再使用。
            self.invalidate(task)

    def invalidate(self, task: asyncio.Task[CheckpointConnection]) -> None:
        """
        存储异常后允许重建索引上下文，迟到错误不影响已恢复的代次。
        """
        if self._ready is task:
            # 其他已借用的请求继续按原活动链路收尾。
            self._ready = None

    async def aclose(self) -> None:
        """
        应用退出时停止后台初始化并释放所属 Redis 连接。
        """
        task = self._ready
        if task is not None and not task.done():
            task.cancel()
            with suppress(asyncio.CancelledError):
                # 先等待初始化退出，再关闭其连接池。
                await task
        if self._client is not None:
            # 当前实例只关闭自己建立的 Redis 客户端。
            await self._client.aclose()


@asynccontextmanager
async def query_checkpoint_lifespan() -> AsyncIterator[QueryCheckpoints | None]:
    """
    服务启动不访问 Redis，健康检查与检查点故障独立。
    """
    url = os.getenv("AI_CHECKPOINT_URL")
    prefix = os.getenv("AI_QUERY_CHECKPOINT_PREFIX", "dataocean:query:v1")
    store = QueryCheckpoints(url, prefix) if url else None
    try:
        yield store
    finally:
        if store is not None:
            # 每个 API 实例回收本实例创建的连接。
            await store.aclose()


@asynccontextmanager
async def checkpoint_connection(
    request: Request, url: str, prefix: str
) -> AsyncIterator[CheckpointConnection]:
    """
    请求借用本应用的检查点连接，独立调用保留自管理连接。
    """
    app = request.scope.get("app")
    store = getattr(app.state, "query_checkpoints", None) if app else None
    if store is not None and store.url == url and store.prefix == prefix:
        # 单轮取消只结束本轮等待，其他冷请求仍可使用同一次初始化。
        task = store.ready()
        connection = await asyncio.shield(task)
        try:
            yield connection
        except _STORAGE_ERRORS:
            # 下一轮重新确认索引，错误仍由原轮按派发阶段分类。
            store.invalidate(task)
            raise
        return
    async with (
        Redis.from_url(url, socket_timeout=3, socket_connect_timeout=2) as client,
        query_saver(client, prefix) as saver,
    ):
        # 独立探针及直接业务调用仍按自身生命周期访问检查点。
        yield client, build(saver)


def stable(value: Any) -> Any:
    """
    指纹排除运行时超时与秘密，其余语义输入必须完全一致。
    """
    if isinstance(value, dict):
        return {
            key: stable(item)
            for key, item in value.items()
            if key not in {"api_key", "apiKey", "timeout", "timeoutSeconds", "remainingSeconds"}
        }
    if isinstance(value, list):
        return [stable(item) for item in value]
    return value


def receipt(saved: Saved, digest: str) -> Any:
    """
    恢复只读取同一输入的回执，外发未知不能模拟成功。
    """
    if digest != saved["digest"]:
        # 只披露指纹不一致的结果。
        raise QueryStepError(status_code=409, detail="QUERY_STEP_CONFLICT")
    error = saved["error"]
    if error:
        # 回执详情进入内部协议前收口到固定分类。
        detail = error if error in _RECEIPT_DIAGNOSTICS else "QUERY_STEP_FAILED"
        raise QueryStepError(status_code=424, detail=detail)
    return saved["value"]


async def journal(request: Request, payload: Any, invoke: Callable[[], Awaitable[Any]]) -> Any:
    """
    先查同一节点回执，只有 Java 首次提交可登记并启动外发。
    """
    try:
        raw_id = request.headers.get("x-query-id", "")
        query_id = str(UUID(raw_id))
        if query_id != raw_id:
            raise ValueError
    except ValueError:
        raise HTTPException(status_code=400, detail="QUERY_REQUEST_REQUIRED") from None
    step = request.headers.get("x-query-step", "")
    if not re.fullmatch(r"[a-z][a-z0-9-]{0,35}", step):
        raise HTTPException(status_code=400, detail="QUERY_STEP_REQUIRED")
    lookup = request.headers.get("x-query-lookup") == "true"
    can_confirm_unstarted = not lookup
    url = os.getenv("AI_CHECKPOINT_URL")
    if not url:
        # 首次派发尚未尝试登记，回读仍只报告存储不可用。
        raise checkpoint_unavailable(can_confirm_unstarted)
    digest = hashlib.sha256(
        json.dumps(stable(jsonable_encoder(payload)), sort_keys=True, ensure_ascii=False).encode()
    ).hexdigest()
    prefix = os.getenv("AI_QUERY_CHECKPOINT_PREFIX", "dataocean:query:v1")
    options = {"configurable": {"thread_id": query_id}}
    claim = f"{prefix}:issued:{query_id}:{step}"
    active = f"{claim}:active"
    try:
        async with checkpoint_connection(request, url, prefix) as (client, graph):
            snapshot = await graph.aget_state(options)
            saved = snapshot.values.get("receipts", {}).get(step)
            if saved is not None:
                # 已经看见原回执，退出时的连接错误也不能认定为尚未外发。
                can_confirm_unstarted = False
                logger.info("问数恢复已确认节点，request=%s，step=%s", query_id, step)
                return receipt(saved, digest)

            # 原调用的指纹和活动身份同时登记，回读不会误判正在启动的节点。
            # 在发出登记命令前收紧失败分类，命令的回包可能丢失。
            can_confirm_unstarted = False
            issued = not lookup and await client.eval(
                """
                if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
                redis.call('SET', KEYS[1], ARGV[1], 'EX', 86400)
                redis.call('SET', KEYS[2], '1', 'EX', ARGV[2])
                return 1
                """,
                2,
                claim,
                active,
                digest,
                _ACTIVE_STEP_SECONDS,
            )
            if not issued:
                # 原调用尚未登记时固定本次回读身份，迟到的首发不能再取执行资格。
                await client.set(claim, digest, nx=True, ex=86400)
                fingerprint, running = await client.mget(claim, active)
                if fingerprint is None:
                    # 核对中记录再次不可用，由原轮次稍后重试。
                    raise QueryStepError(status_code=503, detail="QUERY_CHECKPOINT_UNAVAILABLE")
                if fingerprint.decode() != digest:
                    # 原登记与回读必须匹配。
                    raise QueryStepError(status_code=409, detail="QUERY_STEP_CONFLICT")
                if running is not None:
                    # 尽快交还 Java 工作线程，原节点独立提交回执。
                    raise QueryStepError(status_code=425, detail="QUERY_STEP_RUNNING")
                snapshot = await graph.aget_state(options)
                saved = snapshot.values.get("receipts", {}).get(step)
                if saved is not None:
                    # 活动身份消失后再次读回，覆盖核对期间提交的回执。
                    return receipt(saved, digest)
                raise QueryStepError(status_code=410, detail="QUERY_STEP_UNRECOVERABLE")

            try:
                response = await invoke_step(invoke, digest)
                # 多个解释修订可能前后交叉返回。读取最新线程状态和写入在同一短锁内。
                async with client.lock(
                    f"{prefix}:writer:{query_id}",
                    timeout=_CHECKPOINT_WRITE_LEASE_SECONDS,
                    blocking_timeout=_CHECKPOINT_WRITE_LEASE_SECONDS,
                ):
                    # 写入预算与可选清理预算分开计算，二者都在写租约有效时完成。
                    async with asyncio.timeout(_CHECKPOINT_WRITE_SECONDS):
                        result = await graph.ainvoke(
                            {"step": step, "digest": digest},
                            options,
                            context={"saved": response},
                            # 完整外发已经在图外完成，单节点图只持久化带完整回执的退出状态。
                            durability="exit",
                        )
                    # 保留最新快照和前一份，旧版同步检查点同样可读。清理必须受同一请求写锁保护。
                    await prune_receipts(graph, query_id)
                logger.info("问数节点回执已落盘，request=%s，step=%s", query_id, step)
                return receipt(result["receipts"][step], digest)
            finally:
                # 回执先落盘，完成或退出后清除活动事实。
                await client.delete(active)
    except _STORAGE_ERRORS:
        # 存储不可用时不在内存中代替已有的持久检查点。
        raise checkpoint_unavailable(can_confirm_unstarted) from None


async def prune_receipts(graph: CompiledStateGraph, query_id: str) -> None:
    """
    只回收同一请求的冗余历史快照。最新状态包含所有步骤回执，首发指纹和活动标记不参与清理。
    """
    saver = graph.checkpointer
    if not isinstance(saver, QueryRedisSaver):
        return
    try:
        # 清理失败不撤销已落盘回执，过期时间仍提供最终的存储上限。
        async with asyncio.timeout(2):
            await saver.aprune([query_id], keep_last=2)
    except _STORAGE_ERRORS:
        logger.warning("冗余问数快照暂未回收，request=%s", query_id)


def checkpoint_unavailable(can_confirm_unstarted: bool) -> QueryStepError:
    """
    只有在首次登记命令发出前已明确失败，才允许 Java 稍后重新申请派发。
    """
    detail = (
        "QUERY_CHECKPOINT_NOT_STARTED" if can_confirm_unstarted else "QUERY_CHECKPOINT_UNAVAILABLE"
    )
    return QueryStepError(status_code=503, detail=detail)
