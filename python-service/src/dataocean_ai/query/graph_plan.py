"""
从已核实的业务表达式生成受控分支，在内部对已授权汇总结果执行计算。
"""

from datetime import date, timedelta
from decimal import Decimal, localcontext

from pydantic import BaseModel, ConfigDict, Field

from dataocean_ai.query.analysis import Program, Series, Shape, evaluate, infer, ticks
from dataocean_ai.query.calendar_scope import CalendarScope
from dataocean_ai.query.contracts import Changes, Operand, Plan, QueryGoal, RequestedTerm
from dataocean_ai.query.engine import expand, select
from dataocean_ai.query.members import Unresolved
from dataocean_ai.query.temporal import balance
from dataocean_ai.query.terms import Evidence


def source_shapes(program: Program, operands: list[Operand], grouped: bool) -> list[Shape]:
    """
    单列求和在确认范围内可作汇总，去重必须按目标粒度重新计算。
    """
    return [
        Shape(
            unit=leaf.unit,
            timed=program.period != "TOTAL",
            grouped=grouped,
            across_time=leaf.operation == "SUM",
            across_groups=leaf.operation == "SUM",
        )
        for leaf in operands
    ]


def graph_plan(
    evidence: list[Evidence],
    goal: QueryGoal,
    changes: Changes,
    terms: list[RequestedTerm],
    calendar: CalendarScope,
) -> tuple[Plan, list]:
    """
    每一分支只引用同一发布的获准指标，按共同物理身份对齐。
    """
    program = changes.program
    if (
        not program
        or changes.period != "GIVEN"
        or not changes.start
        or not changes.end
        or goal.link
    ):
        raise Unresolved("请明确分析的日期范围和指标。")
    if goal.ranking and goal.ranking.order in ("ASC", "DESC"):
        # 排名只有在总体和窗口计算之后执行，禁止数据库先截断。
        if program.steps[-1].op not in ("TOP", "BOTTOM", "RANK"):
            raise Unresolved("请确认排名发生在分析的哪一步。")
        if goal.ranking.limit and goal.ranking.limit != program.steps[-1].size:
            raise Unresolved("请确认要返回的排名数量。")
    left = date.fromisoformat(changes.start)
    right = date.fromisoformat(changes.end)
    ticks(left, right, program.period)
    if program.baseline:
        # 基期用于比较，不得影响目标窗口内的最终展示。
        if program.period == "DAY":
            left -= timedelta(days=program.baseline)
        else:
            month = left.year * 12 + left.month - 1 - program.baseline
            left = date(month // 12, month % 12 + 1, 1)
    ticks(left, right, program.period)
    source_goal = goal.model_copy(update={"ranking": None})
    period = changes.model_copy(
        update={
            "grain": "TOTAL" if program.period == "TOTAL" else "DAY",
            "unit": None,
            "start": left.isoformat(),
        }
    )
    if (calendar.start and calendar.start.isoformat() != changes.start) or (
        calendar.end and calendar.end != right
    ):
        raise Unresolved("日历和分析期间存在冲突。")
    # 输入的日期已核实，下面只展开获得批准的额外基期。
    clock = CalendarScope(anchor=calendar.anchor, start=left, end=right, kind="RANGE")
    roots = []
    binding = None
    grouping = None
    common = []
    for name in program.sources:
        definition = select(evidence, name)
        if (
            not definition
            or name != definition.fact["label"]
            or (binding and definition.binding != binding)
        ):
            raise Unresolved("请确认各输入的同版正式定义。")
        binding = definition.binding
        plan, filters = expand(definition, source_goal, period, terms, clock, None)
        if plan.operation not in ("SUM", "COUNT_DISTINCT"):
            raise Unresolved("该复合指标还不能作为分析图的基础分支。")
        if roots and (grouping != plan.grouping or filters != common):
            # 相同显示名并不证明两个分支的物理身份相同。
            raise Unresolved("各指标没有共同的分组身份或筛选范围。")
        grouping, common = plan.grouping, filters
        roots.append(
            Operand(
                metric=name,
                operation=plan.operation,
                field=plan.fields[0],
                time=plan.time,
                unit=plan.unit,
                filters=plan.filters,
            )
        )
    final = infer(program, source_shapes(program, roots, bool(grouping)))[-1]
    if changes.unit and changes.unit != final.unit:
        raise Unresolved("输出单位和运算结果不一致。")
    return Plan(
        decision="READY",
        binding=binding,
        operation="ANALYSIS",
        unit=final.unit,
        fields=[leaf.field for leaf in roots],
        filters=common,
        operands=roots,
        program=program,
        grouping=grouping,
    ), common


class Materialized(BaseModel):
    """
    单次查询回传的有界汇总行。计算过程中不得调用模型或查库。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 已通过编译、独立核对的计划。
    plan: Plan
    # 每行依次为分支编号、时间键、实体键、数值。
    rows: list[list[str | None]] = Field(max_length=2000, repr=False)


class Delivery(BaseModel):
    """
    结果只包含固定轴及一个已确认单位的值。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 日期列和实体列的存在性。
    timed: bool
    grouped: bool
    # 运算结果。
    rows: list[list[str | None]] = Field(max_length=2000)


def materialize(job: Materialized) -> Delivery:
    """
    分支值只能经同一轴身份唯一定位，缺失、重行或截断不能隐式覆盖。
    """
    plan = job.plan
    if plan.operation in ("STATE_END", "STATE_AVG") and plan.time:
        # 只对有完整性凭证的结果计算日均或期末。
        amount = balance(
            job.rows,
            date.fromisoformat(plan.time.start),
            date.fromisoformat(plan.time.end),
            plan.operation == "STATE_AVG",
        )
        return Delivery(timed=False, grouped=False, rows=[[format(amount, "f")]])
    operands = plan.operands
    program = plan.program
    if (
        not operands
        or not program
        or plan.operation != "ANALYSIS"
        or [leaf.metric for leaf in operands] != program.sources
    ):
        raise ValueError("缺少分支定义")
    shapes = source_shapes(program, operands, bool(plan.grouping))
    output = infer(program, shapes)[-1]
    if output.unit != plan.unit:
        raise ValueError("单位不一致")
    period = operands[0].time
    axis = ticks(date.fromisoformat(period.start), date.fromisoformat(period.end), program.period)
    series: list[Series] = [{} for _ in operands]
    with localcontext() as ctx:
        # 保留高精度小数，避免在中间步骤使用二进制浮点数。
        ctx.prec = 38
        for row in job.rows:
            if len(row) != 4 or row[0] not in {str(i) for i in range(len(operands))}:
                raise ValueError("分支回执无效")
            i = int(row[0])
            key = (row[1], row[2])
            if (
                row[1] not in axis
                or (row[2] is not None) != bool(plan.grouping)
                or key in series[i]
            ):
                raise ValueError("业务身份不唯一或期间不符")
            val = Decimal(row[3]) if row[3] is not None else None
            if val is not None and (not val.is_finite() or abs(val.adjusted()) > 100):
                raise ValueError("无效数值")
            series[i][key] = val
        result = evaluate(program, shapes, series, axis)
    rows = []
    for (t, entity), v in result.items():
        # 仅输出已经核实的轴名，不另行查找业务名称。
        current = []
        if output.timed:
            current.append(t)
        if output.grouped:
            current.append(entity)
        if isinstance(v, bool):
            current.append("是" if v else "否")
        else:
            current.append(None if v is None else format(v, "f"))
        rows.append(current)
    if program.steps[-1].op not in ("RANK", "TOP", "BOTTOM"):
        rows.sort(key=lambda r: r[:-1])
    return Delivery(timed=output.timed, grouped=output.grouped, rows=rows)
