"""
用完整索引与验证工作流检查代次、授权、片段归属和逐题对应。
"""

import asyncio
from contextlib import nullcontext
from unittest.mock import AsyncMock, Mock

import httpx
import pytest
from fastapi import HTTPException

from dataocean_ai.adapters import model_receipts
from dataocean_ai.adapters.chat import ModelFailure
from dataocean_ai.knowledge import index, readback, validation


@pytest.fixture
def build():
    """
    同一代次有两个语义不同的章节，检索用词与正式正文分别保存。
    """
    return {
        "candidateId": "41",
        "documentRevisionId": "42",
        "fingerprint": "a" * 64,
        "collection": "test_station",
        "remainingSeconds": 45,
        "model": {
            "revisionId": "9",
            "modelName": "fixture",
            "protocol": "OPENAI_EMBEDDINGS",
            "endpoint": "https://invalid.example",
            "timeoutSeconds": 20,
            "apiKey": "fixture",
        },
        "fragments": [
            {
                "ordinal": ordinal,
                "digest": str(ordinal) * 64,
                "body": title,
                "searchText": title + "及其核准别名",
                "evidence": [
                    {
                        "objectId": "15",
                        "generation": 1,
                        "kind": "COLUMN",
                        "targetId": str(20 + ordinal),
                        "factRevisionId": str(30 + ordinal),
                        "structureRevisionId": "9",
                    }
                ],
            }
            for ordinal, title in enumerate(["场站的唯一标识", "累计流量"])
        ],
        "question": "怎样标识场站",
        "additionalQuestions": ["计量单位是什么"],
    }


def validation_input(build, count=2):
    """
    题单从同一份确认提取摘要，结构内不带标准答案。
    """
    job = {k: v for k, v in build.items() if k not in {"question", "additionalQuestions"}}
    job["fragments"] = [
        {"ordinal": item["ordinal"], "digest": item["digest"]} for item in build["fragments"]
    ]
    job["questions"] = [{"id": str(i + 1), "text": f"核对场站{i}"} for i in range(count)]
    return job


def hit(ordinal):
    """
    独立构造 Milvus 服务返回的稳定身份，禁止从被测的身份函数抄回期望。
    """
    return {
        "id": ordinal,
        "entity": {
            "candidate": "41",
            "revision": "42",
            "embedding": "9",
            "fingerprint": "a" * 64,
            "generation": "test_station",
            "digest": str(ordinal) * 64,
        },
    }


@pytest.fixture
def storage(monkeypatch):
    """
    只替代远端集合，读回顺序不同仍应按主键逐项核实。
    """
    client = Mock()
    client.has_collection.return_value = False
    persisted = []

    def insert(name, rows, **kwargs):
        """
        保存实际写入的行，向量不参与普通字段的回读。
        """
        assert name == "test_station"
        persisted.extend({k: v for k, v in row.items() if k != "vector"} for row in rows)

    client.insert.side_effect = insert
    client.query.side_effect = lambda *args, **kwargs: list(reversed(persisted))
    client.search.return_value = [[hit(0)], [hit(1), hit(0)]]
    for module in (index, validation, readback):
        # 构建、发布复核和逐题验收访问同一个独立存储。
        monkeypatch.setattr(module, "vector_client", lambda timeout: nullcontext(client))
    return client


def authorize(monkeypatch, job):
    """
    租约领取和执行前后核权均走真实的响应解析。
    """

    async def post(client, url, *, params, headers):
        """
        只对当前代次提供输入，其他调用只能核对该次资格。
        """
        assert params == {"runVersion": 1}
        assert url.endswith(("/input", "/recheck"))
        payload = job if url.endswith("/input") else None
        return httpx.Response(200, json={"code": 200, "data": payload})

    monkeypatch.setattr(index, "worker_token", lambda: "test")
    monkeypatch.setattr(httpx.AsyncClient, "post", post)


def test_build_readback_and_validation_share_only_the_same_revision(monkeypatch, build, storage):
    """
    经由真实 LangGraph 生成索引、读取确认快照并逐题核对。
    """
    authorize(monkeypatch, build)
    embedding = AsyncMock(return_value=[[1.0, 2.0]] * 4)
    monkeypatch.setattr(index, "embed", embedding)
    result = asyncio.run(index.execute_index("build", 1, "http://java.invalid"))
    assert [row.ordinal for row in result.observed] == [0, 1]
    assert result.hits == [0, 1] and result.dimension == 2
    assert storage.create_collection.call_args.kwargs["consistency_level"] == "Strong"
    assert embedding.await_args.args[1] == [
        "场站的唯一标识及其核准别名",
        "累计流量及其核准别名",
        "怎样标识场站",
        "计量单位是什么",
    ]
    assert storage.insert.call_args.args[1][0]["body"] == "场站的唯一标识"
    assert storage.search.call_args.kwargs["data"] == [[1.0, 2.0], [1.0, 2.0]]
    assert "核准别名" not in result.model_dump_json()
    snapshot = readback.IndexSnapshot(
        candidate="41",
        revision="42",
        fingerprint=build["fingerprint"],
        embedding="9",
        collection=build["collection"],
        fragments=build["fragments"],
    )
    assert readback.readback(snapshot).verified == 2
    assert storage.query.call_args.kwargs["consistency_level"] == "Strong"

    # 搜索只绑定原题序号，实际命中不能由测试预期覆盖。
    authorize(monkeypatch, validation_input(build))
    recall = AsyncMock(return_value=[[3.0, 1.0], [1.0, 3.0]])
    monkeypatch.setattr(validation, "embed", recall)
    report = asyncio.run(validation.execute_validation("validation", 1, "http://java.invalid"))
    assert recall.await_args.args[1] == ["核对场站0", "核对场站1"]
    assert [(row.id, [item.ordinal for item in row.fragments]) for row in report.matches] == [
        ("1", [0]),
        ("2", [1, 0]),
    ]
    assert model_receipts._scope.get() is None

    # 即使片段摘要未变，正文被替换也不得核实成功。
    snapshot.fragments[0].body = "已经变更"
    with pytest.raises(HTTPException) as changed:
        readback.readback(snapshot)
    assert changed.value.status_code == 409


@pytest.mark.parametrize(
    "key", ["candidate", "revision", "embedding", "generation", "fingerprint", "digest"]
)
def test_both_paths_refuse_a_foreign_hit(build, storage, key):
    """
    每次只替换一个归属字段，不允许用同名集合或相同片段编号混用代次。
    """
    changed = hit(0)
    changed["entity"][key] = "other"
    storage.search.return_value = [[changed], [hit(1)]]
    with pytest.raises(ModelFailure, match="INDEX_READBACK_MISMATCH"):
        index._persist(index.IndexInput.model_validate(build), [[1.0]] * 4)
    job = validation.ValidationInput.model_validate(validation_input(build))
    with pytest.raises(ModelFailure, match="INDEX_READBACK_MISMATCH"):
        validation._search(job, [[1.0]] * 2)


def test_multi_batch_order_and_empty_recall_remain_visible(build, storage):
    """
    空召回要保留对应题号，不能在分批时删除空行或跨题去重。
    """
    size = validation.BATCH_SIZE
    job = validation.ValidationInput.model_validate(validation_input(build, size + 1))
    storage.search.side_effect = [
        [[hit(0)]] * (size - 1) + [[]],
        [[hit(1)]],
    ]
    receipt = validation._search(job, [[1.0]] * (size + 1))
    assert [row.id for row in receipt.matches] == [q.id for q in job.questions]
    assert receipt.matches[-2].fragments == []
    assert receipt.matches[-1].fragments[0].ordinal == 1


def test_rejects_boolean_aliases_in_stored_snapshots(build, storage):
    """
    存储端将主键 1 误写成布尔真时，即使其他字段相同也须阻断发布。
    """
    job = index.IndexInput.model_validate(build)
    fields = index.index_identity("41", "42", job.fingerprint, "9", job.collection)
    payload = index.indexed_rows(fields, job.fragments)
    storage.query.side_effect = None
    storage.query.return_value = [payload[0], {**payload[1], "id": True}]
    with pytest.raises(ModelFailure, match="INDEX_READBACK_MISMATCH"):
        index._persist(job, [[1.0]] * 4)
    storage.search.assert_not_called()


def test_batch_counts_cannot_shift_questions_even_when_total_matches(build, storage):
    """
    前批少一题且后批多一题时总数仍正确，但不能将后批答案关联给上一批。
    """
    size = validation.BATCH_SIZE
    job = validation.ValidationInput.model_validate(validation_input(build, size + 1))
    storage.search.side_effect = [
        [[hit(0)]] * (size - 1),
        [[hit(1)], [hit(0)]],
    ]
    with pytest.raises(ModelFailure, match="INDEX_READBACK_MISMATCH"):
        validation._search(job, [[1.0]] * (size + 1))
    assert storage.search.call_count == 1


@pytest.mark.parametrize("invalid", ["duplicate", "boolean", "missing", "null"])
def test_rejects_malformed_hits_instead_of_reassigning_fragments(build, storage, invalid):
    """
    片段号是真实整数。布尔值、重复记录及空实体都无法作为原章凭据。
    """
    group = {
        "duplicate": [hit(0), hit(0)],
        "boolean": [{**hit(1), "id": True}],
        "missing": [{"id": 1}],
        "null": [{"id": 1, "entity": None}],
    }[invalid]
    storage.search.return_value = [group, [hit(1)]]
    job = validation.ValidationInput.model_validate(validation_input(build))
    with pytest.raises(ModelFailure, match="INDEX_READBACK_MISMATCH"):
        validation._search(job, [[1.0]] * 2)
    with pytest.raises(ModelFailure, match="INDEX_READBACK_MISMATCH"):
        index._persist(index.IndexInput.model_validate(build), [[1.0]] * 4)


@pytest.mark.parametrize(
    "response,code",
    [
        ({"code": 409403}, "BUILD_INTERRUPTED"),
        ({"code": 403003}, "INPUT_STALE"),
        ({"code": 200}, "BUILD_INTERRUPTED"),
        ([], "BUILD_INTERRUPTED"),
    ],
)
def test_unconfirmed_authority_never_exposes_the_source(monkeypatch, response, code):
    """
    未获许可、执行权不明和异常格式分开处理，不传播平台原始回包。
    """
    monkeypatch.setattr(index, "worker_token", lambda: "test")
    client = Mock()
    client.post = AsyncMock(return_value=httpx.Response(200, json=response))
    with pytest.raises(ModelFailure, match=code):
        asyncio.run(index.authority(client, "http://java.invalid", "input", 1))


def test_revocation_between_batches_prevents_more_embedding(monkeypatch, build, storage):
    """
    多批向量化途中收回权限时，不能继续外发剩余题目，也不允许读取索引。
    """
    job = validation_input(build, validation.BATCH_SIZE + 1)
    permission = AsyncMock(side_effect=[job, None, ModelFailure("INPUT_STALE")])
    embed = AsyncMock(return_value=[[1.0]] * validation.BATCH_SIZE)
    monkeypatch.setattr(validation, "authority", permission)
    monkeypatch.setattr(validation, "embed", embed)
    with pytest.raises(ModelFailure, match="INPUT_STALE"):
        asyncio.run(validation.execute_validation("verify", 1, "http://java.invalid"))
    assert embed.await_count == 1
    storage.search.assert_not_called()
    assert model_receipts._scope.get() is None


def test_never_overwrites_an_existing_generation(build, storage):
    """
    同一代次已有集合不能在重试时覆盖，故障回读仍可核实原证据。
    """
    storage.has_collection.return_value = True
    with pytest.raises(ModelFailure, match="INDEX_READBACK_MISMATCH"):
        index._persist(index.IndexInput.model_validate(build), [[1.0]] * 4)
    storage.create_collection.assert_not_called()
    storage.insert.assert_not_called()


def test_storage_fault_has_a_distinct_controlled_outcome(build, storage):
    """
    存储不可用不能等同于正文与证据不匹配。
    """
    storage.query.side_effect = OSError("internal")
    storage.search.side_effect = OSError("internal")
    with pytest.raises(ModelFailure, match="INDEX_UNAVAILABLE"):
        index._persist(index.IndexInput.model_validate(build), [[1.0]] * 4)
    job = validation.ValidationInput.model_validate(validation_input(build))
    with pytest.raises(ModelFailure, match="INDEX_UNAVAILABLE"):
        validation._search(job, [[1.0]] * 2)
    snapshot = readback.IndexSnapshot(
        candidate="41",
        revision="42",
        fingerprint=build["fingerprint"],
        embedding="9",
        collection=build["collection"],
        fragments=build["fragments"],
    )
    with pytest.raises(HTTPException) as unavailable:
        readback.readback(snapshot)
    assert unavailable.value.status_code == 503
    assert "internal" not in str(unavailable.value)
