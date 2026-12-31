"""
在同版目录内绑定业务条件，不读取用户整句或候选计划。
"""

from dataocean_ai.query.contracts import Column, Condition, RequestedTerm
from dataocean_ai.query.roles import names
from dataocean_ai.query.terms import Evidence, fields, identities, mapped_words


class Unresolved(ValueError):
    """
    只携带可以展示的缺项，不把内部候选名和编码写回用户。
    """


def dimension(evidence: list[Evidence], permitted: list[Column], name: str | None) -> Column:
    """
    分组和用户筛选共用唯一的获准列身份。
    """
    matches = [c for c in permitted if not name or c in identities(evidence, name)]
    if not matches and name and len(name) >= 2:
        # 仅在当前指标允许的维度中定位完整业务名的连续简称，不改写成员原值。
        candidates = [
            col
            for col, fact in fields(evidence)
            if col in permitted and name in (fact.get("businessName") or "")
        ]
        matches = [col for col in permitted if col in candidates]
    if len(matches) != 1:
        # 不取第一列，也不删除用户给出的名称后缀。
        raise Unresolved("请明确本次使用的分析维度。")
    return matches[0]


def member(
    evidence: list[Evidence], permitted: list[Column], fixed: list[Condition], term: RequestedTerm
) -> Condition:
    """
    编码按映射唯一绑定，普通文本仅接受独立识别的原值。
    """
    if not term.value or term.value not in term.phrase or not term.mode:
        raise Unresolved("请明确要包含或排除的对象。")
    word = term.value
    supplied = term.field or term.replyDimension
    allowed = permitted + [x.field for x in fixed if x.field not in permitted]
    named = identities(evidence, supplied) if supplied else allowed
    codes = mapped_words(evidence).get(word, set())
    mapped = [
        (col, code)
        for t, c, code in codes
        for col in allowed
        if col.table == t and col.column == c and col in named
    ]
    if mapped:
        # 同名的开放维度与编码之间没有唯一取值依据。
        if len(mapped) != 1 or (not supplied and any(x != mapped[0][0] for x in permitted)):
            raise Unresolved("这个值可能属于不同维度，请指定筛选字段。")
        field, value = mapped[0]
    else:
        # 有编码定义的字段不能用未登记的文字代替正式码。
        field = dimension(evidence, permitted, supplied)
        facts = [v for c, v in fields(evidence) if c == field]
        if (
            codes
            or not facts
            or any(
                v.get("mappings")
                or {"path": "fieldRole", "value": "TEXT"} not in (v.get("usageFacts") or [])
                for v in facts
            )
        ):
            raise Unresolved("请明确该维度中要查询的正式取值。")
        if word in names(facts[0]):
            # 维度本身不能无依据成为同名成员。
            raise Unresolved("请确认要按该维度分组，还是筛选具体对象。")
        value = word
    return Condition(field=field, value=value, exclude=True if term.mode == "EXCLUDE" else None)


def constrained(condition: Condition, fixed: list[Condition]) -> bool:
    """
    固定等值已满足的条件无需重复添加，互斥时不能删除正式条件。
    """
    same = [x for x in fixed if x.field == condition.field]
    if not same:
        return False
    for rule in same:
        # 同一状态的确定等值蕴含对其他编码的排除，反向推论不成立。
        if rule.exclude or (rule.value == condition.value) == bool(condition.exclude):
            raise Unresolved("指定范围与正式指标的固定条件冲突，请选择适用口径。")
    return True


def alternative(name: str, labels: set[str]) -> str | None:
    """
    仅用已确认维度称呼生成一个待核实的成员边界。此函数不决定哪个名称真实存在。
    """
    candidates = set()
    for label in labels:
        # 名称前后缀可能是维度称呼的一部分，保留至少一个字符作为成员。
        length = min(len(label), len(name) - 1)
        for width in range(length, 1, -1):
            part = name[-width:]
            if label.startswith(part) or label.endswith(part):
                # 同一标签只保留最长的完整重叠，多个候选不自行消歧。
                candidates.add(name[:-width])
                break
    return next(iter(candidates)) if len(candidates) == 1 else None
