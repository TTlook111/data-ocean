"""
有界分析表达式。只消费已核实的度量与聚合行，不接受原文、SQL 或任意函数。
"""

from collections import defaultdict
from datetime import date, timedelta
from decimal import Decimal
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, model_validator


class Step(BaseModel):
    """
    输入编号从零开始，必须指向已存在的节点。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 每项操作的输入数量、单位与范围固定。
    op: Literal[
        "ADD",
        "SUBTRACT",
        "MULTIPLY",
        "DIVIDE",
        "GROWTH",
        "PERCENT",
        "TOTAL",
        "SHARE",
        "WEIGHTED_AVG",
        "LAG",
        "MOVING_AVG",
        "CUMULATIVE",
        "RANK",
        "TOP",
        "BOTTOM",
        "GT",
        "LT",
        "EQ",
        "AND",
        "OR",
        "ALL",
        "ANY",
        "CONSECUTIVE",
        "FILTER",
        "END",
        "TIME_AVG",
    ]
    # 左侧或唯一输入。
    left: int = Field(ge=0, lt=28)
    # 二元运算的第二项，除法时是分母。
    right: int | None = Field(default=None, ge=0, lt=28)
    # 排名数量、窗口宽度或平移周期。
    size: int | None = Field(default=None, ge=1, le=366)


BINARY = {
    "ADD",
    "SUBTRACT",
    "MULTIPLY",
    "DIVIDE",
    "GROWTH",
    "WEIGHTED_AVG",
    "GT",
    "LT",
    "EQ",
    "AND",
    "OR",
    "FILTER",
}
SIZED = {"LAG", "MOVING_AVG", "CONSECUTIVE", "TOP", "BOTTOM"}


class Program(BaseModel):
    """
    业务指标、观察日历与有向无环图。层数和规模在执行前受限。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 只接受本轮获准的业务名称，输入的顺序即索引顺序。
    sources: list[str] = Field(min_length=1, max_length=4)
    # 总计、自然日和自然月分别处理。
    period: Literal["TOTAL", "DAY", "MONTH"]
    # 多阶段运算，最后一项为唯一输出。
    steps: list[Step] = Field(min_length=1, max_length=24)
    # 额外读取的比较基期不得进入最终展示。
    baseline: int = Field(default=0, ge=0, le=365)
    # 列出命中条件的成员时不输出布尔数值。
    members: bool = False

    @model_validator(mode="after")
    def validate_graph(self):
        """
        拒绝前向引用、孤立分支和隐式读取无关指标。
        """
        if len(set(self.sources)) != len(self.sources) or any(
            not x.strip() or len(x) > 120 for x in self.sources
        ):
            raise ValueError("指标重复或为空")
        used = set()
        depth = [0] * len(self.sources)
        for step in self.steps:
            # 所有边只能向前引用，节点的入度由运算契约限定。
            refs = [step.left] + ([step.right] if step.right is not None else [])
            if (step.op in BINARY) != (step.right is not None) or (step.op in SIZED) != (
                step.size is not None
            ):
                raise ValueError("运算参数数量不符")
            if max(refs) >= len(depth):
                raise ValueError("计算图存在前向引用")
            used.update(refs)
            depth.append(max(depth[i] for i in refs) + 1)
        if len(used) != len(depth) - 1 or max(depth) > 12:
            raise ValueError("存在无用分支或超过最大深度")
        if self.baseline and (self.period == "TOTAL" or not any(s.op == "LAG" for s in self.steps)):
            raise ValueError("基期必须用于时间比较")
        return self


class Shape(BaseModel):
    """
    运算结果的类型只由已核实的输入和算子推导。
    """

    model_config = ConfigDict(extra="forbid", frozen=True)
    # 单位或无量纲标记。
    unit: str
    # 时间轴和维度轴分别记录。
    timed: bool
    grouped: bool
    # 允许跨组相加与跨期相加需独立证明。
    across_groups: bool = False
    across_time: bool = False
    # 条件序列不能用于普通算术。
    predicate: bool = False


def infer(program: Program, inputs: list[Shape]) -> list[Shape]:
    """
    在派发前推导所有节点形状，交付计算时再次独立核对。
    """
    if len(inputs) != len(program.sources):
        raise ValueError("输入不完整")
    shapes = list(inputs)
    for step in program.steps:
        # 同一个分组身份和观察期间由上游绑定证明。
        op = step.op
        a = shapes[step.left]
        b = shapes[step.right] if step.right is not None else None
        base = {"unit": a.unit, "timed": a.timed, "grouped": a.grouped}
        if b and (a.timed != b.timed or (not a.grouped and b.grouped)):
            raise ValueError("不能对齐统计粒度")
        if a.predicate != (op in {"AND", "OR", "ALL", "ANY", "CONSECUTIVE"}):
            raise ValueError("输入类型与操作不符")
        if b and b.predicate != (op in {"AND", "OR", "FILTER"}):
            raise ValueError("右侧输入类型错误")
        if op in {"ADD", "SUBTRACT", "GROWTH", "LT", "GT", "EQ"} and a.unit != b.unit:
            raise ValueError("单位不一致")
        if op in {"TOTAL", "SHARE", "WEIGHTED_AVG", "TOP", "BOTTOM", "RANK"} and not a.grouped:
            raise ValueError("缺少分组身份")
        if op in {"TOTAL", "SHARE"} and not a.across_groups:
            raise ValueError("不能累加去重、比率或已截断的分组")
        if (
            op
            in {"LAG", "MOVING_AVG", "CUMULATIVE", "ALL", "ANY", "CONSECUTIVE", "END", "TIME_AVG"}
            and not a.timed
        ):
            raise ValueError("需要时间轴")
        if op == "CUMULATIVE" and not a.across_time:
            raise ValueError("状态、去重数或比率不能累计")
        if op == "WEIGHTED_AVG" and (not b.grouped or not b.across_groups):
            raise ValueError("权重必须按同一维度可加")
        if op in {"TOTAL", "WEIGHTED_AVG"}:
            base["grouped"] = False
        if op in {"ALL", "ANY", "END", "TIME_AVG"}:
            base["timed"] = False
        if op in {"AND", "OR", "ALL", "ANY", "CONSECUTIVE", "LT", "GT", "EQ"}:
            base.update(predicate=True, unit="条件")
        elif op == "MULTIPLY":
            base["unit"] = a.unit + "×" + b.unit
        elif op == "DIVIDE":
            base["unit"] = "倍" if a.unit == b.unit else a.unit + "/" + b.unit
        elif op in {"SHARE", "GROWTH", "PERCENT"}:
            if op == "PERCENT" and a.unit != "倍":
                raise ValueError("只有无量纲比值可转换为百分数")
            base["unit"] = "%"
        elif op == "RANK":
            base["unit"] = "名次"
        if op in {"ADD", "SUBTRACT"} and a.grouped == b.grouped:
            # 总体广播的结果不能再作单位成员的可加总量。
            base.update(
                across_groups=a.across_groups and b.across_groups,
                across_time=a.across_time and b.across_time,
            )
        if op == "TOTAL":
            base["across_time"] = a.across_time
        if len(base["unit"]) > 32:
            raise ValueError("派生单位过长")
        shapes.append(Shape(**base))
    if program.members and (not shapes[-1].predicate or not shapes[-1].grouped):
        raise ValueError("成员筛选必须以分组条件为依据")
    return shapes


# 维度键与时段独立。None 表示没有该轴，绝不表示未知成员。
type Key = tuple[str | None, str | None]
type Value = Decimal | bool | None
type Series = dict[Key, Value]


def ticks(first: date, last: date, period: str) -> list[str | None]:
    """
    生成完整自然日历，不能拿相邻可见行冒充相邻业务期。
    """
    if last < first or (last - first).days > 365:
        raise ValueError("分析期间超过单次资源预算")
    if period == "TOTAL":
        return [None]
    days = [(first + timedelta(days=i)).isoformat() for i in range((last - first).days + 1)]
    if period == "MONTH":
        # 首尾残月不能直接进入连续完整月比较。
        if first.day != 1 or (last + timedelta(days=1)).day != 1:
            raise ValueError("需要完整自然月")
        return list(dict.fromkeys(d[:7] for d in days))
    return days


def arithmetic(op: str, x: Value, y: Value) -> Value:
    """
    缺失与零不可互换，除零保留未知值。
    """
    if x is None or y is None:
        return None
    match op:
        case "ADD":
            return x + y
        case "SUBTRACT":
            return x - y
        case "MULTIPLY":
            return x * y
        case "DIVIDE":
            return x / y if y else None
        case "GROWTH":
            return (x - y) * 100 / y if y else None
        case "GT":
            return x > y
        case "LT":
            return x < y
        case "EQ":
            return x == y
        case "AND":
            return x and y
        case "OR":
            return x or y
    raise ValueError("未知的二元操作")


def across_members(step: Step, left: Series, right: Series) -> Series:
    """
    保持同一时段的完整分母。先算占比再做截取，排序以成员键稳定消除并列。
    """
    out = {}
    groups = defaultdict(list)
    for key, value in left.items():
        # 期间之间没有共享分母。
        groups[key[0]].append((key, value))
    for t, items in groups.items():
        op = step.op
        if op in ("TOP", "BOTTOM", "RANK"):
            # 缺值不参加排名，不将其填成零。
            ordered = sorted(
                ((k, v) for k, v in items if v is not None),
                key=lambda p: (p[1] if op == "BOTTOM" else -p[1], p[0][1]),
            )
            for index, (key, val) in enumerate(ordered, 1):
                if op == "RANK" or index <= step.size:
                    out[key] = Decimal(index) if op == "RANK" else val
            continue
        missing = any(v is None for _, v in items)
        total = None if missing else sum(v for _, v in items)
        if op == "TOTAL":
            out[t, None] = total
        elif op == "SHARE":
            for key, val in items:
                out[key] = val * 100 / total if total else None
        elif op == "WEIGHTED_AVG":
            if {k for k, _ in items} != {k for k in right if k[0] == t}:
                raise ValueError("权重成员与数值成员不一致")
            weights = [right[k] for k, _ in items]
            if missing or any(w is None or w < 0 for w in weights) or not sum(weights):
                out[t, None] = None
            else:
                out[t, None] = sum(v * right[k] for k, v in items) / sum(weights)
    return out


def across_time(step: Step, left: Series, axis: list[str | None], baseline: int) -> Series:
    """
    对每个实体独立应用窗口，额外基期只参与比较。
    """
    out = {}
    for who in {k[1] for k in left}:
        # 建立完整日历上的数列。缺期保持未知。
        seq = [left.get((t, who)) for t in axis]
        target = seq[baseline:]
        op = step.op
        if op == "END":
            out[None, who] = target[-1]
        elif op in {"TIME_AVG", "ALL", "ANY"}:
            if None in target:
                # 不以剩余期间证明完整区间的性质。
                out[None, who] = None
            elif op == "TIME_AVG":
                out[None, who] = sum(target) / len(target)
            else:
                out[None, who] = all(target) if op == "ALL" else any(target)
        else:
            for i, t in enumerate(axis):
                if op == "LAG":
                    out[t, who] = seq[i - step.size] if i >= step.size else None
                    continue
                length = i + 1 if op == "CUMULATIVE" else step.size
                part = seq[i + 1 - length : i + 1] if i + 1 >= length else []
                if not part or None in part:
                    out[t, who] = None
                elif op == "CONSECUTIVE":
                    out[t, who] = all(part)
                else:
                    out[t, who] = sum(part) / (length if op == "MOVING_AVG" else 1)
    return out


def evaluate(
    program: Program, shapes: list[Shape], inputs: list[Series], axis: list[str | None]
) -> Series:
    """
    按拓扑顺序计算，分支对齐保留缺项，不在模型中做算术。
    """
    inferred = infer(program, shapes)
    if not axis or len(axis) <= program.baseline or len(inputs) != len(shapes):
        raise ValueError("缺少观察期间或输入")
    values = list(inputs)
    for step in program.steps:
        a = values[step.left]
        b = values[step.right] if step.right is not None else {}
        op = step.op
        if op in {"TOTAL", "SHARE", "WEIGHTED_AVG", "TOP", "BOTTOM", "RANK"}:
            out = across_members(step, a, b)
        elif op in {
            "END",
            "TIME_AVG",
            "LAG",
            "CONSECUTIVE",
            "MOVING_AVG",
            "CUMULATIVE",
            "ALL",
            "ANY",
        }:
            # 限制稀疏序列扩展产生的临时单元数量。
            if len(axis) * len({k[1] for k in a}) > 20000:
                raise ValueError("时间窗口超过计算预算")
            out = across_time(step, a, axis, program.baseline)
        elif op == "PERCENT":
            out = {key: v * 100 if v is not None else None for key, v in a.items()}
        else:
            broadcast = inferred[step.left].grouped and not inferred[step.right].grouped
            keys = set(a) if broadcast or op == "FILTER" else set(a) | set(b)
            out = {}
            for key in keys:
                y = b.get((key[0], None) if broadcast else key)
                if op == "FILTER":
                    if y is True:
                        out[key] = a[key]
                else:
                    out[key] = arithmetic(op, a.get(key), y)
        if len(out) > 20000:
            raise ValueError("中间结果超过计算预算")
        values.append(out)
    # 过滤额外读取的比较基期，不隐藏时段内真正的缺失值。
    skip = set(axis[: program.baseline])
    return {
        k: v
        for k, v in values[-1].items()
        if k[0] not in skip and (not program.members or v is True)
    }
