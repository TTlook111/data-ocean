"""
验证独立规划节点的真实内部入口和可外发字段。
"""

import json
from unittest.mock import AsyncMock

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from dataocean_ai.adapters import model_receipts
from dataocean_ai.knowledge import planning


@pytest.mark.parametrize("first_response", ["normal", "format", "reference"])
def test_document_plan_uses_its_model_and_approved_facts(monkeypatch, first_response):
    """
    规划只向模型提供当前源资料，并绑定知识规划回执归属。
    """
    app = FastAPI()
    app.include_router(planning.router)
    app.dependency_overrides[planning.verify_java] = lambda: None
    candidate = {
        "title": "库存口径",
        "purpose": "按已确认库存说明解释数量",
        "questions": ["如何核对可售库存？"],
        "exclusions": [],
        "gaps": [],
        "basis": [1],
    }

    attempts = 0

    async def response(config, system, data, schema):
        """
        检查实际出站业务身份和模型输入，并返回受控建议。
        """
        assert model_receipts._scope.get() == model_receipts.CallScope(
            "KNOWLEDGE", "document-plan", "201"
        )
        assert config.revision_id == "61"
        assert schema is planning.PlanResult
        assert "配置占位秘密" not in data
        assert "只建议文档范围" in system
        actual = json.loads(data)
        assert actual["facts"][0]["fact"]["revisionId"] == "31"
        assert actual["sourceName"] == "验收库存源"
        assert "configuration" not in actual
        nonlocal attempts
        attempts += 1
        if attempts == 1 and first_response == "format":
            # 完整返回但不符合 Schema 的结果可以在原任务内纠正一次。
            raise planning.StructuredOutputError("MODEL_FORMAT", ("documents:missing",))
        if attempts == 1 and first_response == "reference":
            # 模型给出未提供的编号时不能直接落库。
            return schema.model_validate({"documents": [{**candidate, "basis": [99]}]}), None
        return schema.model_validate({"documents": [candidate]}), None

    generate = AsyncMock(side_effect=response)
    monkeypatch.setattr(planning, "generate", generate)
    job = {
        "taskId": "201",
        "model": {
            "revisionId": "61",
            "protocol": "OPENAI_CHAT_COMPLETIONS",
            "endpoint": "https://planning.invalid/v1",
            "modelName": "fixture",
            "timeoutSeconds": 12,
            "apiKey": "配置占位秘密",
        },
        "planning": {
            "configuration": 7,
            "sourceName": "验收库存源",
            "goal": "",
            "facts": [
                {
                    "number": 1,
                    "fact": {
                        "target": {"objectId": "3", "kind": "TABLE", "targetId": "3"},
                        "revisionId": "31",
                        "label": "inventory",
                        "content": {"definition": "已确认库存范围"},
                        "dependencies": [],
                    },
                }
            ],
            "existingDocuments": [],
        },
    }
    with TestClient(app) as client:
        actual = client.post("/internal/v1/knowledge/document-plans", json=job)
        invalid = client.post("/internal/v1/knowledge/document-plans", json={**job, "taskId": "0"})
    assert actual.status_code == 200
    assert actual.json()["documents"] == [{**candidate, "existingDocumentId": None}]
    assert invalid.status_code == 422
    assert "配置占位秘密" not in invalid.text
    assert generate.await_count == (1 if first_response == "normal" else 2)


def test_scope_is_bound_to_authorized_definition():
    """
    补齐同版列引用，拒绝模型从地域和日期描述中自行推导限制。
    """
    col = {"kind": "COLUMN", "objectId": "4", "targetId": "22"}
    metric = {"kind": "METRIC", "objectId": "4", "targetId": "23"}
    source = planning.Planning(
        sourceName="计量",
        goal="",
        existingDocuments=[],
        facts=[
            {
                "number": 1,
                "fact": {
                    "target": metric,
                    "revisionId": "5",
                    "label": "产量",
                    "content": {"usage": "不计撤销"},
                    "dependencies": [col],
                },
            },
            {
                "number": 2,
                "fact": {
                    "target": col,
                    "revisionId": "6",
                    "label": "数量",
                    "content": {},
                    "dependencies": [],
                },
            },
        ],
    )
    plan = planning.PlanResult(
        documents=[
            {
                "title": "范围",
                "purpose": "说明用法",
                "basis": [1],
                "exclusions": ["只统计沿海地区", "不计撤销"],
            }
        ]
    )
    doc = planning.grounded_documents(plan, source).documents[0]
    assert doc.basis == [1, 2]
    assert doc.exclusions == ["不计撤销"]
    assert doc.gaps and "沿海" not in str(doc.gaps)
    assert plan.documents[0].basis == [1]
