"""
治理、知识规划和问数共用的已确认语义。
"""

import re
from typing import Literal, Self

from pydantic import BaseModel, ConfigDict, Field, model_validator


class Expression(BaseModel):
    """
    仅支持已定义元数的公式，不接收自由表达式。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 叶子保留原始字符串，尤其不能丢失编码前导零。
    operator: Literal[
        "COLUMN",
        "LITERAL",
        "SUM",
        "COUNT_DISTINCT",
        "SUBTRACT",
        "MULTIPLY",
        "DIVIDE",
        "WHEN_EQUAL",
        "WHEN_NOT_EQUAL",
        "COALESCE",
        "DISTINCT_BY",
        "COUNT",
        "ROUND",
        "NUMBER",
    ]
    # 运算节点引用的获准列或字面值。
    value: str | None = Field(default=None, min_length=1)
    # 按公式顺序排列的子表达式。
    arguments: list["Expression"] = Field(default_factory=list, max_length=3)

    @model_validator(mode="after")
    def check_arguments(self) -> Self:
        """
        元数及叶值必须同时成立。
        """
        arity = {
            "COLUMN": 0,
            "LITERAL": 0,
            "SUM": 1,
            "COUNT_DISTINCT": 1,
            "WHEN_EQUAL": 3,
            "WHEN_NOT_EQUAL": 3,
            "NUMBER": 0,
            "COUNT": 1,
            "ROUND": 1,
        }.get(self.operator, 2)
        if len(self.arguments) != arity or (self.value is None) != (arity != 0):
            raise ValueError("公式参数不完整")
        if self.operator == "NUMBER" and not re.fullmatch(
            r"[0-9]{1,12}(?:\.[0-9]{1,8})?", self.value
        ):
            raise ValueError("常量格式无效")
        return self

    def walk(self):
        """
        按表达式的原始顺序枚举操作数，保留同一列的重复引用。
        """
        yield self
        for child in self.arguments:
            yield from child.walk()

    def validate_level(self, level: str = "ROOT", depth: int = 0) -> None:
        """
        聚合值、明细操作数与固定参数不能相互代替。
        """
        if depth > 12:
            raise ValueError("公式超过最大深度")
        op = self.operator
        args = self.arguments
        if op == "DISTINCT_BY" and level == "ROOT" and all(c.operator == "COLUMN" for c in args):
            return
        if op == "ROUND" and level in ("ROOT", "TOTAL"):
            args[0].validate_level("TOTAL", depth + 1)
            return
        if op in ("SUM", "COUNT", "COUNT_DISTINCT") and level in ("ROOT", "TOTAL"):
            args[0].validate_level("ROW", depth + 1)
            return
        if op in ("MULTIPLY", "DIVIDE", "SUBTRACT") or op == "COALESCE" and level == "ROW":
            for child in args:
                child.validate_level("TOTAL" if level == "ROOT" else level, depth + 1)
            return
        if level == "ROW" and op in ("WHEN_EQUAL", "WHEN_NOT_EQUAL"):
            if args[0].operator == "COLUMN" and args[1].operator == "LITERAL":
                args[2].validate_level("ROW", depth + 1)
                return
        if level == "ROW" and op == "COLUMN" or level in ("TOTAL", "ROW") and op == "NUMBER":
            return
        raise ValueError("表达式层级错误")


class Mapping(BaseModel):
    """
    依附于具体字段的编码，不能移用到同名列。
    """

    model_config = ConfigDict(extra="forbid")
    # 数据库保存的实际编码，保留前导零。
    code: str
    # 该编码在确认修订中的业务含义。
    meaning: str
    # 允许用户指代此编码的已确认别名。
    queryAliases: str = ""  # noqa: N815


class UsageFact(BaseModel):
    """
    同版表字段解释只作为业务核验依据，不能提供 SQL 操作或权限。
    """

    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)
    # 明确允许的治理原值，禁止传入不相关的资料或样本。
    path: Literal[
        "fieldRole",
        "rowIdentity",
        "dataScope",
        "unitRequirement",
        "unit",
        "nullMeaning",
        "emptyMeaning",
        "zeroMeaning",
        "timeSemantics",
        "timeZoneMode",
        "businessTimeZone",
        "usageRule",
        "usageNotes",
        "qualityNotes",
    ]
    # 由所属条目的确认修订定位原值，不跨条目补用。
    value: str = Field(min_length=1, max_length=4000)


class Concept(BaseModel):
    """
    单个固定治理修订的同源投影。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 目标身份不依赖显示名称。
    kind: Literal["TABLE", "COLUMN", "RELATION", "METRIC"]
    # 所属目录对象的稳定标识。
    objectId: str  # noqa: N815
    # 本类治理目标的稳定标识。
    id: str
    # 当前引用的确认修订。
    revision: str
    # 供候选回看使用的受控名称。
    label: str
    # 已确认的业务名称。
    businessName: str = ""  # noqa: N815
    # 本目标允许使用的查询别称。
    aliases: str = ""
    # 表的记录粒度或指标的统计粒度。
    grain: str = ""
    # 关联的数量关系与键说明。
    cardinality: str = ""
    # 已明确适用边界的优先口径标记。
    preferred: bool = False
    # 缺失依赖不会在本次目录外自动补充。
    dependencies: list[str] = Field(default_factory=list)
    # 本次目录无法提供的依赖身份。
    missing: list[str] = Field(default_factory=list)
    # 同一确认修订的编码与别名对照。
    mappings: list[Mapping] = Field(default_factory=list, max_length=200)
    # 可用维度，空列表表示只允许整体聚合。
    dimensions: list[str] | None = Field(default=None, max_length=30)
    # 业务解释与可执行计算树分开传输。
    usageFacts: list[UsageFact] = Field(default_factory=list, max_length=14)  # noqa: N815
    # 仅对依赖齐全的正式指标提供公式树。
    expression: Expression | None = None

    @property
    def key(self) -> str:
        """
        与治理快照使用相同的复合身份。
        """
        return f"{self.kind}:{self.objectId}:{self.id}"


class SemanticCatalog(BaseModel):
    """
    只读取同一片段或同一次规划快照，拒绝混入其它版本。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 当前语义目录的协议版本。
    version: Literal[1]
    # 本次获准读取的目标和确认修订。
    concepts: list[Concept]

    @model_validator(mode="after")
    def validate_dependencies(self) -> Self:
        """
        检查依赖缺口与计算树引用，不允许隐式按名称找列。
        """
        index = {entry.key: entry for entry in self.concepts}
        if len(index) != len(self.concepts):
            raise ValueError("重复治理目标")
        for entry in self.concepts:
            # 即使是无法执行的条目，也要准确描述缺失的依据。
            if set(entry.dependencies) - index.keys() != set(entry.missing):
                raise ValueError("缺少依赖说明")
            if entry.usageFacts and (
                entry.kind not in {"TABLE", "COLUMN"}
                or len({item.path for item in entry.usageFacts}) != len(entry.usageFacts)
            ):
                # 不允许非表字段定义冒用，或同一路径出现两个来源。
                raise ValueError("使用依据与所属定义不一致")
            if entry.expression is None:
                continue
            if entry.kind != "METRIC" or entry.missing:
                raise ValueError("公式缺少依据")
            columns = {index[key].id for key in entry.dependencies if index[key].kind == "COLUMN"}
            stack = [entry.expression]
            while stack:
                # 遍历时不根据名称跨源检索。
                node = stack.pop()
                if node.operator == "COLUMN" and node.value not in columns:
                    raise ValueError("公式包含未引用列")
                stack.extend(node.arguments)
        return self
