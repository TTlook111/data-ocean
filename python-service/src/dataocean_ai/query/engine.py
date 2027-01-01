"""
基础问数的确定性展开。只接收结构化需求和同版目录，不解析问句或模型 SQL。
"""

from dataclasses import dataclass

from dataocean_ai.query.calendar_scope import CalendarScope
from dataocean_ai.query.contracts import (
    FIELD_OPS,
    FORMAL_ARITY,
    FORMAL_OPS,
    Changes,
    Column,
    Condition,
    Grouping,
    Operand,
    Plan,
    QueryGoal,
    RequestedTerm,
)
from dataocean_ai.query.members import Unresolved, constrained, dimension, member
from dataocean_ai.query.roles import names
from dataocean_ai.query.state import merge, reset_history, window
from dataocean_ai.query.terms import Evidence


@dataclass(frozen=True)
class Definition:
    """
    身份和公式均来自选定发布修订，不能跨绑定猜测同名定义。
    """

    # 发布绑定。
    binding: str
    # 指标的目录事实。
    fact: dict
    # 同片段的可执行规则。
    rules: dict
    # 本轮该版本的可见依据。
    evidence: list[Evidence]

    @property
    def fixed(self) -> list[Condition]:
        """
        正式条件每次按定义展开，禁止用户操作覆盖。
        """
        return [Condition.model_validate(f) for f in self.rules["fixedFilters"]]

    @property
    def dimensions(self) -> list[Column]:
        """
        只允许正式指标中明确授权的同版维度。
        """
        ids = self.fact.get("dimensions")
        if ids is None:
            return []
        return [
            next(e.fields[i] for e in self.evidence if i in e.fields)
            for i in dict.fromkeys(ids)
            if any(i in e.fields for e in self.evidence)
        ]


def select(evidence: list[Evidence], label: str, binding: str | None = None) -> Definition | None:
    """
    精确名称和已确认别名只允许命中一个稳定身份。
    """
    choices = {}
    by_measure = {}
    for item in evidence:
        snippet = item.snippet
        if binding and snippet.get("binding") != binding:
            continue
        for fact in (snippet.get("semantic") or {}).get("concepts", []):
            if fact["kind"] != "METRIC":
                continue
            source = snippet["binding"]
            for metric in snippet.get("metrics") or []:
                # 片段中缺少可执行定义时不能用相似文本代替。
                if metric["name"] != fact["label"] or not metric.get("metricRules"):
                    continue
                key = (source, fact["id"], fact.get("revision"))
                choice = Definition(
                    source,
                    fact,
                    metric["metricRules"],
                    [e for e in evidence if e.snippet["binding"] == source],
                )
                if label not in (names(fact) | {fact["label"]}):
                    # 只有无固定范围的单列正式求和确实等于原始度量时，才允许按列业务名定位。
                    rule = choice.rules
                    matches = [
                        item.fields[col["id"]]
                        for col in (snippet.get("semantic") or {}).get("concepts", [])
                        if col["kind"] == "COLUMN"
                        and col["id"] in item.fields
                        and label in names(col)
                    ]
                    if (
                        rule.get("operation") == "SUM"
                        and not rule.get("fixedFilters")
                        and not rule.get("requiredFilters")
                        and rule.get("unitMode") == "FIXED"
                        and len(matches) == 1
                        and rule.get("fields") == [matches[0].model_dump()]
                    ):
                        by_measure[key] = choice
                    continue
                if key in choices and choices[key].rules != choice.rules:
                    raise Unresolved("同一指标存在不一致的定义，请核实使用的版本。")
                choices[key] = choice
    if not choices and not binding:
        # 同版历史只能沿用原指标身份，不能用字段别名进行替换。
        choices = by_measure
    if len(choices) > 1:
        raise Unresolved("有多个可用的指标口径，请指定具体定义。")
    return next(iter(choices.values()), None)


def temporary(
    evidence: list[Evidence], label: str, binding: str | None = None, operation: str = "FIELD_SUM"
) -> Definition:
    """
    仅允许已发布字段的显式求和资格和单一业务时间，不改写任何正式指标。
    """
    if operation not in FIELD_OPS:
        raise Unresolved("未获准的字段运算。")
    options = {}
    for item in evidence:
        source = item.snippet["binding"]
        if binding and binding != source:
            continue
        concepts = (item.snippet.get("semantic") or {}).get("concepts", [])
        for fact in concepts:
            col = item.fields.get(fact["id"])
            if fact["kind"] != "COLUMN" or not col or label not in names(fact):
                continue
            # 只有明确确认的结构化授权标记才表示可加，不能根据数字类型推断。
            uses = {v["path"]: v["value"] for v in fact.get("usageFacts", [])}
            if (
                (
                    uses.get("fieldRole") != "MEASURE"
                    and not (
                        operation in {"FIELD_COUNT", "FIELD_COUNT_DISTINCT"}
                        and uses.get("fieldRole") in {"IDENTIFIER", "CATEGORY", "TEXT"}
                    )
                )
                or uses.get("usageRule") != operation.removeprefix("FIELD_")
                or not uses.get("unit")
            ):
                continue
            linked = [c for c in concepts if c.get("objectId") == fact.get("objectId")]
            if not any(c["kind"] == "TABLE" and c.get("grain") for c in linked):
                continue
            dates = []
            dims = []
            for c in linked:
                # 时间和维度也必须由同一授权片段确认。
                if c["kind"] != "COLUMN" or c["id"] not in item.fields:
                    continue
                props = {v["path"]: v["value"] for v in c.get("usageFacts", [])}
                field = item.fields[c["id"]]
                if field.table != col.table:
                    continue
                if (
                    props.get("fieldRole") == "TIME"
                    and props.get("timeSemantics")
                    and field in item.dates
                ):
                    dates.append(field)
                if props.get("fieldRole") in ("TEXT", "CATEGORY"):
                    dims.append(c["id"])
            if len(dates) != 1:
                continue
            rule = {
                "unitMode": "FIXED",
                "unit": uses["unit"],
                "operation": operation,
                "fields": [col.model_dump()],
                "dateField": dates[0].model_dump(),
                "fixedFilters": [],
            }
            options[(source, fact["id"], fact.get("revision"))] = Definition(
                source, {**fact, "label": label, "dimensions": dims}, rule, [item]
            )
    if len(options) != 1:
        raise Unresolved("无法唯一核实字段运算资格、单位、统计粒度与业务日。")
    return next(iter(options.values()))


def expand(
    definition: Definition,
    goal: QueryGoal,
    change: Changes,
    terms: list[RequestedTerm],
    calendar: CalendarScope,
    previous: Plan | None,
) -> tuple[Plan, list[Condition]]:
    """
    沿用可核实的用户条件，按当前定义重建正式度量、时间和名单。
    """
    rules = definition.rules
    op = rules.get("operation")
    count = len(rules.get("fields") or [])
    # 单个正式复合指标直接引用发布时核过的列序，不拆成多个自由计算的字段。
    expected = 1 if op in FIELD_OPS else FORMAL_ARITY.get(op)
    if not 1 <= count <= 4 if op == "EXPRESSION" else count != expected:
        raise Unresolved("正式指标的计算输入不完整，请核实发布定义。")
    if not rules.get("dateField") or rules.get("unitMode") != "FIXED" or not rules.get("unit"):
        raise Unresolved("该指标缺少可直接使用的业务日或固定单位。")
    if change.unit and change.unit != rules["unit"]:
        raise Unresolved("要求的单位与正式定义不同，请明确换算依据。")
    when = window(
        change,
        Column.model_validate(rules["dateField"]),
        calendar,
        previous.time if previous else None,
    )
    dims = definition.dimensions
    fixed = definition.fixed
    old = []
    grouping = None
    if previous:
        # 先剥离旧公式约束，不能将旧指标固定条件带入新定义。
        prior = (
            temporary(
                definition.evidence, previous.metric or "", previous.binding, previous.operation
            )
            if previous.operation in FIELD_OPS
            else select(definition.evidence, previous.metric or "", previous.binding)
        )
        if not prior or previous.operation not in (*FORMAL_OPS, *FIELD_OPS):
            raise Unresolved("上一轮的指标依据已不可用，请重新指定。")
        old = [
            x
            for x in previous.filters
            if x not in prior.fixed and (not previous.time or x.field != previous.time.field)
        ]
        grouping, old = reset_history(previous.grouping, old, change, goal.dimension, goal.ranking)
        if any(x.field not in dims for x in old) or (grouping and grouping.field not in dims):
            raise Unresolved("上轮的维度与本次指标不兼容，请明确保留范围。")
    actions = []
    for term in terms:
        # 固定约束仅能核实或报告冲突，不能参与增删。
        condition = member(definition.evidence, dims, fixed, term)
        if constrained(condition, fixed):
            if term.action == "REMOVE":
                raise Unresolved("正式指标的固定条件不能直接撤销。")
            continue
        actions.append((term.action, condition))
    actual = merge(old, actions)
    for required in rules.get("requiredFilters") or []:
        # 需要单值范围的指标不能擅自汇总多个对象。
        matched = [x for x in actual if x.field.model_dump() == required]
        if len(matched) != 1 or matched[0].exclude:
            raise Unresolved("该指标需要明确的单一筛选值。")
    rank = goal.ranking
    if (
        rank
        and rank.limit is not None
        and rank.order is None
        and grouping
        and grouping.order
        and not goal.dimension
    ):
        # 单独编辑数量时沿用已校验的排序方向。
        rank = rank.model_copy(update={"order": grouping.order})
    if goal.dimension or (rank and rank.order in ("ASC", "DESC")):
        field = (
            dimension(definition.evidence, dims, goal.dimension)
            if goal.dimension
            else (grouping.field if grouping else None)
        )
        if not field:
            raise Unresolved("请明确要按哪个维度排名。")
        grouping = Grouping(
            field=field,
            order=rank.order if rank and rank.order != "NONE" else None,
            limit=rank.limit if rank else None,
        )
    if grouping and when.mode.startswith("TREND") and (grouping.order or grouping.limit):
        # 分组内排名与跨期排名需在汇总后决定。
        raise Unresolved("请明确排名是按各期分别计算还是按整个期间计算。")
    if rank and rank.limit and (not grouping or not grouping.order):
        raise Unresolved("请明确排名依据。")
    if op == "COUNT_SHARE":
        # 分子专属条件不可用于缩小总体。
        subset = Column.model_validate(rules["fields"][1])
        if (grouping and grouping.field == subset) or any(
            c.field == subset for c in actual + fixed
        ):
            raise Unresolved("分组或条件会改变该指标的分母，请明确总体。")
    plan = Plan(
        decision="READY",
        binding=definition.binding,
        metric=definition.fact["label"],
        operation=rules["operation"],
        unit=rules["unit"],
        fields=rules["fields"],
        filters=actual + fixed,
        time=when,
        grouping=grouping,
    )
    return plan, actual


def combine(
    evidence: list[Evidence],
    goal: QueryGoal,
    change: Changes,
    terms: list[RequestedTerm],
    calendar: CalendarScope,
) -> Plan:
    """
    有界计算图只允许同版的两个标量分支。每个分支独立展开，禁止连接原始明细。
    """
    if (
        goal.link
        or goal.dimension
        or terms
        or change.grain != "TOTAL"
        or not change.operand
        or not goal.measure
        or goal.measure == change.operand
        or change.period != "GIVEN"
        or (goal.ranking and goal.ranking.order not in (None, "NONE"))
    ):
        raise Unresolved("请指定同一期间内两个独立汇总量的计算，不附加分组或名单。")
    leaves = []
    binding = None
    for name in (goal.measure, change.operand):
        # 身份必须在本轮候选中唯一，不能在全库里搜索可凑出的值。
        selected = select(evidence, name)
        if not selected or (binding and selected.binding != binding):
            raise Unresolved("需要可以在同一发布版本内核实的两个指标。")
        binding = selected.binding
        branch, _ = expand(
            selected, goal, change.model_copy(update={"unit": None}), [], calendar, None
        )
        if branch.operation not in ("SUM", "COUNT_DISTINCT") or branch.grouping or not branch.time:
            raise Unresolved("目前只能组合独立的单值聚合。")
        leaves.append(
            Operand(
                metric=branch.metric,
                operation=branch.operation,
                field=branch.fields[0],
                time=branch.time,
                unit=branch.unit,
                filters=branch.filters,
            )
        )
    left, right = leaves
    if left.metric == right.metric or (left.time.start, left.time.end) != (
        right.time.start,
        right.time.end,
    ):
        raise Unresolved("两项输入没有独立身份或统计期间不一致。")
    if change.output == "SUBTRACT":
        if left.unit != right.unit:
            raise Unresolved("单位不同，无法直接相减。")
        op, unit = "TOTAL_DIFFERENCE", left.unit
    elif change.output == "DIVIDE":
        # 比率不自动转百分数，零分母保留空值。
        op = "TOTAL_RATIO"
        unit = "倍" if left.unit == right.unit else left.unit + "/" + right.unit
    else:
        raise Unresolved("请明确两项指标之间的运算。")
    if change.unit and change.unit != unit:
        raise Unresolved("指定单位与计算结果不一致。")
    return Plan(
        decision="READY",
        binding=binding,
        operation=op,
        metric=None,
        unit=unit,
        fields=[left.field, right.field],
        filters=[],
        operands=leaves,
    )
