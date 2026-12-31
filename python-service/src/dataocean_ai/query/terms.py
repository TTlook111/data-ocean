"""
智能问数的原词和字段核验。只根据已授权的发布内容识别取值、维度和明细投影。
"""

import re

from pydantic import BaseModel, ConfigDict

from dataocean_ai.query.contracts import Column, Condition, Plan, RequestedTerm
from dataocean_ai.query.roles import names


class Evidence(BaseModel):
    """
    片段提供的逻辑列和发布修订，不包含凭据或业务数据行。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 选中发布内的正式指标与语义片段。
    snippet: dict
    # 稳定字段编号到物理列的映射。
    fields: dict[str, Column]
    # 允许用作时间约束的列。
    dates: list[Column]


# 同版事实中的字段身份和实际编码，不能以相同名称替代物理列。
Predicate = tuple[str, str, str]
# 同名映射完整保留所有候选，只有唯一命中才可用作绑定证据。
WordIndex = dict[str, set[Predicate]]


def fields(evidence: list[Evidence]):
    """
    每个映射都必须来自包含该物理列的同版语义目录。
    """
    for item in evidence:
        # 只遍历绑定到当前修订的概念。
        for fact in (item.snippet.get("semantic") or {}).get("concepts", []):
            # 资料提到但未经授权的字段不能产生正式映射。
            if fact["kind"] == "COLUMN" and (field := item.fields.get(fact["id"])):
                yield field, fact


def identities(evidence: list[Evidence], dimension: str | None) -> list[Column]:
    """
    只接受精确的稳定列、业务名或治理别名，不做任意后缀匹配。
    """
    # 缺少明确维度时不得默认使用当前表的第一列。
    if not dimension:
        return []
    return [
        field
        for field, fact in fields(evidence)
        if dimension in (names(fact) | {field.column, fact["label"]})
    ]


def mapped_words(evidence: list[Evidence]) -> WordIndex:
    """
    从当前发布建立别名到真实字段、编码的多值索引，保留冲突而不以首次命中裁定。
    """
    words: WordIndex = {}
    for field, fact in fields(evidence):
        # 每个可用名称必须对应实际存在的同版列。
        for mapping in fact.get("mappings", []):
            # 一个编码的不同名称都参与消歧。
            for word in names(mapping):
                # 保留不同列的冲突，不以遍历次序选取候选。
                words.setdefault(word, set()).add((field.table, field.column, mapping["code"]))
    return words


def paired_values(
    term: RequestedTerm, evidence: list[Evidence], plan: Plan, words: WordIndex
) -> list[Condition]:
    """
    核实意图合写、规划分列的两个成员。每个原值必须独立命中同版已确认的唯一映射。
    """
    text = term.value
    # 带字段指代、编辑或排除动作的原词保持完整。
    if (
        not text
        or text not in term.phrase
        or term.mode != "INCLUDE"
        or term.field
        or term.replyDimension
        or term.action
    ):
        return []
    if text in words:
        # 目录中存在完整成员时禁止拆出内部短词。
        return []
    matches = []
    # 遍历同版已核实的映射，避免仅从模型提案挑选。
    for alias, keys in words.items():
        # 重复出现或跨列同名时无法确定唯一位置。
        if len(keys) != 1 or text.count(alias) != 1:
            continue
        table, column, value = next(iter(keys))
        for item in plan.filters:
            # 不能扩充计划、替换用户条件、绑定反向筛选或跨列复制取值。
            if not item.exclude and (item.field.table, item.field.column, item.value) == (
                table,
                column,
                value,
            ):
                matches.append((text.index(alias), alias, item))
    pairs = []
    # 只接受覆盖完整原词的唯一分割方案。
    for start, first, left in matches:
        # 不允许吞掉第一个成员前面的限定语。
        if start:
            continue
        for second, word, right in matches:
            # 连写时两个不同字段的独立名称必须完整相邻，禁止拆开单字符编码。
            separator = text[len(first) : second].strip()
            # 限定语必须指向不同列，且原词之间不能有其他条件。
            if second < len(first) or separator not in ("", "的") or left.field == right.field:
                continue
            tail = text[second + len(word) :].strip()
            if (second == len(first) or separator) and (tail or min(len(first), len(word)) < 2):
                # 连写或用“的”连接时，不得以字段简称替剩余字符作解释。
                continue
            if tail and not (
                len(tail) >= 2
                and any(
                    field == right.field and (fact.get("businessName") or "").endswith(tail)
                    for field, fact in fields(evidence)
                )
            ):
                # 剩余原文只能是第二列的已确认字段称呼，不能吞掉其他限定。
                continue
            pairs.append([left, right])
    return pairs[0] if len(pairs) == 1 else []


def listed_pair(term: RequestedTerm, plan: Plan, words: WordIndex) -> list[RequestedTerm]:
    """
    将恰好两个同列正向成员的合写还原为原文片段。后续与正常清单共用位置和数量核验。
    """
    raw = term.value or ""
    # 完整映射和已经明确限定的原词不能作为名单重新拆分。
    if (
        not raw
        or raw in words
        or raw not in term.phrase
        or term.field
        or term.action
        or term.replyDimension
        or term.mode != "INCLUDE"
    ):
        return []
    pair = re.fullmatch(
        r"(.+?)(?:和|与|、|及|或)(.+?)(?:(?:两|二|2)(?:类|项|种|个|组))?(?:合计|汇总|一起)?", raw
    )
    # 找不到清晰的并列边界就不猜测名单成员。
    if not pair:
        return []
    names_in_text = pair.groups()
    if any(len(words.get(word, ())) != 1 for word in names_in_text):
        # 任一名称歧义时不能用模型选中的列替代用户意图。
        return []
    a, b = [next(iter(words[word])) for word in names_in_text]
    proposed = {(c.field.table, c.field.column, c.value) for c in plan.filters if not c.exclude}
    # 只还原同列且实际计划已经同时保留的不同成员。
    if a[:2] != b[:2] or a == b or not {a, b} <= proposed:
        return []
    return [term.model_copy(update={"value": word}) for word in names_in_text]


def exact_terms(
    terms: list[RequestedTerm], plan: Plan, words: WordIndex, source: str
) -> list[RequestedTerm]:
    """
    绑定和字段复核共用同一份原词边界。保留原文供整体审核，仅还原同版唯一取值。
    """
    result = []
    # 每个原词独立核实，不把不同编辑合并为一次替换。
    for term in terms:
        if parts := listed_pair(term, plan, words):
            # 同列清单中的另一成员并非字段的口语别称。
            result.extend(parts)
            continue
        value = term.value
        if (
            value
            and value not in words
            and plan.metric
            and not term.action
            and not term.field
            and not term.replyDimension
            and term.mode == "INCLUDE"
            and value in term.phrase
            and value.count("的") == 1
        ):
            # 对“取值的指标”只剥离连接词及紧随它的完整指标前缀；其他后缀仍须独立核实。
            member, _, prefix = value.partition("的")
            # 连接词后必须确为本次指标，不能只验证其中几个字。
            if (
                len(words.get(member, ())) == 1
                and plan.metric.startswith(prefix)
                and source.count(value) == 1
                and member + "的" + plan.metric in source
            ):
                term = term.model_copy(update={"value": member})
        result.append(term)
    return result


def day_subject(
    question: str,
    window: str,
    terms: list[RequestedTerm],
    plan: Plan,
    evidence: list[Evidence],
    words: WordIndex,
) -> Condition | None:
    """
    复核单日、单一文本维度的对象短语，区分已确认的记录粒度、业务日动作和用户点名的成员。
    """
    if (
        plan.operation != "SUM"
        or not plan.metric
        or plan.grouping
        or not question.startswith(window)
        or question.count(window) != 1
        or any(
            t.mode != "INCLUDE"
            or t.field
            or t.action
            or t.replyDimension
            or t.source == "SUPPLEMENT"
            or not t.value
            or t.value in words
            or t.value not in t.phrase
            or t.phrase not in question
            for t in terms
        )
    ):
        # 明确指定的字段、字典值和排除项不参与文本拆分。
        return None
    definitions = [
        fact
        for item in evidence
        for fact in (item.snippet.get("semantic") or {}).get("concepts", [])
        if fact["kind"] == "METRIC" and fact["label"] == plan.metric
    ]
    if len(definitions) != 1 or len(definitions[0].get("dimensions") or []) != 1:
        # 必须是指标明确允许的唯一维度，不能按物理列顺序猜测对象。
        return None
    metric = definitions[0]
    dimensions = [
        col
        for col, fact in fields(evidence)
        if fact["id"] in metric["dimensions"]
        and not fact.get("mappings")
        and {"path": "fieldRole", "value": "TEXT"} in (fact.get("usageFacts") or [])
    ]
    dates = [col for item in evidence for col in item.dates]
    if len(dimensions) != 1 or len(dates) != 1:
        return None
    fragment = re.split(r"[，,。！？?!；;]", question[len(window) :], maxsplit=1)[0].strip()
    fragment = fragment.split("的" + plan.metric, 1)[0]
    values = {t.value for t in terms}
    member = None
    if fragment.count("的") == 1:
        # 前置动作只有逐字出现在确认粒度中，且完整原词未被拆成多个条件时才可作为已知限定。
        action, _, noun = fragment.partition("的")
        if (
            len(action) >= 2
            and action + "的" in (metric.get("grain") or "")
            and values in ({window + fragment}, {noun})
        ):
            member = noun
    elif fragment.endswith("后"):
        # 只有唯一业务日期列本身声明了该动作，才能与名称分开；其他先后要求不能简化。
        for col, fact in fields(evidence):
            if col != dates[0]:
                continue
            stem = re.sub(r"(?:业务日期|业务日|日期)$", "", fact.get("businessName") or "")
            suffix = stem + "后"
            if len(stem) >= 2 and fragment.endswith(suffix):
                noun = fragment.removesuffix(suffix)
                # 模型可能正确地只交回了对象名。动作来自同一日期列，不要求在条件中重复。
                if values and values <= {noun, suffix}:
                    member = noun
    if (
        not member
        or member in words
        or question.count(member) != 1
        or not re.fullmatch(r"[\w-]{2,80}", member)
        or re.search(
            r"全[部体]|所有|排除|除外|不含|以及|或者|[和与或的]|^(?:非|不|未|每|各)", member
        )
        or any(
            c.field != dates[0] and (c.field != dimensions[0] or c.value != member or c.exclude)
            for c in plan.filters
        )
    ):
        # 任何额外筛选或不同成员都保持待核对，避免把复合条件截短为任意一项。
        return None
    return Condition(field=dimensions[0], value=member)


def measure_modifier(
    question: str, measure: str, metric: str, words: WordIndex
) -> set[Predicate] | None:
    """
    核对连在度量前的单一成员。无映射返回空集，有冲突时返回未决。
    """
    if not metric or not measure.endswith(metric) or measure == metric or measure not in question:
        # 不从其他指标或未出现在原话的改写推导用户条件。
        return set()
    prefix = measure.removesuffix(metric).removesuffix("的")
    matches = {word: ids for word, ids in words.items() if len(word) >= 2 and word in prefix}
    if not matches:
        # 非枚举修饰语仍走原有口径核验。
        return set()
    before, _, after = question.partition(measure)
    if (
        prefix not in matches
        or question.count(measure) != 1
        or not re.search(r"(?:^|[，,。；;\s]|的|\d[月日号]|只看|仅看|只统计)$", before)
        or re.match(r"(?:以外|之外|除外)", after)
        or re.search(r"不|未|非|排除|除去|除了|以及|[与和或、]", prefix)
    ):
        # 否定、并列或只有部分词命中时，不能用正向单值覆盖。
        return None
    keys = matches[prefix]
    if len(keys) != 1:
        # 完整原词也不得跨列或跨编码任选。
        return None
    table, column, _ = next(iter(keys))
    start = len(before)
    for word, targets in words.items():
        # 同码的长短别名必须共享同一原文位置，且不得与另一列或另一状态冲突。
        if len(word) < 2 or word not in question:
            continue
        pos = question.index(word)
        overlaps = pos < start + len(prefix) and pos + len(word) > start
        if overlaps or any(key[:2] == (table, column) for key in targets):
            # 另一处相同编码也可能具有不同的作用域。
            if (
                targets != keys
                or question.count(word) != 1
                or not overlaps
                or pos < start
                or pos + len(word) > start + len(measure)
            ):
                return None
    return keys


def confirmed_modifier(
    item: Condition,
    question: str,
    words: WordIndex,
    plan: Plan,
    confirmed: list[Condition],
    evidence: list[Evidence],
) -> Condition | None:
    """
    用提案中的字段身份核实理解节点漏提的独立原词，不能仅凭子串、样例值或候选列增添条件。
    """
    metric = plan.metric
    # 当前规则只处理单一、明确的度量和正向候选。
    if not metric or metric not in question or item.member or item.exclude:
        return None
    key = (item.field.table, item.field.column, item.value)
    found = []
    for word, identities_for_word in words.items():
        # 同列出现多个候选值、同词跨列或名称包含在指标中均保留歧义。
        if word not in question or len(word) < 2:
            continue
        # 同名词只要涉及本列，就不能忽略其他冲突的身份。
        if any(identity[:2] == key[:2] for identity in identities_for_word):
            # 未能唯一定位的词不能充当新增筛选证据。
            if identities_for_word != {key} or word in metric or question.count(word) != 1:
                return None
            found.append(word)
    # 找不到原词或同时命中多个词时保留缺口。
    if len(found) != 1:
        return None
    word = found[0]
    if any(word in other and other != word and other in question for other in words):
        # 完整名称覆盖短词时不拆取内部成员。
        return None
    before, _, after = question.partition(word)
    if re.search(r"(?:排除|不包含|不包括|不含|除去)\s*$", before):
        # 负向条件需独立核实紧邻操作词，不能接受双重否定或并列成员。
        clause = re.split(r"[，,。；;]", before)[-1]
        # 排除方向只接受单一否定与明确的词尾。
        if len(re.findall(r"排除|不|非|除去", clause)) == 1 and re.match(
            r"^(?:后|的|[，,。！？!?\s]|$)", after
        ):
            return item.model_copy(update={"exclude": True})
        return None
    # 其他否定和并列表达不能降级为单一正向条件。
    if re.search(r"不|排除|除去|除了|以外|之外|非|或|以及|[与和、]", question):
        return None
    boundary = r"(?:^|[，,。；;\s]|\d日|\d号|的|只看|仅看|只统计|限定为)$"
    if named := re.search(r"(?:^|[，,。；;\s])限定([\w-]{1,80})为\s*$", before):
        # 明确指定维度时，不能把另一个字段的同名取值移过来。
        matches = identities(evidence, named[1])
        # 任何不同归属都需要完整判断。
        if not matches or any(field != item.field for field in matches):
            return None
    elif grouped := re.search(r"(?:各个?|每一?个)([\w-]{1,80})\s*$", before):
        # 分组名后紧接的成员可属于另一维度。先核对完整分组名只能指向本次计划的分组列。
        matches = identities(evidence, grouped[1])
        # 分组和成员所属列必须各自明确，且不能相同。
        if (
            not plan.grouping
            or plan.grouping.field == item.field
            or not matches
            or any(field != plan.grouping.field for field in matches)
        ):
            return None
    elif not re.search(boundary, before):
        # 连写时左侧必须恰好是此前独立核实的另一字段成员，不能截短未识别的完整值。
        preceding = [
            alias
            for alias, ids in words.items()
            if len(alias) >= 2
            and before.endswith(alias)
            and re.search(boundary, before[: -len(alias)])
            and any(
                not c.exclude
                and not c.member
                and c.field != item.field
                and ids == {(c.field.table, c.field.column, c.value)}
                for c in confirmed
            )
        ]
        # 较长的未登记名称不能只凭尾部匹配。
        if len(preceding) != 1:
            return None
    # 词尾仍要检查，避免截取更长名称的开头。
    if not (after.startswith(("的", "对应的", metric)) or re.match(r"^[，,。；;\s]", after)):
        return None
    return item


def exclusion_clause(question: str, metric: str | None) -> re.Match[str] | None:
    """
    仅定位指标之后独立声明的单项排除，保留原词。此处不决定字段或可执行的编码。
    """
    clause = re.search(
        r"[，,；;]\s*(?:排除|不包含|不包括|不含|除去)\s*([\w-]{1,120})[。！!\s]*$", question
    )
    if not clause or not metric or metric not in question[: clause.start()]:
        # 不把指标定义内部的词组或没有主句的片段解释成筛选命令。
        return None
    if question.count(clause[1]) != 1 or re.search(
        r"[和与或及]|以及|并且|的|除外|以外|之外|[吗么呢]$", clause[1]
    ):
        # 不对并列、问句、条件修饰和重复指代做单值推断。
        return None
    return clause


def excluded_member(question: str, plan: Plan, words: WordIndex, field: Column) -> Condition | None:
    """
    用户明确排除一个成员时，不能用其余已知编码的正向列表限制未来新值。
    """
    clause = exclusion_clause(question, plan.metric)
    if not clause:
        # 没有完整的末尾排除声明时，不从规划给出的名单倒推。
        return None
    label = clause[1]
    identities_for_word = words.get(label, set())
    # 排除项必须明确指向一个源值。
    if len(identities_for_word) != 1:
        return None
    table, column, code = next(iter(identities_for_word))
    # 其他维度的同名成员不能取代本列排除项。
    if (table, column) != (field.table, field.column):
        return None
    known = {
        value for aliases in words.values() for t, c, value in aliases if (t, c) == (table, column)
    }
    proposed = [c for c in plan.filters if c.field == field]
    if (
        len(proposed) < 2
        or any(c.exclude or c.member for c in proposed)
        or {c.value for c in proposed} != known - {code}
        or any(
            word in question[: clause.start()] and any(key[:2] == (table, column) for key in ids)
            for word, ids in words.items()
        )
    ):
        # 不能用残缺名单、另一项限定或同列已声明的其他要求推回排除值。
        return None
    return Condition(field=field, value=code, exclude=True)


def missing_projection(text: str, plan: Plan) -> bool:
    """
    明细请求点名的技术字段必须在实际投影里，不能把另一个同类编号当成已满足要求。
    """
    # 聚合目标由指标、公式和粒度核验，不把输入列当作输出明细。
    if plan.operation != "VALUES":
        return False
    # 只看输出短语。另作筛选的技术列、普通值和用户未要求返回的字段仍由原流程核对。
    in_list = False
    for part in re.split(r"([，,；;。\n])", text):
        # 逗号可以连接同一列表的后续列，换句或切换到筛选时结束本次输出要求。
        if part == "\n":
            # 换行后需要重新表明输出动作。
            in_list = False
            continue
        clause = part.strip()
        # 列表分隔符本身不改变输出范围。
        if clause in ("，", ",") or not clause:
            continue
        # 新句可能另起筛选或排序要求。
        if clause in ("；", ";", "。"):
            in_list = False
            continue
        ask = re.search(
            r"列出|展示|显示|返回|输出|提供|\b(?:list|show|return|display)\b", clause, re.I
        )
        if ask:
            # 含否定的动词不增加投影要求，之后仍可显式开启另一组输出列。
            in_list = not re.search(r"不(?:要|用|得)?$|无需$|禁止$", clause[: ask.start()])
            clause = clause[ask.end() :]
        # 后续条件不能被误认为另一个返回列。
        elif re.match(
            r"(?:按|用|以|仅看|只看|过滤|筛选|条件|\b(?:where|filter|order|group)\b)", clause, re.I
        ):
            in_list = False
        # 未要求展示的内容留在原来的条件解析路径。
        if not in_list:
            continue
        projection = re.split(
            r"用作|用于|作为|满足|条件为|筛选|\bwhere\b",
            clause,
            maxsplit=1,
            flags=re.I,
        )[0]
        # 仅识别明确技术标识，不按普通业务词猜测输出列。
        for match in re.finditer(
            r"(?<![a-zA-Z0-9_.])(?:[a-zA-Z_]\w*\.)*[a-zA-Z_][a-zA-Z0-9_]*"
            r"(?![a-zA-Z0-9_.])",
            projection,
            re.ASCII,
        ):
            name = match[0]
            # 无技术标记的自然语言词交给完整语义复核。
            if "_" not in name and "." not in name:
                continue
            # 同名字段带有表限定时必须同时核实所属表。
            if not any(name in (f.column, f.table + "." + f.column) for f in plan.fields):
                return True
    return False
