"""
将已理解的业务目标绑定到授权指标。规划与参数修复共用同一入口。
"""

import logging

from pydantic import BaseModel, ConfigDict, Field

from dataocean_ai.query.contracts import (
    MAX_PLAN_EVIDENCE,
    MAX_RECALL_HITS,
    Column,
    Intent,
    ModelJob,
    Plan,
    RerankOrder,
)
from dataocean_ai.query.roles import (
    complete_subset,
    independent_unit,
    names,
    object_tail,
    required_program,
    unavailable,
)
from dataocean_ai.semantics import Expression

logger = logging.getLogger(__name__)


def compatible(kind: str, plan: Plan) -> bool:
    """
    判断一个结果能否覆盖所需运算。多列、多个期间和分组可以独立交付多个值。
    """
    if kind == "PARALLEL":
        return bool(
            plan.grouping
            or plan.time
            and plan.time.mode == "MONTH_COMPARE"
            or plan.operation == "VALUES"
            and len(plan.fields) > 1
        )
    if kind in ("PERCENT", "TENTHS"):
        return plan.operation == "COUNT_SHARE"
    if kind in ("DIVISION", "AVERAGE"):
        return plan.operation in ("SUM_RATIO", "SUM_PER_DISTINCT")
    return kind == "PRODUCT" and plan.operation == "SUM_PRODUCT"


def share(job: ModelJob, plan: Plan, catalog: list[dict]) -> Plan:
    """
    分子只从正式表达式取。显式总体限制、否定和并列子集不能靠删筛选解决。
    """
    goal = job.goal
    tree = next(
        (
            c.get("expression")
            for c in catalog
            if c["kind"] == "METRIC" and c["label"] == plan.metric
        ),
        None,
    )
    gap = Plan(decision="NO_KNOWLEDGE")
    if not tree or tree["operator"] != "DIVIDE" or len(plan.fields) != 2:
        return gap
    left, right = tree["arguments"]
    if left["operator"] != "COUNT_DISTINCT" or right["operator"] != "COUNT_DISTINCT":
        return gap
    condition = left["arguments"][0]
    if condition["operator"] != "WHEN_EQUAL":
        return gap
    field, literal, key = condition["arguments"]
    if key != right["arguments"][0] or literal["operator"] != "LITERAL":
        return gap
    column = next((c for c in catalog if c["kind"] == "COLUMN" and c["id"] == field["value"]), None)
    if not column:
        return gap
    code = literal["value"]
    values = column.get("mappings", [])
    subset = goal.subset or ""
    matches = {item["code"] for item in values if any(name in subset for name in names(item))}
    if matches and matches != {code}:
        return gap
    if any(name in (goal.population or "") for item in values for name in names(item)):
        return Plan(decision="MISSING_SHARE_BASE")
    # 直接引用完整指标，或由主体和度量唯一组成同一名称，不能把另一状态当作正式分子。
    measure = goal.measure or ""
    subject = goal.population or goal.whole or ""
    named = plan.metric and (
        measure == plan.metric
        or measure
        and plan.metric.endswith(measure)
        and subject.endswith(plan.metric.removesuffix(measure))
        and subject in job.question
        and measure in job.question
    )
    exact = any(item["code"] == code and subset in names(item) for item in values)
    requirement = goal.answer.requirement
    if (
        not exact
        and matches == {code}
        and requirement
        and requirement.numerator == "EQUAL"
        and subject
        and subject in job.question
        and subset in job.question
    ):
        # 分子可能保留了统计对象。状态与完整名称须同属已确认编码，
        # 且剥离状态后的对象须与总体一致，不靠任意文本相似度放行。
        approved = {word for item in values if item["code"] == code for word in names(item)}
        exact = any(
            (noun := object_tail(subset, word))
            and word + noun in approved
            and subject.endswith(noun)
            and complete_subset(job.question, word)
            for word in approved
        )
    if not (
        exact
        and complete_subset(job.question, subset)
        or named
        and (not subset or subset == measure)
    ):
        return gap
    # 模型重复写入公式内部条件时，只移除完全相同的正向等值。实际用户筛选另行保留。
    outer = []
    for item in plan.filters:
        if item.field != plan.fields[1]:
            outer.append(item)
        elif item.exclude or item.value != code or not exact:
            return gap
    unit = "成" if "TENTHS" in goal.answer.calculations else "%"
    if plan.unit not in (None, "%", unit):
        return gap
    return plan.model_copy(
        update={"unit": unit, "filters": outer, "factor": 10 if unit == "成" else 100}
    )


def unit_key(text: str) -> str:
    """
    每单位的书写差异不改变分母或量纲。
    """
    return text.strip().replace("／", "/").replace("每", "/")


def metric_unit_matches(metric: dict, requested: str) -> bool:
    """
    依据同一指标的正式单位核对写法差异，不执行数量级转换。
    """
    unit = (metric.get("metricRules") or {}).get("unit")
    return bool(unit and requested and unit_key(unit) == unit_key(requested))


def program(metric: dict) -> Expression | None:
    """
    排序阶段和最终绑定读取同一份正式公式，不执行任意文本。
    """
    if (metric.get("metricRules") or {}).get("operation") != "EXPRESSION":
        return None
    return published_expression(metric.get("rule"))


def published_expression(rule: object) -> Expression | None:
    """
    目录缺项或公式层级错误时不产生可执行候选，历史重放也遵循相同规则。
    """
    if not isinstance(rule, str):
        return None
    try:
        tree = Expression.model_validate_json(rule)
        tree.validate_level()
        return tree
    except ValueError:
        # 反序列化与层级校验均可能拒绝受损的发布内容，不能回显原文。
        return None


def programs(job: ModelJob):
    """
    从已审核指标读取可执行结构，不能从用户原文或模型回包反序列化公式。
    """
    for snippet in job.evidence:
        for metric in snippet.get("metrics") or []:
            if tree := program(metric):
                # 片段身份和指标名称必须同时保留。
                yield snippet["binding"], metric["name"], tree


def weight_column(tree: Expression) -> str | None:
    """
    权重必须同时参与分子的行内乘积和分母求和，不能只凭运算符集合推断。
    """
    for node in tree.walk():
        if node.operator != "DIVIDE":
            continue
        left, right = node.arguments
        if left.operator != "SUM" or right.operator != "SUM":
            continue
        product, weight = left.arguments[0], right.arguments[0]
        if (
            product.operator == "MULTIPLY"
            and weight.operator == "COLUMN"
            and weight in product.arguments
        ):
            return weight.value
    return None


def confirmed_weight(catalog: list[dict], weight: str, column: str | None) -> bool:
    """
    用户明示的权重只允许指向本版唯一的已确认分母列。
    """
    matches = {
        ".".join(item["label"].split(".")[-2:])
        for item in catalog
        if item.get("kind") == "COLUMN"
        and item.get("label")
        and any(name.endswith(weight) for name in names(item))
    }
    return matches == {column}


def satisfies(tree: Expression, reason: str) -> bool:
    """
    只按已发布树的实际能力筛选候选，业务对象和取值另由独立语义节点核验。
    """
    nodes = list(tree.walk())
    operators = {node.operator for node in nodes}
    if reason == "MISSING_ROW_GRAIN":
        return "COUNT" in operators
    if reason == "MISSING_SUM_GRAIN":
        return tree.operator == "DISTINCT_BY"
    if reason == "MISSING_WEIGHT_BASIS":
        return weight_column(tree) is not None
    if reason == "MISSING_UNIT_SCALE":
        return "NUMBER" in operators and "SUM" in operators
    if reason == "MISSING_SHARE_EXCLUSION":
        return "COUNT_DISTINCT" in operators and "WHEN_NOT_EQUAL" in operators
    if reason == "MISSING_SHARE_UNION":
        return {"COUNT_DISTINCT", "WHEN_EQUAL", "COALESCE"} <= operators
    if reason == "MISSING_SHARE_BASE":
        return any(
            node.operator == "DIVIDE"
            and node.arguments[1].operator == "COUNT_DISTINCT"
            and node.arguments[1].arguments[0].operator == "WHEN_EQUAL"
            for node in nodes
        )
    return False


def group_options(job: ModelJob, choice: dict) -> list[dict]:
    """
    从同版目录提取展示候选。优先使用正式分组清单和精确引用，
    没有明示时不把联接键、固定条件列和运算列作为对象名称。
    """
    dimension = job.goal.dimension
    if not dimension:
        return []
    contexts = [s for s in job.evidence if s.get("binding") == choice["binding"]]
    concepts = [c for s in contexts for c in (s.get("semantic") or {}).get("concepts", [])]
    definitions = [m for m in concepts if m["kind"] == "METRIC" and m["label"] == choice["name"]]
    dimensions = [set(m["dimensions"]) for m in definitions if m.get("dimensions") is not None]
    keys = {
        ref for rel in concepts if rel["kind"] == "RELATION" for ref in rel.get("dependencies", [])
    }
    rules = choice["metricRules"]
    inputs = [*rules.get("fields", []), rules.get("dateField"), rules.get("unitField")]
    inputs.extend(f["field"] for f in rules.get("fixedFilters") or [])
    exact = []
    display = []
    for item in concepts:
        if item["kind"] != "COLUMN" or any(item["id"] not in allowed for allowed in dimensions):
            continue
        # 只提供在授权片段内有唯一物理定位的列，不能在同名表间猜测。
        label = item["label"]
        parts = label.rsplit(".", 2)
        if len(parts) < 2:
            continue
        table, column = parts[-2:]
        names_in_catalog = [s.get("tables", {}).get(table, {}).get(column) for s in contexts]
        description = next((value for value in names_in_catalog if value), None)
        if not description:
            continue
        field = {"table": table, "column": column}
        entry = {"field": field, "description": description}
        if dimension in (names(item) | {column, label}):
            if entry not in exact:
                exact.append(entry)
        elif dimensions or (
            field not in inputs and f"COLUMN:{item['objectId']}:{item['id']}" not in keys
        ):
            if entry not in display:
                display.append(entry)
    return exact or display


def expression_choices(job: ModelJob) -> list[dict] | Plan | None:
    """
    只有普通聚合无法满足的明确要求才限定候选。
    缺口、普通规划和已授权的表达式选择使用不同的返回类型。
    """
    gap = unavailable(job)
    if not gap:
        return None
    choices = []
    for snippet in job.evidence:
        for metric in snippet.get("metrics") or []:
            # 候选身份始终附带原始发布，不允许引用相同名称的其他版本。
            tree = program(metric)
            if not tree or not satisfies(tree, gap.decision):
                continue
            choice = {**metric, "binding": snippet["binding"]}
            if job.goal.dimension:
                # 分组与公式使用同一候选身份，模型只能从审核范围内选择。
                groups = group_options(job, choice)
                if not groups:
                    continue
                choice["groups"] = groups
            if choice not in choices:
                choices.append(choice)
    return choices or gap


def count_reference(plan: Plan, selected: list[dict]) -> str | None:
    """
    只补同版、同一去重键的唯一指标名。重复章节不能投票，也不能引入隐藏的固定筛选。
    """
    if not plan.binding or plan.operation != "COUNT_DISTINCT" or len(plan.fields) != 1:
        # 物理身份不完整时不靠名称相似度猜测。
        logger.info("问数指标绑定拒绝，原因=PLAN_INCOMPLETE")
        return None
    key = plan.fields[0].model_dump()
    candidates = set()
    for snippet in selected:
        # 在本次已经授权的同一发布内查找。
        for metric in snippet.get("metrics") or []:
            rules = metric.get("metricRules") or {}
            if rules.get("operation") == "COUNT_DISTINCT" and rules.get("fields") == [key]:
                # 固定条件不同的同名定义由下游完整规则比较拒绝。
                candidates.add(metric.get("name"))
    if not candidates:
        # 相同字段出现在其他运算中也不能补齐度量。
        logger.info("问数指标绑定拒绝，原因=METRIC_NOT_RECALLED")
        return None
    if len(candidates) != 1 or None in candidates:
        # 多个不同口径使用同一去重键时必须明确选择。
        logger.info("问数指标绑定拒绝，原因=PLAN_INCOMPLETE")
        return None
    return candidates.pop()


def bind_metric(job: ModelJob, plan: Plan) -> Plan:
    """
    只接受同版唯一物理定义，按显式引用填入字段，不替换模型已经给出的相反选择。
    """
    goal = job.goal
    if plan.decision != "READY" or not goal or not goal.answer:
        return plan
    gap = Plan(decision="NO_KNOWLEDGE")
    selected = [item for item in job.evidence if item.get("binding") == plan.binding]
    required = goal.answer.requirement
    count_keys = bool(
        required
        and required.kind == "COUNT_KEYS"
        and required.expression
        and required.expression in job.question
        and goal.answer.mode == "DATA"
        and not goal.subset
        and not goal.population
    )
    if count_keys and plan.operation in ("COUNT_SHARE", "SUM_PER_DISTINCT", "SUM_RATIO"):
        # 比率与每对象均值即使引用同一键也不能替代计数。
        logger.info("问数指标绑定拒绝，原因=COUNT_GRAIN_CONFLICT")
        return gap
    inferred = count_keys and plan.operation == "COUNT_DISTINCT" and not plan.metric
    if inferred:
        # 模型没有选择其他指标时才可按确切键补齐名称。
        name = count_reference(plan, selected)
        if not name:
            # 缺少或存在多份候选时，上游已记下具体原因。
            return gap
        if goal.measure and goal.measure != name:
            # 不能因去重键相同覆盖用户明确指定的其他度量。
            logger.info("问数指标绑定拒绝，原因=METRIC_CONFLICT")
            return gap
        plan = plan.model_copy(update={"metric": name})
    rules = [
        item["metricRules"]
        for snippet in selected
        for item in snippet.get("metrics") or []
        if item.get("name") == plan.metric and item.get("metricRules")
    ]
    if rules and any(item != rules[0] for item in rules):
        # 同名冲突不能用片段的先后顺序消解。
        logger.info("问数指标绑定拒绝，原因=METRIC_CONFLICT")
        return gap
    rule = rules[0] if rules else {}
    if inferred and rule.get("fixedFilters"):
        # 缺少显式指标选择时，禁止按一个键补出带隐含范围的口径。
        logger.info("问数指标绑定拒绝，原因=SCOPE_CONFLICT")
        return gap
    operation = rule.get("operation")
    fields = [Column.model_validate(f) for f in rule.get("fields") or []]
    if operation and fields:
        # 分母与表达式来自同一确认修订，缺字段可绑定，倒置输入或擅自增加列必须拒绝。
        if plan.operation != operation and not (
            plan.fields == fields
            and (plan.operation, operation)
            in {("SUM_RATIO", "SUM_PER_DISTINCT"), ("SUM", "SUM_DIFFERENCE")}
        ):
            logger.info("问数指标绑定拒绝，原因=OPERATION_CONFLICT")
            return gap
        if (
            plan.fields
            and plan.fields != fields
            and not (
                plan.grouping and [f for f in plan.fields if f != plan.grouping.field] == fields
            )
        ):
            logger.info("问数指标绑定拒绝，原因=FIELD_CONFLICT")
            return gap
        plan = plan.model_copy(update={"operation": operation, "fields": fields})
    catalog = [
        c for snippet in selected for c in (snippet.get("semantic") or {}).get("concepts", [])
    ]
    # 新意图的运算角色以独立原话核验为准，旧回执没有该结构时才读取历史权重。
    weighted = goal.answer.mode != "KNOWLEDGE" and (
        required.kind == "WEIGHTED" if required else bool(goal.weight)
    )
    if weighted:
        # 简写的汇总比值由有序输入核实，完整表达式另核对行内乘积和分母。
        if not goal.weight or goal.weight not in job.question:
            return Plan(decision="MISSING_WEIGHT_BASIS")
        if operation != "EXPRESSION" and (
            operation != "SUM_RATIO"
            or len(fields) != 2
            or not confirmed_weight(catalog, goal.weight, f"{fields[1].table}.{fields[1].column}")
        ):
            return Plan(decision="MISSING_WEIGHT_BASIS")
    if operation == "EXPRESSION":
        matches = [
            tree
            for binding, label, tree in programs(job)
            if binding == plan.binding and label == plan.metric
        ]
        if not matches or any(tree != matches[0] for tree in matches):
            return gap
        tree = matches[0]
        if weighted and not confirmed_weight(catalog, goal.weight, weight_column(tree)):
            return Plan(decision="MISSING_WEIGHT_BASIS")
        reason = unavailable(job)
        if reason and not satisfies(tree, reason.decision):
            return reason
        # 表达式的常量和单位来自授权事实，模型只指定目标，不能把公式内的条件提升到整体。
        predicates = {
            node.arguments[0].value
            for node in tree.walk()
            if node.operator in ("WHEN_EQUAL", "WHEN_NOT_EQUAL")
        }
        if any(f"{c.field.table}.{c.field.column}" in predicates for c in plan.filters):
            return gap
        if not fields or not rule.get("unit"):
            return gap
        if (
            required
            and (unit := required.unit)
            and unit in job.question
            and unit != rule["unit"]
            and unit_key(unit) != unit_key(rule["unit"])
        ):
            return Plan(decision="MISSING_UNIT_SCALE")
        return plan.model_copy(update={"unit": rule["unit"], "fields": fields})
    if any(True for _ in programs(job)) and (reason := unavailable(job)):
        return reason
    for kind in goal.answer.calculations:
        if kind == "PARALLEL" and goal.link and goal.link.grouping:
            # 目标分组将在正式解析中按前一轮实际投影绑定，缺列仍须拒绝。
            continue
        if not compatible(kind, plan):
            return Plan(decision=f"UNSUPPORTED_{kind}")
    if plan.operation == "VALUES":
        return plan
    if goal.memberCount and not goal.dimension and plan.grouping:
        return gap
    groups = [f for snippet in selected for f in snippet.get("groupFields") or []]
    if goal.axis and plan.time and plan.time.mode in ("TREND", "TREND_DESC"):
        # 日期分组归一为时间轴后仍核验同一物理列。
        if any(field != plan.time.field.model_dump() for field in groups):
            return gap
        groups = []
    if groups and (not plan.grouping or plan.grouping.field.model_dump() not in groups):
        return gap
    if plan.operation == "COUNT_SHARE":
        return share(job, plan, catalog)
    # 单位只采用确认的完整形式。对加权均值允许省略已明确的分母，禁止转换量级。
    requested = independent_unit(required.unit, goal.measure, job.question) if required else ""
    if rule.get("unitMode") == "FIXED" and (unit := rule.get("unit")):
        if (
            requested
            and requested == goal.qualifier
            and job.question.count(requested) == 1
            and not unit_key(requested).endswith(unit_key(unit))
            and (not plan.unit or unit_key(plan.unit) == unit_key(unit))
        ):
            # 已选指标的限定与单位共用唯一原文位置时，没有独立的换算要求。
            # 只在规划与正式单位一致时去重，带有正式单位的量级变化仍须核对。
            requested = ""
        for stated in (requested, plan.unit):
            if (
                stated
                and unit_key(stated) != unit_key(unit)
                and not (
                    goal.weight
                    and operation == "SUM_RATIO"
                    and unit_key(unit).startswith(unit_key(stated) + "/")
                )
            ):
                return Plan(decision="MISSING_UNIT_SCALE")
        return plan.model_copy(update={"unit": unit})
    if rule.get("unitMode") == "COLUMN" and (requested or plan.unit):
        # 同一单位列的已确认代码和名称等价，不能据此执行数量级换算。
        source = rule.get("unitField") or {}
        units = [
            m
            for item in catalog
            if item.get("kind") == "COLUMN"
            and item.get("label", "").split(".")[-2:] == [source.get("table"), source.get("column")]
            for m in item.get("mappings", [])
        ]
        choices = set()
        for value in (requested, plan.unit):
            if not value:
                continue
            codes = {m["code"] for m in units if value in names(m)}
            if len(codes) > 1:
                return Plan(decision="MISSING_UNIT_SCALE")
            choices.add(next(iter(codes), value))
        if len(choices) != 1:
            return Plan(decision="MISSING_UNIT_SCALE")
        return plan.model_copy(update={"unit": choices.pop()})
    return plan


class Priority(BaseModel):
    """
    只读取原意图和有权读取的各片段指标，不传业务库内容。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 当前问题已经核实的统计意图。
    intent: Intent
    # 按召回片段分别提供的获准指标定义。
    metrics: list[list[dict]] = Field(min_length=2, max_length=MAX_RECALL_HITS, repr=False)


async def prioritize(job: Priority) -> RerankOrder:
    """
    按明确的指标或输出单位保留召回窗口中的匹配证据，不推测被省略的单位。
    """
    goal = job.intent.goal
    ids = list(range(len(job.metrics)))
    if not goal:
        return RerankOrder(order=ids)
    requested = goal.answer.requirement if goal.answer else None
    named = [
        i
        for i in ids
        if any(m.get("name") == goal.measure and goal.measure for m in job.metrics[i])
    ]
    # 先保留满足明确计算粒度和集合要求的片段。普通同名度量不能挤掉它们。
    reason = required_program(requested) if requested and goal.answer.mode != "KNOWLEDGE" else None
    matching = [
        i
        for i in ids
        if reason
        and any((tree := program(metric)) and satisfies(tree, reason) for metric in job.metrics[i])
    ]
    units = [
        i
        for i in ids
        if requested
        and requested.unit
        and any(metric_unit_matches(m, requested.unit) for m in job.metrics[i])
    ]
    # 同名与单位必须由同一指标定义证明。短名称命中但单位矛盾时，
    # 优先保留实际计量候选，不让不相关的同名片段消耗整个窗口。
    named_units = [
        i
        for i in units
        if any(
            m.get("name") == goal.measure and metric_unit_matches(m, requested.unit)
            for m in job.metrics[i]
        )
    ]
    # 保留不匹配单位的具名定义，避免把真实单位换算缺口误变成另一个指标。
    preferred = matching or named_units or list(dict.fromkeys([*units, *named]))
    if len(preferred) > MAX_PLAN_EVIDENCE:
        # 同名定义超过容量时不能按召回先后静默挑选。
        from dataocean_ai.adapters.chat import ModelFailure

        raise ModelFailure("QUERY_RESOURCE_LIMIT")
    remaining = [i for i in ids if i not in preferred]
    window = preferred + remaining[: MAX_PLAN_EVIDENCE - len(preferred)]
    first = matching
    if (
        not reason
        and not named_units
        and units
        and requested.kind == "MEASURE"
        and (
            goal.measure in requested.expression
            if goal.measure
            else requested.unit in requested.expression
        )
        and goal.answer.mode == "DATA"
    ):
        # 关系文本可能使指标落后。只在同一条定义上核对单位和完整的度量名，
        # 不从一个片段的不同指标拼出依据，也不把相似单位当作等价。
        grounded = [
            i
            for i in units
            if any(
                len(name := m.get("name") or "") >= 2
                and (goal.measure or requested.expression).endswith(name)
                and metric_unit_matches(m, requested.unit)
                for m in job.metrics[i]
            )
        ]
        # 只前置第一份匹配依据，重复引用不挤走其他章节。唯一同单位候选仍须完整绑定。
        first = grounded[:1] or (units if len(units) == 1 else [])
    return RerankOrder(order=sorted(ids, key=lambda i: (i not in window, i not in first)))
