"""
验证候选发现回写的实际资料与限定的目录。
"""

import json

from dataocean_ai.adapters.chat import CallReceipt
from dataocean_ai.governance.discovery import (
    Candidate,
    DiscoveryAnswer,
    ExistingMetric,
    metric_signature,
)
from dataocean_ai.governance.table_description import SourceContext, prepare, validate_answer


def test_confirmed_metric_reuse_preserves_scope_differences():
    """
    重新命名的相同计算应复用正式定义，改变业务范围、粒度或编码时仍需人工确认。
    """
    rules = {
        "dateMode": "BUSINESS_DAY",
        "dateFieldId": "12",
        "fixedFilters": [{"fieldId": "13", "value": "SETTLED"}],
        "unitMode": "FIXED",
        "unit": "元",
    }
    confirmed = ExistingMetric(
        name="实收金额",
        meaning="已经结算的金额",
        usage="按业务日统计",
        rule="SUM(ledger.amount)",
        fields=["11", "12", "13"],
        metricRules=rules,
    )
    proposal = Candidate(
        name="已结算金额",
        meaning="已结算流水金额",
        usage="按业务日统计",
        rule="SUM( ledger.amount )",
        fields=["13", "11", "12"],
        pairs=[],
        citations=[],
        metricRules=rules,
    )
    assert metric_signature(confirmed) == metric_signature(proposal)
    # 补充未参与计算或业务约束的依赖字段不构成新的可执行口径。
    proposal.fields.append("14")
    assert metric_signature(confirmed).equivalent(metric_signature(proposal))
    # 不同目录身份即使公式名称相同，也不能凭文字裁定为同一指标。
    proposal.fields.remove("11")
    assert not metric_signature(confirmed).equivalent(metric_signature(proposal))
    proposal.fields.append("11")
    proposal.metricRules.requiredFilterFieldIds = ["12"]
    assert not metric_signature(confirmed).equivalent(metric_signature(proposal))
    proposal.metricRules.requiredFilterFieldIds = None
    proposal.metricRules.fixedFilters[0].value = "UNSETTLED"
    assert not metric_signature(confirmed).equivalent(metric_signature(proposal))


def test_discovery_reuses_same_calculation_with_additional_evidence():
    """模型多列出一个未参与计算的依赖不再产生同口径候选。"""
    rules = {
        "dateMode": "BUSINESS_DAY",
        "dateFieldId": "12",
        "fixedFilters": [{"fieldId": "13", "value": "SETTLED"}],
        "unitMode": "FIXED",
        "unit": "元",
    }
    formal = {
        "name": "实收金额",
        "meaning": "已结算金额",
        "usage": "按日",
        "rule": "SUM(ledger.amount)",
        "fields": ["11", "12", "13"],
        "metricRules": rules,
    }
    columns = [
        {"id": number, "name": name, "type": native, "comment": None, "primary": False}
        for number, name, native in [
            ("11", "amount", "decimal"),
            ("12", "day", "date"),
            ("13", "state", "varchar"),
            ("14", "entry_type", "varchar"),
        ]
    ]
    context = SourceContext.model_validate(
        {
            "objectName": "ledger",
            "sourceComment": None,
            "columns": [],
            "contentPaths": [],
            "notes": [],
            "discovery": {
                "kind": "METRIC",
                "anchor": "1",
                "tables": [{"id": "1", "name": "ledger", "fields": columns, "foreignKeys": []}],
                "existingMetrics": [formal],
            },
        }
    )
    state = prepare({"context": context})
    proposal = {
        **formal,
        "name": "已结算净额",
        "fields": ["11", "12", "13", "14"],
        "pairs": [],
        "citations": [],
    }
    distinct = {
        **proposal,
        "name": "未结算金额",
        "metricRules": {**rules, "fixedFilters": [{"fieldId": "13", "value": "OPEN"}]},
    }
    state["discovered"] = DiscoveryAnswer.model_validate({"candidates": [proposal, distinct]})
    state["call"] = CallReceipt(
        revision_id="2",
        model_name=None,
        provider_call_id=None,
        elapsed_ms=1,
        input_tokens=None,
        output_tokens=None,
    )
    assert [candidate.name for candidate in validate_answer(state)["result"].candidates] == [
        "未结算金额"
    ]


def test_discovery_returns_located_evidence_without_transient_identifiers() -> None:
    """
    候选只保存当前发送的资料实际位置，忽略未知标号。
    """
    context = SourceContext.model_validate(
        {
            "objectName": "products",
            "sourceComment": None,
            "columns": [],
            "contentPaths": [],
            "notes": [{"id": "21", "body": "在册商品按唯一商品编号计数。", "attachments": []}],
            "discovery": {
                "kind": "METRIC",
                "anchor": "1",
                "tables": [
                    {
                        "id": "1",
                        "name": "products",
                        "fields": [
                            {
                                "id": "11",
                                "name": "id",
                                "type": "bigint",
                                "comment": None,
                                "primary": True,
                            }
                        ],
                        "foreignKeys": [],
                    }
                ],
            },
        }
    )
    state = prepare({"context": context})
    assert json.loads(state["prompt"])["scope"]["anchor"] == "1"
    state["discovered"] = DiscoveryAnswer.model_validate(
        {
            "candidates": [
                {
                    "name": "在册数",
                    "meaning": "在册商品",
                    "rule": "COUNT(DISTINCT products.id)",
                    "usage": "件",
                    "pairs": [],
                    "fields": ["11"],
                    "citations": ["E1", "E99"],
                    "metricRules": {
                        "dateMode": "NONE",
                        "fixedFilters": [],
                        "unitMode": "FIXED",
                        "unit": "件",
                    },
                }
            ]
        }
    )
    state["call"] = CallReceipt(
        revision_id="2",
        model_name=None,
        provider_call_id=None,
        elapsed_ms=1,
        input_tokens=None,
        output_tokens=None,
    )
    result = validate_answer(state)["result"].model_dump(by_alias=True)
    assert result["usedNoteIds"] == ["21"]
    assert "citations" not in result["candidates"][0]
    assert [ref["noteId"] for ref in result["candidates"][0]["evidence"]] == ["21"]
    assert result["candidates"][0]["metricRules"] == {
        "dateMode": "NONE",
        "dateFieldId": None,
        "fixedFilters": [],
        "unitMode": "FIXED",
        "unit": "件",
        "unitFieldId": None,
    }


def test_discovery_keeps_unknown_metric_rules_distinct_from_confirmed_none() -> None:
    """
    缺少支付值依据和已知币种列在候选中保持独立。
    """
    answer = DiscoveryAnswer.model_validate(
        {
            "candidates": [
                {
                    "name": "订单金额",
                    "meaning": "已支付订单金额",
                    "rule": "SUM(orders.amount)",
                    "usage": "仅统计支付订单",
                    "pairs": [],
                    "fields": ["11", "12", "14"],
                    "citations": [],
                    "metricRules": {
                        "dateMode": "BUSINESS_DAY",
                        "dateFieldId": "12",
                        "unitMode": "COLUMN",
                        "unitFieldId": "14",
                    },
                }
            ]
        }
    )
    rules = answer.model_dump()["candidates"][0]["metricRules"]
    assert rules["fixedFilters"] is None
    assert rules["dateFieldId"] == "12"
    assert rules["unitFieldId"] == "14"


def test_discovery_fits_anchor_and_rejects_unseen_columns():
    """长注释不挤掉整张发起表，跨表外键不能漏列，规则字段须在可见范围。"""
    from dataocean_ai.governance.discovery import Candidate, DiscoveryScope
    from dataocean_ai.governance.table_description import candidate_fields, fit_discovery

    field = {
        "id": "2",
        "name": "device",
        "type": "int",
        "primary": True,
        "comment": "长注释" * 3000,
    }
    anchor = {
        "id": "1",
        "name": "machine",
        "fields": [field],
        "foreignKeys": [[{"left": "2", "right": "4"}]],
    }
    other = {"id": "3", "name": "unit", "fields": [field | {"id": "4"}], "foreignKeys": []}
    scope = DiscoveryScope(kind="METRIC", anchor="1", tables=[other, anchor])
    limits = set()
    selected = fit_discovery(scope, 230, limits)
    assert len(selected) == 1 and selected[0]["id"] == "1"
    assert not selected[0]["foreignKeys"] and limits == {"INPUT_BUDGET"}
    candidate = Candidate(
        name="设备",
        meaning="",
        rule="",
        usage="",
        fields=["2"],
        pairs=[],
        citations=[],
        metricRules={"dimensionFieldIds": ["4"], "requiredFilterFieldIds": ["6"]},
    )
    assert candidate_fields(candidate) == {"2", "4", "6"}
