"""
验证正文入口使用独立调用记账，并保护模型配置和内部正文。
"""

import json
from unittest.mock import AsyncMock

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from pydantic import ValidationError

from dataocean_ai.adapters import model_receipts
from dataocean_ai.knowledge import draft_generation


@pytest.mark.parametrize(
    ("feedback", "usage"),
    [(False, ("KNOWLEDGE", "document-write")), (True, ("FEEDBACK", "feedback-chapter-revision"))],
)
@pytest.mark.parametrize("invented", [False, True])
def test_draft_binds_receipt_to_actual_task_and_revision(monkeypatch, feedback, usage, invented):
    """
    原章节只作比对资料，出站调用绑定正文模型与实际任务。
    """
    app = FastAPI()
    app.include_router(draft_generation.router)
    app.dependency_overrides[draft_generation.verify_java] = lambda: None
    change = {"sectionIndex": 0, "title": "库存范围", "body": "当前可用数量。", "basis": [1]}

    async def result(config, system, data, schema):
        """
        核对实际出站身份、确认修订和输出契约。
        """
        assert model_receipts._scope.get() == model_receipts.CallScope(*usage, "201")
        assert config.revision_id == "61"
        assert "零起始序号" in system
        assert ("只允许建议替换" in system) == feedback
        assert "单测密钥" not in data
        actual = json.loads(data)
        assert actual["original"] == [
            {"sectionIndex": 0, "title": "人工说明", "body": "手工正文。"}
        ]
        assert actual["brief"]["facts"][0]["fact"]["revisionId"] == "31"
        # 合法的章节编号也可能引用不支持的说法。
        proposed = change
        if invented:
            proposed = {**change, "title": "全局唯一", "body": "全局唯一，重复插入自动去重。"}
        return schema.model_validate({"changes": [proposed]}), None

    generate = AsyncMock(side_effect=result)
    monkeypatch.setattr(draft_generation, "generate", generate)
    job = {
        "taskId": "201",
        "feedbackChapter": feedback,
        "model": {
            "revisionId": "61",
            "protocol": "OPENAI_CHAT_COMPLETIONS",
            "endpoint": "https://fixture.invalid/v1",
            "modelName": "fixture",
            "timeoutSeconds": 12,
            "apiKey": "单测密钥",
        },
        "brief": {
            "title": "库存说明",
            "purpose": "当前库存",
            "questions": [],
            "exclusions": [],
            "gaps": [],
            "facts": [
                {
                    "number": 1,
                    "selected": True,
                    "fact": {
                        "target": {"objectId": "3", "kind": "TABLE", "targetId": "3"},
                        "revisionId": "31",
                        "label": "inventory",
                        "content": {"businessName": "库存范围", "purpose": "当前可用数量。"},
                        "dependencies": [],
                    },
                }
            ],
        },
        "original": [{"title": "人工说明", "body": "手工正文。"}],
    }
    with TestClient(app) as client:
        # 经过真正的内部 HTTP 处理器核对异常不会泄露凭据。
        path = "/internal/v1/knowledge/document-drafts"
        response = client.post(path, json=job)
        invalid = client.post(path, json={**job, "taskId": "0"})
        if feedback:
            # 单章范围不能在提交正文时扩大为多章。
            cross_chapter = client.post(path, json={**job, "original": job["original"] * 2})
            assert cross_chapter.status_code == 422
    assert response.status_code == 200
    if invented:
        # 任何修订均不能将支持范围扩大到原材料没有提及的规则。
        assert "全局唯一" not in response.text and "自动去重" not in response.text
        assert "当前可用数量" in response.text
    else:
        # 原本已经有完整依据的建议保留原来的具体文本。
        assert response.json() == {"changes": [change]}
    assert invalid.status_code == 422
    assert "单测密钥" not in invalid.text
    generate.assert_awaited_once()


def test_human_notes_cannot_introduce_claims_into_confirmed_sections():
    """
    修订有效不能代替正文核实，只有当前主动事实能决定正式内容。
    """
    app = FastAPI()
    app.include_router(draft_generation.router)
    app.dependency_overrides[draft_generation.verify_java] = lambda: None
    brief = measurement_brief("METRIC", {"name": "仪表", "meaning": "保留停机记录"})
    original = {"title": "仪表", "body": "排除停机记录", "editorNote": "内部说明"}
    job = {"original": original, "facts": [item.model_dump() for item in brief.facts]}
    route = "/internal/v1/knowledge/chapter-review"
    with TestClient(app) as client:
        # 空任务、数量越界以及额外字段均须返回同一受控错误。
        for invalid in ([], [job] * 13, [{**job, "unknown": "内部说明"}]):
            response = client.post(route, json=invalid)
            assert response.status_code == 422
            assert response.json() == {"detail": "CHAPTER_REVIEW_INPUT_INVALID"}
        # 正反定义、正文私加同义词和未选择的依赖不能通过。
        actual = client.post(route, json=[job]).json()[0]
        assert actual == {
            "title": "仪表",
            "body": "保留停机记录",
            "consistent": False,
            "searchText": "仪表\n保留停机记录",
        }
        original["body"] = "保留停机记录"
        assert client.post(route, json=[job]).json()[0]["consistent"]
        original["body"] += "，也称故障停机"
        assert not client.post(route, json=[job]).json()[0]["consistent"]
        job["facts"][-1]["selected"] = False
        assert client.post(route, json=[job]).status_code == 422


def test_confirmed_terms_are_scoped_to_each_revision_and_ordinal():
    """
    主动字段和指标依赖使用同版编码、别名及单位声明，不借相邻章节或人工备注。
    """
    brief = measurement_brief("METRIC", {"name": "测点记录", "meaning": "按测点统计"})
    column = brief.facts[0].fact
    column.content = {
        "businessName": "仪器等级",
        "meaning": "核准等级",
        "queryAliases": "设备分级",
        "valueMappings": [
            {"code": "01", "meaning": "优", "queryAliases": "一级"},
            {"code": "02", "meaning": "合格"},
        ],
        "unitRequirement": "OPTIONAL",
        "usageRule": "不含临时数据",
    }
    original = draft_generation.OriginalSection(title="测点记录", body="按测点统计")
    review = draft_generation.ChapterReview(original=original, facts=brief.facts)
    before = draft_generation.chapter_review(review)
    assert "设备分级" not in before.body
    # 没有别名的编码保留原始身份和含义，不借用相邻成员的别名。
    assert "02　合格" in before.searchText and "02 的取值别名" not in before.searchText
    for token in ["设备分级", "01 的取值别名　一级", "单位要求　选填", "不含临时数据"]:
        # 实际检索输入保留明确限制，正文只展开主动依据。
        assert token in before.searchText
        assert token in draft_generation.confirmed_text(column, {})[1]
    column.revisionId = "42"
    column.content = {"meaning": "确认读数", "unitRequirement": "REQUIRED", "unit": "毫升"}
    after = draft_generation.chapter_review(review)
    assert "单位要求　必填" in after.searchText and "单位　毫升" in after.searchText
    assert "一级" not in after.searchText and "毫升" not in before.searchText


@pytest.mark.parametrize(
    "declaration",
    [
        {"unitRequirement": "未确认"},
        {"unitRequirement": "OPTIONAL", "queryAliases": "依赖术语" * 2049},
    ],
)
def test_review_refuses_unsupported_or_oversized_dependency_text(declaration):
    """
    不能丢弃未知声明或截断检索依赖后确认正文，接口也不得回显原始资料。
    """
    brief = measurement_brief("METRIC", {"name": "测点记录", "meaning": "按测点统计"})
    brief.facts[0].fact.content = {"meaning": "监测记录", **declaration}
    original = draft_generation.OriginalSection(title="测点记录", body="按测点统计")
    review = draft_generation.ChapterReview(original=original, facts=brief.facts)
    with pytest.raises(draft_generation.HTTPException) as failure:
        draft_generation.chapter_review(review)
    assert failure.value.status_code == 422
    assert failure.value.detail == "CHAPTER_FACTS_INCOMPLETE"


def test_fresh_draft_covers_twelve_roots_without_rewriting_updates():
    """
    以十二项主动依据和一项依赖重放缺引，新增节须能独立通过正式核对。
    """
    brief = measurement_brief("METRIC", {"name": "测点记录", "meaning": "按测点统计"})
    for number in range(6, 17):
        # 各确认项有独立身份，不能让模型正文或未选依赖代替。
        item = brief.facts[0].model_copy(deep=True)
        item.number = number
        item.selected = True
        item.fact.target.targetId = str(number)
        item.fact.content = {"meaning": f"第{number}测点"}
        brief.facts.append(item)
    proposal = proposed_section()
    proposal.changes[0].basis = list(range(5, 16))
    fresh = draft_generation.ground_changes(proposal, brief, create=True)
    assert [row.basis for row in fresh.changes] == [list(range(5, 16)), [16]]
    extra = fresh.changes[1]
    assert extra.body == "第16测点" and extra.sectionIndex is None
    review = draft_generation.ChapterReview(
        original=draft_generation.OriginalSection(title=extra.title, body=extra.body),
        facts=[brief.facts[-1]],
    )
    assert draft_generation.chapter_review(review).consistent
    # 局部更新不能自动补入未选择替换的章节，空回包也不能伪造成功。
    proposal.changes[0].sectionIndex = 0
    assert len(draft_generation.ground_changes(proposal, brief).changes) == 1
    empty = draft_generation.DraftResult(changes=[])
    assert not draft_generation.ground_changes(empty, brief, create=True).changes


def test_historical_grouping_language_does_not_create_aliases():
    """
    历史正文和编辑备注中的分组说法不能自动进入当前字段别名或检索内容。
    """
    brief = measurement_brief("METRIC", {"meaning": "按类目统计"})
    field = brief.facts[0]
    field.selected = True
    field.fact.content = {"businessName": "类目名称", "meaning": "商品归属分类"}
    original = draft_generation.OriginalSection(
        title="类目名称", body="商品类目、商品品类和各品类都表示类目名称。"
    )
    job = draft_generation.ChapterReview(original=original, facts=[field])
    before = draft_generation.chapter_review(job)
    assert not before.consistent and "商品品类" not in before.searchText
    # 仅模拟经人工裁定后形成的新修订，按组提问的表达仍不充当别名。
    field.fact.revisionId = "11"
    field.fact.content["queryAliases"] = "商品类目；商品品类"
    after = draft_generation.chapter_review(job)
    assert "商品类目；商品品类" in after.body and "各品类" not in after.searchText
    assert not after.consistent and before.searchText != after.searchText


@pytest.mark.parametrize("value", [True, 1.0, "1"])
@pytest.mark.parametrize("field", ["sectionIndex", "basis"])
def test_draft_cannot_coerce_chapter_or_governance_identity(field, value):
    """
    供应商回包必须使用整数编号，布尔值、小数或字符串不能静默指向另一节或另一项依据。
    """
    change = {"sectionIndex": 0, "title": "采样", "body": "记录采样地点", "basis": [1]}
    change[field] = [value] if field == "basis" else value
    with pytest.raises(ValidationError):
        # 还原紧凑编号前就拒绝不合规的 JSON 值。
        draft_generation.DraftResult.model_validate_json(json.dumps({"changes": [change]}))


def test_only_selected_roots_can_be_restored():
    """
    中间的自动依赖没有独立编号，不能通过越界引用冒充主动依据。
    """
    result = draft_generation.DraftResult(
        changes=[{"sectionIndex": None, "title": "时效", "body": "正式定义", "basis": [1, 3, 3]}]
    )
    restored = draft_generation.restore_numbers(result, [1, 2, 8])
    assert restored.changes[0].basis == [1, 8]
    with pytest.raises(draft_generation.ModelFailure):
        draft_generation.restore_numbers(result, [1, 2])


def measurement_brief(kind: str, definition: dict) -> draft_generation.Brief:
    """
    用不同表的同名测点和独立监测日构造获批范围。
    """
    facts = []
    columns = []
    for number, label in enumerate(["样本.测点", "设备.测点", "样本.监测日", "样本.质量码"], 1):
        # 依赖编号不能单独作为章节依据。
        target = {
            "kind": "COLUMN",
            "objectId": "8" if number == 2 else "7",
            "targetId": str(number),
        }
        columns.append(target)
        facts.append(
            {
                "number": number,
                "selected": False,
                "fact": {
                    "target": target,
                    "label": label,
                    "content": {"meaning": "已核对的测点资料"},
                    "dependencies": [],
                    "revisionId": "10",
                },
            }
        )
    facts.append(
        {
            "number": 5,
            "selected": True,
            "fact": {
                "target": {"kind": kind, "objectId": "7", "targetId": "99"},
                "revisionId": "15",
                "label": "已核对的监测范围",
                "content": definition,
                "dependencies": columns,
            },
        }
    )
    return draft_generation.Brief.model_validate(
        {
            "title": "环境监测",
            "purpose": "检查监测日适用范围",
            "questions": [],
            "exclusions": [],
            "gaps": ["所有历史记录均有效"],
            "facts": facts,
        }
    )


def proposed_section() -> draft_generation.DraftResult:
    """
    模拟格式正确、引用存在却扩大口径的模型提议。
    """
    return draft_generation.DraftResult(
        changes=[
            {
                "sectionIndex": None,
                "title": "任意统计",
                "body": "含全部未核验值，无时限。",
                "basis": [5],
            }
        ]
    )


def test_generated_section_respects_java_text_limits_without_cutting_facts():
    """
    补充平面字符占用两个 UTF-16 单元。标题可以缩写，超长的确认正文必须整节拒绝。
    """
    brief = measurement_brief("METRIC", {"name": "𠮷" * 60, "meaning": "按次核实"})
    section = draft_generation.ground_changes(proposed_section(), brief).changes[0]
    assert len(section.title.encode("utf-16-le")) <= 200
    assert "�" not in section.title
    assert section.body == "按次核实"

    # 单项长名称在展示标题缩写后仍须能被完整的治理原名召回。
    original = draft_generation.OriginalSection(title=section.title, body=section.body)
    review = draft_generation.ChapterReview(original=original, facts=brief.facts)
    checked = draft_generation.chapter_review(review)
    assert checked.consistent and "𠮷" * 60 in checked.searchText

    # 限制内的原文逐字保留，超过一个单元也不能裁掉末尾的业务约束。
    content = brief.facts[-1].fact.content
    content["meaning"] = "𠮷" * 3000
    assert (
        draft_generation.ground_changes(proposed_section(), brief).changes[0].body
        == content["meaning"]
    )
    content["meaning"] += "止"
    with pytest.raises(draft_generation.ModelFailure, match="MODEL_FORMAT"):
        draft_generation.ground_changes(proposed_section(), brief)


def test_exact_metric_scope_includes_confirmed_limits_and_preserves_string_codes():
    """
    不得省略固定筛选、时间、单位与必须先限定的维度。
    """
    brief = measurement_brief(
        "METRIC",
        {
            "meaning": "有效测量值合计",
            "metricRules": {
                "fixedFilters": [{"fieldId": "4", "value": "001"}],
                "dateMode": "BUSINESS_DAY",
                "dateFieldId": "3",
                "unitMode": "FIXED",
                "unit": "mg",
                "grain": "单个测点每天",
                "dimensionFieldIds": [],
                "requiredFilterFieldIds": ["1"],
            },
        },
    )
    section = draft_generation.ground_changes(proposed_section(), brief).changes[0]
    assert section.basis == [5]
    for required in (
        '样本.质量码 = "001"',
        "样本.监测日",
        "mg",
        "单个测点每天",
        "样本.测点",
        "仅整体汇总",
    ):
        assert required in section.body
    assert "设备.测点" not in section.body and "未核验值" not in section.body
    # 即使另一份获批事实刚好包含同编号字段，也不能跨越这条指标自身的依赖。
    brief.facts[-1].fact.dependencies.pop()
    with pytest.raises(draft_generation.ModelFailure):
        draft_generation.ground_changes(proposed_section(), brief)


def test_conflicting_metric_usage_cannot_be_rendered():
    """
    遗留确认说明和结构化单位有冲突时不能拼成一节正式依据。
    """
    brief = measurement_brief(
        "METRIC",
        {
            "meaning": "称量合计",
            "usage": "以千克为单位，包含全部阶段",
            "metricRules": {
                "unitMode": "FIXED",
                "unit": "克",
                "dateMode": "NONE",
                "fixedFilters": [{"fieldId": "4", "value": "01"}],
            },
        },
    )
    with pytest.raises(draft_generation.ModelFailure, match="MODEL_FORMAT"):
        # 必须在写入文档前停止，不能截去冲突的一侧。
        draft_generation.ground_changes(proposed_section(), brief)


def test_exact_relation_uses_direction_and_confirmed_window():
    """
    同名字段保留所属表，关系的生效范围不可从模型口述中推断。
    """
    brief = measurement_brief(
        "RELATION",
        {
            "rule": "多对一",
            "pairs": [{"left": "1", "right": "2"}],
            "relationWindow": {
                "mode": "DATE_RANGE",
                "validFrom": "2025-01-01",
                "validThrough": "2025-03-31",
            },
        },
    )
    section = draft_generation.ground_changes(proposed_section(), brief).changes[0]
    assert "样本.测点 → 设备.测点" in section.body
    assert "2025-01-01" in section.body and "2025-03-31" in section.body
    assert "无时限" not in section.body and "任意" not in section.title
