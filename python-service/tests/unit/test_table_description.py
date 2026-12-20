"""
验证资料裁剪原因、模型输入预算及确切引用的行为。
"""

import base64
import json

from dataocean_ai.adapters.chat import CallReceipt
from dataocean_ai.governance.table_description import (
    MAX_PROMPT_BYTES,
    ModelAnswer,
    SourceContext,
    prepare,
    validate_answer,
)


def test_table_context_keeps_only_sent_evidence() -> None:
    """
    按序列化预算限制长中文资料，并记录超列和无法解析的附件。
    """
    context = SourceContext.model_validate(
        {
            "objectName": "fixture",
            "sourceComment": "",
            "columns": [{"name": f"column_{i}", "type": "text", "comment": ""} for i in range(101)],
            "contentPaths": ["purpose"],
            "notes": [
                {"id": "1", "body": "退货不计入营业额。", "attachments": []},
                {
                    "id": "2",
                    "body": "",
                    "attachments": [
                        {
                            "id": "2",
                            "name": "source.pdf",
                            "data": base64.b64encode(b"%PDF-fixture").decode(),
                        }
                    ],
                },
                {"id": "3", "body": "长资料" * 8000, "attachments": []},
            ],
        }
    )
    state = prepare({"context": context})
    prompt = state["prompt"]
    assert len(prompt.encode("utf-8")) <= MAX_PROMPT_BYTES
    assert len(json.loads(prompt)["columns"]) <= 100
    assert set(state["limits"]) == {"COLUMN_LIMIT", "ATTACHMENT_UNAVAILABLE", "INPUT_BUDGET"}
    assert state["locators"]["E1"].noteId == "1"
    assert "2" not in state["used"]


def test_unannotated_table_does_not_accept_unsupported_business_fields() -> None:
    """
    只提供可检查的记录草稿，即使上游返回了未授权的业务断言。
    """
    context = SourceContext.model_validate(
        {
            "objectName": "community.repairs",
            "sourceComment": "",
            "columns": [
                {"name": "site_id", "type": "bigint", "comment": None},
                {"name": "recorded_on", "type": "date", "comment": ""},
            ],
            "contentPaths": ["purpose", "rowGrain", "rowIdentity", "updatePolicy"],
            "notes": [],
        }
    )
    state = prepare({"context": context})
    assert json.loads(state["prompt"])["allowedFields"] == ["purpose", "rowGrain"]
    state["answer"] = ModelAnswer.model_validate(
        {
            "fields": [
                {"field": "rowGrain", "value": "每条记录保存站点与登记日期", "citations": []},
                {"field": "rowIdentity", "value": "同一站点当天唯一", "citations": []},
                {"field": "updatePolicy", "value": "每天更新", "citations": []},
            ]
        }
    )
    state["call"] = CallReceipt(
        revision_id="21",
        model_name="fixture",
        provider_call_id=None,
        elapsed_ms=10,
        input_tokens=None,
        output_tokens=None,
    )
    result = validate_answer(state)["result"]
    assert result.content == {"rowGrain": "每条记录保存站点与登记日期"}


def test_mappings_and_conflicts_need_actual_evidence():
    """字段编码保留前导零，冲突项和无出处的推测不得进草稿。"""
    context = SourceContext.model_validate(
        {
            "objectName": "tickets",
            "sourceComment": "",
            "columns": [],
            "targetColumn": {"name": "stage", "type": "varchar", "comment": None},
            "contentPaths": ["queryAliases", "valueMappings", "unit", "unitRequirement"],
            "notes": [
                {"id": "1", "body": "工序 01 受理 单位为件", "attachments": []},
                {"id": "2", "body": "单位为次", "attachments": []},
            ],
        }
    )
    state = prepare({"context": context})
    state["call"] = CallReceipt(
        revision_id="21",
        model_name="fixture",
        provider_call_id=None,
        elapsed_ms=10,
        input_tokens=None,
        output_tokens=None,
    )
    for code in ("01", "1"):
        # 两种输入都带真实出处，仅精确编码能被采纳。
        state["answer"] = ModelAnswer.model_validate(
            {
                "fields": [
                    {
                        "field": "valueMappings",
                        "value": [{"code": code, "meaning": "受理"}],
                        "citations": ["E1"],
                    },
                    {"field": "unit", "value": "件", "citations": ["E1"]},
                    {"field": "unit", "value": "次", "citations": ["E2"]},
                    {"field": "unitRequirement", "value": "REQUIRED", "citations": ["E99"]},
                    {"field": "queryAliases", "value": "工序", "citations": ["E1"]},
                ]
            }
        )
        result = validate_answer(state)["result"]
        assert result.issues["unit"] == "CONFLICT"
        assert result.issues["unitRequirement"] == "MISSING_EVIDENCE"
        assert result.content["queryAliases"] == "工序"
        assert "unit" not in result.content
        assert ("valueMappings" in result.content) == (code == "01")
        assert {ref.noteId for ref in result.evidence if ref.contentPath == "unit"} == {"1", "2"}
