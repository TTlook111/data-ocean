"""
在专用测试命名空间验证治理和知识任务的持久化交付。
"""

import os
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock
from uuid import uuid4

import pytest
from fastapi import HTTPException

from dataocean_ai.governance import queue, worker


@pytest.fixture
def isolated_queue(monkeypatch):
    """
    仅连接显式测试地址，使用唯一前缀并按确切键清理。
    """
    url = os.getenv("DO_QUERY_TEST_REDIS_URL")
    if not url:
        pytest.skip("缺少测试 Redis 地址")
    task = uuid4()
    prefix = "test:governance:" + task.hex
    monkeypatch.setenv("AI_QUEUE_URL", url)
    monkeypatch.setenv("AI_QUEUE_PREFIX", prefix)
    queue.connection.cache_clear()
    assert queue.prefix() == prefix
    client = queue.connection()
    stream = queue.stream()
    client.xgroup_create(stream, worker.GROUP, id="0", mkstream=True)
    try:
        yield client, stream, task
    finally:
        # 仅删除本次生成的任务与租约，无需扫描其他服务的键。
        keys = [queue.task_key(task, 1, kind) for kind in ("governance", "knowledge", "validation")]
        client.delete(stream, *keys, *(key + ":lease" for key in keys))
        client.close()
        queue.connection.cache_clear()


def test_deduplicated_tasks_keep_independent_family_receipts(isolated_queue, monkeypatch):
    """
    同代次三种任务互不覆盖，重投仅确认消息，不重复执行工作流。
    """
    client, stream, task = isolated_queue
    with pytest.raises(HTTPException) as missing:
        queue.status(task, 1)
    assert missing.value.status_code == 404
    actions = {
        "governance": queue.enqueue,
        "knowledge": queue.enqueue_knowledge,
        "validation": queue.enqueue_validation,
    }
    for submit in actions.values():
        assert submit(task, 1).state == "QUEUED" and submit(task, 1).state == "QUEUED"
    assert client.xlen(stream) == 3
    flow = SimpleNamespace(
        ainvoke=AsyncMock(
            return_value={"result": queue.QueueState(runVersion=1, state="SUCCEEDED")}
        )
    )
    for name in ("execute_index", "execute_validation"):
        monkeypatch.setattr(
            worker, name, AsyncMock(return_value=queue.QueueState(runVersion=1, state="SUCCEEDED"))
        )
    entries = client.xreadgroup(worker.GROUP, "local", {stream: ">"}, count=3)[0][1]
    for identity, entry in entries:
        # 重放同一消息时，必须保留持久结果。
        worker.consume(client, stream, identity, entry, flow, "https://fixture.invalid")
        worker.consume(client, stream, identity, entry, flow, "https://fixture.invalid")
        assert actions[entry["kind"]](task, 1).state == "SUCCEEDED"
    assert client.xlen(stream) == 0 and queue.status(task, 1).result["runVersion"] == 1
    flow.ainvoke.assert_awaited_once()
    worker.execute_index.assert_awaited_once()
    worker.execute_validation.assert_awaited_once()


def test_transferred_lease_cannot_publish_or_acknowledge(isolated_queue, monkeypatch):
    """
    模拟执行期间租约转移，原工作者的回执与确认均不能生效。
    """
    client, stream, task = isolated_queue
    queue.enqueue(task, 1)
    identity, entry = client.xreadgroup(worker.GROUP, "local", {stream: ">"})[0][1][0]
    key = queue.task_key(task, 1) + ":lease"

    def transfer(*args):
        """
        新工作者接手时保留消息供重新核实。
        """
        client.set(key, "replacement", ex=30)
        return queue.QueueState(runVersion=1, state="SUCCEEDED")

    process = Mock(side_effect=transfer)
    monkeypatch.setattr(worker, "process", process)
    worker.consume(client, stream, identity, entry, None, "")
    worker.consume(client, stream, identity, entry, None, "")
    process.assert_called_once()
    assert queue.status(task, 1).state == "RUNNING"
    assert (
        client.get(key) == "replacement" and client.xpending(stream, worker.GROUP)["pending"] == 1
    )


@pytest.mark.parametrize(
    "error,code",
    [
        (worker.ModelFailure("STALE_INPUT"), "STALE_INPUT"),
        (RuntimeError("fixture"), "MODEL_FAILED"),
    ],
)
def test_failed_workflows_keep_only_safe_diagnostics(monkeypatch, error, code):
    """
    可识别失败保留受控码，异常正文不进入队列。
    """
    monkeypatch.setattr(worker, "execute_task", AsyncMock(side_effect=error))
    result = worker.process({"run": "1", "task": str(uuid4())}, None, "")
    assert result.state == "FAILED" and result.failureCode == code and result.result is None


def test_queue_outage_is_not_a_missing_receipt(monkeypatch):
    """
    无法读取或写入队列时不能误报任务丢失。
    """
    monkeypatch.setattr(queue, "connection", Mock(side_effect=queue.RedisError()))
    for action in (queue.enqueue, queue.status):
        with pytest.raises(HTTPException) as failure:
            action(uuid4(), 1)
        assert failure.value.status_code == 503 and failure.value.detail == "QUEUE_UNAVAILABLE"


def test_worker_recovers_pending_before_new_messages(monkeypatch):
    """
    已有消费组按游标先恢复再读新任务。队列临时断开后退避并从原位置继续。
    """
    client = Mock()
    client.xgroup_create.side_effect = worker.ResponseError("BUSYGROUP")
    client.xautoclaim.side_effect = [
        ("1-0", [("old", {"task": "old"})]),
        worker.RedisError(),
        ("0-0", []),
        KeyboardInterrupt(),
    ]
    client.xreadgroup.return_value = [("test", [("new", {"task": "new"})])]
    dispatch = Mock()
    pause = Mock()
    monkeypatch.setattr(worker, "connection", lambda: client)
    monkeypatch.setattr(worker, "stream", lambda: "test")
    monkeypatch.setattr(worker, "consume", dispatch)
    monkeypatch.setattr(worker, "configure_logging", Mock())
    monkeypatch.setattr(worker, "GovernanceSettings", Mock())
    monkeypatch.setattr(worker, "time", SimpleNamespace(sleep=pause))
    with pytest.raises(KeyboardInterrupt):
        worker.main()
    assert [call.args[2] for call in dispatch.call_args_list] == ["old", "new"]
    assert [call.args[4] for call in client.xautoclaim.call_args_list] == [
        "0-0",
        "1-0",
        "1-0",
        "0-0",
    ]
    pause.assert_called_once_with(1)
