"""
指标入库前的正式口径核对，仅使用平台已核权的确认定义和固定字段身份。
"""

import json
import re
from dataclasses import dataclass
from datetime import date
from decimal import Decimal, InvalidOperation
from typing import Literal, Self

from pydantic import BaseModel, ConfigDict, Field, model_validator

from dataocean_ai.governance.discovery import MetricRules
from dataocean_ai.semantics import Expression

# 每次只核对一页正式定义，原有模型上下文和预算不参与此接口。
MetricCheck = Literal["DUPLICATE", "DISTINCT", "UNVERIFIED"]


class MetricStructure(BaseModel):
    """
    平台已经校验的同源结构引用，限定名仅用于定位稳定字段。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 对象及其固定结构修订仅用于记录来源身份。
    objectId: str  # noqa: N815
    # 字段所属对象的结构修订。
    objectRevision: str  # noqa: N815
    # 列的稳定身份和当前有效修订。
    fieldId: str  # noqa: N815
    # 当前列在目录中的固定修订。
    fieldRevision: str  # noqa: N815
    # 实际限定名和目录技术类型。
    label: str
    # 参与表达式核验的原生列类型。
    type: str


class MetricDefinition(BaseModel):
    """
    只包含判重必需的公式、执行约束及依赖，不传递名称、解释或资料正文。
    """

    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)
    # 纯计算公式及定义所选稳定依赖。
    rule: str | None = Field(default=None, max_length=4000)
    # 本项计算声明的依赖字段。
    fields: list[str] | None = None
    # 核对日期、单位及业务范围所使用的规则。
    metricRules: MetricRules | None = None  # noqa: N815
    # 平台已核验的实际依赖结构。
    structures: list[MetricStructure]


class MetricReviewInput(BaseModel):
    """
    同一源锁内逐批比较已经准备好的候选和当前可见的确认定义。
    """

    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)
    # 同一批候选保持顺序，当前确认页不超过固定页容量。
    proposals: list[MetricDefinition] = Field(min_length=1, max_length=6)
    # 当前批次可用于比较的已确认指标。
    confirmed: list[MetricDefinition] = Field(max_length=40)
    # 前一批的累计决定，首次为空，保持与候选原顺序一一对应。
    previous: list[MetricCheck] = Field(max_length=6)
    # 当前批次的授权和定义覆盖是否可完整核对。
    complete: bool

    @model_validator(mode="after")
    def check_size(self) -> Self:
        """
        防止回执顺序或数量脱离固定候选列表。
        """
        if self.previous and len(self.previous) != len(self.proposals):
            raise ValueError("指标判重回执数量不一致")
        return self


class MetricReviewResult(BaseModel):
    """
    按候选原顺序返回累计的确定性结果，Java 只据此保存或复用。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 对应 proposals 的完整累计决定列表。
    decisions: list[MetricCheck]
    # 本页新增的重复证明引用 confirmed 的位置，已核实的前页重复无需重新引用。
    matches: list[list[int]]


# 旧版可执行公式和现行运算树统一为有序操作数，拒绝无法识别的正文。
_FIELD = r"[^\W\d]\w*(?:\.[^\W\d]\w*){1,2}"
_SUM = re.compile(rf"SUM\s*\(\s*({_FIELD})(?:\s*([-*])\s*({_FIELD}))?\s*\)", re.I)
_DISTINCT = rf"COUNT\s*\(\s*DISTINCT\s+({_FIELD})\s*\)"
_COUNT = re.compile(_DISTINCT, re.I)
_RATIO = re.compile(
    rf"SUM\s*\(\s*({_FIELD})\s*\)\s*/\s*(?:{_DISTINCT}|SUM\s*\(\s*({_FIELD})\s*\))", re.I
)
_SHARE = re.compile(
    rf"COUNT\s*\(\s*DISTINCT\s+CASE\s+WHEN\s+({_FIELD})\s*=\s*'([\w.+ -]{{1,120}})'"
    rf"\s+THEN\s+({_FIELD})\s+END\s*\)\s*/\s*{_DISTINCT}",
    re.I,
)
# 判重使用正式目录的实际参数类型，文本编码和数值的等价关系独立。
_TEXT_TYPE = re.compile(r"(char|varchar|character|text|enum).*", re.I)
_NUMBER_TYPE = re.compile(
    r"(tinyint|smallint|mediumint|int|integer|bigint|decimal|numeric|double|float|real).*", re.I
)
_DECIMAL = re.compile(r"[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?")


def number_key(raw: str) -> str:
    """
    精确归一有界十进制参数，不经过浮点数或依赖 Decimal 的默认舍入上下文。
    """
    if not _DECIMAL.fullmatch(raw):
        raise ValueError("数值参数格式无效")
    try:
        value = Decimal(raw)
    except InvalidOperation as invalid:
        raise ValueError("数值参数无法核实") from invalid
    if not value.is_finite():
        raise ValueError("数值参数无法核实")
    if not value:
        # 所有数值零具有相同的等值条件语义。
        return "0"
    sign, digits, exponent = value.as_tuple()
    size = len(digits)
    while not digits[size - 1]:
        # 删除无意义末尾零，同时保留原数值的数量级。
        size -= 1
    exponent += len(digits) - size
    if size > 65 or abs(exponent) > 65:
        raise ValueError("数值参数超过可核实范围")
    return format(Decimal((sign, digits[:size], exponent)), "f")


def parameter_key(raw: str, native_type: str) -> str:
    """
    根据实际字段类型归一条件值。字符值保持源编码，日期只接受完整合法日期。
    """
    if len(raw) > 120:
        raise ValueError("条件值超出可核实范围")
    if _TEXT_TYPE.fullmatch(native_type):
        return raw
    if _NUMBER_TYPE.fullmatch(native_type):
        return number_key(raw)
    if native_type.casefold() == "date" and re.fullmatch(r"\d{4}-\d{2}-\d{2}", raw):
        return date.fromisoformat(raw).isoformat()
    raise ValueError("条件字段或值无法核实")


def expression(rule: str) -> Expression | None:
    """
    只解析现有正式协议支持的旧版公式，结构化表达式复用共享校验。
    """

    def column(name: str) -> Expression:
        """
        限定名稍后再绑定到已授权的稳定字段。
        """
        return Expression(operator="COLUMN", value=name)

    def unique_node(pairs: list[tuple[str, object]]) -> dict:
        """
        拒绝重复属性，不能用最后一个 JSON 值覆盖前面的实际公式节点。
        """
        node = dict(pairs)
        if len(node) != len(pairs):
            raise ValueError("公式节点含重复属性")
        return node

    rule = rule.strip()
    if rule.startswith("{"):
        return Expression.model_validate(json.loads(rule, object_pairs_hook=unique_node))
    if match := _SUM.fullmatch(rule):
        value = column(match[1])
        if match[2]:
            # 行内乘积及差额必须保留实际操作数方向。
            value = Expression(
                operator="MULTIPLY" if match[2] == "*" else "SUBTRACT",
                arguments=[value, column(match[3])],
            )
        return Expression(operator="SUM", arguments=[value])
    if match := _COUNT.fullmatch(rule):
        return Expression(operator="COUNT_DISTINCT", arguments=[column(match[1])])
    if match := _RATIO.fullmatch(rule):
        # 汇总后的比值及去重均值使用各自的分母。
        return Expression(
            operator="DIVIDE",
            arguments=[
                Expression(operator="SUM", arguments=[column(match[1])]),
                Expression(
                    operator="COUNT_DISTINCT" if match[2] else "SUM",
                    arguments=[column(match[2] or match[3])],
                ),
            ],
        )
    if (
        (match := _SHARE.fullmatch(rule))
        and match[3].casefold() == match[4].casefold()
        and match[2].strip()
    ):
        # 分子条件只作用于去重分子，源值保持原样。
        subset = Expression(
            operator="WHEN_EQUAL",
            arguments=[
                column(match[1]),
                Expression(operator="LITERAL", value=match[2]),
                column(match[3]),
            ],
        )
        return Expression(
            operator="DIVIDE",
            arguments=[
                Expression(operator="COUNT_DISTINCT", arguments=[subset]),
                Expression(operator="COUNT_DISTINCT", arguments=[column(match[4])]),
            ],
        )
    return None


@dataclass(frozen=True)
class MetricSignature:
    """
    同源字段身份、已确认运算及结构化执行范围构成业务签名。
    """

    # 按正式字段身份和运算结构规范化的计算内容。
    calculation: str
    # 已核验的全部真实依赖身份。
    dependencies: frozenset[str]

    def equivalent(self, other: "MetricSignature") -> bool:
        """
        无关补充依赖不改变同一口径，互不包含的依赖仍需确认。
        """
        return self.calculation == other.calculation and (
            self.dependencies <= other.dependencies or other.dependencies <= self.dependencies
        )


def metric_signature(metric: MetricDefinition) -> MetricSignature | None:
    """
    缺少公式、字段唯一身份或任一核心约束时，不能声明已完成判重。
    """
    if not metric.rule or not metric.metricRules or not metric.fields:
        return None
    structures = {ref.fieldId: ref for ref in metric.structures}
    if (
        len(structures) != len(metric.structures)
        or len(set(metric.fields)) != len(metric.fields)
        or set(metric.fields) != structures.keys()
    ):
        return None
    rules = metric.metricRules.model_dump()
    if any(rules.get(key) is None for key in ("dateMode", "fixedFilters", "unitMode")):
        return None
    # 明确的无约束模式下，旧记录的空值语义相同。
    for key in ("dateFieldId", "unitFieldId", "unit"):
        if not (rules.get(key) or "").strip():
            rules[key] = None
    date_id, unit_id = rules["dateFieldId"], rules["unitFieldId"]
    if (rules["dateMode"] == "BUSINESS_DAY") != bool(date_id):
        return None
    if (rules["unitMode"] == "COLUMN") != bool(unit_id) or (rules["unitMode"] == "FIXED") != bool(
        (rules.get("unit") or "").strip()
    ):
        return None
    filters = rules["fixedFilters"]
    if {item["fieldId"] for item in filters}.intersection(
        rules.get("requiredFilterFieldIds") or []
    ):
        # 矛盾范围不得参与正式判重。
        return None
    if len({item["fieldId"] for item in filters}) != len(filters) or any(
        not item["value"].strip() for item in filters
    ):
        return None
    required = {item["fieldId"] for item in filters}
    required.update(value for value in (date_id, unit_id) if value)
    for key in ("requiredFilterFieldIds", "dimensionFieldIds"):
        if rules.get(key) is not None:
            # 可用、必选维度的集合顺序不属于统计口径。
            if len(set(rules[key])) != len(rules[key]):
                return None
            required.update(rules[key])
            rules[key] = sorted(rules[key])
    if not required.issubset(structures):
        return None
    if date_id and structures[date_id].type.casefold() != "date":
        return None
    if unit_id and not _TEXT_TYPE.fullmatch(structures[unit_id].type):
        return None
    if any(
        field == date_id
        or not (
            _TEXT_TYPE.fullmatch(structures[field].type)
            or _NUMBER_TYPE.fullmatch(structures[field].type)
        )
        for field in rules.get("requiredFilterFieldIds") or []
    ):
        # 业务日期与要求用户明确的单值维度属于不同约束。
        return None

    def bind(node: Expression) -> Expression:
        """
        由本次固定依赖唯一绑定公式字段，禁止用同名字段替代。
        """
        if node.operator == "COLUMN":
            name = node.value.casefold()
            matches = [
                ref.fieldId
                for ref in structures.values()
                if ref.label.casefold() == name
                or name.count(".") == 1
                and ref.label.casefold().partition(".")[2] == name
            ]
            if len(matches) != 1:
                raise ValueError("指标公式字段未唯一核实")
            return node.model_copy(update={"value": matches[0]})
        if node.operator == "NUMBER":
            # 数值常量采用相同的精确十进制身份。
            return node.model_copy(update={"value": number_key(node.value)})
        arguments = [bind(child) for child in node.arguments]
        if node.operator in ("WHEN_EQUAL", "WHEN_NOT_EQUAL"):
            # 仅在已定位的条件字段类型下比较常量，文本编码绝不按数值转换。
            key = parameter_key(arguments[1].value, structures[arguments[0].value].type)
            arguments[1] = arguments[1].model_copy(update={"value": key})
        return node.model_copy(update={"arguments": arguments})

    try:
        for item in filters:
            # 固定条件限可明确绑定的文本或数值，业务日期仍由其专属模式核对。
            native_type = structures[item["fieldId"]].type
            if not (_TEXT_TYPE.fullmatch(native_type) or _NUMBER_TYPE.fullmatch(native_type)):
                return None
            item["value"] = parameter_key(item["value"], native_type)
        rules["fixedFilters"] = sorted(filters, key=lambda item: (item["fieldId"], item["value"]))
        tree = expression(metric.rule)
        if tree is None:
            return None
        tree.validate_level()
        legacy = not metric.rule.lstrip().startswith("{")
        if (
            not legacy
            or tree.operator == "DIVIDE"
            or tree.operator == "SUM"
            and tree.arguments[0].operator == "MULTIPLY"
        ) and rules["unitMode"] != "FIXED":
            # 结构化公式及旧复合量需要明确的固定计量单位，缺失时不能宣称已核清。
            return None
        bound = bind(tree)
    except ValueError:
        # 无法执行或无法唯一绑定的定义只能等待人工核实。
        return None
    if not any(node.operator == "COLUMN" for node in bound.walk()):
        return None
    # 旧版比值有独立的舍入、空键和百分比尺度约定，不能与任意同形状运算树合并。
    semantics = "LEGACY_RATIO" if tree.operator == "DIVIDE" and legacy else "EXPRESSION"
    return MetricSignature(
        json.dumps([semantics, bound.model_dump(), rules], ensure_ascii=False, sort_keys=True),
        frozenset(structures),
    )


def review_metrics(job: MetricReviewInput) -> MetricReviewResult:
    """
    逐页累积正式判重结果。有限参考样本或未核全的范围不能作为无重复的依据。
    """
    formal = [metric_signature(metric) for metric in job.confirmed]
    outcomes = []
    matches = []
    for index, proposal in enumerate(job.proposals):
        # 一条当前可见且有效的确认口径足以证明重复；其它未核全批次只影响无匹配结论。
        before = job.previous[index] if job.previous else None
        signature = metric_signature(proposal)
        match = next(
            (
                i
                for i, other in enumerate(formal)
                if signature and other and signature.equivalent(other)
            ),
            None,
        )
        if before == "DUPLICATE":
            outcomes.append("DUPLICATE")
            matches.append([])
        elif match is not None:
            outcomes.append("DUPLICATE")
            matches.append([match])
        elif (
            not job.complete
            or before == "UNVERIFIED"
            or signature is None
            or any(other is None for other in formal)
        ):
            outcomes.append("UNVERIFIED")
            matches.append([])
        else:
            outcomes.append("DISTINCT")
            matches.append([])
    return MetricReviewResult(decisions=outcomes, matches=matches)
