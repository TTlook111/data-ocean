"""多次澄清只处理本次差量，覆盖原问缺值、名单和跨轮用户更正。"""

from dataocean_ai.query.clarification import accumulate, annotate, prepare_answer
from dataocean_ai.query.contracts import ContextJob, Intent, RequestedTerm


def context(snapshot, answers, text, prompt="请补充要查询的站点。"):
    """测试使用冻结模型引用，不发起外部模型请求。"""
    return ContextJob(
        model={
            "protocol": "OPENAI_CHAT_COMPLETIONS",
            "modelName": "test",
            "endpoint": "local",
            "revisionId": "1",
        },
        workflowVersion=3,
        originalQuestion="统计指定站点的运费",
        question=text,
        clarification=prompt,
        prior={"answers": answers, "goal": snapshot.goal, "snapshot": snapshot},
    )


def response(text):
    """答复模型仅输出最新一项。"""
    term = RequestedTerm(phrase=text, value=text, mode="INCLUDE", action="APPEND", through=text)
    return Intent(
        retrievalQuery=text, conditions=[term], ambiguous=False, resolvesClarification=True
    )


def test_later_answer_does_not_restore_missing_dimension():
    """第一次给筛选，第二次给指标。恢复后不能复活缺项。"""
    original = Intent(
        retrievalQuery="运费",
        goal={"measure": "运费"},
        conditions=[{"phrase": "指定站点", "field": "站点", "mode": "INCLUDE"}],
        ambiguous=True,
        ambiguity="SCOPE",
    )
    first = context(original, [], "东站")
    assert annotate(original, first.originalQuestion).prompt == first.clarification
    result = accumulate(first, response("东站"))
    assert result.scopeReference == "站点"
    assert result.conditions[0].replyDimension == "站点"
    restored = Intent.model_validate_json(result.model_dump_json())
    second = context(restored, ["东站"], "实收运费", "哪项运费？")
    final = accumulate(
        second,
        Intent(
            retrievalQuery="实收运费",
            conditions=[],
            goal={"measure": "实收运费"},
            ambiguous=False,
            resolvesClarification=True,
        ),
    )
    assert final.conditions == result.conditions and final.goal.measure == "实收运费"
    assert not final.ambiguous and not final.prompt
    # 其他追问的答复不能挪作站点。
    unrelated = accumulate(context(original, [], "白班", "什么班次？"), response("白班"))
    assert unrelated.ambiguous
    assert not unrelated.conditions[-1].replyDimension and not unrelated.scopeReference
    assert not annotate(original, "其他问题").prompt
    assert not annotate(
        original.model_copy(update={"conditions": original.conditions * 2}), first.originalQuestion
    ).prompt


def test_complete_only_missing_members_and_keep_offsets():
    """累计成员去重，已满足数量的条件不能再次追问。"""
    original = Intent(
        retrievalQuery="运费",
        goal={"measure": "运费", "memberCount": 2},
        conditions=[],
        ambiguous=True,
        ambiguity="MEMBERS",
    )
    first = context(original, [], "甲", "请提供名单。")
    one = accumulate(
        first, response("甲").model_copy(update={"ambiguous": True, "resolvesClarification": False})
    )
    assert one.prompt.startswith("还差 1 个")
    assert prepare_answer(first).memberCount == 2
    repeated = context(one, ["甲"], "甲", one.prompt)
    assert prepare_answer(repeated).memberCount == 1
    assert prepare_answer(repeated).prior.snapshot is None
    two = accumulate(repeated, response("甲"))
    assert two.ambiguous and two.prompt == one.prompt
    final = accumulate(context(two, ["甲", "甲"], "乙", one.prompt), response("乙"))
    assert final.resolvesClarification and not final.ambiguous
    assert final.conditions[-1].through == "甲；甲；乙"
    assert not final.prompt
