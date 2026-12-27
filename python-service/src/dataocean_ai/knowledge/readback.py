"""
在发布检查和切换后确认实际代次的内容及同版证据。
"""

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, ConfigDict, Field

from dataocean_ai.adapters.milvus import vector_client
from dataocean_ai.governance.security import verify_java
from dataocean_ai.knowledge.index import Fragment, index_identity, indexed_rows

router = APIRouter(prefix="/internal/v1/knowledge-index", dependencies=[Depends(verify_java)])


class IndexSnapshot(BaseModel):
    """
    输入仅来自 Java 当前绑定，身份和内容均须完整一致。
    """

    model_config = ConfigDict(hide_input_in_errors=True)

    # 实际组合的稳定身份及已固定的片段。
    candidate: str = Field(pattern="^[0-9]+$")
    # 候选对应的文档修订编号。
    revision: str = Field(pattern="^[0-9]+$")
    # 核实索引与构建输入一致的指纹。
    fingerprint: str = Field(pattern="^[0-9a-f]{64}$")
    # 当前索引使用的向量模型修订。
    embedding: str = Field(pattern="^[0-9]+$")
    # 获准回读的实际索引集合。
    collection: str = Field(pattern="^[A-Za-z][A-Za-z0-9_]{1,95}$")
    # 预期存在的本版正文片段与依据。
    fragments: list[Fragment] = Field(min_length=1, max_length=12, repr=False)


class Readback(BaseModel):
    """
    确认回执只提供可复核的身份、指纹和实际片段数。
    """

    # 完成核对的集合名称。
    collection: str
    # 经回读确认的构建输入指纹。
    fingerprint: str
    # 实际完成核对的片段数量。
    verified: int


@router.post("/readback", response_model=Readback)
def readback(snapshot: IndexSnapshot) -> Readback:
    """
    用 Strong 读取现有代次，不生成或修改索引。
    """
    from pymilvus.exceptions import MilvusException

    identity = index_identity(
        snapshot.candidate,
        snapshot.revision,
        snapshot.fingerprint,
        snapshot.embedding,
        snapshot.collection,
    )
    expected = indexed_rows(identity, snapshot.fragments)
    if len(expected) != len(snapshot.fragments):
        # 重复片段编号无法证明完整性。
        raise HTTPException(status_code=409, detail="INDEX_READBACK_MISMATCH")
    try:
        # 连接参数统一由适配器管理，超时仍由业务场景决定。
        with vector_client(3) as client:
            rows = client.query(
                snapshot.collection,
                filter="",
                limit=len(expected) + 1,
                output_fields=list(next(iter(expected.values()))),
                consistency_level="Strong",
                timeout=4,
            )
            if len(rows) != len(expected) or {row["id"]: row for row in rows} != expected:
                # 正文、治理依据或身份有任一不一致，都不返回成功回执。
                raise HTTPException(status_code=409, detail="INDEX_READBACK_MISMATCH")
            return Readback(
                collection=snapshot.collection, fingerprint=snapshot.fingerprint, verified=len(rows)
            )
    except (MilvusException, OSError, TimeoutError):
        # 对外只保留稳定错误，连接和实际内容不外露。
        raise HTTPException(status_code=503, detail="INDEX_UNAVAILABLE") from None
    except (ValueError, KeyError):
        raise HTTPException(status_code=409, detail="INDEX_READBACK_MISMATCH") from None
