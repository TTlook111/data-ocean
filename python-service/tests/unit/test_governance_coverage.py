"""
用合成资料验证结构核对、确认重用与对象级证据归属，不请求外部模型。
"""

import json

import pytest

from dataocean_ai.adapters.chat import CallReceipt
from dataocean_ai.governance.definition import ContentInput, check_content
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


@pytest.mark.parametrize(
    "native,role,declared,expected",
    [
        ("DATE", "TIME", {}, "NOT_APPLICABLE"),
        ("date", "TIME", {"unitRequirement": "REQUIRED"}, "MISSING_EVIDENCE"),
        ("DATE", "TIME", {"unit": "天"}, "CONFIRMED"),
        ("TIMESTAMP", "TIME", {}, "MISSING_EVIDENCE"),
        ("INT", "MEASURE", {}, "MISSING_EVIDENCE"),
        ("DATE", "MEASURE", {}, "MISSING_EVIDENCE"),
    ],
)
def test_unit_applicability_matches_confirmation(native, role, declared, expected):
    """
    同一修订的日期、时间戳和持续时长在局部重新生成与完整性检查中应一致。
    """
    content = {"fieldRole": role, "meaning": "观测周期", "timeSemantics": "采集日", **declared}
    decision = check_content(ContentInput(column=True, nativeType=native, content=content))
    context = SourceContext(
        objectName="observations",
        sourceComment=None,
        columns=[],
        notes=[],
        targetColumn={"name": "period", "type": native, "comment": None},
        contentPaths=["unit"],
        confirmed={"revisionId": "7", "content": content},
    )
    assert result(context).issues == {"unit": expected}
    sent = json.loads(prepare({"context": context})["prompt"])["confirmed"]["content"]
    assert "unitRequirement" not in sent
    assert ("unit" in decision.notApplicable) == (expected == "NOT_APPLICABLE")
    if expected == "NOT_APPLICABLE":
        # 日期没有单位声明时，两项一起排除，新的计量证据仍需交给人核实。
        assert "unitRequirement" in decision.notApplicable
        context.targetColumn.comment = "单位为秒。"
        assert result(context, ("unit", "秒")).issues == {"unit": "CONFLICT"}


def test_special_values_cannot_bypass_evidence_in_free_text():
    """
    重放同句含两项声明的传感器注释，拒绝模型附加的缺测原因。
    """
    context = SourceContext(
        objectName="samples",
        sourceComment=None,
        columns=[],
        notes=[],
        targetColumn={
            "name": "flow_ml",
            "type": "decimal",
            "comment": "计量单位为毫升。零表示实际测得零，空值表示没有读数",
        },
        contentPaths=["meaning", "nullMeaning", "zeroMeaning"],
    )
    receipt = result(
        context,
        ("meaning", "采样流量。零值表示实际测量结果为零，空值表示未进行测量或无有效读数。"),
        ("nullMeaning", "没有读数"),
    )
    expected = {"nullMeaning": "没有读数", "zeroMeaning": "实际测得零"}
    assert receipt.content == expected
    assert receipt.issues["meaning"] == "MISSING_EVIDENCE"
    # 模型整项漏报或改写缺失原因时只采信目标注释中的完整声明。
    assert result(context).content == expected
    assert result(context, ("nullMeaning", "设备停机")).content == expected
    assert result(context, ("meaning", "采样流量")).content == {**expected, "meaning": "采样流量"}


def test_comment_completion_preserves_conditions_and_respects_scope():
    """
    仅补当前申请的独立声明，冲突、历史确认、条件前缀与不可空约束不可绕过。
    """
    context = SourceContext(
        objectName="loans",
        sourceComment="空值表示已延期",
        columns=[],
        notes=[],
        targetColumn={
            "name": "days",
            "type": "int",
            "comment": "零表示已归还，空值表示未登记，仅限旧记录。",
        },
        contentPaths=["nullMeaning"],
    )
    assert result(context).content == {"nullMeaning": "未登记，仅限旧记录"}
    context.targetColumn.comment = "空值表示未登记。空值表示已延期。"
    assert result(context, ("nullMeaning", "未登记")).issues == {"nullMeaning": "CONFLICT"}
    context.targetColumn.comment = "仅在历史期间，空值表示未登记。"
    assert result(context).issues == {"nullMeaning": "MISSING_EVIDENCE"}
    context.targetColumn.comment = "空值表示未登记。"
    context.targetColumn.nullable = False
    assert result(context).issues == {"nullMeaning": "CONFLICT"}


@pytest.mark.parametrize("prior", [None, "没有读数", "空值表示没有读数。"])
def test_equivalent_special_value_declarations_keep_confirmed_revision(prior):
    """
    句末标点或同一声明的完整原句不构成冲突，再次生成不得覆盖已有确认。
    """
    context = SourceContext(
        objectName="samples",
        sourceComment=None,
        columns=[],
        notes=[],
        targetColumn={"name": "reading", "type": "decimal", "comment": "空值表示没有读数。"},
        contentPaths=["nullMeaning"],
        confirmed={"revisionId": "7", "content": {"nullMeaning": prior}} if prior else None,
    )
    receipt = result(context, ("nullMeaning", "空值表示没有读数。"))
    if prior:
        # 相同含义只回报当前确认状态。
        assert not receipt.content and receipt.issues == {"nullMeaning": "CONFIRMED"}
    else:
        # 首次建议可保留完整原句。
        assert receipt.content == {"nullMeaning": "空值表示没有读数。"} and not receipt.issues


def test_special_value_keeps_conflicting_citations_for_review():
    """
    同一列两份资料给出不同空串释义，即使模型只选了一方也不能直接采纳。
    """
    context = SourceContext(
        objectName="visits",
        sourceComment=None,
        columns=[],
        notes=[
            {"id": "1", "body": "visits.note\n空串表示未登记。", "attachments": []},
            {"id": "2", "body": "visits.note\n空串表示已撤销。", "attachments": []},
        ],
        targetColumn={"name": "note", "type": "varchar", "comment": None},
        contentPaths=["emptyMeaning"],
    )
    receipt = result(context, ("emptyMeaning", "未登记"))
    assert not receipt.content and receipt.issues == {"emptyMeaning": "CONFLICT"}
    assert {ref.noteId for ref in receipt.evidence} == {"1", "2"}
    # 明确列名可以引出有效释义，但无引用时不能用企业资料自动填报。
    context.notes = context.notes[:1]
    context.notes[0].body = "note：空串表示未登记。"
    assert result(context, ("emptyMeaning", "未登记")).content == {"emptyMeaning": "未登记"}
    assert result(context).issues == {"emptyMeaning": "MISSING_EVIDENCE"}


@pytest.mark.parametrize(
    "heading,accepted",
    [
        ("reading", True),
        ("samples.reading", True),
        ("other.reading", False),
        ("samplesXreading", False),
        ("仅在旧系统", False),
    ],
)
def test_value_declaration_requires_an_exact_field_heading(heading, accepted):
    """
    只接受本列及本表限定的技术标题，保留审核时指回完整原文的定位。
    """
    text = f"{heading}：空值表示未登记。"
    context = SourceContext(
        objectName="samples",
        sourceComment=None,
        columns=[],
        notes=[{"id": "1", "body": text, "attachments": []}],
        targetColumn={"name": "reading", "type": "int", "comment": None},
        contentPaths=["nullMeaning"],
    )
    receipt = result(context, ("nullMeaning", "未登记"))
    if accepted:
        # 标题归属检查只影响释义判断，原文偏移不可挪动。
        assert receipt.content == {"nullMeaning": "未登记"}
        assert [(ref.start, ref.end) for ref in receipt.evidence] == [(0, len(text))]
    else:
        # 其他来源与附条件标题不能作为本列的普通声明。
        assert receipt.issues == {"nullMeaning": "MISSING_EVIDENCE"}
