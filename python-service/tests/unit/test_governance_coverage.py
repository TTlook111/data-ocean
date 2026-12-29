"""
用合成资料验证结构核对、确认重用与对象级证据归属，不请求外部模型。
"""

import json

import pytest

from dataocean_ai.adapters.chat import CallReceipt
from dataocean_ai.governance.table_description import (
    MAX_PROMPT_BYTES,
    ModelAnswer,
    SourceContext,
    prepare,
    validate_answer,
)


def result(context, *items):
    """
    仅模拟模型供应商输出，实际执行生产输入裁剪、引用核验和缺口分流。
    """
    state = prepare({"context": context})
    state["call"] = CallReceipt(
        revision_id="1",
        model_name="fixture",
        provider_call_id=None,
        elapsed_ms=1,
        input_tokens=None,
        output_tokens=None,
    )
    state["answer"] = ModelAnswer(
        fields=[
            {"field": key, "value": value, "citations": list(state["locators"])}
            for key, value in items
        ]
    )
    return validate_answer(state)["result"]


def test_confirmed_values_keep_revision_without_recreating_a_suggestion():
    """
    物理键不充当业务去重依据，明确的已有定义不得重写。
    """
    context = SourceContext(
        objectName="device",
        sourceComment=None,
        columns=[],
        notes=[],
        targetColumn={"name": "id", "type": "bigint", "nullable": False, "comment": None},
        contentPaths=["meaning", "unit", "businessTimeZone", "nullMeaning", "sensitivityNotes"],
        physical={"primaryKey": ["site", "id"], "uniqueKeys": [["serial"]], "nullable": False},
        confirmed={
            "revisionId": "7",
            "content": {"meaning": "设备编号", "fieldRole": "IDENTIFIER", "format": "不应外发"},
        },
    )
    payload = json.loads(prepare({"context": context})["prompt"])
    assert payload["physical"]["primaryKey"] == ["site", "id"]
    assert payload["confirmed"]["revisionId"] == "7"
    assert "format" not in payload["confirmed"]["content"]
    receipt = result(context)
    assert receipt.content == {}
    assert receipt.issues == {
        "meaning": "CONFIRMED",
        "unit": "NOT_APPLICABLE",
        "businessTimeZone": "NOT_APPLICABLE",
        "nullMeaning": "NOT_APPLICABLE",
        "sensitivityNotes": "MISSING_EVIDENCE",
    }
    assert result(context, ("meaning", "员工编号")).issues["meaning"] == "CONFLICT"


def test_large_confirmed_mapping_is_never_sent_in_part():
    """
    即使超预算仍在本地维护原始确认状态。
    """
    context = SourceContext(
        objectName="tickets",
        sourceComment=None,
        columns=[],
        notes=[],
        targetColumn={"name": "stage", "type": "char", "comment": None},
        contentPaths=["valueMappings"],
        confirmed={
            "revisionId": "8",
            "content": {
                "valueMappings": [{"code": str(i), "meaning": "已受理" * 30} for i in range(150)]
            },
        },
    )
    data = prepare({"context": context})
    assert len(data["prompt"].encode()) <= MAX_PROMPT_BYTES
    assert "valueMappings" not in json.loads(data["prompt"])["confirmed"]["content"]
    assert result(context).issues == {"valueMappings": "CONFIRMED"}


@pytest.mark.parametrize(
    "claim,expected",
    [
        ("单位必须填写", "REQUIRED"),
        ("OPTIONAL", "OPTIONAL"),
        ("REQUIRED", "REQUIRED"),
        ("单位选填", "OPTIONAL"),
        ("单位必须填写。单位选填", "CONFLICT"),
        ("单位并非必填", "MISSING_EVIDENCE"),
    ],
)
def test_unit_declaration_uses_cited_evidence(claim, expected):
    """
    真实资料不必写程序枚举，不能吞掉相反条件。
    """
    context = SourceContext(
        objectName="samples",
        sourceComment=None,
        columns=[],
        notes=[{"id": "1", "body": claim + "。", "attachments": []}],
        targetColumn={"name": "mass", "type": "decimal", "comment": None},
        contentPaths=["unitRequirement"],
    )
    receipt = result(
        context, ("unitRequirement", "OPTIONAL" if expected == "OPTIONAL" else "REQUIRED")
    )
    assert (receipt.content | receipt.issues)["unitRequirement"] == expected


def test_composite_key_is_not_partially_sent_when_budget_is_exceeded():
    """
    大型物理键超出预算时整个字段组留在本地，不能将前缀冒充唯一键。
    """
    context = SourceContext(
        objectName="archive",
        sourceComment=None,
        columns=[],
        notes=[],
        contentPaths=["purpose"],
        physical={"primaryKey": ["tenant", "archive_id"], "uniqueKeys": [["序号" * 20]] * 120},
    )
    prepared = prepare({"context": context})
    assert "physical" not in json.loads(prepared["prompt"])
    assert "INPUT_BUDGET" in prepared["limits"]


@pytest.mark.parametrize(("meaning", "expected"), [("已借", "CONFIRMED"), ("已还", "CONFLICT")])
def test_confirmed_mapping_preserves_code_and_omitted_alias(meaning, expected):
    """
    同版编码缺省别名时仍可复用，已有含义改变则明确报告冲突。
    """
    context = SourceContext(
        objectName="loans",
        sourceComment=None,
        columns=[],
        notes=[{"id": "1", "body": f"01 表示{meaning}。", "attachments": []}],
        targetColumn={"name": "stage", "type": "char", "comment": None},
        contentPaths=["valueMappings"],
        confirmed={
            "revisionId": "8",
            "content": {"valueMappings": [{"code": "01", "meaning": "已借"}]},
        },
    )
    receipt = result(context, ("valueMappings", [{"code": "01", "meaning": meaning}]))
    assert receipt.issues == {"valueMappings": expected}
    assert receipt.content == {}


def test_unscoped_range_does_not_become_a_master_table_constraint():
    """
    有来源引文仍须核实适用表，不能把另一对象的条件应用到主档。
    """
    context = SourceContext(
        objectName="devices",
        sourceComment=None,
        columns=[],
        contentPaths=["dataScope"],
        notes=[{"id": "1", "body": "工单统计仅包含已验收的记录。", "attachments": []}],
    )
    assert result(context, ("dataScope", "仅包含已验收的记录")).issues == {
        "dataScope": "MISSING_EVIDENCE"
    }
