"""共享语义目录的封闭性与引用权限。"""

import pytest
from pydantic import ValidationError

from dataocean_ai.semantics import SemanticCatalog


def test_semantic_catalog_rejects_unbound_inputs():
    """同号不同类目标可共存，未声明列不得作为计算输入。"""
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
