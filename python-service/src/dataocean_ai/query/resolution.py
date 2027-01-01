"""
组装最终可执行计划。模型选择业务角色，绑定只读取获准证据，失败不降级。
"""

import logging
import re
from dataclasses import dataclass
from datetime import date, timedelta
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, SerializerFunctionWrapHandler, model_serializer

from dataocean_ai.query.binding import published_expression
from dataocean_ai.query.calendar_scope import (
    CalendarInput,
    calendar_literal,
    calendar_scope,
    has_date,
    month_offset,
    partial_days,
    repeats_comparison_period,
)
from dataocean_ai.query.clarification import (
    LIST_SCOPE_PROMPT,
    WHOLE_SCOPE_PROMPT,
    counted_dimension,
)
from dataocean_ai.query.contracts import (
    FIELD_OPS,
    Column,
    Condition,
    Grouping,
    Intent,
    Plan,
    QueryGoal,
    RequestedTerm,
    TimeSelection,
)
from dataocean_ai.query.engine import combine, expand, select, temporary
from dataocean_ai.query.frame import _DATE_PROMPT, _WEEK_PROMPT, Frame, FrameInput
from dataocean_ai.query.graph_plan import graph_plan
from dataocean_ai.query.history import (
    REPLACEMENT,
    HistoricalField,
    HistoryDecision,
    ReferenceInput,
    select_reference,
    shifted_month,
)
from dataocean_ai.query.members import Unresolved, alternative
from dataocean_ai.query.roles import (
    covers_all,
    grouped_scope,
    names,
    negated_atom,
    object_tail,
    series_member,
)
from dataocean_ai.query.temporal import state_plan
from dataocean_ai.query.terms import (
    Evidence,
    Predicate,
    WordIndex,
    confirmed_modifier,
    day_subject,
    exact_terms,
    excluded_member,
    fields,
    identities,
    mapped_words,
    measure_modifier,
    missing_projection,
    paired_values,
)
from dataocean_ai.query.understanding import stated_numbers

logger = logging.getLogger(__name__)


class MemberQuery(BaseModel):
    """
    两个候选都必须来自同一原始值和已发布维度。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 已绑定的用户筛选，不能扩展到其他字段。
    condition: Condition
    # 由同一原词派生的候选片段。
    candidate: str = Field(min_length=1, max_length=120)
    # 名录要多核实是否存在两条同名记录，普通类别只确认存在。
    lookupMode: Literal["TEXT", "DIRECTORY"] | None = None  # noqa: N815


class Presence(BaseModel):
    """
    授权源仅回传两个等值条件的存在性。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 原取值是否存在。
    original: bool
    # 候选值是否存在。
    candidate: bool
    # 来源只报告是否发现重名，不传回计数。
    ambiguous: bool | None = None


class Input(BaseModel):
    """
    只允许本次已选版本或同一会话的上一轮正式计划。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 本轮已核验的话题、历史和日历范围。
    frame: Frame
    # 原问、补答及可承接的会话记忆。
    context: FrameInput
    # 同一授权范围内召回的正式定义。
    evidence: list[Evidence] = Field(min_length=1, max_length=8)
    # 问题理解节点提取的用户要求。
    intent: Intent | None = None
    # 仅限已核权后的第二次绑定。
    presence: Presence | None = None
    # 等待核实的模型计划，历史复用时可以省略。
    draft: Plan | None = None

    @model_serializer(mode="wrap")
    def stable_request(self, handler: SerializerFunctionWrapHandler) -> dict:
        """
        无取证事实的已登记请求须沿用原始输入指纹。
        """
        payload = handler(self)
        if self.presence and self.presence.ambiguous is None:
            payload["presence"].pop("ambiguous", None)
        if self.presence is None:
            payload.pop("presence", None)
        return payload


class Resolution(BaseModel):
    """
    明确返回调用规划、等待、拒绝或已完成的计划。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 不能表达完整时间范围时返回明确的能力缺口编码。
    action: Literal["PLAN", "WAIT", "READY", "GAP", "UNSUPPORTED_TIME_WINDOWS"]
    # 可选取证请求，不能把建议的片段直接当作正式条件。
    lookup: MemberQuery | None = None
    # 只有准备就绪的决定才携带可执行计划。
    plan: Plan | None = None
    # 需要用户补充的未确认事项。
    prompt: str | None = Field(default=None, max_length=180)
    # 本轮实际使用的获准历史请求。
    previousId: str | None = None  # noqa: N815
    # 复用计划时同时锁定上一轮实际表和关联修订。
    retain: bool = False
    # 经逐项核验的用户条件，独立于指标自带的固定限制。
    conditions: list[Condition] = Field(default_factory=list, max_length=8)


def wait(prompt: str) -> Resolution:
    """
    已填条件不进入下一次追问。
    """
    return Resolution(action="WAIT", prompt=prompt)


def scope_name_matches(phrase: str, labels: set[str]) -> bool:
    """
    口语字段至少需要与真实字段名共享可辨认的词片段。
    此检查只缩小待复核范围，最终语义等价仍须独立确认。
    """

    def tokens(text: str) -> set[str]:
        """
        中文按连续双字、其他文字按完整词形提取，不使用行业词表。
        """
        result = set()
        for part in re.findall(r"[\u3400-\u9fff]+|[a-z0-9]+", text.casefold()):
            if "\u3400" <= part[0] <= "\u9fff":
                result.update(part[i : i + 2] for i in range(len(part) - 1))
            elif len(part) >= 3:
                result.add(part)
        return result

    return bool(tokens(phrase) & {word for label in labels for word in tokens(label)})


def proposed_scope_name(term: RequestedTerm, alias: str) -> str:
    """
    将值域词与字段表达分开，不能用取值自身证明字段含义。
    """
    if term.field:
        return term.field
    value = term.value or ""
    if value.startswith(alias):
        return object_tail(value, alias)
    if value.endswith(alias):
        return value[: -len(alias)].strip()
    return ""


@dataclass(frozen=True)
class ScopeProposal:
    """
    口语维度绑定及同一候选对应的独立复核输入。
    """

    # 只保留已定位的真实列、编码和方向。
    condition: Condition
    # 原字段词或脱去实际取值的修饰短语。
    requested_names: tuple[str, ...]
    # 同一字段的获准名称与别名。
    confirmed_names: tuple[str, ...]


def proposed_enum(
    term: RequestedTerm, evidence: list[Evidence], draft: Plan | None
) -> ScopeProposal | None:
    """
    规划前仅提示成员与同列字段名能完整还原的唯一编码。
    绑定时必须核对真实提案，最终语义复核仍须独立核对该字段。
    """
    if term.action or term.replyDimension or not term.value or term.value not in term.phrase:
        return None
    exact = set()
    composed = set()
    echoed = set()
    requested = {}
    confirmed = {}
    for field, fact in fields(evidence):
        # 同列全部编码共享正式字段名，显式维度的词片段只需核对一次。
        labels = names(fact) | {field.column, fact["label"]}
        name_matches = not term.field or scope_name_matches(term.field, labels)
        # 不从示例、任意自由文本或近似编码推断源库取值。
        for mapping in fact.get("mappings", []):
            identity = (field.table, field.column, mapping["code"])
            for alias in names(mapping):
                label = proposed_scope_name(term, alias)
                if term.value == alias:
                    exact.add(identity)
                elif object_tail(term.value, alias) or (
                    term.value.endswith(alias) and term.value[: -len(alias)].strip()
                ):
                    composed.add(identity)
                else:
                    # 不匹配原取值的别名不能作为该候选的字段语言证据。
                    continue
                # 无正式同义关系时至少要有字段自身的语言证据，并独立复核。
                # 同值多列的冲突仍由完整值域检查发现，不能先裁剪后声称唯一。
                if label and name_matches:
                    # 同一份绑定证据交给独立复核，避免复核重新猜测对应的原话和别名。
                    phrase = label if term.field else term.value.replace(alias, "[取值]", 1)
                    requested.setdefault(identity, set()).add(phrase)
                    confirmed.setdefault(identity, set()).update(labels)
                    # 仅允许“完整成员 + 本列业务名开头”，不从任意原词中删除尾字。
                    suffix = object_tail(term.value, alias)
                    if (
                        len(alias) >= 2
                        and suffix
                        and any(name.startswith(suffix) for name in names(fact))
                        and (not term.field or term.field.startswith(suffix))
                    ):
                        echoed.add(identity)
    matches = exact or composed
    if len(matches) != 1 or not matches <= requested.keys():
        return None
    identity = next(iter(matches))
    table, column, code = identity
    condition = Condition(
        field=Column(table=table, column=column),
        value=code,
        exclude=True if term.mode == "EXCLUDE" else None,
    )
    # 方向来自用户原词，规划阶段会移除模型给出的排除标记，显式的反向条件仍拒绝。
    proposed = [c for c in draft.filters if c.field == condition.field] if draft else []
    if any(c.exclude and not condition.exclude for c in proposed):
        # 不将排除提案静默翻为包含。
        return None
    verified = any(c.value == code and bool(c.exclude) == bool(condition.exclude) for c in proposed)
    if identity in echoed and not exact:
        # 模型复述的原词不能授权其他列、另一个编码、未确认的后缀或含糊的否定。
        before = term.phrase.partition(term.value)[0]
        clause = re.split(r"[，,。；;]", before)[-1]
        negatives = re.findall(r"不包含|不包括|不含|排除|除去|除|非|不|未", clause)
        verified = (
            term.phrase.count(term.value) == 1
            and term.mode in ("INCLUDE", "EXCLUDE")
            and len(negatives) == int(bool(condition.exclude))
            and (
                draft is None
                or any(c.value in (code, term.value) and not c.member for c in proposed)
            )
        )
    if verified:
        # 成员集合标志由本地绑定添加，不影响同一字段、值及方向的语义复核身份。
        return ScopeProposal(
            condition,
            tuple(sorted(requested[identity])),
            tuple(sorted(confirmed[identity])),
        )
    return None


def locate(
    term: RequestedTerm, evidence: list[Evidence], draft: Plan, allow_proposed: bool = True
) -> Condition | None:
    """
    编码只使用已批准的值域，字面参数须原样绑定到模型指定的获准列。
    """
    value = term.value
    if not value or value not in term.phrase:
        return None
    candidates = identities(evidence, term.replyDimension or term.field)
    if (
        not candidates
        and term.source == "SUPPLEMENT"
        and term.field
        and term.field in term.phrase
        and not term.replyDimension
        and term.mode == "INCLUDE"
    ):
        # 名单中的维度简称只能匹配同版唯一的名称列，并须有规划实际提议的同列原值。
        matches = identities(evidence, term.field + "名称")
        if len(matches) == 1 and any(
            c.field == matches[0] and c.value == value and not c.exclude for c in draft.filters
        ):
            candidates = matches
    if (
        not candidates
        and term.action == "REPLACE"
        and term.mode == "INCLUDE"
        and not term.replyDimension
        and term.field
        and len(term.field) >= 2
        and term.field in term.phrase
    ):
        # 有明确替换动作时先按旧条件定位维度。简称必须是已确认业务名的后缀，不能按新值猜列。
        prior = {
            (field.table, field.column)
            for field, fact in fields(evidence)
            if (fact.get("businessName") or "").endswith(term.field)
            and any(item.field == field and not item.exclude for item in draft.filters)
        }
        if len(prior) != 1:
            return None
        table, column = next(iter(prior))
        exact = {
            mapping["code"]
            for field, fact in fields(evidence)
            if (field.table, field.column) == (table, column)
            for mapping in fact.get("mappings", [])
            if value in names(mapping)
        }
        if len(exact) != 1:
            return None
        return Condition(field=Column(table=table, column=column), value=exact.pop())
    if (term.field or term.replyDimension) and not candidates:
        # 未登记的口语维度只能核实模型已选择的唯一正式值域。
        proposal = proposed_enum(term, evidence, draft) if allow_proposed else None
        return proposal.condition if proposal else None
    # 正式原值优先于组合解释。同列的字段名与成员名必须完整覆盖原词，
    # 不允许跨列拼接，也不按相似度挑选不同的编码。
    choices = set()
    qualified = set()
    retained = set()
    for field, fact in fields(evidence):
        if candidates and field not in candidates:
            continue
        labels = names(fact) | {field.column, fact["label"]}
        for mapping in fact.get("mappings", []):
            # 只接受当前字段审批过的取值和别名。
            identity = (field.table, field.column, mapping["code"])
            aliases = names(mapping)
            if value in aliases:
                choices.add(identity)
            elif (
                not term.field
                and not term.replyDimension
                and not term.action
                and term.mode == "INCLUDE"
                and any(column.table == field.table for column in draft.fields)
                and any(
                    condition.field == field
                    and condition.value == mapping["code"]
                    and not condition.exclude
                    for condition in draft.filters
                )
                and any(
                    object_tail(value, alias) in {"主表", "明细表", "事实表", "维表"}
                    for alias in aliases
                )
            ):
                # 正式成员后紧接表角色时，要求同表度量输入和已提议的同码筛选共同佐证。
                # 不用表角色猜关联，原句、去重键与物理关系仍交给独立语义复核。
                qualified.add(identity)
            elif any(
                object_tail(value, alias) in labels
                or (value.endswith(alias) and value[: -len(alias)].strip() in labels)
                for alias in aliases
            ):
                qualified.add(identity)
            elif (
                term.action == "REPLACE"
                and not term.field
                and any(c.field == field and not c.exclude for c in draft.filters)
            ):
                # 仅替换上次已用的同一列。已确认的完整成员和字段名连续组成原词时才可缩写字段。
                label = fact.get("businessName") or ""
                if any(
                    len(tail := object_tail(value, alias)) >= 2
                    and label.startswith(tail)
                    and term.phrase.count(value) == 1
                    for alias in aliases
                ):
                    retained.add(identity)
    if not choices:
        # 有多个解释时仍由下方唯一性检查拒绝。
        choices = qualified or retained
    if not choices:
        # 枚举域不能以任意原文充当真实编码。
        restricted = [field for field, fact in fields(evidence) if fact.get("mappings")]
        candidates = [field for field in candidates if field not in restricted]
        if (term.field or term.replyDimension) and not candidates:
            return None
        # 不把示例值、截断短语或自动生成的编码补进 WHERE。
        choices = {
            (c.field.table, c.field.column, value)
            for c in draft.filters
            if c.value == value
            and c.field not in restricted
            and (not candidates or c.field in candidates)
        }
        if not choices:
            choices = {(c.table, c.column, value) for c in candidates}
    if not choices and not candidates and allow_proposed:
        proposal = proposed_enum(term, evidence, draft)
        return proposal.condition if proposal else None
    if len(choices) != 1:
        return None
    table, column, code = choices.pop()
    return Condition(
        field=Column(table=table, column=column),
        value=code,
        exclude=True if term.mode == "EXCLUDE" else None,
    )


def narrowed_counts(
    question: str,
    goal: QueryGoal | None,
    terms: list[RequestedTerm] | None,
    evidence: list[Evidence],
    words: WordIndex,
) -> set[str]:
    """
    用户仅排除若干成员时，同列固定为单一成员的计数无法代表余下总体。
    点名口径、显式包含、历史条件和公式限定仍按原有的专门规则复核。
    """
    need = goal.answer.requirement if goal and goal.answer else None
    if (
        not need
        or need.kind != "COUNT_KEYS"
        or not need.expression
        or need.expression not in question
        or goal.answer.mode != "DATA"
        or goal.subset
        or goal.population
        or goal.qualifier
        or goal.link
        or goal.filterOnly
        or not terms
        or not any(t.mode == "EXCLUDE" for t in terms)
    ):
        # 仅核实原问中明确的普通对象计数。
        return set()
    excluded = set()
    included = set()
    for term in terms:
        # 只有完整、可定位且在本版值域中唯一的原词才确定排除对应的列。
        if (
            term.action
            or term.replyDimension
            or term.source == "SUPPLEMENT"
            or not term.value
            or term.value not in term.phrase
            or term.phrase not in question
        ):
            return set()
        targets = words.get(term.value, set())
        if term.mode == "EXCLUDE" and len(targets) == 1:
            # 显式指定列时还须核对实际字段身份。
            table, column, _ = next(iter(targets))
            if not term.field or Column(table=table, column=column) in identities(
                evidence, term.field
            ):
                excluded.add((table, column))
        else:
            # 明确的正向限制不能因同列另有排除而被撤销。
            included.update(key[:2] for key in targets)
    open_fields = excluded - included
    if not open_fields:
        # 别名不唯一或另有肯定范围时不能按补集收窄候选。
        return set()
    blocked = set()
    for item in evidence:
        # 同名指标不跨发布处理，禁止用固定值列表代替原问的补集。
        for metric in item.snippet.get("metrics") or []:
            rules = metric.get("metricRules") or {}
            name = metric.get("name")
            if not name or name in question or rules.get("operation") != "COUNT_DISTINCT":
                # 用户点名的完整指标不能被普通计数替换。
                continue
            for fixed in rules.get("fixedFilters") or []:
                # 其他列上的固定条件与本次排除独立。
                field = fixed["field"]
                if (field["table"], field["column"]) in open_fields:
                    blocked.add(name)
    return blocked


def series_filter(term: RequestedTerm, evidence: list[Evidence], plan: Plan) -> Condition | None:
    """
    点名对象必须来自本版可见列与原始条件。自由文本不从相似名称或其他枚举猜物理列。
    """
    member = locate(term, evidence, plan)
    if not member or not any(field == member.field for field, _ in fields(evidence)):
        # 不接受未发布的提案字段。
        return None
    if member.field in plan.fields or plan.time and member.field == plan.time.field:
        # 计量输入或时间范围不能代替业务对象的身份。
        return None
    return member


def internal_roles(
    job: Input, plan: Plan, evidence: list[Evidence]
) -> dict[str, set[Predicate]] | None:
    """
    按确认树中条件列、编码和作用域验证占比。
    同一操作数的完整原话和已知取值共享同一份已验证条件。
    """
    goal = job.intent.goal if job.intent else None
    if not goal or plan.operation != "EXPRESSION" or not goal.subset:
        return {}
    rules = [
        m.get("rule")
        for item in evidence
        for m in item.snippet.get("metrics") or []
        if m.get("name") == plan.metric
    ]
    if not rules or any(rule != rules[0] for rule in rules):
        return None
    tree = published_expression(rules[0])
    if tree is None:
        return None
    ratio = next(
        (
            node
            for node in tree.walk()
            if node.operator == "DIVIDE"
            and all(arg.operator == "COUNT_DISTINCT" for arg in node.arguments)
        ),
        None,
    )
    if not ratio:
        return {}
    tests = []
    for arg in ratio.arguments:
        tests.append(
            {
                (node.arguments[0].value, node.arguments[1].value, node.operator)
                for node in arg.walk()
                if node.operator in ("WHEN_EQUAL", "WHEN_NOT_EQUAL")
            }
        )
    if not tests[0]:
        return None
    names_by_code = {}
    for field, fact in fields(evidence):
        for entry in fact.get("mappings", []):
            identity = (f"{field.table}.{field.column}", entry["code"])
            names_by_code.setdefault(identity, set()).update(names(entry))

    def proven(text: str | None, expected: set) -> bool:
        """
        同一编码有多个叫法时只计一次，未出现的状态也不能偷偷合并。
        """
        if not text:
            return not expected
        columns = {key for key, _, _ in tests[0] | tests[1]}
        actual = {
            pair
            for pair, aliases in names_by_code.items()
            if pair[0] in columns and any(name in text for name in aliases)
        }
        return actual == {(key, code) for key, code, _ in expected}

    if not proven(goal.subset, tests[0] - tests[1]) or not proven(goal.population, tests[1]):
        return None
    numerator = tests[0] - tests[1]
    roles = {goal.subset: numerator}
    requirement = goal.answer.requirement if goal.answer else None
    if (
        requirement
        and requirement.numerator == "UNION"
        and len(numerator) > 1
        and len({key for key, _, _ in numerator}) == 1
        and all(op == "WHEN_EQUAL" for _, _, op in numerator)
        and any(node.operator == "COALESCE" for node in ratio.arguments[0].walk())
    ):
        # 模型可能把同一组成员作为一条条件复述，省去分子末尾的运算说明。
        # 仅当完整成员集合、列、原文位置和方向均已证实时才可归回该分子。
        for term in job.intent.conditions or []:
            value = term.value
            if (
                value
                and term.mode == "INCLUDE"
                and value in goal.subset
                and goal.subset in job.context.question
                and proven(value, numerator)
                and not any(value in aliases for aliases in names_by_code.values())
            ):
                roles[value] = numerator
    if goal.population:
        # 分母中另行指定的限制属于分母，不能重复作用到整个数据集。
        roles[goal.population] = tests[1]
    return roles


def duplicates_operand(
    term: RequestedTerm,
    source: str,
    operands: dict[str, set[Predicate]],
    evidence: list[Evidence],
    plan: Plan,
) -> bool:
    """
    只消除同一位置、同一列且同方向的重复提取。
    独立字段、编辑、重复提及或取值无法唯一定位时保留外部条件。
    """
    value = term.value
    if (
        not operands
        or not value
        or term.action
        or term.replyDimension
        or term.source != "QUESTION"
        or value not in term.phrase
        or source.count(value) != 1
    ):
        return False
    if term.field:
        # 已明确的维度只允许消除同一正式条件列上的完整取值，不跨维度吞掉限制。
        matches = {
            f"{field.table}.{field.column}"
            for field, fact in fields(evidence)
            if any(n.endswith(term.field) for n in names(fact))
        }
        if len(matches) != 1:
            return False
        for phrase, tests in operands.items():
            if phrase in source and value in phrase and term.field in phrase:
                return any(
                    key in matches
                    and op == ("WHEN_NOT_EQUAL" if term.mode == "EXCLUDE" else "WHEN_EQUAL")
                    and any(
                        f"{field.table}.{field.column}" == key
                        and value in names(m)
                        and m["code"] == code
                        for field, fact in fields(evidence)
                        for m in fact.get("mappings", [])
                    )
                    for key, code, op in tests
                )
        return False
    if value in operands:
        # 复述完整短语时也要保留与正式条件方向相反的排除项。
        return term.mode == "INCLUDE" or (
            term.mode == "EXCLUDE" and any(op == "WHEN_NOT_EQUAL" for _, _, op in operands[value])
        )
    targets = [tests for phrase, tests in operands.items() if phrase in source and value in phrase]
    if len(targets) != 1 or term.mode not in ("INCLUDE", "EXCLUDE"):
        return False
    bound = locate(term, evidence, plan)
    if not bound and term.mode == "INCLUDE":
        # 复述的否定短语须完整覆盖同一取值，且确实由分子内部的不等条件实现。
        # 独立同名编码已由 locate 优先处理，不能把多义、双重否定或另一字段静默消去。
        meanings = [
            (f"{field.table}.{field.column}", mapping)
            for field, fact in fields(evidence)
            for mapping in fact.get("mappings", [])
        ]
        if any(value in names(mapping) for _, mapping in meanings):
            return False
        resolved = {
            (key, mapping["code"], "WHEN_NOT_EQUAL")
            for key, mapping in meanings
            if any(value.endswith(alias) and negated_atom(value, alias) for alias in names(mapping))
        }
        return len(resolved) == 1 and resolved == targets[0]
    if not bound:
        return False
    identity = f"{bound.field.table}.{bound.field.column}"
    operator = "WHEN_NOT_EQUAL" if bound.exclude else "WHEN_EQUAL"
    return (identity, bound.value, operator) in targets[0]


def whole_group_echo(plan: Plan, evidence: list[Evidence], job: Input, field: Column) -> bool:
    """
    只有明确要求按列展示且提案恰好列出该列全部已知编码时，才将其识别为值域复述。
    """
    goal = job.intent.goal if job.intent else None
    if (
        not plan.grouping
        or field != plan.grouping.field
        or not goal
        or not goal.dimension
        or goal.memberCount
        or job.context.supplement
        or goal.subset
        or goal.dimension not in job.context.question
        or field not in identities(evidence, goal.dimension)
    ):
        return False
    proposed = [c for c in plan.filters if c.field == field]
    if (
        len(proposed) == 1
        and proposed[0].value in ("*", goal.dimension)
        and not proposed[0].exclude
        and not proposed[0].member
        and "*" not in job.context.question
        and job.context.question.count(goal.dimension) == 1
        and not job.intent.conditions
        and not job.intent.scopeReference
        and not goal.link
        and not goal.population
        and not any(
            proposed[0].value in names(mapping)
            for column, fact in fields(evidence)
            if column == field
            for mapping in fact.get("mappings") or []
        )
    ):
        # 仅在明确按列分组且没有成员限制时，去掉模型回填的维度名或通配占位。
        return True
    # 单个指定值或带有排除项时不能擅自扩成全量。
    if len(proposed) < 2 or any(c.exclude for c in proposed):
        return False
    mappings = [
        m for column, fact in fields(evidence) if column == field for m in fact.get("mappings", [])
    ]
    if any(word in job.context.question for value in mappings for word in names(value)):
        # 用户明确点名的成员不能因恰好等于已列举值域而丢失。
        return False
    return {c.value for c in proposed} == {m["code"] for m in mappings}


def repeats_grouped_count(
    clause: str, question: str, goal: QueryGoal, plan: Plan, evidence: list[Evidence]
) -> bool:
    """
    核实独立计次分句的两个对象是否恰好由当前分组和正式去重键承担。
    """
    if (
        len(plan.fields) != 1
        or not plan.grouping
        or not goal.dimension
        or not goal.measure
        or goal.measure not in question
        or goal.link
        or goal.memberCount
        or question.count(clause) != 1
        or clause not in (part.strip() for part in re.split(r"[，,。！？!?；;]", question))
    ):
        # 不从含其他条件的长句截取部分计次说明，也不改变历史编辑或名单。
        return False
    # 只识别两个对象之间明确的单次计数关系，对象词和单位必须另有同版依据。
    match = re.fullmatch(
        r"(?:同一|每一?)个?(.{2,40}?)(?:中|内|下)的?(?:同一|每一?)个?(.{2,40}?)"
        r"(?:只|仅)(?:算|计|计算|统计)(?:作|为)?(?:一|1)(\S{1,12})",
        clause,
    )
    if not match or match[3] not in ("次", plan.unit):
        # 不同次数、数量或其他量纲不能解释为当前去重规则。
        return False
    left, right = match[1], match[2]
    key = left if right == goal.dimension else right
    if goal.dimension not in (left, right) or key == goal.dimension or key not in goal.measure:
        # 其中一个对象必须是分组原词，另一个必须独立出现在计量原词中。
        return False
    # 两个词分别核对实际采用的列，不能借同版其他列的名称证明当前身份。
    return all(
        any(
            field == column and any(name.startswith(word) for name in names(fact))
            for field, fact in fields(evidence)
        )
        for column, word in ((plan.fields[0], key), (plan.grouping.field, goal.dimension))
    )


def apply_terms(
    job: Input,
    plan: Plan,
    evidence: list[Evidence],
    fixed: list[Condition],
    base: list[Condition],
    operands: dict[str, set[Predicate]],
    words: WordIndex,
) -> list[Condition] | None:
    """
    按原次序应用用户编辑。禁止清空固定条件或以其他字段的答复覆盖原字段。
    """
    goal = job.intent.goal if job.intent else None
    context = job.context
    pending = []
    terms = (job.intent.conditions or []) if job.intent else []
    if (
        plan.operation == "SUM"
        and terms
        and not fixed
        and not base
        and goal
        and goal.measure == plan.metric
        and not (goal.link or goal.filterOnly or goal.memberCount or goal.subset or goal.population)
        and not context.supplement
        and not job.intent.scopeReference
        and job.frame.calendar.kind == "DAY"
        and (time_intent := job.frame.calendar.timeIntent)
        and len(time_intent.windows) == 1
    ):
        # 只处理完整日期旁的独立对象。时间和原词未核实时仍按常规条件逐项拒绝或澄清。
        subject = day_subject(
            context.question, time_intent.windows[0], terms, plan, evidence, words
        )
        if subject:
            return [subject]
    if goal and goal.axis and not context.supplement and not job.intent.scopeReference:
        # 冻结的旧意图也可能只提取了另一分句的状态，回放时必须核实点名对象。
        member = series_member(context.question, goal, terms)
        if member:
            if not series_filter(member, evidence, plan):
                # 发布证据或列绑定尚不明确时禁止退化成全部对象。
                logger.info("问数范围绑定拒绝，原因=SUBJECT_UNBOUND")
                return None
            if member not in terms:
                # 补回的原词仍须经过常规条件、方向与固定条件冲突检查。
                terms = [member, *terms]
    # 按原始顺序执行新条件、替换和撤销。
    for term in exact_terms(terms, plan, words, context.question):
        source = context.supplement if term.source == "SUPPLEMENT" else context.question
        if (
            not source
            or term.phrase not in source
            or term.through
            and not source.startswith(term.through)
        ):
            return None
        if term.action == "REMOVE" and not term.value:
            targets = identities(evidence, term.field)
            if not targets or not any(item.field in targets for item in base):
                return None
            base[:] = [item for item in base if item.field not in targets]
            continue
        value = term.value
        if (
            term.field in ("日期", "时间")
            and term.field in term.phrase
            and not term.action
            and not term.replyDimension
            and term.mode == "INCLUDE"
            and value
            and value not in words
            and job.frame.calendar.kind == "DAY"
            and calendar_literal(source, value)
            and not any(
                f not in item.dates for item in evidence for f in identities([item], term.field)
            )
        ):
            # 唯一业务日已经由日历绑定。存在同名非日期字段、真实枚举或其他限定时不能省略条件。
            continue
        if duplicates_operand(term, source, operands, evidence, plan):
            # 内部条件已在对应聚合中生效，不能扩大到公共筛选。
            continue
        if not term.action and not term.field and term.mode == "INCLUDE" and value:
            if (
                plan.operation == "COUNT_DISTINCT"
                and goal
                and term.source == "QUESTION"
                and not term.replyDimension
                and not context.supplement
                and value in term.phrase
                and value not in words
                and repeats_grouped_count(value, source, goal, plan, evidence)
            ):
                # 只消除已由实际分组去重实现的整句回声，完整原话仍交给独立语义复核。
                continue
            if (
                not term.replyDimension
                and not base
                and (pair := paired_values(term, evidence, plan, words))
            ):
                # 只补足新查询中成对的正向限定，历史替换和删除仍按原来的字段身份办理。
                base.extend(pair)
                pending.extend((item, term) for item in pair)
                continue
            if (
                goal
                and goal.answer
                and goal.answer.requirement
                and goal.answer.requirement.kind == "COUNT_KEYS"
                and value == goal.answer.requirement.expression
            ):
                # 已经核实的完整计数目标不能同时成为查询值。
                continue
            if calendar_literal(source, value) and job.frame.calendar.kind not in ("NONE", "MODEL"):
                continue
            if (
                job.frame.calendar.kind == "RANGE"
                and (window := job.frame.calendar.timeIntent)
                and window.output == "SINGLE"
                and window.windows == [value]
                and not term.replyDimension
                and value in term.phrase
                and value not in words
            ):
                # 仅消除和已确认整段闭区间逐字一致的时间回声，不能拆掉业务限定或明确枚举。
                continue
            structural = goal and (
                value in (goal.dimension, goal.axis)
                or (
                    plan.metric
                    and goal.measure == plan.metric
                    and plan.metric in source
                    and value in plan.metric
                    and source.count(value) == 1
                )
                or goal.whole
                and covers_all(goal.whole)
                and value in goal.whole
                and source.count(value) == 1
            )
            if not structural:
                # 已知字段的全量声明不能作为具体原值。任何同名正式取值优先。
                structural = (
                    covers_all(value)
                    and len(value) > 2
                    and any(
                        n.endswith(value[2:]) for _, fact in fields(evidence) for n in names(fact)
                    )
                )
            # 结构性复述不能覆盖同版可核实的具体成员；非全量的 whole 是业务范围，
            # 与显式包含条件重合时仍须按值域和提案绑定。
            if (
                structural
                and not locate(term, evidence, plan)
                and not any(
                    value in names(mapping)
                    for _, fact in fields(evidence)
                    for mapping in fact.get("mappings", [])
                )
            ):
                continue
            if goal and value == goal.subset and plan.operation == "COUNT_SHARE":
                continue
        bound = locate(term, evidence, plan)
        if (
            not bound
            and goal
            and goal.filterOnly
            and len(terms) == 1
            and term.action == "REPLACE"
            and term.mode == "INCLUDE"
            and not term.field
            and not term.replyDimension
            and not context.supplement
            and len(base) == 1
            and not base[0].exclude
            and not base[0].member
            and value
            and value not in words
            and (edit := REPLACEMENT.fullmatch(source))
            and not edit["field"]
            and edit["value"] == value
        ):
            # 明确只换值时，沿用唯一已执行的开放文本字段。固定条件、字典和多列条件均不能猜测。
            facts = [fact for col, fact in fields(evidence) if col == base[0].field]
            if facts and all(
                not fact.get("mappings")
                and {"path": "fieldRole", "value": "TEXT"} in (fact.get("usageFacts") or [])
                for fact in facts
            ):
                bound = Condition(field=base[0].field, value=value)
        if not bound:
            # 公式的固定范围不能替代未绑定的用户条件。确切复述已经由同列编码匹配。
            return None
        if term.action == "REMOVE":
            if bound not in base:
                return None
            base.remove(bound)
            continue
        if term.action == "REPLACE":
            base[:] = [item for item in base if item.field != bound.field]
        if bound not in base:
            # 多轮重复提及同一限制只保留一个有效条件。
            base.append(bound)
        pending.append((bound, term))
    # 任何编辑都不能覆盖或反向排除指标的固定条件。
    for condition in fixed:
        # 同列的正向值必须一致，排除值不能排除该列的固定值。
        if any(
            c.field == condition.field and (c.value == condition.value) == bool(c.exclude)
            for c in base
        ):
            # 无法同时满足时整轮停止绑定。
            return None
    return bind_members(base, pending, goal.memberCount if goal else None)


def bind_members(
    base: list[Condition],
    pending: list[tuple[Condition, RequestedTerm]],
    count: int | None,
) -> list[Condition] | None:
    """
    按列核对仍生效的清单成员，避免把多个可选值编译为互斥等式。
    """
    grouped = {}
    for item, term in pending:
        # 历史编辑移除的项和排除条件均不参与正向清单。
        if item not in base or item.exclude:
            continue
        key = (item.field.table, item.field.column)
        grouped.setdefault(key, {})[item.value] = term
    verified = set()
    for key, members in grouped.items():
        # 单个成员保留普通等值语义。
        if len(members) < 2:
            continue
        if not count:
            # 未声明个数时只承认原句中明确并列的正向成员。
            sources = {(term.source, term.phrase) for term in members.values()}
            if len(sources) != 1 or any(
                term.action or term.mode != "INCLUDE" for term in members.values()
            ):
                return None
            # 每个成员必须有独立原文位置，不能将较长名称内部的短名称拆为另一项。
            ranges = sorted(
                (term.phrase.find(term.value), term.phrase.find(term.value) + len(term.value))
                for term in members.values()
            )
            if any(a[1] > b[0] for a, b in zip(ranges, ranges[1:], strict=False)):
                # 重叠片段不能拆成独立成员。
                return None
        elif len(members) != count:
            # 已声明个数的清单必须完整。
            return None
        verified.add(key)
    if count and count > 1 and len(verified) != 1:
        # 清单归属必须唯一。
        return None
    return [
        item.model_copy(update={"member": True})
        if (item.field.table, item.field.column) in verified
        and not item.exclude
        and item.value in grouped[(item.field.table, item.field.column)]
        else item
        for item in base
    ]


def bind_period(
    plan: Plan, calendar, dates: list[Column], rules: dict, history, previous: Plan | None
) -> TimeSelection | None:
    """
    在冻结的业务时钟和上一轮真实日期上绑定窗口，示例日期不进入默认范围。
    """
    time = plan.time
    old = previous.time if previous else None
    registered = rules.get("dateField")
    field = Column.model_validate(registered) if registered else time.field if time else None
    if previous and history.kind in (
        "ADJACENT",
        "WEEK",
        "MONTH",
        "CHANGE_DATE",
        "KEEP_DATE",
        "KEEP_SCOPE",
    ):
        if not old:
            options = [c for c in previous.filters if c.field in dates and not c.exclude]
            if len(options) > 1 and field:
                options = [c for c in options if c.field == field]
            if len(options) == 1:
                target = options[0]
                old = TimeSelection(
                    field=target.field,
                    mode="DAY",
                    start=target.value,
                    end=target.value,
                    defaulted=False,
                )
        if old:
            field = old.field
        if history.kind in ("KEEP_DATE", "KEEP_SCOPE"):
            return old
    if not field and calendar.kind in ("DAY", "MONTH", "RANGE", "COMPARE") and len(dates) == 1:
        field = dates[0]
    if not field:
        return None
    defaulted = False
    if history.offset:
        if not old or not old.start or old.start != old.end:
            return None
        start = end = date.fromisoformat(old.start) + timedelta(days=history.offset)
        mode = "DAY"
    elif history.kind in ("MONTH", "WEEK"):
        start, end = history.start, history.end
        mode = "TREND" if history.kind == "WEEK" else "RANGE"
    elif calendar.kind == "COMPARE":
        start = calendar.start
        end = month_offset(calendar.end, 1) - timedelta(days=1)
        mode = "MONTH_COMPARE"
    elif calendar.start:
        start, end = calendar.start, calendar.end
        # 单日合计扩展到整月时，旧 DAY 仅说明旧窗口，不能据此擅自逐日展开。
        total = (
            calendar.total
            or plan.grouping
            or time
            and time.mode == "RANGE"
            or (
                history.kind == "CHANGE_DATE"
                and old
                and old.mode == "DAY"
                and calendar.kind == "MONTH"
            )
        )
        mode = "DAY" if start == end else "TREND" if calendar.daily or not total else "RANGE"
    elif calendar.kind == "MODEL":
        if not time or not time.start or not time.end:
            return None
        start, end = date.fromisoformat(time.start), date.fromisoformat(time.end)
        mode = time.mode
    else:
        if not registered and not (time and time.mode in ("TREND", "TREND_DESC")):
            return None
        defaulted = True
        end = calendar.anchor
        mode = "TREND" if calendar.daily or time and time.mode in ("TREND", "TREND_DESC") else "DAY"
        start = end - timedelta(days=6 if mode == "TREND" else 0)
    if mode == "TREND" and plan.grouping and plan.grouping.field == field and plan.grouping.order:
        # 按数值排日期时，时间只提供区间，日期仍是排名的分组键。
        mode = "RANGE"
    elif mode == "TREND" and time and time.mode == "TREND_DESC":
        # 日期边界重算不改变已绑定的倒序。
        mode = "TREND_DESC"
    return TimeSelection(
        field=field, mode=mode, start=start.isoformat(), end=end.isoformat(), defaulted=defaulted
    )


def same_day_member(
    job: Input, previous: Plan, plan: Plan, fixed: list[Condition], dates: list[Column]
) -> RequestedTerm | None:
    """
    用户同时回指日期、改换对象时，前后两份计划必须指向同一发布和同一列。
    """
    old = previous.time
    if (
        not old
        or old.mode != "DAY"
        or not old.start
        or old.start != old.end
        or old.field not in dates
        or plan.time
        and plan.time.field != old.field
        or previous.binding != plan.binding
        or previous.metric != plan.metric
        or previous.operation != plan.operation
        or previous.fields != plan.fields
        or previous.grouping
        or plan.grouping
        or job.context.supplement
    ):
        # 不能跨口径或把多日汇总当作一天继续查询。
        return None
    text = job.context.question
    change = re.fullmatch(
        r"\s*(?:请|再)?(?:换成|改成|换为|改为)(同一天|同一日|同日|当天)的?"
        r"([\w-]{1,80})[，,]([^，,；;。！？!?]+)[。！？!?\s]*",
        text,
    )
    if not change or has_date(change[3]):
        return None
    reference, value = change[1], change[2]
    if any(
        term.value not in (reference, value, reference + "的" + value)
        or term.mode != "INCLUDE"
        or term.action not in (None, "REPLACE")
        or term.field
        or term.replyDimension
        or term.phrase not in text
        for term in job.intent.conditions or []
    ):
        # 其余条件和显式编辑不能被局部换值覆盖。
        return None
    prior = [c for c in previous.filters if c not in fixed and c.field not in dates]
    current = [c for c in plan.filters if c not in fixed and c.field not in dates]
    if (
        len(prior) != 1
        or len(current) != 1
        or prior[0].field != current[0].field
        or any(c.member or c.exclude for c in prior + current)
        or text.count(value) != 1
    ):
        return None
    # 编码映射仍走同版值域核对，拒绝未经核实的计划参数。
    term = RequestedTerm(phrase=text, value=value, mode="INCLUDE", source="QUESTION")
    if locate(term, job.evidence, plan) == current[0]:
        return term
    return None


def linked_history(job: Input, previous: Plan) -> HistoryDecision | None:
    """
    时间位移只能作用于单日。完整日期由日历优先裁定，缺少年份的月份取历史窗口唯一年份。
    """
    link = job.intent.goal.link
    calendar = job.frame.calendar
    old = previous.time
    change = {
        "previousId": link.requestId,
        "shortValue": None,
        "offset": None,
        "continuation": True,
        "kind": "NEW",
    }
    if link.repeat and calendar.kind == "DAY":
        # 明确日期由日历唯一裁定，历史承接只能保留其他业务条件。
        change["kind"] = "CHANGE_DATE"
        return job.frame.history.model_copy(update=change)
    if calendar.kind == "MODEL" and partial_days(job.context.question):
        # 尚未解析的具体日号也不能降级为模型选中的整月。
        return None
    if (
        calendar.kind == "MONTH"
        and link.repeat
        and link.month
        and calendar.start
        and link.month == calendar.start.month
    ):
        # 已有明确完整年月时，原文窗口优先于生成模型错误的方向标记。
        change["kind"] = "CHANGE_DATE"
    elif link.period in ("NEXT_MONTH", "PREVIOUS_MONTH"):
        # 不把单日、缺月或不完整区间当作月度基准。明确的新日历窗口优先，冲突时停止。
        if not link.repeat or link.month or calendar.start:
            return None
        period = shifted_month(old, 1 if link.period == "NEXT_MONTH" else -1)
        if not period:
            return None
        change.update(start=period[0], end=period[1], kind="MONTH")
    elif link.period in ("NEXT", "PREVIOUS"):
        if not old or not old.start or old.start != old.end or calendar.start:
            return None
        change.update(kind="ADJACENT", offset=1 if link.period == "NEXT" else -1)
    elif link.month and not calendar.start:
        if not old or not old.start or not old.end:
            return None
        first, last = date.fromisoformat(old.start), date.fromisoformat(old.end)
        if first.year != last.year or first > last:
            return None
        start = first.replace(month=link.month, day=1)
        change.update(start=start, end=month_offset(start, 1) - timedelta(days=1), kind="MONTH")
    elif link.period == "SAME" and not calendar.start:
        if not old:
            return None
        change["kind"] = "KEEP_SCOPE" if link.repeat else "KEEP_DATE"
    elif link.repeat:
        if not calendar.start:
            return None
        change["kind"] = "CHANGE_DATE"
    return job.frame.history.model_copy(update=change)


def repeats_mapped_value(
    item: Condition,
    terms: list[RequestedTerm],
    evidence: list[Evidence],
    conditions: list[Condition],
) -> bool:
    """
    提议将用户原词放错列时，只认可独立绑定的唯一正式映射，禁止移除其他限制。
    """
    if not any(item.field in snippet.fields.values() for snippet in evidence):
        return False
    if (
        item.exclude
        or item.member
        or any(field == item.field and fact.get("mappings") for field, fact in fields(evidence))
    ):
        return False
    stated = [term for term in terms if term.value == item.value]
    if len(stated) != 1:
        return False
    term = stated[0]
    if term.field or term.replyDimension or term.action or term.mode != "INCLUDE":
        return False
    # 该词必须在同版所有字段的真实值域里只有一个解释，不能根据提议选择近似列。
    exact = {
        (field.table, field.column, mapping["code"])
        for field, fact in fields(evidence)
        for mapping in fact.get("mappings", [])
        if item.value in names(mapping)
    }
    return len(exact) == 1 and any(
        not condition.exclude
        and condition.field != item.field
        and (condition.field.table, condition.field.column, condition.value) in exact
        for condition in conditions
    )


def explicit_grouping(job: Input, plan: Plan, columns: list[Column]) -> Grouping | None:
    """
    从明示的分组要求恢复被规划遗漏的唯一列。不能替换已有决定或凭记忆发明维度和排行。
    """
    goal = job.intent.goal if job.intent else None
    text = job.context.question
    if (
        not goal
        or not goal.dimension
        or plan.grouping
        or not columns
        or any(column != columns[0] for column in columns)
        or goal.link
        or goal.axis
        or goal.memberCount
        or job.context.supplement
        or (goal.ranking and goal.ranking.order != "NONE")
        or (plan.time and plan.time.mode in ("TREND", "TREND_DESC", "MONTH_COMPARE"))
        or job.frame.calendar.daily
        or job.frame.calendar.kind == "COMPARE"
        or plan.operation not in ("COUNT_DISTINCT", "SUM")
        or not plan.metric
        or goal.measure != plan.metric
        or plan.metric not in text
        or text.count(goal.dimension) != 1
    ):
        # 同名多列、历史回指和其他粒度的选择都需要独立核对。
        return None
    before, _, after = text.partition(goal.dimension)
    if not re.search(r"(?:^|[\s,，；;]|\d[日号]|查询|查看|统计)(?:各个?|每一?个|按)\s*$", before):
        # 维度仅出现在日期、其他业务词或否定句中不能作为输出要求。
        return None
    if re.search(r"不(?:按|用|要|必|区分|分组)|无需|禁止|合并|汇成一", text):
        # 计划与原话的汇总或否定要求冲突，不能按单个分组提示补列。
        return None
    # 必须逐字确认维度右边界。若紧接另一列取值，只允许理解节点已独立提取的完整正向限定。
    tail = after.strip()
    if tail.startswith(("分别", "分组", "逐项")):
        # 独立的分组动词给出了明确右边界。
        return Grouping(field=columns[0])
    if before.rstrip().endswith("按"):
        # “按”也会引出过滤和计算方法，单凭介词无法确定用途。
        return None
    tails = [plan.metric, "的" + plan.metric]
    for term in job.intent.conditions or []:
        # 不使用模型补造的条件或指向历史轮次的修改。
        if term.value and term.mode == "INCLUDE" and not term.action and term.value in term.phrase:
            # 限定词在后续绑定中继续检查所属列、实际编码和方向。
            tails.extend((term.value + "的" + plan.metric, term.value + plan.metric))
    return Grouping(field=columns[0]) if tail.startswith(tuple(tails)) else None


def primary(job: Input, *, verify_text: bool = False) -> Resolution | None:
    """
    只将可核实的基础问题交给确定性引擎，未支持的公式仍用受控规划。
    """
    intent = job.intent
    if not intent or not intent.changes or not intent.goal or intent.ambiguous:
        return None
    goal = intent.goal
    change = intent.changes
    if (
        change.output == "RAW"
        or (job.context.supplement and not verify_text)
        or (goal.answer and goal.answer.calculations and change.output == "VALUE")
    ):
        return None
    link = goal.link
    previous = None
    if link:
        # 只查获准历史，不使用模型复述的成员和期间。
        previous = next(
            (
                entry.plan
                for entry in job.context.memory.recent
                if entry.requestId == link.requestId
            ),
            None,
        )
        if previous is None:
            return Resolution(action="GAP")
    label = goal.measure or (previous.metric if previous else None)
    if not label:
        return None
    try:
        if change.output in {"STATE_END", "STATE_AVG"}:
            # 状态口径不允许退化为普通跨期求和。
            return Resolution(
                action="READY",
                plan=state_plan(
                    job.evidence, goal, change, intent.conditions or [], job.frame.calendar
                ),
            )
        if change.output == "ANALYSIS":
            # 业务计算图只允许在证据齐全时进入编译。
            graph, scope_terms = graph_plan(
                job.evidence, goal, change, intent.conditions or [], job.frame.calendar
            )
            return Resolution(action="READY", plan=graph, conditions=scope_terms)
        if change.output in ("DIVIDE", "SUBTRACT"):
            # 只使用已确认的分支计划，绝不让模型提供物理子查询。
            combined = combine(
                job.evidence, goal, change, intent.conditions or [], job.frame.calendar
            )
            return Resolution(action="READY", plan=combined)
        scope = previous.binding if previous else None
        definition = select(job.evidence, label, scope)
        if change.output in FIELD_OPS or (
            previous and previous.operation in FIELD_OPS and not goal.measure
        ):
            # 正式指标与字段同名时必须先消歧，不能隐式删除固定规则。
            if definition:
                return wait("请区分正式指标与本次计算的原始字段。")
            operation = change.output if change.output in FIELD_OPS else previous.operation
            definition = temporary(job.evidence, label, scope, operation)
        if not definition or definition.rules.get("operation") not in (
            "SUM",
            "COUNT_DISTINCT",
            *FIELD_OPS,
        ):
            # 未识别到正式口径时仍需按授权候选进行概念定位。
            return None
        if definition.rules.get("unitMode") != "FIXED" or not definition.rules.get("dateField"):
            return None
        plan, conditions = expand(
            definition, goal, change, intent.conditions or [], job.frame.calendar, previous
        )
        lookup = None
        if len(conditions) == 1 and not conditions[0].exclude and not conditions[0].member:
            # 仅对本轮明确提出的单值维度核实名称边界。重用历史不重复探测。
            original = conditions[0]
            facts = [fact for col, fact in fields(definition.evidence) if col == original.field]
            labels = {f["businessName"] for f in facts if f.get("businessName")}
            source = next(
                (term for term in intent.conditions or [] if term.value == original.value), None
            )
            candidate = alternative(original.value, labels)
            mode = None
            if verify_text and source and change.output == "VALUE":
                # 两次独立提取的同一名称边界只作为候选，仍需真实取值证明。
                if source.boundary and original.value.startswith(source.boundary):
                    candidate = source.boundary
                mode = "DIRECTORY" if original.field.table != plan.fields[0].table else "TEXT"
                candidate = candidate or original.value
            if (
                candidate
                and facts
                and all(not f.get("mappings") for f in facts)
                and any(
                    t.value == original.value and t.source != "SUPPLEMENT"
                    for t in intent.conditions or []
                )
            ):
                if job.presence is None:
                    lookup = MemberQuery(condition=original, candidate=candidate, lookupMode=mode)
                elif job.presence.ambiguous or (
                    mode == "DIRECTORY" and job.presence.ambiguous is None
                ):
                    return wait("该名称未能唯一定位，请提供能区分对象的正式名称。")
                elif job.presence.original == job.presence.candidate:
                    return wait("名称无法唯一定位，请提供该对象的正式名称。")
                elif job.presence.candidate:
                    # 仅在完整名称不存在、短名称存在时按正式候选重新绑定。
                    conditions = [original.model_copy(update={"value": candidate})]
                    plan = plan.model_copy(update={"filters": conditions + definition.fixed})
        return Resolution(
            action="READY",
            plan=plan,
            lookup=lookup,
            conditions=conditions,
            previousId=link.requestId if link else None,
            retain=bool(previous and previous.metric == plan.metric),
        )
    except Unresolved as error:
        return wait(str(error))
    except (ValueError, OverflowError):
        # 不能表达的范围不进入技术修复或旧句式分支。
        return Resolution(action="GAP")


async def resolve(job: Input) -> Resolution:
    """
    首次决定可否复用。生成和修正之后使用相同授权输入收束为一份最终计划。
    """
    calendar = job.frame.calendar
    if calendar.timeIntent is None:
        # 升级前的冻结回执可能仅含局部日期。核对完整性，不改写原窗口或重新申请模型。
        checked = await calendar_scope(
            CalendarInput(
                anchor=job.context.memory.timeAnchor,
                question=job.context.question,
                supplement=job.context.supplement,
            )
        )
        if checked.multiple_windows:
            return Resolution(action="UNSUPPORTED_TIME_WINDOWS")
        if checked.kind == calendar.kind == "COMPARE" and (checked.start, checked.end) == (
            calendar.start,
            calendar.end,
        ):
            # 旧回执仅在比较月份及顺序均一致时使用重新核实的原话位置。
            calendar = checked
    if calendar.multiple_windows:
        # 即使模型已返回合法单区间或历史可以复用，也不能把它当作整题计划。
        return Resolution(action="UNSUPPORTED_TIME_WINDOWS")
    direct = primary(job)
    if direct is not None:
        # 已确定的状态不能再次按原话改写。
        return direct
    history = job.frame.history
    prior = (
        job.context.memory.recent[-1] if history.previousId and job.context.memory.recent else None
    )
    previous = prior.plan if prior and history.previousId == prior.requestId else None
    intent = job.intent
    goal = intent.goal if intent else None
    link = goal.link if goal else None
    gap = Resolution(action="GAP")
    if link:
        # 只从有权访问的冻结记录取回条件，永远不信任模型重述的旧值。
        turn = next((t for t in job.context.memory.recent if t.requestId == link.requestId), None)
        if not turn:
            return gap
        previous = turn.plan
        try:
            # 仅请求把“这几天”拆为逐日数据时，从同一轮的实际窗口核对自然日数。
            old = previous.time
            interval = re.fullmatch(
                r"\s*这([一二两三四五六七八九十百\d]+)天[，,\s]*(?:请|再)?"
                r"(?:按天|按日|逐日|每天|每日)(?:拆开|分开|分别|展开)?"
                r"(?:来)?(?:看|显示|列出|统计|展示)?[吧呢。？！?!\s]*",
                job.context.question,
            )
            if interval and link.repeat and not job.context.supplement:
                if (
                    not old
                    or old.mode != "RANGE"
                    or not old.start
                    or not old.end
                    or previous.grouping
                    or intent.conditions
                    or link.period not in ("SAME", "QUESTION")
                    or link.month
                ):
                    # 没有唯一可回指的实际汇总窗口，不能自行确定拆分的日期。
                    return gap
                start, end = date.fromisoformat(old.start), date.fromisoformat(old.end)
                if (end - start).days + 1 != stated_numbers(interval[1]).get(interval[1]):
                    return gap
                calendar = calendar.model_copy(
                    update={"kind": "RANGE", "start": start, "end": end, "daily": True}
                )
                changed = history.model_copy(
                    update={
                        "kind": "CHANGE_DATE",
                        "previousId": link.requestId,
                        "continuation": True,
                    }
                )
            else:
                changed = linked_history(job, previous)
        except (ValueError, OverflowError):
            # 历史窗口损坏或月份位移越界时，不得回退到默认日期。
            return gap
        if not changed:
            return gap
        history = changed
    edit = bool(goal and goal.filterOnly)
    reuse = (
        link.repeat
        if link
        else history.kind in ("ADJACENT", "MONTH", "WEEK", "CHANGE_DATE", "KEEP_SCOPE") or edit
    )
    if reuse and not previous:
        return gap
    if history.shortValue and previous:
        # 简短替换只接受上轮条件所在的确认列。
        if any(
            metric.get("name") == history.shortValue
            for item in job.evidence
            for metric in item.snippet.get("metrics") or []
        ):
            # 同名指标和筛选值不能仅凭简短换值指令消歧。
            return wait("请说明要更换统计指标还是筛选条件。")
        term = RequestedTerm(
            phrase=job.context.question,
            value=history.shortValue,
            mode="INCLUDE",
            action="REPLACE",
            source="QUESTION",
        )
        replacement = locate(term, job.evidence, previous)
        if replacement and any(old.field == replacement.field for old in previous.filters):
            intent = Intent(retrievalQuery=job.context.question, conditions=[term])
            job = job.model_copy(update={"intent": intent})
            reuse = True
    if edit and (
        not intent.conditions
        or goal.measure
        or goal.dimension
        or goal.memberCount
        or goal.axis
        or goal.subset
    ):
        return gap
    if intent and intent.ambiguous:
        metrics = list(
            dict.fromkeys(
                m["name"]
                for item in job.evidence
                for m in item.snippet.get("metrics") or []
                if m.get("name") and len(m["name"]) <= 32
            )
        )
        if (
            intent.ambiguity == "SCOPE"
            and goal
            and goal.measure
            and goal.measure in job.context.question
            and goal.qualifier
            and goal.qualifier in job.context.question
            and len(intent.conditions or []) == 1
            and intent.conditions[0].phrase == goal.qualifier
            and not intent.conditions[0].value
            and not intent.conditions[0].field
            and not job.context.supplement
            and not intent.scopeReference
            and not link
            and not any(
                scope_name_matches(goal.measure, {name}) or goal.measure == name for name in metrics
            )
        ):
            # 唯一未绑定的片段本身是度量限定，且当前依据没有可对应的度量，追问筛选值不能补齐知识。
            return gap
        prompts = {
            "METRIC": "你想看哪个指标？"
            + ("可查看" + "、".join(metrics[:3]) + "。" if metrics else ""),
            "RANKING": "请确认按哪个维度排名、排序方向和要取的组数。",
            "MEMBERS": "请列出要统计的对象名称或编号。",
        }
        return wait(intent.prompt or prompts.get(intent.ambiguity, "你想包含或排除哪些业务范围？"))
    if not reuse and not job.draft:
        return Resolution(action="PLAN")
    plan = previous if reuse else job.draft
    if not plan or plan.decision != "READY":
        return gap
    if missing_projection(job.context.question, plan) or missing_projection(
        job.context.supplement or "", plan
    ):
        # 已知输出缺失时不能交付部分替代结果。实际列权限仍由平台独立核对。
        return gap
    evidence = [item for item in job.evidence if item.snippet.get("binding") == plan.binding]
    if not evidence:
        # 区分缺少所选发布与已有片段的取值校验失败。
        logger.info("问数绑定拒绝，原因=EVIDENCE_MISSING")
        return gap
    definitions = [
        metric["metricRules"]
        for item in evidence
        for metric in item.snippet.get("metrics") or []
        if metric.get("name") == plan.metric and metric.get("metricRules")
    ]
    if plan.operation != "VALUES" and not definitions:
        # 区分计划未指定口径和所选发布确实没有可用定义。
        reason = "PLAN_INCOMPLETE" if not plan.metric else "METRIC_NOT_RECALLED"
        logger.info("问数范围绑定拒绝，原因=%s", reason)
        return gap
    if plan.operation != "VALUES" and any(d != definitions[0] for d in definitions):
        logger.info("问数范围绑定拒绝，原因=METRIC_CONFLICT")
        return gap
    rules = definitions[0] if definitions else {}
    if link and link.grouping and not reuse:
        # 新统计量可以换发布，只复用旧展示列；必须在新版本重新核对物理身份。
        if not previous.grouping or previous.grouping.field not in [
            field for field, _ in fields(evidence)
        ]:
            return gap
        plan = plan.model_copy(
            update={"grouping": previous.grouping.model_copy(update={"order": None, "limit": None})}
        )
    if not reuse and goal:
        # 只约束确有同版身份的分组。其它口语映射交给独立的语义复核。
        groups = identities(evidence, goal.dimension)
        if (
            goal.axis
            and plan.time
            and plan.time.mode in ("TREND", "TREND_DESC")
            and not plan.grouping
        ):
            # 时间轴已经投影业务日，重名或跨列的维度不能随之消失。
            if any(field != plan.time.field for field in groups) or (
                rules.get("dateField") and rules["dateField"] != plan.time.field.model_dump()
            ):
                return gap
            groups = []
        if groups and not plan.grouping:
            # 补齐后的列仍需经过完整语义复核和平台投影权限检查。
            grouping = explicit_grouping(job, plan, groups)
            if not grouping:
                # 原话或同版证据有歧义时不能降级交付未分组的总数。
                logger.info("问数范围绑定拒绝，原因=GROUP_MISSING")
                return gap
            plan = plan.model_copy(update={"grouping": grouping})
        elif groups and plan.grouping.field not in groups:
            # 规划给出不同列时不擅自替换。
            logger.info("问数范围绑定拒绝，原因=GROUP_CONFLICT")
            return gap
        if goal.memberCount and not goal.dimension and plan.grouping:
            return gap
    if not reuse and plan.operation != "VALUES":
        # 同名但单位、计算输入或固定约束不同的候选不能靠召回排序自动消歧。
        for item in job.evidence:
            if item.snippet.get("binding") == plan.binding:
                continue
            for other in item.snippet.get("metrics") or []:
                alternative = other.get("metricRules")
                if other.get("name") != plan.metric or not alternative or alternative == rules:
                    continue
                limits = [
                    Condition.model_validate(c) for c in alternative.get("fixedFilters") or []
                ]
                stated = (
                    [locate(term, evidence, plan) for term in (intent.conditions or [])]
                    if intent
                    else []
                )
                if any(
                    c and c.field == f.field and (c.value == f.value) == bool(c.exclude)
                    for c in stated
                    for f in limits
                ):
                    continue
                return wait("有多个已发布的统计口径，你想查哪个范围？")
    dates = []
    for item in evidence:
        for field in item.dates:
            if field not in dates:
                dates.append(field)
    fixed = [Condition.model_validate(item) for item in rules.get("fixedFilters") or []]
    if (
        previous
        and intent
        and not reuse
        and not calendar.start
        and (member := same_day_member(job, previous, plan, fixed, dates))
        and intent.scopeReference in (None, member.value)
        and (
            not link
            or (
                link.period in ("SAME", "QUESTION")
                and not link.month
                and not link.grouping
                and link.scope in (None, member.value)
            )
        )
    ):
        # 日期来自上一轮真实执行，当前对象来自新的逐字条件，两者均须通过后续核验。
        history = history.model_copy(update={"kind": "KEEP_DATE", "continuation": True})
        if link:
            # 已核实的新值不能再当作历史字段查找，保留该轮身份与日期回指。
            link = link.model_copy(update={"scope": None})
            goal = goal.model_copy(update={"link": link})
        intent = intent.model_copy(
            update={"conditions": [member], "scopeReference": None, "goal": goal}
        )
        job = job.model_copy(update={"intent": intent})
    requirement = goal.answer.requirement if goal and goal.answer else None
    if calendar.kind == "MODEL" and goal:
        if (
            goal.ranking
            and goal.ranking.order in ("ASC", "DESC")
            and plan.grouping
            and plan.grouping.order == goal.ranking.order
            and plan.grouping.field not in dates
            and goal.dimension
            and goal.dimension in job.context.question
            and not job.context.supplement
            and not reuse
            and calendar.timeIntent
            and len(calendar.timeIntent.windows) == 1
            and re.match(r"^\s*(?:请)?(?:比较|对比)", job.context.question)
        ):
            # 前置比较动词描述各组排行。去掉该动词后仍必须由日历独立给出唯一单日。
            text = re.sub(r"^\s*(?:请)?(?:比较|对比)(?:一下)?", "", job.context.question)
            comparable = await calendar_scope(
                CalendarInput(anchor=job.context.memory.timeAnchor, question=text)
            )
            if comparable.kind == "DAY" and comparable.timeIntent == calendar.timeIntent:
                calendar = comparable
        # 日期边界词可能位于分子或计次约束内。仅用已经逐字核实的业务短语消歧。
        candidates = [goal.qualifier]
        if requirement and requirement.kind in ("SHARE", "COUNT_ROWS", "SUM_ONCE"):
            candidates.extend([goal.subset, requirement.expression])
        for qualifier in candidates:
            if not qualifier:
                continue
            calendar = await calendar_scope(
                CalendarInput(
                    anchor=job.context.memory.timeAnchor,
                    question=job.context.question,
                    supplement=job.context.supplement,
                    qualifier=qualifier,
                )
            )
            if calendar.kind != "MODEL":
                break
    if calendar.multiple_windows:
        # 口径限定消歧也必须建立在完整时间意图之上。
        return Resolution(action="UNSUPPORTED_TIME_WINDOWS")
    try:
        # 仅替换或编辑历史筛选时，沿用上次实际执行的时间窗。
        # 明确变更日期仍交给日历节点，不能因本轮没有新日期而退回今天。
        if reuse and history.kind == "NEW" and calendar.kind == "NONE":
            time = previous.time
        else:
            time = bind_period(plan, calendar, dates, rules, history, previous)
    except (ValueError, OverflowError):
        return gap
    if not time and history.kind in ("ADJACENT", "CHANGE_DATE", "WEEK", "MONTH"):
        return wait(_WEEK_PROMPT if history.kind == "WEEK" else _DATE_PROMPT)
    if not time and (rules.get("dateField") or calendar.kind not in ("NONE", "MODEL")):
        return gap
    base = (
        [
            item
            for item in previous.filters
            if item not in fixed and (not time or item.field != time.field)
        ]
        if reuse
        else []
    )
    reference = link.scope if link and not reuse else intent.scopeReference if intent else None
    referenced = bool(link)
    if reference and not any(
        term.source == "SUPPLEMENT" and reference in (term.field, term.replyDimension)
        for term in intent.conditions or []
    ):
        # 只允许同一绑定已核验的原筛选提供回指，不把同名多值或排除成员当成单值。
        prior_filters = previous.filters if previous and previous.binding == plan.binding else []
        options = [
            HistoricalField(
                index=index,
                names=sorted(names(fact) | {field.column, fact["label"]}),
                excluded=bool(item.exclude),
            )
            for index, item in enumerate(prior_filters)
            for field, fact in fields(evidence)
            if field == item.field
        ]
        selected = await select_reference(ReferenceInput(dimension=reference, fields=options))
        if selected.index is None and link:
            # 简称只能在原筛选中唯一定位，不从相似度猜测，排除和多值不作肯定引用。
            hits = {item.index for item in options if any(reference in name for name in item.names)}
            if len(hits) == 1 and not prior_filters[next(iter(hits))].exclude:
                selected = selected.model_copy(update={"index": next(iter(hits))})
        if selected.index is None:
            return wait(f"请补充要查询的{reference}。")
        chosen = prior_filters[selected.index]
        if link and not goal.dimension and plan.grouping and plan.grouping.field == chosen.field:
            # 只回指唯一筛选且没有要求逐组展示，不把来源列同时投影为结果维度。
            plan = plan.model_copy(update={"grouping": None})
        if chosen not in base:
            base.append(chosen)
        referenced = True
    if intent:
        # 已唯一指明字段和值，但正式枚举没有该编码时应交由治理补齐，重复提问不会增加证据。
        for term in intent.conditions or []:
            source = job.context.supplement if term.source == "SUPPLEMENT" else job.context.question
            if (
                not source
                or not term.field
                or not term.value
                or term.field not in term.phrase
                or term.value not in term.phrase
                or term.phrase not in source
            ):
                continue
            candidates = identities(evidence, term.field)
            keys = {(f.table, f.column) for f in candidates}
            if (
                len(keys) == 1
                and any(f in candidates and fact.get("mappings") for f, fact in fields(evidence))
                and not locate(term, evidence, plan)
            ):
                # 已知字段且原词无法定位时，与未召回指标分开记录。
                logger.info("问数绑定拒绝，原因=TERM_UNBOUND")
                return gap
    if (
        goal
        and goal.population
        and plan.operation != "COUNT_SHARE"
        and plan.operation != "EXPRESSION"
        and calendar.kind == "COMPARE"
        and not set(goal.answer.calculations if goal.answer else ()).intersection(
            {"PERCENT", "TENTHS", "DIVISION"}
        )
        and job.context.question.count(goal.population) == 1
    ):
        # 跨期总体也可能限定业务范围。只有原词、列和正式映射均与提议一致才允许绑定。
        hint = RequestedTerm(
            phrase=job.context.question, value=goal.population, mode="INCLUDE", source="QUESTION"
        )
        match = locate(hint, evidence, plan)
        if (
            match
            and match in plan.filters
            and match not in base
            and match not in fixed
            and any(
                field == match.field
                and any(m["code"] == match.value for m in fact.get("mappings", []))
                for field, fact in fields(evidence)
            )
        ):
            base.append(match)
    # 只解析一次操作数，避免因目录缺口再次向用户询问已给出的条件。
    operands = internal_roles(job, plan, evidence)
    if operands is None:
        return gap
    # 每次计划只建立一份授权目录索引，所有范围检查使用同一组候选。
    words = mapped_words(evidence)
    if goal and goal.dimension and intent.conditions and not (reuse or job.context.supplement):
        # 旧的范围回执可能保留了完整复合词。只在本次选中的发布内重建原词边界。
        intent = grouped_scope(intent, job.context.question, [fact for _, fact in fields(evidence)])
        if intent.ambiguous:
            # 用户已补答过的旧回执不得反复要求澄清。
            return gap if intent.resolvesClarification else wait(intent.prompt)
        job = job.model_copy(update={"intent": intent})
    if (
        time
        and time.mode == "MONTH_COMPARE"
        and calendar.kind == "COMPARE"
        and intent
        and intent.conditions
        and not (reuse or link or job.context.supplement)
    ):
        # 先确定比较轴已承担的原词，再核对真正的业务条件和度量中的状态。
        # 同名编码、明确业务字段、排除与编辑仍须逐项绑定，不能因为碰巧像月份就删去。
        terms = [
            term
            for term in intent.conditions
            if not (
                term.mode == "INCLUDE"
                and not (term.field or term.replyDimension or term.action or term.through)
                and term.source != "SUPPLEMENT"
                and term.value
                and term.value not in words
                and term.value in term.phrase
                and term.phrase in job.context.question
                and not any(c.field != time.field and c.value == term.value for c in plan.filters)
                and repeats_comparison_period(term.value, calendar)
            )
        ]
        if len(terms) != len(intent.conditions):
            # 限定在本次解析副本，保持意图回执及原始问句不变。
            intent = intent.model_copy(update={"conditions": terms})
            job = job.model_copy(update={"intent": intent})
    if fixed and intent and not reuse:
        # 校验冻结提案，不能只在首次生成的模型输入中限制计数范围。
        if plan.metric in narrowed_counts(
            job.context.question, goal, intent.conditions, evidence, words
        ):
            logger.info("问数绑定拒绝，原因=EXCLUSION_SCOPE_CONFLICT")
            return gap
        # 用户明确覆盖全部取值时，不能用带同列固定限制的计数或其他指标代替。
        whole = [goal.whole] if goal and goal.whole else []
        whole.extend(t.value for t in intent.conditions or [] if t.mode == "INCLUDE" and t.value)
        for value in whole:
            # 真实值优先，只有原话中已确认的整列范围才与固定限制互斥。
            if (
                value not in words
                and covers_all(value)
                and len(value) > 2
                and value in job.context.question
                and any(c.field in identities(evidence, value[2:]) for c in fixed)
            ):
                logger.info("问数范围绑定拒绝，原因=SCOPE_CONFLICT")
                return gap
    if (
        intent
        and not intent.resolvesClarification
        and len(intent.conditions or []) == 1
        and not job.context.supplement
        and not plan.grouping
        and not reuse
        and not link
    ):
        # 如果没有任何已确认的同名编码，规划器复述「数量＋量词＋字段」也不能证明名单。
        term = intent.conditions[0]
        quantity = counted_dimension(term.value)
        if (
            quantity
            and term.mode == "INCLUDE"
            and not term.action
            and not term.field
            and not term.replyDimension
            and term.value in term.phrase
            and term.phrase in job.context.question
            and term.value not in words
            and any(
                quantity[1] in {name, name.removesuffix("名称")}
                for _, fact in fields(evidence)
                for name in names(fact)
            )
        ):
            return wait(LIST_SCOPE_PROMPT)
    conditions = apply_terms(job, plan, evidence, fixed, base, operands, words)
    if conditions is None:
        # 不记录用户的筛选原词、业务值或具体规划内容。
        logger.info("问数绑定拒绝，原因=TERM_UNBOUND")
        if intent and not intent.resolvesClarification and len(intent.conditions or []) == 1:
            # 总体和已发布范围的关系尚不明确时，向用户核实。
            term = intent.conditions[0]
            if (
                term.value
                and term.value in job.context.question
                and term.mode == "INCLUDE"
                and not term.action
                and not term.field
                and term.value not in words
            ):
                if goal and goal.whole and term.value in goal.whole and term.value.startswith("全"):
                    # 没有足够依据判断用户所指总体时，明确说明要核实的范围。
                    return wait(WHOLE_SCOPE_PROMPT)
        return (
            gap if intent and intent.resolvesClarification else wait("你想包含或排除哪些业务范围？")
        )
    if (
        goal
        and goal.measure
        and plan.metric
        and plan.operation in ("SUM", "COUNT_DISTINCT")
        and not (
            reuse
            or link
            or goal.subset
            or goal.population
            or goal.memberCount
            or job.context.supplement
            or intent.conditions
            and (
                calendar.kind != "COMPARE"
                or any(term.value and term.value in goal.measure for term in intent.conditions)
            )
        )
    ):
        # 双月比较中独立的其他筛选不能遮住度量里的状态，已显式提取的限制沿用原方向。
        modifier = measure_modifier(job.context.question, goal.measure, plan.metric, words)
        if modifier is None:
            # 仅保留封闭原因，禁止输出用户原词和业务编码。
            logger.info("问数绑定拒绝，原因=MODIFIER_AMBIGUOUS")
            return gap
        if modifier:
            # 经唯一性校验后只可能剩下一个列和编码。
            table, column, value = next(iter(modifier))
            field = Column(table=table, column=column)
            candidates = [c for c in plan.filters + fixed if c.field == field]
            if not candidates or any(c.value != value or c.exclude or c.member for c in candidates):
                # 不补造计划中没有的限制，也不允许以无条件总量代替。
                logger.info("问数绑定拒绝，原因=MODIFIER_MISSING")
                return gap
            if not any(c.field == field for c in fixed + conditions):
                # 固定范围只执行一次。
                conditions.append(candidates[0])
    # 显式承接时只有已核验的用户条件、所引用的筛选和新指标的固定条件可以生效。
    # 规划复述的旧固定条件不能再次加入。旧协议仍只接受原来的范围。
    for item in plan.filters if not reuse and not link else []:
        if item.field in dates or item in fixed or any(c.field == item.field for c in conditions):
            continue
        if whole_group_echo(plan, evidence, job, item.field):
            # 分组不增加用户没有要求的成员限制。
            continue
        if (
            goal
            and not goal.subset
            and not goal.population
            and not goal.memberCount
            and not job.context.supplement
            and not any(c.field == item.field for c in fixed)
            and (omitted := excluded_member(job.context.question, plan, words, item.field))
        ):
            # 同列条件只恢复一次，执行前仍按原问和完整计划独立复核。
            conditions.append(omitted)
            continue
        if (
            intent
            and goal
            and not job.context.supplement
            and (
                not goal.subset
                or (
                    # 单项趋势中误标为子集的原词须与唯一正式成员、度量和时间轴同时一致。
                    # 分子、占比和含分母的请求仍按独立操作数核验。
                    goal.axis
                    and goal.axis in job.context.question
                    and goal.measure == plan.metric
                    and plan.operation in ("SUM", "COUNT_DISTINCT")
                    and time
                    and time.mode in ("TREND", "TREND_DESC")
                    and not goal.population
                    and not goal.whole
                    and not (goal.answer and goal.answer.calculations)
                    and (not requirement or requirement.kind == "UNKNOWN")
                    and words.get(goal.subset)
                    == {(item.field.table, item.field.column, item.value)}
                )
            )
            and not goal.memberCount
            and not any(c.field == item.field for c in fixed)
            and sum(c.field == item.field for c in plan.filters) == 1
            and (
                modifier := confirmed_modifier(
                    item, job.context.question, words, plan, conditions, evidence
                )
            )
        ):
            # 完整条件继续进入独立语义审核，禁止改写固定范围。
            conditions.append(modifier)
            continue
        if (
            intent
            and not any(c.field == item.field for c in fixed)
            and repeats_mapped_value(item, intent.conditions or [], evidence, conditions)
        ):
            # 计划中的显示值不能同时作为另一列的编号参与等值比较。保留已核实的条件继续语义复核。
            continue
        if (
            history.continuation
            and previous
            and previous.binding == plan.binding
            and item in previous.filters
        ):
            conditions.append(item)
            referenced = True
        elif not intent and re.search(
            rf"(?<![A-Za-z0-9_.-]){re.escape(item.value)}(?![A-Za-z0-9_.-])",
            job.context.question + " " + (job.context.supplement or ""),
        ):
            # 旧回执缺少条件列表时只接受独立的完整字面量。
            conditions.append(item)
        elif not (
            goal
            and goal.whole
            and covers_all(goal.whole)
            and plan.grouping
            and item.field == plan.grouping.field
        ):
            # 只保留拒绝阶段及封闭原因，不记录具体原词和参数。
            logger.info("问数范围绑定拒绝，原因=UNVERIFIED_FILTER")
            return gap
    if fixed and any(item.exclude for item in conditions):
        # 只有同一正式枚举里不同的两个编码才能证明排除已被等值蕴含。
        # 保留用户原条件供独立复核，不把排除条件转换成新的状态限制。
        codes = {entry for options in words.values() for entry in options}
        implied = {
            (col.table, col.column, value)
            for rule in fixed
            if not rule.exclude
            for col in (rule.field,)
            if (col.table, col.column, rule.value) in codes
            for table, name, value in codes
            if (table, name) == (col.table, col.column) and value != rule.value
        }
        conditions = [
            item
            for item in conditions
            if not (item.exclude and (item.field.table, item.field.column, item.value) in implied)
        ]
    filters = [item for item in conditions if item not in fixed] + fixed
    if len(filters) > 8:
        return gap
    for required in rules.get("requiredFilters") or []:
        field = Column.model_validate(required)
        if len([c for c in filters if c.field == field and not c.exclude]) != 1:
            return gap if intent and intent.resolvesClarification else wait("请补充所需的筛选值。")
    result = plan.model_copy(update={"filters": filters, "time": time})
    if (
        goal
        and goal.dimension
        and plan.grouping
        and not plan.grouping.order
        and not plan.grouping.limit
        and not identities(evidence, goal.dimension)
        and not reuse
        and not link
        and job.context.question.count(goal.dimension) == 1
        and not re.search(r"分别|分组|逐项|各自|按.+统计", job.context.question)
    ):
        # 唯一取值被误当成分组维度时，只去掉同列、同码的冗余投影，保留精确筛选。
        matches = words.get(goal.dimension, set())
        # 同列同值已经被正向限定时才可消除重复分组。
        if len(matches) == 1 and any(
            c.field == plan.grouping.field
            and not c.exclude
            and not c.member
            and (c.field.table, c.field.column, c.value) in matches
            for c in conditions
        ):
            result = result.model_copy(update={"grouping": None})
    if (
        calendar.kind == "COMPARE"
        and goal
        and not goal.dimension
        and not goal.memberCount
        and not reuse
        and not link
        and plan.grouping
        and not plan.grouping.order
        and not plan.grouping.limit
        and (not goal.ranking or goal.ranking.order == "NONE")
    ):
        # 自然月是比较轴。已限定唯一成员的列不再额外分组，显式维度、排名或多值均保留。
        members = [item for item in conditions if item.field == plan.grouping.field]
        same_date = (
            time
            and not calendar.daily
            and time.mode == "MONTH_COMPARE"
            and time.field == plan.grouping.field
            and rules.get("dateField") == time.field.model_dump()
            and (not plan.time or plan.time.field == time.field)
        )
        if same_date or (len(members) == 1 and not members[0].exclude and not members[0].member):
            # 月份投影已使用同一业务日，不能再按每天分组。其他列仍须独立核实。
            result = result.model_copy(update={"grouping": None})
    # 只保存可对比的结构信息，不输出业务名称、具体取值或原始模型响应。
    logger.info(
        "问数范围绑定完成，operation=%s，fixed=%d，conditions=%d，grouped=%s",
        result.operation,
        len(fixed),
        len(conditions),
        result.grouping is not None,
    )
    return Resolution(
        action="READY",
        plan=result,
        conditions=conditions,
        retain=reuse,
        previousId=history.previousId
        if reuse or referenced or history.kind == "KEEP_DATE"
        else None,
    )
