"""
澄清只处理本次增量，原问及已回答的目标和条件均来自冻结回执。
"""

import re

from dataocean_ai.query.contracts import ContextJob, Intent, QueryGoal
from dataocean_ai.query.understanding import stated_numbers

# 只在本轮冻结的追问中接受名单或明确的全量答复，不能由用户原话自行触发。
LIST_SCOPE_PROMPT = "请列出要统计的对象名称，或确认是否统计当前范围内的全部对象。"
WHOLE_SCOPE_PROMPT = "请确认是统计当前数据源的全部记录，还是限定在某个具体范围？"
_COUNTED = re.compile(
    r"([一二两三四五六七八九十百\d]+)(?:个|条|家|所|种|项|组|台|位|座|份|支)([\u3400-\u9fff]{2,})"
)
_ALL_RECORDS = re.compile(
    r"\s*(?:请)?(?:统计|查询|按)?(?:当前|本)?(?:数据源|来源|授权范围|范围)?(?:内)?的?"
    r"(?:全部|所有)(?:数据|记录|对象)(?:统计|汇总|查询)?(?:[，,]不限定([\w]{2,20}))?[。.!！\s]*"
)


def counted_dimension(value: str | None) -> tuple[int, str] | None:
    """
    识别数量指代的规模与字段原词，是否指称当前维度仍需由发布事实核对。
    """
    match = _COUNTED.fullmatch(value or "")
    if match and (count := stated_numbers(match[1]).get(match[1], 0)) > 1:
        return count, match[2]
    return None


def scope_reply(job: ContextJob, previous: Intent, delta: Intent) -> Intent | None:
    """
    对单项范围追问，明确的全体或完整名单替代原来的未决指代。其他补答沿用增量核实。
    """
    if (
        job.clarification not in (LIST_SCOPE_PROMPT, WHOLE_SCOPE_PROMPT)
        or not job.prior
        or job.prior.answers
        or not previous.goal
        or previous.goal.link
        or previous.scopeReference
        or len(previous.conditions or []) != 1
    ):
        return None
    term = previous.conditions[0]
    if (
        not term.value
        or term.mode != "INCLUDE"
        or term.action
        or term.field
        or term.value not in term.phrase
        or term.phrase not in (job.originalQuestion or "")
    ):
        return None
    quantity = counted_dimension(term.value)
    if job.clarification == LIST_SCOPE_PROMPT:
        if not quantity:
            return None
    elif not previous.goal.whole or term.value not in previous.goal.whole:
        return None
    whole = _ALL_RECORDS.fullmatch(job.question)
    goal = previous.goal.model_copy(update={"whole": None, "memberCount": None})
    if whole and (not whole[1] or whole[1] in term.value):
        # 只有完整短答能清除这一项待解释的范围，含附带限制的回答不得扩张。
        return previous.model_copy(
            update={
                "goal": goal,
                "conditions": [],
                "ambiguous": False,
                "ambiguity": None,
                "prompt": None,
                "resolvesClarification": True,
            }
        )
    if not quantity or not delta.conditions:
        return None
    count, dimension = quantity
    members = delta.conditions
    head = members[0]
    # 只有量词紧邻本轮维度，且落在完整名单之前，才可能是模型重复提取的范围标记。
    label = re.search(r"(?:全部|所有)" + re.escape(dimension), job.question)
    if (
        len(members) == count + 1
        and label
        and head.field in (None, dimension)
        and head.through
        and job.question.startswith(head.through)
        and len(head.through) in (label.start() + 2, label.end())
        and (
            (head.action == "REMOVE" and not head.value and not head.mode)
            or (
                head.action in ("APPEND", "REPLACE")
                and head.mode == "INCLUDE"
                and head.value in (label[0][:2], label[0])
            )
        )
        and all(item.value and item.value in job.question[label.end() :] for item in members[1:])
        and not re.search(r"不含|排除|不要|去掉|不包括", job.question)
    ):
        # 原条件只是数量占位，明确列出的成员继续按相同的字段和取值规则核验。
        members = members[1:]
    if not all(
        item.value
        and item.mode == "INCLUDE"
        and item.action in ("APPEND", "REPLACE")
        and item.field in (None, dimension)
        and item.value in item.phrase
        and item.phrase in job.question
        and job.question.count(item.value) == 1
        for item in members
    ):
        return None
    # 名单的每个取值仍须通过同版列和原词绑定，仅计数相同不能决定筛选。
    complete = (
        delta.resolvesClarification is True
        and not delta.ambiguous
        and len({item.value for item in members}) == len(members) == count
    )
    return annotate(
        delta.model_copy(
            update={
                "goal": goal.model_copy(update={"memberCount": count}),
                "conditions": [
                    item.model_copy(update={"source": "SUPPLEMENT"}) for item in members
                ],
                "ambiguous": not complete,
                "ambiguity": None if complete else "MEMBERS",
                "resolvesClarification": True if complete else None,
            }
        ),
        job.originalQuestion or "",
    )


def missing_dimension(question: str, intent: Intent) -> str | None:
    """
    只有一个原话中缺值的正向筛选可以接收无字段短答。
    """
    if intent.ambiguity != "SCOPE" or intent.scopeReference:
        return None
    missing = [term for term in intent.conditions or [] if not term.value]
    if len(missing) != 1:
        return None
    term = missing[0]
    if (
        term.field
        and term.mode == "INCLUDE"
        and not term.action
        and term.field in term.phrase
        and term.phrase in question
        and not (intent.goal and intent.goal.dimension == term.field)
    ):
        return term.field
    return None


def remaining(intent: Intent) -> int | None:
    """
    同一对象的重复回答只算一次，撤回与排除不计入已给名单。
    """
    expected = intent.goal.memberCount if intent.goal and intent.ambiguity == "MEMBERS" else None
    if not expected:
        return None
    supplied = {
        term.value
        for term in intent.conditions or []
        if term.source == "SUPPLEMENT"
        and term.mode == "INCLUDE"
        and term.action != "REMOVE"
        and term.value
    }
    return expected - len(supplied)


def prepare_answer(job: ContextJob) -> ContextJob:
    """
    仅将此前确认的目标和答复送往模型，计算剩余名额不需要模型再次阅读名单。
    """
    if not job.prior or not job.prior.snapshot:
        return job
    count = remaining(job.prior.snapshot)
    prior = job.prior.model_copy(update={"snapshot": None})
    return job.model_copy(
        update={"prior": prior, "memberCount": count if count and count > 0 else None}
    )


def annotate(intent: Intent, question: str) -> Intent:
    """
    按尚缺的维度或名单数量生成展示所需的数据，不能使用模型自报的历史位置。
    """
    field = missing_dimension(question, intent)
    count = remaining(intent)
    prompt = None
    if field:
        prompt = f"请补充要查询的{field}。"
    elif count and count > 0 and count < intent.goal.memberCount:
        prompt = f"还差 {count} 个，请补充剩余的名称或编号。"
    elif intent.ambiguity == "MEMBERS":
        prompt = "请列出要统计的对象名称或编号。"
    return intent.model_copy(update={"prompt": prompt})


def merge_goal(job: ContextJob, previous: QueryGoal | None, reply: Intent) -> QueryGoal | None:
    """
    澄清答复只修改本次原话明确给出的目标成分，已核实的运算不由复述覆盖。
    """
    delta = reply.goal
    if not delta:
        return previous
    if not previous:
        # 原问题没有目标时，新的目标仍要求本次答复给出可定位的证据。
        return delta if delta.measure and delta.measure in job.question else None
    # 已归为筛选的原文不能同时提供新度量或运算操作数。
    conditions = [term.phrase for term in reply.conditions or []]
    changes = {
        name: value
        for name, value in delta.model_dump(exclude_none=True).items()
        if isinstance(value, str)
        and value in job.question
        and not any(value in condition for condition in conditions)
    }
    # 排行的结构化方向是独立变更；仅在缺少排行或本轮出现新度量时接纳。
    if delta.ranking and (
        not previous.ranking
        or "measure" in changes
        or job.prior
        and job.prior.snapshot
        and job.prior.snapshot.ambiguity == "RANKING"
    ):
        changes["ranking"] = delta.ranking
    requirement = delta.answer.requirement if delta.answer else None
    if (
        requirement
        and requirement.expression
        and requirement.expression in job.question
        and not any(requirement.expression in condition for condition in conditions)
        and ("measure" in changes or "weight" in changes)
    ):
        changes["answer"] = delta.answer
    return previous.model_copy(update=changes)


def accumulate(job: ContextJob, delta: Intent) -> Intent:
    """
    只追加最新回执。短答必须对应实际提问，后续改指标不能复活已回答的空占位。
    """
    if not job.prior or not job.prior.snapshot:
        return delta
    previous = job.prior.snapshot
    original = job.originalQuestion or ""
    if replacement := scope_reply(job, previous, delta):
        # 本次已核对的范围不能再与尚未解释的数量短语同时作为条件。
        return replacement
    pending = previous.scopeReference or missing_dimension(original, previous)
    prefix = "".join(answer + "；" for answer in job.prior.answers)
    terms = [
        item.model_copy(update={"source": item.source or "QUESTION"})
        for item in previous.conditions or []
    ]
    resolved = delta.resolvesClarification is True and delta.ambiguous is False
    reference = previous.scopeReference
    for raw in delta.conditions or []:
        # 位置必须相对于实际用户答复。未经提示的值不能补到另一维度。
        short = (
            pending
            and resolved
            and len(delta.conditions) == 1
            and raw.mode == "INCLUDE"
            and raw.action in ("APPEND", "REPLACE")
            and raw.value
            and (
                raw.field == pending
                or (
                    not raw.field
                    and raw.value == raw.phrase == job.question.strip()
                    and job.clarification == f"请补充要查询的{pending}。"
                )
            )
        )
        if short:
            terms = [
                item
                for item in terms
                if not (item.source == "QUESTION" and item.field == pending and not item.value)
            ]
            reference = pending
        terms.append(
            raw.model_copy(
                update={
                    "source": "SUPPLEMENT",
                    "through": prefix + raw.through if raw.through else None,
                    "replyDimension": pending if short else None,
                }
            )
        )
    members = previous.ambiguity == "MEMBERS"
    goal = previous.goal if members else merge_goal(job, previous.goal, delta)
    result = delta.model_copy(
        update={
            "goal": goal,
            "conditions": terms,
            "scopeReference": reference,
            "ambiguity": previous.ambiguity if members else delta.ambiguity,
        }
    )
    if members:
        count = remaining(result)
        resolved = resolved and count in (None, 0)
    if pending and any(
        t.source == "QUESTION" and t.field == pending and not t.value for t in terms
    ):
        # 答复命中另一项时，原问的空占位仍在，不能只信任模型的已完成标志。
        resolved = False
    if previous.ambiguous and not resolved:
        # 不得把只回答另一条件的答复当成当前缺项已经消失。
        result = result.model_copy(update={"ambiguous": True, "ambiguity": previous.ambiguity})
    elif resolved:
        result = result.model_copy(update={"ambiguous": False, "ambiguity": None})
    result = result.model_copy(update={"resolvesClarification": True if resolved else None})
    return annotate(result, original)
