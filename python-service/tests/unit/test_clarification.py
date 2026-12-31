"""
多次澄清只处理本次差量，覆盖原问缺值、名单和跨轮用户更正。
"""

from dataocean_ai.query.clarification import accumulate, annotate, prepare_answer
from dataocean_ai.query.contracts import ContextJob, Intent, RequestedTerm


def context(snapshot, answers, text, prompt="请补充要查询的站点。"):
    """
    测试使用冻结模型引用，不发起外部模型请求。
    """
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
    """
    答复模型仅输出最新一项。
    """
    term = RequestedTerm(phrase=text, value=text, mode="INCLUDE", action="APPEND", through=text)
    return Intent(
        retrievalQuery=text, conditions=[term], ambiguous=False, resolvesClarification=True
    )


def test_confirm_all_only_releases_the_single_unresolved_scope():
    """
    只接受本轮实际追问的全量答复，其他条件和含排除的长答均不得被宽化。
    """
    prompt = "请确认是统计当前数据源的全部记录，还是限定在某个具体范围？"
    text = "全省站点运费合计"
    original = Intent(
        retrievalQuery=text,
        goal={"measure": "运费", "whole": "全省站点"},
        conditions=[{"phrase": text, "value": "全省站点", "mode": "INCLUDE"}],
    )
    question = "统计当前数据源的全部记录。"
    job = context(original, [], question, prompt).model_copy(update={"originalQuestion": text})
    reply = Intent(retrievalQuery=question, ambiguous=True, ambiguity="SCOPE", conditions=[])
    result = accumulate(job, reply)
    assert result.resolvesClarification and not result.ambiguous
    assert result.conditions == [] and result.goal.measure == "运费" and not result.goal.whole
    # 原话追加限制或提示问题不一致时沿用原有保护。
    for update in ({"question": "全部记录，排除北站"}, {"clarification": "请指定运费口径。"}):
        assert accumulate(job.model_copy(update=update), reply).conditions


def test_confirmed_object_names_replace_count_placeholder():
    """
    只有收到完整、不同且全部来自用户答复的名称后，才能移除原来的数量占位。
    """
    prompt = "请列出要统计的对象名称，或确认是否统计当前范围内的全部对象。"
    text = "统计两个站点的运费"
    initial = Intent(
        retrievalQuery=text,
        goal={"measure": "运费"},
        conditions=[{"phrase": text, "value": "两个站点", "mode": "INCLUDE"}],
    )
    job = context(initial, [], "东站、北站", prompt).model_copy(update={"originalQuestion": text})
    reply = Intent(
        retrievalQuery=job.question,
        ambiguous=False,
        resolvesClarification=True,
        conditions=[
            {"phrase": job.question, "mode": "INCLUDE", "action": "APPEND", "value": value}
            for value in ("东站", "北站")
        ],
    )
    result = accumulate(job, reply)
    assert result.goal.memberCount == 2
    assert [term.value for term in result.conditions] == ["东站", "北站"]
    assert not accumulate(job, response("东站")).resolvesClarification
    # 全量说明后紧接完整名单时，模型可能先输出一项无值的移除。不得删除真实排除项。
    statement = "按全部站点汇总，包括东站、北站"
    clear = RequestedTerm(phrase=statement, field="站点", action="REMOVE", through="按全部站点")
    members = [
        term.model_copy(update={"field": "站点", "phrase": statement}) for term in reply.conditions
    ]
    expanded = job.model_copy(update={"question": statement})
    result = accumulate(expanded, reply.model_copy(update={"conditions": [clear, *members]}))
    assert result.goal.memberCount == 2
    assert [term.value for term in result.conditions] == ["东站", "北站"]
    removed = clear.model_copy(update={"value": "北站"})
    blocked = accumulate(expanded, reply.model_copy(update={"conditions": [removed, *members]}))
    assert any(term.action == "REMOVE" for term in blocked.conditions)
    # 全量修饰语偶尔被当作独立成员，不能把它算入下文已经完整给出的名单。
    coverage = clear.model_copy(
        update={"action": "REPLACE", "mode": "INCLUDE", "value": "全部", "through": "按全部"}
    )
    duplicate = reply.model_copy(update={"conditions": [coverage, *members]})
    exact = accumulate(expanded, duplicate)
    assert exact.resolvesClarification and not exact.ambiguous
    assert [term.value for term in exact.conditions] == ["东站", "北站"]
    # 相同字样若没有修饰本轮维度，不能将其作为量词剔除。
    other = expanded.model_copy(update={"question": "按全部线路汇总，包括东站、北站"})
    assert not accumulate(other, duplicate).goal.memberCount


def test_later_answer_does_not_restore_missing_dimension():
    """
    第一次给筛选，第二次给指标。恢复后不能复活缺项。
    """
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
    """
    累计成员去重，已满足数量的条件不能再次追问。
    """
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


def test_filter_reply_cannot_reclassify_frozen_measure():
    """
    补充筛选时模型复述的运算、分组及权重均不得覆盖之前已核验的目标。
    """
    original = Intent(
        retrievalQuery="实收运费",
        goal={"measure": "实收运费", "answer": {"mode": "DATA", "calculations": []}},
        conditions=[],
        ambiguous=True,
        ambiguity="SCOPE",
    )
    reply = Intent(
        retrievalQuery="东站实收运费",
        goal={
            "measure": "实收运费",
            "dimension": "站点",
            "weight": "元",
            "answer": {
                "mode": "DATA",
                "calculations": ["AVERAGE"],
                "requirement": {
                    "kind": "WEIGHTED",
                    "expression": "实收运费",
                    "numerator": "UNKNOWN",
                    "denominator": "",
                    "unit": "元",
                },
            },
        },
        conditions=[
            {"phrase": "站点等于东站", "field": "站点", "value": "东站", "mode": "INCLUDE"}
        ],
        ambiguous=False,
        resolvesClarification=True,
    )
    final = accumulate(context(original, [], "站点等于东站"), reply)
    assert final.goal == original.goal
    assert not final.ambiguous


def test_new_measure_requires_actual_answer_evidence():
    """
    首次补齐缺失的统计目标，与补充条件中的模型臆测分开处理。
    """
    original = Intent(retrievalQuery="查询", ambiguous=True, ambiguity="METRIC")
    reply = Intent(
        retrievalQuery="实收金额",
        goal={"measure": "实收金额"},
        ambiguous=False,
        resolvesClarification=True,
    )
    assert accumulate(context(original, [], "实收金额"), reply).goal.measure == "实收金额"
    assert accumulate(context(original, [], "东站"), reply).goal is None


def test_clarification_accepts_explicit_new_operation_only():
    """
    用户补充明确运算时才接纳新目标说明，单纯值域过滤不改运算。
    """
    original = Intent(
        retrievalQuery="运费", goal={"measure": "运费"}, ambiguous=True, ambiguity="METRIC"
    )
    reply = Intent(
        retrievalQuery="按件数加权的运费",
        ambiguous=False,
        resolvesClarification=True,
        goal={
            "measure": "运费",
            "weight": "件数",
            "answer": {
                "mode": "DATA",
                "calculations": ["AVERAGE"],
                "requirement": {
                    "kind": "WEIGHTED",
                    "expression": "按件数加权",
                    "numerator": "UNKNOWN",
                    "denominator": "",
                    "unit": "元",
                },
            },
        },
    )
    final = accumulate(context(original, [], "按件数加权的运费", "请明确统计方法。"), reply)
    assert final.goal.weight == "件数"
    assert final.goal.answer.requirement.kind == "WEIGHTED"
