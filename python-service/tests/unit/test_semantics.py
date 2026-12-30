"""
共享语义目录的封闭性与引用权限。
"""

import pytest
from pydantic import ValidationError

from dataocean_ai.semantics import SemanticCatalog


def test_semantic_catalog_rejects_unbound_inputs():
    """
    同号不同类目标可共存，未声明列不得作为计算输入。
    """
    column = {"kind": "COLUMN", "objectId": "1", "id": "2", "revision": "4", "label": "s.events.id"}
    metric = {
        **column,
        "kind": "METRIC",
        "revision": "5",
        "dependencies": ["COLUMN:1:2"],
        "dimensions": [],
        "expression": {"operator": "SUM", "arguments": [{"operator": "COLUMN", "value": "2"}]},
    }
    catalog = SemanticCatalog(version=1, concepts=[column, metric])
    assert catalog.concepts[1].dimensions == []
    # 同版使用条件只接受获准路径，同一项目不能有多条互相覆盖的结论。
    usage = {"path": "zeroMeaning", "value": "尚未登记"}
    fact = column | {"usageFacts": [usage]}
    assert SemanticCatalog(version=1, concepts=[fact]).concepts[0].usageFacts[0].value == "尚未登记"
    for invalid in ([usage, usage], [{"path": "rawSample", "value": "x"}]):
        # 结构错误必须在模型之前被拒绝。
        with pytest.raises(ValidationError):
            SemanticCatalog(version=1, concepts=[column | {"usageFacts": invalid}])
    for replacement in (
        {"dependencies": []},
        {"missing": ["COLUMN:1:2"]},
        {"sql": "text"},
        {"expression": {"operator": "SUM"}},
    ):
        # 无效输入不能被自动修补后继续交给模型。
        with pytest.raises(ValidationError):
            SemanticCatalog(version=1, concepts=[column, metric | replacement])
    with pytest.raises(ValidationError):
        SemanticCatalog(version=1, concepts=[column, column])


def test_index_checks_every_representative_question(monkeypatch):
    """
    模型批次和文档代表问须逐一对应，少返回向量不能进入写入。
    """
    import asyncio
    from types import SimpleNamespace

    from dataocean_ai.knowledge import index

    seen = []

    async def authorize(*args):
        """
        本测试只验证已通过前置校验后的向量批次。
        """
        return None

    async def embed(model, texts):
        """
        记录每次分批发送的实际顺序。
        """
        seen.extend(texts)
        return [[1.0] for _ in texts]

    monkeypatch.setattr(index, "authority", authorize)
    monkeypatch.setattr(index, "embed", embed)
    monkeypatch.setattr(index, "BATCH_SIZE", 2)
    job = SimpleNamespace(
        model=None,
        fragments=[
            SimpleNamespace(body="正文", searchText=None),
            SimpleNamespace(body="用途和原文", searchText="取值别名及同版证据"),
        ],
        question="定义",
        additionalQuestions=["边界", "计算"],
    )
    runtime = SimpleNamespace(context={"source": job, "client": None, "endpoint": "", "run": 1})
    assert len(asyncio.run(index._vectors({}, runtime))["vectors"]) == 5
    assert seen == ["正文", "取值别名及同版证据", "定义", "边界", "计算"]
