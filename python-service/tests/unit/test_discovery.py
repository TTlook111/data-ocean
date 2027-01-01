"""
验证候选发现回写的实际资料与限定的目录。
"""

import json

import pytest

from dataocean_ai.adapters.chat import CallReceipt
from dataocean_ai.governance.discovery import (
    Candidate,
    DiscoveryAnswer,
    ExistingMetric,
    supported_relation,
)
from dataocean_ai.governance.metric_review import (
    MetricDefinition,
    MetricReviewInput,
    metric_signature,
    review_metrics,
)
from dataocean_ai.governance.table_description import SourceContext, prepare, validate_answer


def review_definition(metric: Candidate | ExistingMetric) -> MetricDefinition:
    """
    按平台已核验的固定台账投影，只提交真实依赖及执行规则。
    """
    labels = {
        "11": "ledger.amount",
        "12": "ledger.day",
        "13": "ledger.state",
        "14": "ledger.entry_type",
    }
    return MetricDefinition(
        rule=metric.rule,
        fields=metric.fields,
        metricRules=metric.metricRules,
        structures=[
            {
                "objectId": "1",
                "objectRevision": "8",
                "fieldId": field,
                "fieldRevision": "9",
                "label": labels[field],
                "type": {"11": "decimal", "12": "date"}.get(field, "varchar"),
            }
            for field in metric.fields
        ],
    )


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
    signature = metric_signature(review_definition(confirmed))
    assert signature == metric_signature(review_definition(proposal))
    # 补充未参与计算或业务约束的依赖字段不构成新的可执行口径。
    proposal.fields.append("14")
    assert signature.equivalent(metric_signature(review_definition(proposal)))
    # 不同目录身份即使公式名称相同，也不能凭文字裁定为同一指标。
    proposal.fields.remove("11")
    assert metric_signature(review_definition(proposal)) is None
    proposal.fields.append("11")
    proposal.metricRules.requiredFilterFieldIds = ["12"]
    assert metric_signature(review_definition(proposal)) is None
    proposal.metricRules.requiredFilterFieldIds = ["14"]
    assert not signature.equivalent(metric_signature(review_definition(proposal)))
    proposal.metricRules.requiredFilterFieldIds = None
    proposal.metricRules.fixedFilters[0].value = "UNSETTLED"
    assert not signature.equivalent(metric_signature(review_definition(proposal)))


@pytest.mark.parametrize(
    ("field", "before", "after", "expected"),
    [
        ("11", "1", "1.0", "DUPLICATE"),
        ("11", "12", "1.20e1", "DUPLICATE"),
        ("11", "0", "-0.00", "DUPLICATE"),
        (
            "11",
            "123456789012345678901234567890123456789",
            "123456789012345678901234567890123456789.0",
            "DUPLICATE",
        ),
        ("13", "01", "1", "DISTINCT"),
        ("13", "1", "1.0", "DISTINCT"),
        ("11", "1", "未知", "UNVERIFIED"),
        ("11", "1", "1e9999", "UNVERIFIED"),
    ],
)
def test_metric_review_uses_actual_fixed_condition_parameter_identity(
    field, before, after, expected
):
    """
    根据实际列类型比较固定条件，十进制精度保持准确，字符编码保持原始值。
    """
    formal = ExistingMetric(
        name="金额",
        meaning="",
        usage="",
        rule="SUM(ledger.amount)",
        fields=list(dict.fromkeys(["11", field])),
        metricRules={
            "dateMode": "NONE",
            "unitMode": "NONE",
            "fixedFilters": [{"fieldId": field, "value": before}],
        },
    )
    candidate = formal.model_copy(deep=True)
    candidate.metricRules.fixedFilters[0].value = after
    result = review_metrics(
        MetricReviewInput(
            proposals=[review_definition(candidate)],
            confirmed=[review_definition(formal)],
            previous=[],
            complete=True,
        )
    )
    assert result.decisions == [expected]


def test_metric_review_rejects_a_fixed_filter_also_required_from_the_question():
    """
    同一字段既固定又要求用户补充时，即使两份定义完全相同也不能证明重复。
    """
    metric = ExistingMetric(
        name="入账金额",
        meaning="",
        usage="",
        rule="SUM(ledger.amount)",
        fields=["11", "13"],
        metricRules={
            "dateMode": "NONE",
            "unitMode": "NONE",
            "fixedFilters": [{"fieldId": "13", "value": "01"}],
            "requiredFilterFieldIds": ["13"],
        },
    )
    item = review_definition(metric)
    receipt = review_metrics(
        MetricReviewInput(proposals=[item], confirmed=[item], previous=[], complete=True)
    )
    assert receipt.decisions == ["UNVERIFIED"]


def test_metric_review_normalizes_numeric_formula_constants_and_absent_modes():
    """
    明确无日期和单位约束的空值具有相同语义，数值常量保留精确的实际参数身份。
    """
    rule = {
        "operator": "MULTIPLY",
        "arguments": [
            {"operator": "SUM", "arguments": [{"operator": "COLUMN", "value": "ledger.amount"}]},
            {"operator": "NUMBER", "value": "1.0"},
        ],
    }
    formal = ExistingMetric(
        name="金额",
        meaning="",
        usage="",
        rule=json.dumps(rule),
        fields=["11"],
        metricRules={"dateMode": "NONE", "unitMode": "FIXED", "unit": "元", "fixedFilters": []},
    )
    candidate = formal.model_copy(deep=True)
    candidate.metricRules.dateFieldId = " "
    candidate.metricRules.unitFieldId = " "
    rule["arguments"][1]["value"] = "1"
    candidate.rule = json.dumps(rule)
    result = review_metrics(
        MetricReviewInput(
            proposals=[review_definition(candidate)],
            confirmed=[review_definition(formal)],
            previous=[],
            complete=True,
        )
    )
    assert result.decisions == ["DUPLICATE"]
    # 简单旧公式明确无单位时，历史空白附属字段不构成不同口径。
    formal.rule = candidate.rule = "SUM(ledger.amount)"
    formal.metricRules.unitMode = candidate.metricRules.unitMode = "NONE"
    formal.metricRules.unit = None
    candidate.metricRules.unit = " "
    assert metric_signature(review_definition(formal)) == metric_signature(
        review_definition(candidate)
    )


@pytest.mark.parametrize(
    ("field", "first", "second", "expected"),
    [("11", "1.0", "1", "DUPLICATE"), ("13", "01", "1", "DISTINCT")],
)
def test_metric_review_uses_typed_conditional_formula_literals(field, first, second, expected):
    """
    条件聚合中的字面量同样按实际条件字段类型判重，禁止改写原始文本编码。
    """
    label = "ledger.amount" if field == "11" else "ledger.state"
    tree = {
        "operator": "COUNT_DISTINCT",
        "arguments": [
            {
                "operator": "WHEN_EQUAL",
                "arguments": [
                    {"operator": "COLUMN", "value": label},
                    {"operator": "LITERAL", "value": first},
                    {"operator": "COLUMN", "value": "ledger.entry_type"},
                ],
            }
        ],
    }
    formal = ExistingMetric(
        name="条件记录数",
        meaning="",
        usage="",
        rule=json.dumps(tree),
        fields=[field, "14"],
        metricRules={"dateMode": "NONE", "unitMode": "FIXED", "unit": "件", "fixedFilters": []},
    )
    candidate = formal.model_copy(deep=True)
    tree["arguments"][0]["arguments"][1]["value"] = second
    candidate.rule = json.dumps(tree)
    result = review_metrics(
        MetricReviewInput(
            proposals=[review_definition(candidate)],
            confirmed=[review_definition(formal)],
            previous=[],
            complete=True,
        )
    )
    assert result.decisions == [expected]


@pytest.mark.parametrize("cropped", [False, True])
def test_discovery_reuses_same_calculation_with_additional_evidence(cropped):
    """
    模型参考存在或被预算裁剪时均保留候选，由落库前的正式核对裁定是否复用。
    """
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
                "existingMetrics": [formal | {"meaning": "长说明" * 10000}]
                if cropped
                else [formal],
            },
        }
    )
    state = prepare({"context": context})
    assert bool(json.loads(state["prompt"])["scope"]["existingMetrics"]) is not cropped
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
        "已结算净额",
        "未结算金额",
    ]
    receipt = review_metrics(
        MetricReviewInput(
            proposals=[
                review_definition(Candidate.model_validate(item)) for item in (proposal, distinct)
            ],
            confirmed=[review_definition(ExistingMetric.model_validate(formal))],
            previous=[],
            complete=True,
        )
    )
    assert receipt.decisions == ["DUPLICATE", "DISTINCT"]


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


@pytest.mark.parametrize("anchor", ["10", "20"])
def test_complete_catalog_key_survives_an_empty_relation_response(anchor):
    """
    两端发起发现均能找回同一条复合外键；无关、残缺以及重名字段不能造出关联。
    """

    def table(identity, name, columns, keys):
        """
        两套业务对象故意共用列名，使按字段名猜关系的实现无法通过。
        """
        return {
            "id": identity,
            "name": name,
            "fields": [
                {"id": i, "name": label, "type": "int", "comment": None, "primary": False}
                for i, label in columns
            ],
            "foreignKeys": keys,
        }

    pairs = [{"left": "1", "right": "3"}, {"left": "2", "right": "4"}]
    scope = {
        "kind": "RELATION",
        "anchor": anchor,
        "tables": [
            table("10", "lab.visit", [("1", "region"), ("2", "site")], [pairs, pairs]),
            table("20", "lab.station", [("3", "region"), ("4", "id")], []),
            table("30", "hr.visit", [("5", "site")], [[{"left": "5", "right": "99"}]]),
        ],
    }
    context = SourceContext(
        objectName="lab.visit",
        sourceComment=None,
        columns=[],
        contentPaths=[],
        notes=[
            {"id": "21", "body": "站点记录仅限新年度生效，起始日为2026-01-01。", "attachments": []}
        ],
        discovery=scope,
    )
    state = prepare({"context": context})
    state["discovered"] = DiscoveryAnswer(candidates=[])
    state["call"] = CallReceipt(
        revision_id="1",
        model_name="fixture",
        provider_call_id=None,
        elapsed_ms=1,
        input_tokens=1,
        output_tokens=1,
    )
    candidates = validate_answer(state)["result"].candidates
    assert len(candidates) == 1
    assert [pair.model_dump() for pair in candidates[0].pairs] == pairs
    assert not candidates[0].evidence and candidates[0].relationWindow is None
    # 方向反转的完整建议已具备全部字段，不再追加第二项。
    state["discovered"] = DiscoveryAnswer(
        candidates=[
            Candidate(
                name="已有建议",
                meaning="站点记录",
                rule="关联",
                usage="",
                pairs=[{"left": p["right"], "right": p["left"]} for p in pairs],
                fields=[],
                citations=[],
            )
        ]
    )
    assert [x.name for x in validate_answer(state)["result"].candidates] == ["已有建议"]

    # 真实的键和现有引用不能替额外推测的状态、数量关系与使用限制背书。
    proposal = state["discovered"].candidates[0].model_dump()
    proposal.update(
        citations=["E1"],
        meaning="可查询该站的复核结论。",
        rule="一对一且只能有一个负责人",
        usage="可用于所有审核场景。",
    )
    annotated = validate_answer({**state, "discovered": DiscoveryAnswer(candidates=[proposal])})[
        "result"
    ].candidates
    assert len(annotated) == 1
    assert annotated[0].meaning == candidates[0].meaning
    assert annotated[0].rule == candidates[0].rule
    assert not annotated[0].usage

    # 物理外键无法证明业务日期。虚构出处或无出处的窗口不能跟随真实键进入审核。
    for citations in ([], ["E99"], ["E1", "E99"]):
        # 结构依旧有效，只有缺少依据的模型扩展需要舍弃。
        proposal = state["discovered"].candidates[0].model_dump()
        proposal["citations"] = citations
        proposal["relationWindow"] = {"mode": "DATE_RANGE", "validFrom": "2026-01-01"}
        proposal["usage"] = "仅限新年度生效"
        state["discovered"] = DiscoveryAnswer(candidates=[proposal])
        restored = validate_answer(state)["result"].candidates
        assert len(restored) == 1
        assert restored[0].relationWindow is None and not restored[0].usage
        assert [pair.model_dump() for pair in restored[0].pairs] == pairs

    # 所有资料都可回读时才保留建议的适用期和引用，并且不额外重复相同的外键。
    proposal["citations"] = ["E1"]
    state["discovered"] = DiscoveryAnswer(candidates=[proposal])
    supported = validate_answer(state)["result"].candidates
    assert len(supported) == 1
    assert supported[0].relationWindow.validFrom == "2026-01-01"
    assert [ref.noteId for ref in supported[0].evidence] == ["21"]

    # 即使资料编号有效，也不能把资料中不存在的截止日写入真实关联。
    proposal["relationWindow"]["validThrough"] = "2027-12-31"
    state["discovered"] = DiscoveryAnswer(candidates=[proposal])
    rejected = validate_answer(state)["result"].candidates
    assert len(rejected) == 1
    assert rejected[0].relationWindow is None and not rejected[0].usage
    assert [pair.model_dump() for pair in rejected[0].pairs] == pairs


@pytest.mark.parametrize(
    ("window", "expected"),
    [
        ({"mode": "DATE_RANGE", "validFrom": "2024-02-29", "validThrough": "2026-01-02"}, True),
        ({"mode": "DATE_RANGE", "validThrough": "2026-01-02"}, True),
        ({"mode": "DATE_RANGE", "validFrom": "2026-01-02", "validThrough": "2024-02-29"}, False),
        ({"mode": "DATE_RANGE", "validFrom": "2025-02-29"}, False),
        ({"mode": "DATE_RANGE", "validThrough": "2026-12-31"}, False),
        ({"mode": "DATE_RANGE"}, False),
        ({"mode": "NONE", "validThrough": "2026-01-02"}, False),
        ({"mode": "NONE"}, False),
    ],
)
def test_relation_dates_require_valid_endpoints_in_cited_excerpts(window, expected):
    """
    核对闰日、不同日期写法和单边窗口。未引用的原文不能为另一条候选补证。
    """
    candidate = Candidate(
        name="设备与测点",
        meaning="按设备编号关联",
        rule="设备编号相同",
        usage="",
        fields=[],
        pairs=[{"left": "12", "right": "23"}],
        citations=["E1"],
        relationWindow=window,
    )
    excerpts = {
        "E1": "有效期为2024年2月29日至2026/1/2。误录日期2025-02-29。",
        "E2": "另一套设备截至2026-12-31。",
    }
    assert supported_relation(candidate, excerpts) is expected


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
    """
    长注释不挤掉整张发起表，跨表外键不能漏列，规则字段须在可见范围。
    """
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


@pytest.mark.parametrize("rank", [40, 41])
def test_formal_metric_review_across_reference_sample_boundary(rank):
    """
    确认指标处于第 40、41 项时，正式逐批回执仍能识别完全相同的口径。
    """
    metric = ExistingMetric(
        name="合成指标",
        meaning="",
        usage="",
        rule="SUM(ledger.amount)",
        fields=["11"],
        metricRules={"dateMode": "NONE", "fixedFilters": [], "unitMode": "FIXED", "unit": "元"},
    )
    proposal = review_definition(metric)
    different = proposal.model_copy(update={"rule": "COUNT(DISTINCT ledger.amount)"})
    confirmed = [different] * 41
    confirmed[rank - 1] = proposal
    decisions = []
    for start in (0, 40):
        # 上一页结果由 Python 累积，不能将首批无匹配当作全范围唯一。
        decisions = review_metrics(
            MetricReviewInput(
                proposals=[proposal, different],
                confirmed=confirmed[start : start + 40],
                previous=decisions,
                complete=True,
            )
        ).decisions
    assert decisions == ["DUPLICATE", "DUPLICATE"]


def test_formal_metric_review_binds_qualified_names_and_structured_formula():
    """
    同一稳定字段上的旧公式与结构化公式可复用，同名不同字段以及不同计算保持独立。
    """
    formal = review_definition(
        ExistingMetric(
            name="合成指标",
            meaning="",
            usage="",
            rule="SUM(ledger.amount)",
            fields=["11"],
            metricRules={"dateMode": "NONE", "fixedFilters": [], "unitMode": "FIXED", "unit": "元"},
        )
    )
    qualified = formal.model_copy(
        update={
            "structures": [
                formal.structures[0].model_copy(update={"label": "finance.ledger.amount"})
            ]
        }
    )
    tree = qualified.model_copy(
        update={
            "rule": json.dumps(
                {
                    "operator": "SUM",
                    "arguments": [{"operator": "COLUMN", "value": "finance.ledger.amount"}],
                }
            )
        }
    )
    distinct = qualified.model_copy(
        update={
            "fields": ["21"],
            "structures": [qualified.structures[0].model_copy(update={"fieldId": "21"})],
        }
    )
    assert review_metrics(
        MetricReviewInput(
            proposals=[tree, distinct], confirmed=[qualified], previous=[], complete=True
        )
    ).decisions == ["DUPLICATE", "DISTINCT"]


def test_legacy_ratio_does_not_merge_with_different_execution_semantics():
    """
    旧公式的聚合除法有固定舍入规则，不能用任意未声明舍入的运算树冒充相同口径。
    """
    formal = review_definition(
        ExistingMetric(
            name="比值",
            meaning="",
            usage="",
            rule="SUM(ledger.amount)/COUNT(DISTINCT ledger.entry_type)",
            fields=["11", "14"],
            metricRules={
                "dateMode": "NONE",
                "fixedFilters": [],
                "unitMode": "FIXED",
                "unit": "元/项",
            },
        )
    )
    structured = formal.model_copy(
        update={
            "rule": json.dumps(
                {
                    "operator": "DIVIDE",
                    "arguments": [
                        {
                            "operator": "SUM",
                            "arguments": [{"operator": "COLUMN", "value": "ledger.amount"}],
                        },
                        {
                            "operator": "COUNT_DISTINCT",
                            "arguments": [{"operator": "COLUMN", "value": "ledger.entry_type"}],
                        },
                    ],
                }
            )
        }
    )
    assert review_metrics(
        MetricReviewInput(proposals=[structured], confirmed=[formal], previous=[], complete=True)
    ).decisions == ["DISTINCT"]


def test_metric_review_incomplete_scope_and_later_match():
    """
    无法核全授权范围及候选自身缺少核心约束均保留待核实，后续实际命中可以证明重复。
    """
    formal = review_definition(
        ExistingMetric(
            name="合成指标",
            meaning="",
            usage="",
            rule="SUM(ledger.amount)",
            fields=["11"],
            metricRules={"dateMode": "NONE", "fixedFilters": [], "unitMode": "NONE"},
        )
    )
    incomplete = formal.model_copy(update={"metricRules": None})
    distinct = review_metrics(
        MetricReviewInput(proposals=[formal, incomplete], confirmed=[], previous=[], complete=True)
    )
    assert distinct.decisions == ["DISTINCT", "UNVERIFIED"]
    missing = review_metrics(
        MetricReviewInput(proposals=[formal, incomplete], confirmed=[], previous=[], complete=False)
    )
    assert missing.decisions == ["UNVERIFIED", "UNVERIFIED"]
    found = review_metrics(
        MetricReviewInput(
            proposals=[formal, incomplete],
            confirmed=[formal],
            previous=missing.decisions,
            complete=True,
        )
    )
    assert found.decisions == ["DUPLICATE", "UNVERIFIED"]


def test_metric_review_http_contract_is_independent_of_model_queue():
    """
    实际认证入口使用同一类型化判重接口，非法前页回执不能成为业务结论。
    """
    from fastapi import FastAPI
    from fastapi.testclient import TestClient

    from dataocean_ai.governance import queue

    app = FastAPI()
    app.include_router(queue.router)
    app.dependency_overrides[queue.verify_java] = lambda: None
    formal = review_definition(
        ExistingMetric(
            name="合成指标",
            meaning="",
            usage="",
            rule="SUM(ledger.amount)",
            fields=["11"],
            metricRules={"dateMode": "NONE", "fixedFilters": [], "unitMode": "NONE"},
        )
    )
    body = MetricReviewInput(
        proposals=[formal], confirmed=[formal], previous=[], complete=True
    ).model_dump(mode="json")
    with TestClient(app) as client:
        result = client.post("/internal/v1/tasks/governance/metric-review", json=body)
        assert result.status_code == 200 and result.json() == {
            "decisions": ["DUPLICATE"],
            "matches": [[0]],
        }
        body["previous"] = ["DISTINCT", "DISTINCT"]
        assert (
            client.post("/internal/v1/tasks/governance/metric-review", json=body).status_code == 422
        )


def test_relations_require_a_real_join_in_the_cited_passage():
    """
    两张表分别列举同名属性不等于存在关联；只有明确映射当前字段对的同一段资料可补充关系。
    """
    from dataocean_ai.governance.discovery import DiscoveryScope, relation_candidates

    tables = []
    for i, name in enumerate(("warehouse", "telemetry", "profile"), 1):
        # 三张无外键表故意共用同名编码列。
        tables.append(
            dict(
                id=str(i),
                name=name,
                foreignKeys=[],
                fields=[
                    dict(id=str(10 * i), name="code", type="varchar", primary=False, comment=None)
                ],
            )
        )
    scope = DiscoveryScope(anchor="1", kind="RELATION", tables=tables)
    candidate = Candidate(
        name="编码关联",
        meaning="测试",
        rule="等值",
        usage="",
        fields=[],
        pairs=[dict(left="10", right="20")],
        citations=["E1"],
    )
    # 相同编码、旁表关系和否定陈述均不能单独支持连接。
    for text in (
        "warehouse.code 表示区域，telemetry.code 记录区域。",
        "按编号关联 telemetry.code 和 profile.code。",
        "warehouse.code 不可关联 telemetry.code。",
    ):
        assert not relation_candidates(scope, [candidate], {"E1": text})
    # 资料支持真实等式，不支持模型另行添加的业务用途。
    proven = "warehouse.code = telemetry.code"
    accepted = relation_candidates(scope, [candidate], {"E1": proven})
    assert len(accepted) == 1 and accepted[0].pairs == candidate.pairs
    assert accepted[0].rule == proven and "测试" not in accepted[0].meaning
    assert not relation_candidates(scope, [candidate], {"E1": "禁止使用 " + proven})
    assert not relation_candidates(scope, [candidate], {"E1": "不能按 " + proven + " 关联"})
    assert not relation_candidates(scope, [candidate], {"E1": "Do not join on " + proven})
    assert not relation_candidates(scope, [candidate], {"E1": "不建议使用 " + proven})
    # 引用中的否定词不能从用途说明中截去。肯定的独立声明则应按原文保留。
    annotated = candidate.model_copy(update={"usage": "用于归档"})
    rejected = relation_candidates(scope, [annotated], {"E1": proven + "。禁止用于归档。"})
    assert len(rejected) == 1 and not rejected[0].usage
    clear = relation_candidates(scope, [annotated], {"E1": proven + "。适用范围：用于归档。"})
    assert len(clear) == 1 and clear[0].usage == annotated.usage
    other = candidate.model_copy(deep=True)
    other.pairs[0].left = "30"
    assert not relation_candidates(scope, [other], {"E1": "profile.code = telemetry.code"})


def test_discovery_material_cannot_mix_independent_technical_subjects():
    """
    仅提到另一张表的原件不能参与本表指标生成。无技术标识的共用材料和明确的跨表定义仍可用。
    """
    from dataocean_ai.governance.table_description import source_sections

    tables = [
        dict(id=str(i), name=name, fields=[], foreignKeys=[])
        for i, name in enumerate(("event", "cost_event"), 1)
    ]
    context = SourceContext(
        objectName="event",
        sourceComment=None,
        columns=[],
        contentPaths=[],
        notes=[],
        discovery=dict(kind="METRIC", anchor="1", tables=tables),
    )
    assert not source_sections("cost_event.value：按时段汇总成本", context)
    for raw in ("共同说明", "event.key 关联 cost_event.key", "event.value：实际合计"):
        # 保留原件字节来源，不拼接或改写证据。
        assert source_sections(raw, context) == [(0, raw)]


def test_neighbors_and_snapshot_candidates():
    """
    名录排在无关表前，复合身份中的日期只形成时点候选。
    """
    from dataocean_ai.governance.discovery import DiscoveryScope, grain_evidence, related_tables

    def table(n):
        """
        使用跨对象唯一的结构编号。
        """
        return dict(
            id=n,
            name=n,
            fields=[dict(id=n, type="int", name=n, primary=True, comment=None)],
            foreignKeys=[],
        )

    current = table("1")
    current["fields"].append(dict(id="4", name="day", type="date", primary=True, comment=None))
    current["foreignKeys"] = [[dict(left="1", right="3")]]
    scope = DiscoveryScope(kind="METRIC", anchor="1", tables=[table("2"), current, table("3")])
    ordered = related_tables(scope)
    assert [t.id for t in ordered] == ["1", "3", "2"]
    proof = grain_evidence([t.model_dump() for t in ordered])
    assert proof[0]["timeInIdentity"]
    assert proof[0]["links"] == [{"target": "3", "columns": ["1"], "role": "referenceCandidate"}]
