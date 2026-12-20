"""将已理解的业务目标绑定到授权指标。规划与参数修复共用同一入口。"""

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
from dataocean_ai.query.roles import complete_subset, names


def compatible(kind: str, plan: Plan) -> bool:
    """判断一个结果能否覆盖所需运算。多列、多个期间和分组可以独立交付多个值。"""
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
    """分子只从正式表达式取。显式总体限制、否定和并列子集不能靠删筛选解决。"""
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
    """每单位的书写差异不改变分母或量纲。"""
    return text.strip().replace("／", "/").replace("每", "/")


def bind_metric(job: ModelJob, plan: Plan) -> Plan:
    """只接受同版唯一物理定义，按显式引用填入字段，不替换模型已经给出的相反选择。"""
    goal = job.goal
    if plan.decision != "READY" or not goal or not goal.answer:
        return plan
    gap = Plan(decision="NO_KNOWLEDGE")
    selected = [item for item in job.evidence if item.get("binding") == plan.binding]
    rules = [
        item["metricRules"]
        for snippet in selected
        for item in snippet.get("metrics") or []
        if item.get("name") == plan.metric and item.get("metricRules")
    ]
    if rules and any(item != rules[0] for item in rules):
        return gap
    rule = rules[0] if rules else {}
    operation = rule.get("operation")
    fields = [Column.model_validate(f) for f in rule.get("fields") or []]
    if operation and fields:
        # 分母与表达式来自同一确认修订，缺字段可绑定，倒置输入或擅自增加列必须拒绝。
        if plan.operation != operation and not (
            plan.fields == fields
            and (plan.operation, operation)
            in {("SUM_RATIO", "SUM_PER_DISTINCT"), ("SUM", "SUM_DIFFERENCE")}
        ):
            return gap
        if (
            plan.fields
            and plan.fields != fields
            and not (
                plan.grouping and [f for f in plan.fields if f != plan.grouping.field] == fields
            )
        ):
            return gap
        plan = plan.model_copy(update={"operation": operation, "fields": fields})
    for kind in goal.answer.calculations:
        if not compatible(kind, plan):
            return Plan(decision=f"UNSUPPORTED_{kind}")
    if plan.operation == "VALUES":
        return plan
    if goal.memberCount and not goal.dimension and plan.grouping:
        return gap
    groups = [f for snippet in selected for f in snippet.get("groupFields") or []]
    if groups and (not plan.grouping or plan.grouping.field.model_dump() not in groups):
        return gap
    catalog = [
        c for snippet in selected for c in (snippet.get("semantic") or {}).get("concepts", [])
    ]
    if plan.operation == "COUNT_SHARE":
        return share(job, plan, catalog)
    # 单位只采用确认的完整形式。对加权均值允许省略已明确的分母，禁止转换量级。
    required = goal.answer.requirement
    requested = required.unit if required else ""
    if rule.get("unitMode") == "FIXED" and (unit := rule.get("unit")):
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
    if rule.get("unitMode") == "COLUMN" and requested:
        return plan.model_copy(update={"unit": requested})
    return plan


class Priority(BaseModel):
    """只读取原意图和有权读取的各片段指标，不传业务库内容。"""

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    intent: Intent
    metrics: list[list[dict]] = Field(min_length=2, max_length=MAX_RECALL_HITS, repr=False)


async def prioritize(job: Priority) -> RerankOrder:
    """按明确的指标或输出单位保留召回窗口中的匹配证据，不推测被省略的单位。"""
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
    preferred = named or [
        i
        for i in ids
        if requested
        and requested.unit
        and any((m.get("metricRules") or {}).get("unit") == requested.unit for m in job.metrics[i])
    ]
    if len(preferred) > MAX_PLAN_EVIDENCE:
        # 同名定义超过容量时不能按召回先后静默挑选。
        from dataocean_ai.adapters.chat import ModelFailure

        raise ModelFailure("QUERY_RESOURCE_LIMIT")
    remaining = [i for i in ids if i not in preferred]
    window = preferred + remaining[: MAX_PLAN_EVIDENCE - len(preferred)]
    return RerankOrder(order=sorted(ids, key=lambda i: i not in window))
