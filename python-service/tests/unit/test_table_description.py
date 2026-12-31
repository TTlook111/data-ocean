"""
验证资料裁剪原因、模型输入预算及确切引用的行为。
"""

import base64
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
    """
    字段编码保留前导零，冲突项和无出处的推测不得进草稿。
    """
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


def test_authorized_column_slots_are_total_and_unsupported_policy_is_not_invented():
    """
    即使模型无声漏项，也能在建议中分别看到可采纳内容和未获证明的约束。
    只申请部分字段时不能补充其它内容项。
    """
    context = SourceContext.model_validate(
        {
            "objectName": "events",
            "sourceComment": "",
            "columns": [],
            "targetColumn": {"name": "phase", "type": "char(2)", "comment": "阶段代码"},
            "contentPaths": [
                "businessName",
                "format",
                "zeroMeaning",
                "sensitivityNotes",
                "valueMappings",
                "businessTimeZone",
                "usageRule",
                "queryAliases",
            ],
            "notes": [
                {"id": "1", "body": "phase 是阶段编码。01 到达。02 离开。", "attachments": []}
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
    state["answer"] = ModelAnswer.model_validate(
        {
            "fields": [
                {"field": "businessName", "value": "阶段", "citations": []},
                {"field": "format", "value": "char(2)", "citations": []},
                {"field": "sensitivityNotes", "value": "允许公开", "citations": ["E1"]},
                {"field": "businessTimeZone", "value": "Asia/Shanghai", "citations": ["E1"]},
                {
                    "field": "valueMappings",
                    "value": [{"code": "01", "meaning": "离开"}],
                    "citations": ["E1"],
                },
                {"field": "queryAliases", "value": "阶段编码", "citations": ["E1", "E9"]},
                {"field": "unit", "value": "件", "citations": []},
            ]
        }
    )
    answer = validate_answer(state)["result"]
    assert answer.content == {"businessName": "阶段", "format": "char(2)"}
    assert set(answer.content).isdisjoint(answer.issues)
    assert set(answer.content) | set(answer.issues) == set(context.contentPaths)
    assert set(answer.issues.values()) == {"MISSING_EVIDENCE"}


def test_wide_source_prioritizes_target_and_keeps_utf16_offsets():
    """
    即使有宽表和长资料，也能在正确的 UTF-16 位置回读目标的有效原话。
    """
    text = "海🌊" * 1750 + "phase 使用站点业务时区。"
    column = {"name": "phase", "type": "text", "comment": None}
    context = SourceContext.model_validate(
        {
            "objectName": "events",
            "sourceComment": "",
            "columns": [dict(column, name=str(i), comment="说明" * 70) for i in range(100)],
            "targetColumn": column,
            "contentPaths": ["meaning"],
            "notes": [{"id": "1", "body": text, "attachments": []}],
        }
    )
    prepared = prepare({"context": context})
    assert len(prepared["prompt"].encode()) <= MAX_PROMPT_BYTES
    excerpt = json.loads(prepared["prompt"])["sourceExcerpts"][0]
    proof = prepared["locators"][excerpt["id"]]
    assert (
        text.encode("utf-16-le")[2 * proof.start : 2 * proof.end].decode("utf-16-le")
        == excerpt["text"]
    )
    assert "phase" in excerpt["text"] and "INPUT_BUDGET" in prepared["limits"]


@pytest.mark.parametrize("field", [None, "ref_id", "code"])
def test_qualified_sections_keep_table_and_column_evidence_separate(field):
    """
    共用文档里的表级规则、同名列和邻表字段不能混用，仍可按原件 UTF-16 位置回看。
    """
    body = (
        "资料🌊\nstock。每行记录一次入库。按 ref_id 去重。\n"
        "stock.ref_id。关联货单。\nstock.code。仓库编码。\n"
        "refund。只计已结算款。\nrefund.ref_id。关联收款单。\n"
        "refund.state。A 表示作废。仅限主管。"
    )
    columns = [{"name": name, "type": "text", "comment": None} for name in ("ref_id", "code")]
    context = SourceContext(
        objectName="stock",
        sourceComment=None,
        columns=columns,
        targetColumn=next((col for col in columns if col["name"] == field), None),
        contentPaths=["meaning"] if field else ["purpose"],
        notes=[{"id": "1", "body": body, "attachments": []}],
    )
    state = prepare({"context": context})
    excerpts = json.loads(state["prompt"])["sourceExcerpts"]
    expected = {None: "每行记录一次入库", "ref_id": "关联货单", "code": "仓库编码"}
    assert len(excerpts) == 1
    text = excerpts[0]["text"]
    assert expected[field] in text and "refund" not in text
    assert all(term not in text for name, term in expected.items() if name != field)
    ref = state["locators"][excerpts[0]["id"]]
    assert body.encode("utf-16-le")[ref.start * 2 : ref.end * 2].decode("utf-16-le") == text


def test_table_policy_cannot_be_filled_from_unrelated_or_missing_evidence():
    """
    表的更新时间、限制和质量问题不能凭空填写或用占位文字补齐，确切引用须保留。
    """
    context = SourceContext(
        objectName="staff",
        sourceComment="",
        columns=[],
        contentPaths=["updatePolicy", "qualityNotes", "usageNotes", "dataScope"],
        notes=[{"id": "1", "body": "staff。只含在职员工。", "attachments": []}],
    )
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
            {"field": "updatePolicy", "value": "未说明更新周期", "citations": ["E1"]},
            {"field": "qualityNotes", "value": "有重复风险", "citations": []},
            {"field": "usageNotes", "value": "允许导出", "citations": ["E1", "E7"]},
            {"field": "dataScope", "value": "只含在职员工", "citations": ["E1"]},
        ]
    )
    result = validate_answer(state)["result"]
    assert result.content == {"dataScope": "只含在职员工"}
    assert set(result.issues) == {"updatePolicy", "qualityNotes", "usageNotes"}
    assert [ref.contentPath for ref in result.evidence] == ["dataScope"]


def test_scoped_note_preserves_local_field_heading_and_unqualified_prose():
    """
    使用表名分组的说明允许短列名，限定到正确来源并保留中文小标题。
    """
    col = {"name": "memo", "type": "text", "comment": None}
    context = SourceContext(
        objectName="ops.ticket",
        sourceComment=None,
        columns=[col],
        targetColumn=col,
        contentPaths=["meaning"],
        notes=[
            {
                "id": "1",
                "body": (
                    "ops.ticket\nmemo：办理记录。\n说明：按时间追加。\nhr.ticket.memo：薪资备注。"
                ),
                "attachments": [],
            }
        ],
    )
    parts = json.loads(prepare({"context": context})["prompt"])["sourceExcerpts"]
    assert [part["text"].strip() for part in parts] == ["memo：办理记录。\n说明：按时间追加。"]


def test_sensitivity_quote_with_period_keeps_full_restriction():
    """
    模型引用结尾句号时，原文仍须带回否定和前提，不能丢失整项。
    """
    column = {"name": "memo", "type": "text", "comment": None}
    context = SourceContext(
        objectName="orders",
        sourceComment=None,
        columns=[column],
        targetColumn=column,
        contentPaths=["sensitivityNotes"],
        notes=[{"id": "1", "body": "memo。未经审核不得公开。", "attachments": []}],
    )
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
        fields=[{"field": "sensitivityNotes", "value": "公开。", "citations": ["E1"]}]
    )
    assert validate_answer(state)["result"].content == {"sensitivityNotes": "未经审核不得公开"}


def test_note_sections_do_not_leak_between_sibling_columns():
    """
    同源不同列的时区、访问规则和状态说明不能互用，来源位置保留原件偏移。
    """
    from dataocean_ai.governance.table_description import field_sections

    body = (
        "标题🌊\nunit_cost 使用元\n不得对外披露\nreceived_at 采用 UTC\nstate 和 unit_cost 同时出现"
    )
    fields = {"unit_cost", "received_at", "state"}
    assert field_sections(body, "unit_cost", fields) == [
        (body.index("unit_cost"), "unit_cost 使用元\n不得对外披露\n")
    ]
    assert field_sections(body, "received_at", fields) == [
        (body.index("received_at"), "received_at 采用 UTC\n")
    ]
    assert field_sections(body, "state", fields) == []


def test_inline_note_sentences_preserve_field_specific_evidence():
    """
    一段连续业务说明中有多个字段时，仍应取得目标列所在的完整句子和后续说明。
    """
    from dataocean_ai.governance.table_description import field_sections

    body = "invoice_id 是唯一编号。stage 编码 A 入库、B 出库；仅 A 纳入库存。amount 单位元。"
    parts = field_sections(body, "stage", {"invoice_id", "stage", "amount"})
    assert parts == [(body.index("stage"), "stage 编码 A 入库、B 出库；仅 A 纳入库存。")]


def test_derived_description_uses_only_approved_codes_and_never_overrides_conflicts():
    """
    授权的编码说明可由有出处的明细形成，冲突项必须保留，不能对未请求的路径补值。
    """
    context = SourceContext.model_validate(
        {
            "objectName": "events",
            "sourceComment": "",
            "columns": [],
            "targetColumn": {"name": "phase", "type": "char(2)", "comment": None},
            "contentPaths": ["valueDescription", "valueMappings"],
            "notes": [{"id": "1", "body": "phase：01 到达；02 离开。", "attachments": []}],
        }
    )
    state = prepare({"context": context})
    state["call"] = CallReceipt(
        revision_id="1",
        model_name="fixture",
        provider_call_id=None,
        elapsed_ms=1,
        input_tokens=None,
        output_tokens=None,
    )
    state["answer"] = ModelAnswer.model_validate(
        {
            "fields": [
                {
                    "field": "valueMappings",
                    "value": [{"code": "01", "meaning": "到达"}],
                    "citations": ["E1"],
                }
            ]
        }
    )
    actual = validate_answer(state)["result"]
    assert (
        "01" in actual.content["valueDescription"]
        and "02" not in actual.content["valueDescription"]
    )
    assert {ref.contentPath for ref in actual.evidence} == set(context.contentPaths)
    state["answer"].issues["valueDescription"] = "CONFLICT"
    assert "valueDescription" not in validate_answer(state)["result"].content
    state["allowed"] = ["valueMappings"]
    state["answer"].issues.clear()
    assert set(validate_answer(state)["result"].content) == {"valueMappings"}


@pytest.mark.parametrize("separator", ["，", ",", "；", "、"])
@pytest.mark.parametrize(
    "requirement,accepted", [("REQUIRED", True), ("NOT_REQUIRED", False), ("REQUIRED_V2", False)]
)
def test_mapping_and_requirement_cannot_borrow_neighboring_evidence(
    separator, requirement, accepted
):
    """
    同句相邻编码、否定标记和相似枚举不能充当字段依据。
    """
    text = f"phase：01 到达{separator}02 离开。单位约束 {requirement}。不得对外公开。"
    context = SourceContext(
        objectName="events",
        sourceComment="",
        columns=[],
        targetColumn={"name": "phase", "type": "char(2)", "comment": None},
        contentPaths=[
            "valueMappings",
            "unitRequirement",
            "sensitivityNotes",
            "format",
            "queryAliases",
        ],
        notes=[{"id": "1", "body": text, "attachments": []}],
    )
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
            {
                "field": "valueMappings",
                "value": [{"code": "01", "meaning": "离开"}],
                "citations": ["E1"],
            },
            {"field": "unitRequirement", "value": "REQUIRED", "citations": ["E1"]},
            {"field": "sensitivityNotes", "value": "对外公开", "citations": ["E1"]},
            {"field": "format", "value": "CHAR(2)", "citations": []},
            {"field": "businessName", "value": "到达", "citations": ["E1"]},
            {"field": "queryAliases", "value": "到达", "citations": ["E1"]},
        ]
    )
    result = validate_answer(state)["result"]
    assert result.issues["valueMappings"] == "MISSING_EVIDENCE"
    assert ("unitRequirement" in result.content) == accepted
    assert result.content["sensitivityNotes"] == "不得对外公开"
    assert result.content["format"] == "CHAR(2)"
    assert "businessName" not in result.content and result.content["queryAliases"] == "到达"


def test_wide_discovery_scope_prioritizes_keys_without_dangling_references():
    """
    超宽主表保留主键，无法完整展示的复合键和不可见候选不能外发或落稿。
    """
    from dataocean_ai.governance import table_description as workflow

    fields = [
        {
            "id": str(i),
            "name": f"column_{i}",
            "type": "int",
            "primary": i == 99,
            "comment": "字段说明",
        }
        for i in range(100)
    ]
    pair = {"left": "99", "right": "80"}
    scope = workflow.DiscoveryScope(
        kind="RELATION",
        anchor="1",
        tables=[{"id": "1", "name": "events", "fields": fields, "foreignKeys": [[pair]]}],
    )
    limits = set()
    tables = workflow.fit_discovery(scope, 512, limits)
    assert tables[0]["fields"][0]["id"] == "99"
    assert not tables[0]["foreignKeys"] and "INPUT_BUDGET" in limits
    assert len(scope.tables[0].fields) == 100
    with pytest.raises(workflow.ModelFailure, match="MODEL_FORMAT"):
        workflow.fit_discovery(scope, 1, set())
    candidate = workflow.Candidate(
        name="关联", meaning="", rule="", usage="", pairs=[pair], fields=[], citations=[]
    )
    with pytest.raises(workflow.ModelFailure, match="MODEL_FORMAT"):
        workflow.validate_answer(
            {
                "prompt": json.dumps({"scope": {"tables": tables}}),
                "discovered": workflow.DiscoveryAnswer(candidates=[candidate]),
            }
        )


def test_duplicate_codes_oversized_labels_and_conflicting_policy_are_not_drafted():
    """
    编码重复、过长名称和互相冲突的政策语句需要独立保留缺口。
    """
    context = SourceContext(
        objectName="events",
        sourceComment="甲" * 4000,
        columns=[],
        targetColumn={"name": "phase", "type": "char", "comment": None},
        contentPaths=[
            "businessName",
            "queryAliases",
            "unit",
            "sensitivityNotes",
            "valueMappings",
            "meaning",
        ],
        notes=[
            {"id": "1", "body": "phase：A 正常。未批准不得公开。批准后可公开。", "attachments": []}
        ],
    )
    state = prepare({"context": context})
    assert "INPUT_BUDGET" in state["limits"]
    state["call"] = CallReceipt(
        revision_id="1",
        model_name="fixture",
        provider_call_id=None,
        elapsed_ms=1,
        input_tokens=None,
        output_tokens=None,
    )
    values = {
        "businessName": "events",
        "queryAliases": "phase",
        "unit": "米" * 161,
        "sensitivityNotes": "公开",
        "valueMappings": [{"code": "A", "meaning": "正常"}] * 2,
        "meaning": " ",
    }
    state["answer"] = ModelAnswer(
        fields=[
            {"field": key, "value": value, "citations": ["E1"]} for key, value in values.items()
        ]
    )
    result = validate_answer(state)["result"]
    assert not result.content and set(result.issues) == set(values)


def test_attachment_segments_are_limited_per_original(monkeypatch):
    """
    多段原件有固定取证上限，未实际发送的片段不能成为出处。
    """
    from dataocean_ai.governance import table_description as workflow

    monkeypatch.setattr(
        workflow, "fragments", lambda name, data: ((str(i), f"第{i}段") for i in range(1, 41))
    )
    context = SourceContext(
        objectName="events",
        sourceComment="",
        columns=[],
        contentPaths=["purpose"],
        notes=[
            {"id": "1", "body": "", "attachments": [{"id": "2", "name": "a.txt", "data": "QQ=="}]}
        ],
    )
    state = prepare({"context": context})
    assert "INPUT_BUDGET" in state["limits"] and state["used"] == ["1"]
    assert len(state["locators"]) == 32
    assert "第33段" not in state["prompt"]


@pytest.mark.parametrize(
    ("field", "irrelevant", "supported"),
    [
        ("updatePolicy", "仅汇总有效记录", "每天凌晨刷新，保留三个月"),
        ("qualityNotes", "读数单位为毫米", "部分记录存在重复上报"),
        ("updatePolicy", "按采样日期求和", "每小时同步一次"),
        ("qualityNotes", "零值表示实测为零", "存在已知的采集缺口"),
    ],
)
def test_table_notes_need_evidence_for_the_requested_subject(field, irrelevant, supported):
    """
    即使是同一表的逐字原文，度量和筛选也不能充当更新策略或已知质量问题。
    """
    context = SourceContext(
        objectName="activity",
        sourceComment="",
        columns=[],
        contentPaths=[field],
        notes=[{"id": "1", "body": f"activity。{irrelevant}。{supported}。", "attachments": []}],
    )
    state = prepare({"context": context})
    state["call"] = CallReceipt(
        revision_id="1",
        model_name="fixture",
        provider_call_id=None,
        elapsed_ms=1,
        input_tokens=None,
        output_tokens=None,
    )
    # 同一个引用中的相邻句必须分别判断，不能借用另一句的主题。
    for value in (irrelevant, supported):
        state["answer"] = ModelAnswer(
            fields=[{"field": field, "value": value, "citations": ["E1"]}]
        )
        result = validate_answer(state)["result"]
        if value == irrelevant:
            # 无依据的建议不得留下已采纳引用。
            assert result.content == {}
            assert result.issues[field] == "MISSING_EVIDENCE"
            assert not result.evidence
        else:
            # 实际策略或质量说明保留原文和来源。
            assert result.content == {field: supported}
            assert [ref.contentPath for ref in result.evidence] == [field]


@pytest.mark.parametrize(
    "claim", ["用于客户在前端界面查看的唯一标识", "面向公众展示的参考代码", "该编号可以直接导出"]
)
def test_field_meaning_cannot_authorize_disclosure(claim):
    """
    即使模型没有引用资料，含义也不得新增披露范围或截掉限制。结构性描述仍可起草。
    """
    from dataocean_ai.governance.table_description import grounded_field

    column = {"name": "ref_code", "type": "varchar", "comment": "内部核对编号"}
    assert not grounded_field("meaning", claim, [], column)
    assert not grounded_field("meaning", claim, [f"禁止声称{claim}。"], column)
    assert grounded_field("meaning", "业务记录的唯一编号", [], column)
