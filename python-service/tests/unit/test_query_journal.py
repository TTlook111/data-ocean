"""
核对问数回执的输入约束和同一请求的并发写入。
"""

import asyncio
import os
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock
from uuid import uuid4

import pytest
from fastapi import HTTPException, Request
from fastapi.testclient import TestClient
from redis.exceptions import ConnectionError, ResponseError

from dataocean_ai.adapters.chat import ModelFailure
from dataocean_ai.api.app import create_app
from dataocean_ai.query import api as query_api
from dataocean_ai.query import journal


def envelope(request_id: str, step: str, lookup: bool = False) -> Request:
    """
    构造不携带业务原文的内部节点调用标记。
    """
    return Request(
        {
            "type": "http",
            "headers": [
                (b"x-query-id", request_id.encode()),
                (b"x-query-step", step.encode()),
                (b"x-query-lookup", str(lookup).lower().encode()),
            ],
        }
    )


@pytest.mark.parametrize(
    ("request_id", "step", "status", "detail"),
    [
        pytest.param("bad", "plan", 400, "QUERY_REQUEST_REQUIRED", id="malformed-id"),
        pytest.param(
            "00000000-0000-4000-A000-000000000001",
            "plan",
            400,
            "QUERY_REQUEST_REQUIRED",
            id="uppercase-id",
        ),
        pytest.param(
            "00000000-0000-4000-a000-000000000001",
            "invalid step",
            400,
            "QUERY_STEP_REQUIRED",
            id="unknown-step",
        ),
        pytest.param(
            "00000000-0000-4000-a000-000000000001",
            "plan",
            503,
            "QUERY_CHECKPOINT_NOT_STARTED",
            id="missing-checkpoint",
        ),
    ],
)
def test_bad_identity_or_missing_checkpoint_fail_before_dispatch(
    monkeypatch, request_id, step, status, detail
):
    """
    参数不合法或未配置检查点时，返回原有错误且不外发。
    """
    monkeypatch.delenv("AI_CHECKPOINT_URL", raising=False)
    dispatch = AsyncMock()

    # 错误响应使用封闭类别，不返回原始模型输入。
    with pytest.raises(HTTPException) as error:
        asyncio.run(journal.journal(envelope(request_id, step), {"lists": [3, 5]}, dispatch))
    assert (error.value.status_code, error.value.detail) == (status, detail)
    dispatch.assert_not_called()


def test_unreachable_checkpoint_fails_before_dispatch(monkeypatch):
    """
    完整配置的检查点无法连接时，同样不外发。
    """

    def offline(*_args, **_options):
        """
        模拟已指定检查点的连接失败。
        """
        raise OSError("offline")

    dispatch = AsyncMock()
    monkeypatch.setenv("AI_CHECKPOINT_URL", "redis://127.0.0.1:1")
    monkeypatch.setattr(journal.Redis, "from_url", offline)

    # 已指定地址仍然不可用，不能继续向模型发请求。
    with pytest.raises(HTTPException) as error:
        asyncio.run(journal.journal(envelope(str(uuid4()), "plan"), {}, dispatch))
    assert error.value.detail == "QUERY_CHECKPOINT_NOT_STARTED"
    dispatch.assert_not_called()


@pytest.mark.parametrize(
    ("reason", "retries"),
    [
        ("Index already exists", True),
        ("SEARCH_INDEX_EXISTS Index already exists", True),
        ("Unknown Index name", False),
    ],
)
def test_setup_retries_only_existing_index_races(monkeypatch, reason, retries):
    """
    两个索引可先后被其他冷请求建好，其余初始化异常保留原分类。
    """
    attempts = 0

    async def setup(_saver):
        """
        模拟两个索引的存在检查与实际创建之间发生竞争。
        """
        nonlocal attempts
        attempts += 1
        if attempts <= 2:
            # RedisVL 暴露底层 Redis 命令错误为异常原因。
            raise journal.RedisSearchError("测试初始化失败") from ResponseError(reason)

    monkeypatch.setattr(journal.AsyncRedisSaver, "asetup", setup)
    saver = object.__new__(journal.QueryRedisSaver)
    if retries:
        # 两次冲突后最后一次完整初始化能够成功。
        asyncio.run(saver.asetup())
        assert attempts == 3
    else:
        # 模块、权限或索引结构等异常不能当作竞争吞掉。
        with pytest.raises(journal.RedisSearchError):
            asyncio.run(saver.asetup())
        assert attempts == 1


def test_registration_reply_loss_is_not_confirmed_unstarted(monkeypatch):
    """
    派发登记一旦尝试，即使回包断连也不能向 Java 保证本次尚未开始。
    """
    monkeypatch.setenv("AI_CHECKPOINT_URL", "redis://127.0.0.1:1")

    class Boundary:
        """
        允许建立检查点与读取空回执，仅在申请派发的命令上断开。
        """

        async def __aenter__(self):
            """
            返回测试中的 Redis 或检查点句柄。
            """
            return self

        async def __aexit__(self, *_error):
            """
            关闭合成句柄。
            """

        async def aget_state(self, _options):
            """
            表示还没有可回读的已完成结果。
            """
            return SimpleNamespace(values={})

        async def eval(self, *_args):
            """
            派发命令可能已提交，调用端无法确认返回。
            """
            raise ConnectionError()

    async def no_dispatch():
        """
        未取得许可时不进入模型调用。
        """
        pytest.fail("登记命令结果未知时不得外发")

    boundary = Boundary()
    # 只替换连接、初始化及图读取边界，保留正式回执分流逻辑。
    monkeypatch.setattr(journal.Redis, "from_url", lambda *_args, **_kwargs: boundary)
    monkeypatch.setattr(journal, "query_saver", lambda *_args: boundary)
    monkeypatch.setattr(journal, "build", lambda _saver: boundary)
    with pytest.raises(HTTPException) as failed:
        # 普通 503 保持既有回读语义，避免下一代重发原节点。
        asyncio.run(journal.journal(envelope(str(uuid4()), "plan"), {}, no_dispatch))
    assert (failed.value.status_code, failed.value.detail) == (503, "QUERY_CHECKPOINT_UNAVAILABLE")


def test_checkpoint_initialization_reuses_pool_but_retries_failed_index_setup(monkeypatch):
    """
    冷请求共用同一次初始化，存储恢复后复用原连接，迟到的失败回调不得清掉新代次。
    """
    client = SimpleNamespace(aclose=AsyncMock())
    pool_factory = Mock(return_value=client)
    saver = SimpleNamespace(
        asetup=AsyncMock(side_effect=[ConnectionError("初始化暂不可用"), None]),
        aset_client_info=AsyncMock(),
    )
    graph = object()
    monkeypatch.setattr(journal.Redis, "from_url", pool_factory)
    monkeypatch.setattr(journal, "query_saver", Mock(return_value=saver))
    monkeypatch.setattr(journal, "build", Mock(return_value=graph))

    async def exercise():
        """
        检查两个并行等待者使用同一任务，随后验证下一轮及服务退出。
        """
        store = journal.QueryCheckpoints("redis://127.0.0.1:1", "测试问数回执")
        first = store.ready()
        assert store.ready() is first
        with pytest.raises(ConnectionError, match="初始化暂不可用"):
            await first
        recovered = store.ready()
        assert recovered is not first
        assert await recovered == (client, graph)

        # 旧请求退出不能迫使正在使用的连接重复初始化。
        store.invalidate(first)
        assert store.ready() is recovered
        await store.aclose()

    asyncio.run(exercise())
    pool_factory.assert_called_once()
    assert saver.asetup.await_count == 2
    saver.aset_client_info.assert_awaited_once()
    client.aclose.assert_awaited_once()


def test_shared_checkpoint_store_invalidates_storage_failure_for_next_request(monkeypatch):
    """
    共享检查点读写故障由原轮按派发阶段分类，并让下一轮重新初始化。
    """
    store = journal.QueryCheckpoints("redis://127.0.0.1:1", "测试问数回执")
    first_handle = (object(), object())
    second_handle = (object(), object())
    initialize = AsyncMock(side_effect=[first_handle, second_handle])
    monkeypatch.setattr(store, "_initialize", initialize)
    request = Request(
        {
            "type": "http",
            "app": SimpleNamespace(
                state=SimpleNamespace(query_checkpoints=store),
            ),
        }
    )

    async def exercise():
        """
        模拟已借到连接的请求遇到存储异常，再用同一个应用借下一代连接。
        """
        with pytest.raises(ConnectionError, match="回执暂不能读取"):
            async with journal.checkpoint_connection(request, store.url, store.prefix) as first:
                assert first == first_handle
                raise ConnectionError("回执暂不能读取")
        async with journal.checkpoint_connection(request, store.url, store.prefix) as second:
            assert second == second_handle

    asyncio.run(exercise())
    assert initialize.await_count == 2


@pytest.mark.parametrize("shared", [False, True])
def test_eight_cold_queries_share_indexes_without_losing_first_dispatch(monkeypatch, shared):
    """
    八个独立轮次从空命名空间并发登记，每一轮都能写入和回读自己的结果。
    """
    url = os.getenv("DO_QUERY_TEST_REDIS_URL")
    if not url:
        # 冷启动依赖真实搜索索引，不能用内存替代。
        pytest.skip("需要本机独立 Redis 检查点实例")
    namespace = "dataocean:query-review-test:cold:" + uuid4().hex
    monkeypatch.setenv("AI_CHECKPOINT_URL", url)
    monkeypatch.setenv("AI_QUERY_CHECKPOINT_PREFIX", namespace)
    ids = [str(uuid4()) for _ in range(8)]
    calls = []
    setups = 0
    setup = journal.QueryRedisSaver.asetup

    async def counted_setup(saver):
        """
        记录实际初始化次数，继续建立真实 Redis 检查点。
        """
        nonlocal setups
        setups += 1
        await setup(saver)

    monkeypatch.setattr(journal.QueryRedisSaver, "asetup", counted_setup)

    async def run():
        """
        精确核对两个测试索引的初始空状态及八轮并发。
        """
        names = {namespace + ":checkpoint", namespace + ":write"}
        async with (
            journal.Redis.from_url(url, decode_responses=True) as client,
            journal.query_checkpoint_lifespan() as store,
        ):
            # 只认本轮唯一命名空间的索引。
            assert not names.intersection(await client.execute_command("FT._LIST"))

            async def ask(index, lookup=False):
                """
                各轮结果绑定各自输入，回读不能再次发出。
                """

                async def invoke():
                    """
                    记录每个轮次唯一一次模型动作。
                    """
                    calls.append(index)
                    return index

                request = envelope(ids[index], "intent", lookup)
                if shared:
                    # 与正式 API 一样从应用状态借用同一检查点运行时。
                    request.scope["app"] = SimpleNamespace(
                        state=SimpleNamespace(query_checkpoints=store)
                    )
                return await journal.journal(request, {"i": index}, invoke)

            try:
                # 八个请求同时触达依赖的索引检查与创建。
                assert await asyncio.gather(
                    *(ask(i) for i in range(8)), return_exceptions=True
                ) == list(range(8))
                assert await asyncio.gather(
                    *(ask(i, True) for i in range(8)), return_exceptions=True
                ) == list(range(8))
                assert sorted(calls) == list(range(8))
                if shared:
                    # 已有回执及同批的冷请求均共用一次成功初始化。
                    assert setups == 1
            finally:
                # 仅清理本次测试创建的索引和业务键。
                for name in names.intersection(await client.execute_command("FT._LIST")):
                    await client.execute_command("FT.DROPINDEX", name)
                keys = [key async for key in client.scan_iter(match=namespace + ":*")]
                if keys:
                    await client.unlink(*keys)

    asyncio.run(run())


def test_shared_checkpoint_attempt_can_recover_without_serial_retries(monkeypatch):
    """
    同批失联共同收到错误，下一批可以初始化并忽略前一代的迟到故障。
    """
    store = journal.QueryCheckpoints("redis://127.0.0.1:1", "fixture")
    calls = 0
    connection = (object(), object())

    async def initialize():
        """
        第一次不可用，第二次恢复，避免访问其他 Redis 实例。
        """
        nonlocal calls
        calls += 1
        if calls == 1:
            # 让并发调用收到同一个已知 Redis 失败。
            raise ConnectionError("fixture unavailable")
        return connection

    monkeypatch.setattr(store, "_initialize", initialize)

    async def run():
        """
        核对旧任务失败不污染恢复后的成功缓存。
        """
        old = store.ready()
        assert all(store.ready() is old for _ in range(32))
        with pytest.raises(ConnectionError):
            await old
        current = store.ready()
        assert current is not old
        assert await current == connection
        store.invalidate(old)
        assert store.ready() is current
        assert calls == 2

    asyncio.run(run())


@pytest.mark.parametrize(
    ("digest", "error", "status", "detail"),
    [
        (None, None, 503, "QUERY_CHECKPOINT_UNAVAILABLE"),
        ("different", None, 409, "QUERY_STEP_CONFLICT"),
        ("same", "MODEL_RESULT_UNKNOWN", 424, "MODEL_RESULT_UNKNOWN"),
        ("same", "provider-private-text", 424, "QUERY_STEP_FAILED"),
    ],
)
def test_query_http_preserves_only_known_diagnostics(monkeypatch, digest, error, status, detail):
    """
    已认证的正式路由保留 Java 需要的失败分类，拒绝输出提供方原文。
    """
    monkeypatch.delenv("AI_CHECKPOINT_URL", raising=False)
    monkeypatch.setenv("AI_JAVA_PUBLIC_KEY", "unused-test-key.pem")
    app = create_app()
    client = TestClient(app)
    path = "/internal/v1/query/rerank"
    headers = {"X-Query-Id": str(uuid4()), "X-Query-Step": "rerank", "X-Query-Lookup": "true"}
    payload = {
        "model": {
            "revisionId": "11",
            "protocol": "JSON_RERANK",
            "endpoint": "https://example.invalid/rerank",
            "modelName": "test-model",
        },
        "query": "合成问题",
        "documents": ["候选一", "候选二"],
    }
    assert client.post(path, headers=headers, json=payload).status_code == 401

    def authorized_service():
        """
        只绕过签名生成，保留真实路由校验与异常转发。
        """

    async def read_saved(_request, _payload, _invoke):
        """
        让正式回执边界处理已保存的结果，不产生外发。
        """
        return journal.receipt({"digest": digest, "value": None, "error": error}, "same")

    app.dependency_overrides[query_api.verify_java] = authorized_service
    if digest is not None:
        # 无检查点实例的场景由真实入口直接生成 503。
        monkeypatch.setattr(query_api, "journal", read_saved)
    response = client.post(path, headers=headers, json=payload)
    assert response.status_code == status
    assert response.json() == {"detail": detail}


def test_replays_failure_and_rejects_read_of_unissued_step(monkeypatch):
    """
    真实 Redis 保留已确认的失败，拒绝为未知动作生成新回执。
    """
    url = os.getenv("DO_QUERY_TEST_REDIS_URL")
    if not url:
        pytest.skip("需要本机独立 Redis 检查点实例")
    monkeypatch.setenv("AI_CHECKPOINT_URL", url)
    monkeypatch.setenv("AI_QUERY_CHECKPOINT_PREFIX", "dataocean:query-review-test")
    request_id = str(uuid4())
    calls = 0

    async def failure():
        """
        模拟外部服务实际返回失败。
        """
        nonlocal calls
        calls += 1
        raise ModelFailure("TIMEOUT")

    async def run():
        """
        首次失败落盘后再次读取，调用次数必须保持不变。
        """
        with pytest.raises(HTTPException) as missing:
            await journal.journal(envelope(request_id, "semantic", True), {}, failure)
        assert missing.value.status_code == 410
        assert missing.value.detail == "QUERY_STEP_UNRECOVERABLE"
        with pytest.raises(HTTPException) as late:
            # 未发起即被核实的同一阶段也不能接受迟到的首发。
            await journal.journal(envelope(request_id, "semantic"), {}, failure)
        assert late.value.detail == "QUERY_STEP_UNRECOVERABLE"
        for lookup in (False, True):
            # 第二次只回放已经确认的失败类型。
            with pytest.raises(HTTPException) as failed:
                await journal.journal(envelope(request_id, "plan", lookup), {"flags": [1]}, failure)
            assert failed.value.status_code == 424
            assert failed.value.detail == "TIMEOUT"

    asyncio.run(run())
    assert calls == 1


def test_step_digest_excludes_credentials_and_budget() -> None:
    """
    原任务重启后预算可缩减，秘密和剩余时间都不参与输入摘要。
    """
    original = {"model": {"apiKey": "private", "timeoutSeconds": 22, "revisionId": "4"}}
    resumed = {"model": {"apiKey": "new-secret", "timeoutSeconds": 6, "revisionId": "4"}}
    assert (
        journal.stable(original)
        == journal.stable(resumed)
        == {
            "model": {"revisionId": "4"},
        }
    )


def test_confirmed_receipt_cannot_be_used_for_a_changed_payload() -> None:
    """
    回执属于实际提交的输入，其他条件不能读取旧结果。
    """
    with pytest.raises(HTTPException) as rejected:
        journal.receipt({"digest": "original", "value": 85, "error": None}, "changed")
    assert rejected.value.status_code == 409


def test_node_receipt_preserves_confirmed_value_or_failure() -> None:
    """
    回放实际成功值和可审计的失败状态，保持二者与输入摘要绑定。
    """

    async def success() -> dict[str, list[int]]:
        """
        模拟说明节点实际收到的事实编号。
        """
        return {"factIds": [2, 1]}

    async def timed_out() -> None:
        """
        模拟节点已外发并收到确定的超时。
        """
        raise ModelFailure("TIMEOUT")

    accepted = asyncio.run(journal.invoke_step(success, "digest"))
    assert journal.receipt(accepted, "digest") == {"factIds": [2, 1]}

    failed = asyncio.run(journal.invoke_step(timed_out, "digest"))
    assert failed == {"digest": "digest", "value": None, "error": "TIMEOUT"}
    with pytest.raises(HTTPException) as error:
        # 超时回执在回查时保持原原因，避免外发被误认为未发生。
        journal.receipt(failed, "digest")
    assert (error.value.status_code, error.value.detail) == (424, "TIMEOUT")


def test_slow_checkpoint_write_keeps_concurrent_receipts(monkeypatch: pytest.MonkeyPatch) -> None:
    """
    两个并发回执都能经过超过旧时限的落盘，各节点只执行一次。
    """
    url = os.getenv("DO_QUERY_TEST_REDIS_URL")
    if not url:
        # 该用例验证真实检查点写入及之后的独立读取。
        pytest.skip("需要本机独立 Redis 检查点实例")
    monkeypatch.setenv("AI_CHECKPOINT_URL", url)
    monkeypatch.setenv("AI_QUERY_CHECKPOINT_PREFIX", "dataocean:query-review-test:slow-write")
    request_id = str(uuid4())
    calls = 0
    graph_invoke = journal.CompiledStateGraph.ainvoke
    first_write_started = asyncio.Event()

    async def slow_write(graph, state, *args, **kwargs):
        """
        首个回执取得租期后模拟慢写入，第二个回执等到锁释放后再提交。
        """
        if state["step"] == "semantic":
            # 等待者只有在写锁已被持有后才开始提交。
            first_write_started.set()
            await asyncio.sleep(9)
        return await graph_invoke(graph, state, *args, **kwargs)

    async def invoke() -> str:
        """
        记录实际进入外发边界的次数。
        """
        nonlocal calls
        calls += 1
        return "confirmed"

    async def run() -> None:
        """
        两份回执依次落盘，再从独立连接核对相同输入及回执。
        """
        first = asyncio.create_task(journal.journal(envelope(request_id, "semantic"), {}, invoke))
        await asyncio.wait_for(first_write_started.wait(), 20)
        second = journal.journal(envelope(request_id, "output"), {}, invoke)
        assert await asyncio.gather(first, second) == ["confirmed", "confirmed"]
        for step in ("semantic", "output"):
            # 核对既有回执后用调用计数验证每个节点只执行一次。
            saved = await journal.journal(envelope(request_id, step, True), {}, invoke)
            assert saved == "confirmed"

    monkeypatch.setattr(journal.CompiledStateGraph, "ainvoke", slow_write)
    asyncio.run(run())
    assert calls == 2


def test_concurrent_steps_keep_independent_receipts(monkeypatch: pytest.MonkeyPatch) -> None:
    """
    两个独立调用写同一个 LangGraph 线程时，保留两份实际回执。
    """
    url = os.getenv("DO_QUERY_TEST_REDIS_URL")
    if not url:
        pytest.skip("需要本机独立 Redis 检查点实例")
    monkeypatch.setenv("AI_CHECKPOINT_URL", url)
    monkeypatch.setenv("AI_QUERY_CHECKPOINT_PREFIX", "dataocean:query-review-test")
    request_id = str(uuid4())

    def request(step: str, lookup: bool = False) -> Request:
        """
        生成纯测试任务的内部标识。
        """
        return Request(
            {
                "type": "http",
                "headers": [
                    (b"x-query-id", request_id.encode()),
                    (b"x-query-step", step.encode()),
                    (b"x-query-lookup", str(lookup).lower().encode()),
                ],
            }
        )

    async def run() -> None:
        """
        保持首节点尚未提交回执，同时启动第二个不同节点。
        """
        first_started = asyncio.Event()
        release_first = asyncio.Event()

        async def first() -> str:
            """
            模拟已发起且尚未收妥的说明请求。
            """
            first_started.set()
            await release_first.wait()
            return "first"

        async def second() -> str:
            """
            不同解释修订独立留存，但写入同一线程。
            """
            return "second"

        async def must_not_invoke() -> None:
            """
            回查只读取旧回执。
            """
            pytest.fail("回查不应重新执行节点")

        task_a = asyncio.create_task(journal.journal(request("explanation-1"), {"id": 1}, first))
        await asyncio.wait_for(first_started.wait(), 8)
        try:
            # 查回执时真实执行仍持有活动标记，不能把它判作丢失。
            with pytest.raises(HTTPException) as running:
                await journal.journal(request("explanation-1", True), {"id": 1}, must_not_invoke)
            assert (running.value.status_code, running.value.detail) == (425, "QUERY_STEP_RUNNING")
            task_b = asyncio.create_task(
                journal.journal(request("explanation-2"), {"id": 2}, second)
            )
            # 让第二份回执先落盘，再释放先启动的慢节点，避免时序偶发。
            assert await asyncio.wait_for(asyncio.shield(task_b), 8) == "second"
        finally:
            release_first.set()
            assert await asyncio.wait_for(task_a, 12) == "first"
        assert (
            await journal.journal(request("explanation-1", True), {"id": 1}, must_not_invoke)
            == "first"
        )
        assert (
            await journal.journal(request("explanation-2", True), {"id": 2}, must_not_invoke)
            == "second"
        )

    asyncio.run(run())


def test_lookup_resumes_after_redis_is_reachable_again(monkeypatch: pytest.MonkeyPatch) -> None:
    """
    回执已保存在实际 Redis，连接故障和恢复均沿用同一请求与节点。
    """
    url = os.getenv("DO_QUERY_TEST_REDIS_URL")
    if not url:
        # 集成场景需要可用的隔离命名空间及 Redis 检查点模块。
        pytest.skip("需要本机独立 Redis 检查点实例")
    monkeypatch.setenv("AI_QUERY_CHECKPOINT_PREFIX", "dataocean:query-review-test")
    request_id = str(uuid4())
    calls = 0

    async def invoke() -> str:
        """
        只允许原始节点执行一次。
        """
        nonlocal calls
        calls += 1
        return "original"

    async def run() -> None:
        """
        在同一轮注入连接失败，恢复后必须读到已经保存的成功回执。
        """
        monkeypatch.setenv("AI_CHECKPOINT_URL", url)
        payload = {"model": {"revisionId": "42"}, "question": "库存"}
        assert await journal.journal(envelope(request_id, "plan"), payload, invoke) == "original"
        monkeypatch.setenv("AI_CHECKPOINT_URL", "redis://127.0.0.1:1")
        with pytest.raises(HTTPException) as unavailable:
            # 此时没有可核实的结束证据。
            await journal.journal(envelope(request_id, "plan", True), payload, invoke)
        assert (unavailable.value.status_code, unavailable.value.detail) == (
            503,
            "QUERY_CHECKPOINT_UNAVAILABLE",
        )
        monkeypatch.setenv("AI_CHECKPOINT_URL", url)
        restored = await journal.journal(envelope(request_id, "plan", True), payload, invoke)
        assert restored == "original"

    asyncio.run(run())
    assert calls == 1


def test_completed_receipts_bound_history_and_keep_older_steps(monkeypatch):
    """
    读取本机真实 Redis。压缩只减少重复快照，重建连接后仍可回读最早的结果和失败回执。
    """
    url = os.getenv("DO_QUERY_TEST_REDIS_URL")
    if not url:
        pytest.skip("需要本机独立 Redis 检查点实例")
    prefix = "dataocean:query-review-test:bounded"
    monkeypatch.setenv("AI_CHECKPOINT_URL", url)
    monkeypatch.setenv("AI_QUERY_CHECKPOINT_PREFIX", prefix)
    rid = str(uuid4())

    async def verify():
        """
        先用旧的同步图写入，再按现行入口追加、压缩及重开回读。
        """
        async with (
            journal.Redis.from_url(url) as client,
            journal.query_saver(client, prefix) as saver,
        ):
            # 旧回执由一次完整节点落盘，后续回读不能覆盖已有结果。
            old = journal.Saved(digest="old", value="legacy", error=None)
            cfg = {"configurable": {"thread_id": rid}}
            await journal.build(saver).ainvoke(
                {"step": "start", "digest": "old"}, cfg, context={"saved": old}, durability="sync"
            )
        actions = [AsyncMock(return_value={"value": i}) for i in range(6)]
        for i, action in enumerate(actions):
            # 一次首发，六份独立证据。
            await journal.journal(envelope(rid, f"step-{i}"), {"key": i}, action)
        async with (
            journal.Redis.from_url(url) as client,
            journal.query_saver(client, prefix) as saver,
        ):
            # 两个快照必须包括完整的累计状态。不得删除独立的派发凭据。
            keys = [k async for k in client.scan_iter(match=f"{prefix}:checkpoint:{rid}:*")]
            assert len(keys) == 2
            latest = await journal.build(saver).aget_state(cfg)
            assert latest.values["receipts"]["start"] == old
            assert await client.exists(f"{prefix}:issued:{rid}:step-0")
        for i, action in enumerate(actions):
            # 新连接按原编号读取；不能重新执行。
            assert await journal.journal(envelope(rid, f"step-{i}", True), {"key": i}, action) == {
                "value": i
            }
            action.assert_awaited_once()

    asyncio.run(verify())


def test_storage_pruning_failure_does_not_turn_a_committed_reply_into_a_retry():
    """
    冗余清理与首发完成分开判定。仅操作指定请求，不能重新提交供应商调用。
    """
    saver = Mock(spec=journal.QueryRedisSaver)
    saver.aprune = AsyncMock(side_effect=journal.RedisVLError("test"))
    rid = str(uuid4())
    asyncio.run(journal.prune_receipts(SimpleNamespace(checkpointer=saver), rid))
    saver.aprune.assert_awaited_once_with([rid], keep_last=2)


def test_timeout_is_a_known_receipt_not_a_missing_call():
    """
    调用超时后保存已完成的错误，禁止改为尚未登记。
    """
    invoke = AsyncMock(side_effect=TimeoutError)
    saved = asyncio.run(journal.invoke_step(invoke, "identity"))
    assert saved == {"digest": "identity", "value": None, "error": "TIMEOUT"}
    invoke.assert_awaited_once()


def test_close_cancels_a_pending_initializer():
    """
    关闭应用时取消未结束的初始化，不能残留后台任务。
    """

    async def exercise():
        """
        在真实事件循环内核对取消和释放。
        """
        store = journal.QueryCheckpoints("local", "prefix")
        task = store.ready()
        assert store.ready() is task
        await store.aclose()
        assert task.cancelled()
        await journal.prune_receipts(SimpleNamespace(checkpointer=None), "unused")

    asyncio.run(exercise())
