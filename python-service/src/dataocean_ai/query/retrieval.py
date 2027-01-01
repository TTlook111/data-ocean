"""
按固定索引与模型版本召回和重排知识片段。
"""

import asyncio
import logging
from itertools import zip_longest

from langsmith import tracing_context

from dataocean_ai.adapters.chat import (
    ModelConfiguration,
    ModelFailure,
)
from dataocean_ai.adapters.embedding import embed
from dataocean_ai.adapters.milvus import vector_client
from dataocean_ai.adapters.reranking import rerank
from dataocean_ai.query.contracts import (
    MAX_PLAN_EVIDENCE,
    MAX_RECALL_HITS,
    Hit,
    Index,
    RerankConfiguration,
    RerankJob,
    RerankOrder,
    Retrieval,
)

logger = logging.getLogger(__name__)


def search(index: Index, vector: list[float]) -> list[tuple[float, Hit]]:
    """
    强一致读取指定的真实代次，并核对每条命中的完整身份。
    """
    from pymilvus.exceptions import MilvusException

    identity = {
        "candidate": index.candidate,
        "revision": index.revision,
        "fingerprint": index.fingerprint,
        "embedding": index.embedding.revision_id,
        "generation": index.collection,
    }
    expected = {fragment.ordinal: fragment.digest for fragment in index.fragments}
    try:
        # 连接参数统一由适配器管理，超时仍由业务场景决定。
        with vector_client(4) as client:
            groups = client.search(
                index.collection,
                data=[vector],
                limit=min(MAX_RECALL_HITS, len(expected)),
                output_fields=[*identity, "digest"],
                consistency_level="Strong",
                timeout=5,
            )
            matches = []
            for row in groups[0]:
                # 跨代次结果和无法回读的摘要都必须停止。
                value = row["entity"]
                if (
                    row["id"] not in expected
                    or expected[row["id"]] != value.get("digest")
                    or any(
                        value.get(key) != expected_value for key, expected_value in identity.items()
                    )
                ):
                    raise ModelFailure("INDEX_MISMATCH")
                matches.append(
                    (
                        float(row["distance"]),
                        Hit(binding=index.binding, ordinal=row["id"], digest=value["digest"]),
                    )
                )
            return matches
    except (MilvusException, OSError, TimeoutError, ValueError, IndexError, KeyError):
        # 机器响应只报告失效类别。
        raise ModelFailure("INDEX_UNAVAILABLE") from None


async def recall(job: Retrieval) -> list[Hit]:
    """
    一个向量模型修订只编码一次，每个代次独立核验实际命中。
    """
    try:
        with tracing_context(enabled=False):
            async with asyncio.timeout(min(19, job.remainingSeconds)):
                models = {}
                for index in job.indexes:
                    # 只有初次调用可以使用模型配置发起向量化。
                    if not isinstance(index.embedding, ModelConfiguration):
                        raise ModelFailure("MODEL_CONFIGURATION_UNAVAILABLE")
                    models[index.embedding.revision_id] = index.embedding
                if len(models) > 8:
                    # 模型修订数量与发布数量独立，避免增加外部调用上限。
                    raise ModelFailure("INDEX_UNAVAILABLE")
                embedding_tasks = [
                    asyncio.create_task(embed(model, [job.question])) for model in models.values()
                ]
                try:
                    # 同批全部成功才进入索引查询，结果沿用模型修订顺序。
                    vectors = await asyncio.gather(*embedding_tasks)
                finally:
                    # 失败或超时时取消同批剩余向量化，等待客户端释放连接后再返回。
                    for task in embedding_tasks:
                        task.cancel()
                    await asyncio.gather(*embedding_tasks, return_exceptions=True)
                by_revision = dict(zip(models, vectors, strict=True))
                groups = []
                for start in range(0, len(job.indexes), MAX_PLAN_EVIDENCE):
                    # 单批并发受限，复用同一向量并沿用统一超时，不能只搜第一页。
                    page = job.indexes[start : start + MAX_PLAN_EVIDENCE]
                    groups.extend(
                        await asyncio.gather(
                            *(
                                asyncio.to_thread(
                                    search, index, by_revision[index.embedding.revision_id][0]
                                )
                                for index in page
                            )
                        )
                    )
        # 分数仅在同一向量模型内比较，跨模型按稳定配置顺序各保留命中。
        ranked: dict[str, list[tuple[float, Hit]]] = {}
        for index, group in zip(job.indexes, groups, strict=True):
            ranked.setdefault(index.embedding.revision_id, []).extend(group)
        # 每个修订内先合并全部发布，再按同一评分尺度排序。
        ordered = []
        for group in ranked.values():
            # 同分沿用固定的索引和命中次序。
            group.sort(key=lambda item: item[0], reverse=True)
            ordered.append([hit for _, hit in group[:MAX_RECALL_HITS]])
        if sum(map(len, ordered)) <= MAX_PLAN_EVIDENCE:
            # 全部可进入规划时保留原修订顺序，避免无谓改变小集合的排列。
            return [hit for group in ordered for hit in group]
        # 超出规划窗口时按修订轮流取一条，短列表用完后由其余列表补齐。
        merged = [hit for row in zip_longest(*ordered) for hit in row if hit is not None]
        return merged[:MAX_RECALL_HITS]
    except (ModelFailure, TimeoutError) as failure:
        # 禁止将来源内容或上游消息带入响应和日志。
        code = failure.args[0] if isinstance(failure, ModelFailure) else "TIMEOUT"
        logger.warning("问数正式检索未完成，类型=%s", code)
        raise ModelFailure(code) from None


async def rank_documents(job: RerankJob) -> RerankOrder:
    """
    调用已确认可用的排序模型。
    """
    if not isinstance(job.model, RerankConfiguration):
        # 回执使用的只读引用不能启动外发。
        raise ModelFailure("MODEL_CONFIGURATION_UNAVAILABLE")
    return RerankOrder(order=await rerank(job.model, job.query, job.documents))
