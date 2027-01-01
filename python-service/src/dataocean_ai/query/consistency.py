"""
在独立语言复核之前核实用户变更与编译后的日期、成员和粒度。
"""

from datetime import date, timedelta

from dataocean_ai.query.contracts import FIELD_OPS, FORMAL_OPS, CompiledShape, ModelJob, Plan


def physical(plan: Plan, shape: CompiledShape) -> str | None:
    """逐项核对写入 SQL 的谓词来源及运算，禁止漏项、重复和集合扩大。"""
    group = plan.grouping
    axis = plan.time.field if plan.time and plan.time.mode.startswith("TREND") else None
    if shape.axis != axis or shape.dimension != (group.field if group else None):
        return "GROUPING"
    if (shape.direction, shape.maximum) != ((group.order, group.limit) if group else (None, None)):
        return "RANKING"
    expected = {
        i for i, item in enumerate(plan.filters) if not plan.time or item.field != plan.time.field
    }
    last = 0
    for use in shape.predicates:
        # 复用参数、复用来源和不存在的来源都必须阻断。
        if use.position <= last or use.source not in expected:
            return "FILTER"
        expected.remove(use.source)
        last = use.position
        item = plan.filters[use.source]
        eligible = [
            x
            for x in plan.filters
            if x.field == item.field and not x.exclude and (x.member or x.field == shape.dimension)
        ]
        operator = (
            "NE" if item.exclude else "IN" if item in eligible and len(eligible) > 1 else "EQ"
        )
        if (use.field, use.operator) != (item.field, operator):
            return "FILTER"
    return "FILTER" if expected else None


def conflict(job: ModelJob) -> str | None:
    """
    仅报告属性类别。错误计划不能由语言模型放行。
    """
    change, plan, goal = job.changes, job.plan, job.goal
    selected = job.selection.selected if job.selection else None
    if plan and selected and selected.actual and (difference := physical(plan, selected.actual)):
        return difference
    if not change or not plan or not goal or plan.decision != "READY" or change.output == "RAW":
        return None
    if change.output in {"STATE_END", "STATE_AVG"}:
        # 对期末查询只派发截止日。日均查询还需核验整个业务日历。
        if (
            plan.operation != change.output
            or not plan.time
            or (plan.time.start, plan.time.end) != (change.start, change.end)
        ):
            return "PERIOD"
        if (
            job.selection
            and job.selection.selected
            and change.end not in job.selection.selected.boundDates
        ):
            return "BOUND_DATE"
        return None
    if change.program or plan.program:
        # 核对有序图及其每个输入，禁止生成提案自行增删分析步骤。
        if (
            plan.operation != "ANALYSIS"
            or not change.program
            or change.program != plan.program
            or not plan.operands
            or [leaf.metric for leaf in plan.operands] != change.program.sources
        ):
            return "PROGRAM"
        return None
    if plan.operands or change.output in ("DIVIDE", "SUBTRACT"):
        # 每个分支独立核对原始顺序、确认身份和编译日期。
        expected = {"DIVIDE": "TOTAL_RATIO", "SUBTRACT": "TOTAL_DIFFERENCE"}.get(change.output)
        if not plan.operands or plan.operation != expected or len(plan.operands) != 2:
            return "OPERATION"
        for term, leaf in zip((goal.measure, change.operand), plan.operands, strict=True):
            if leaf.metric != term:
                return "OPERAND"
            if (leaf.time.start, leaf.time.end) != (change.start, change.end):
                return "PERIOD"
        if (
            job.selection
            and job.selection.selected
            and not {change.start, change.end}.issubset(job.selection.selected.boundDates)
        ):
            return "BOUND_DATE"
        return None
    if plan.operation not in (*FORMAL_OPS, *FIELD_OPS):
        return None
    prior = None
    if goal.link:
        matches = [
            item
            for item in (job.memory or {}).get("recent", [])
            if item["requestId"] == goal.link.requestId
        ]
        if len(matches) != 1:
            return "REFERENCE"
        prior = Plan.model_validate(matches[0]["plan"])
    tm = plan.time
    if change.period == "GIVEN":
        if not tm or (tm.start, tm.end) != (change.start, change.end):
            return "PERIOD"
    if change.period in ("SAME", "NEXT", "PREVIOUS"):
        if not tm or not prior or not prior.time:
            return "REFERENCE"
        delta = timedelta(days={"SAME": 0, "NEXT": 1, "PREVIOUS": -1}[change.period])
        try:
            for before, after in ((prior.time.start, tm.start), (prior.time.end, tm.end)):
                # 起止边界都要核对，不能只验证业务日期列。
                if not before or (date.fromisoformat(before) + delta).isoformat() != after:
                    return "PERIOD"
        except (ValueError, OverflowError):
            return "PERIOD"
    if change.grain == "DAY" and (not tm or tm.mode not in ("TREND", "TREND_DESC")):
        return "GRAIN"
    if change.grain == "TOTAL" and tm and tm.mode.startswith("TREND"):
        return "GRAIN"
    if change.grain == "KEEP" and prior and prior.time and tm:
        if prior.time.mode.startswith("TREND") != tm.mode.startswith("TREND"):
            return "GRAIN"
    if goal.ranking and goal.ranking.order in ("ASC", "DESC"):
        if not plan.grouping or (plan.grouping.order, plan.grouping.limit) != (
            goal.ranking.order,
            goal.ranking.limit,
        ):
            return "RANKING"
    targets = {x.target for x in change.resets or []}
    if "GROUP" in targets and plan.grouping:
        return "GROUPING"
    if targets & {"ORDER", "LIMIT"} and (
        not prior
        or not prior.grouping
        or not plan.grouping
        or prior.grouping.field != plan.grouping.field
        or plan.grouping.limit is not None
        or plan.grouping.order != (None if "ORDER" in targets else prior.grouping.order)
    ):
        return "RANKING"
    if goal.ranking and goal.ranking.limit and not goal.ranking.order:
        if (
            not prior
            or not prior.grouping
            or not plan.grouping
            or plan.grouping != prior.grouping.model_copy(update={"limit": goal.ranking.limit})
        ):
            return "RANKING"
    if prior and prior.metric == plan.metric and prior.binding == plan.binding:
        # 没有声明修改的成员必须保留，不能依赖提案再复述一次。
        if (
            "USER_FILTERS" not in targets
            and not job.requestedTerms
            and any(x not in plan.filters for x in prior.filters)
        ):
            return "FILTER"
        if (
            prior.grouping
            and not targets & {"GROUP", "ORDER", "LIMIT"}
            and not goal.dimension
            and not goal.ranking
            and prior.grouping != plan.grouping
        ):
            return "GROUPING"
    if job.selection and job.selection.selected and tm and tm.start and tm.end:
        # 只读 Java 编译时实际绑定的日期，不能从原始计划自证。
        if not {tm.start, tm.end}.issubset(job.selection.selected.boundDates):
            return "BOUND_DATE"
    return None
