"""
治理正文统一核验。技术引用和适用条件只依据定义，不访问模型或数据源。
"""

import re
from datetime import date
from typing import Literal
from unicodedata import normalize

from pydantic import BaseModel, ConfigDict, Field

from dataocean_ai.semantics import Expression


class Window(BaseModel):
    """
    已由治理人员确认的含端点区间。
    """

    model_config = ConfigDict(extra="forbid")
    # 开始生效日，包含当日。
    validFrom: date | None = None  # noqa: N815
    # 最后适用日，包含当日。
    validThrough: date | None = None  # noqa: N815


class DefinitionInput(BaseModel):
    """
    内部协议不接受凭据、样本或任意 SQL 命令。
    """

    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    # 待核验的业务含义。
    meaning: str | None = Field(default=None, max_length=4000)
    # 关联说明或计算公式原文。
    rule: str | None = Field(default=None, max_length=4000)
    # 已声明的使用条件与限制。
    usage: str | None = Field(default=None, max_length=4000)
    # 可单独核对的结构化适用期。
    window: Window | None = None


class Decision(BaseModel):
    """
    结构化回包不能追加额外说明或执行命令。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 当前定义能否按已声明的范围使用。
    allowed: bool
    # 核验时识别出的字段引用，仍需核对归属。
    references: list[str]


# 迁移原确认边界，只有与结构化端点一致的独立日期说明可重复出现。
_RESTRICTION = re.compile(
    "仅|只(?:适用|用于|允许|限|在|对|当|能|可|含|匹配|关联|保留|取)|限于|另限|不适用|不使用|不得|排除|剔除|不含|不计|必须|需要满足|开始适用|适用期|有效期|生效|失效|截止|截至|才能|才可|方可|(?:状态|标志|标识)\\s*(?:为|是|已|未|!=|<>|=)|(?i:\\b(?:where|only|except|unless)\\s+)|(?:<=|>=|<>|!=|=|<|>)\\s*(?:['\"]|[+-]?\\d|(?i:null|true|false)\\b)|(?<!\\d)\\d{4}\\s*[-/.]\\s*\\d{1,2}|[0-9〇零一二三四五六七八九]{4}\\s*年|[0-9一二三四五六七八九十]{1,3}\\s*月\\s*[0-9一二三四五六七八九十]{1,3}\\s*(?:日|号)"
)
_START_NOTE = re.compile(
    "(?:自|从)?(\\d{4}-\\d{2}-\\d{2})(?:起(?:生效|适用)?|开始(?:生效|适用))(?:\\(含当日\\))?"
)
_END_NOTE = re.compile("(?:截至|截止至)(\\d{4}-\\d{2}-\\d{2})(?:\\(含当日\\))?")
_RANGE_NOTE = re.compile(
    "(?:适用期[:：])?(?:自|从)?(\\d{4}-\\d{2}-\\d{2})(?:至|到)(\\d{4}-\\d{2}-\\d{2})(?:\\(含起止日\\))?"
)
_CLAUSES = re.compile("[\\r\\n。；;，,]+")
_QUALIFIED = re.compile(r"(?:[^\W\d]\w*\.){1,2}[^\W\d]\w*")


def independent_note(window: Window, clause: str) -> bool:
    """
    日期文字只能复述已确认的端点，不能定义或拓宽窗口。
    """
    note = "".join(clause.split())
    start, end = window.validFrom, window.validThrough
    if not start and not end and re.fullmatch(r"(?:日期|时间)?适用期[:：]?(?:不限|无限制)", note):
        return True
    if match := _START_NOTE.fullmatch(note):
        return str(start) == match[1]
    if match := _END_NOTE.fullmatch(note):
        return str(end) == match[1]
    if match := _RANGE_NOTE.fullmatch(note):
        return str(start) == match[1] and str(end) == match[2]
    return False


def inspect_definition(job: DefinitionInput) -> Decision:
    """
    只提取实际字段引用，字符串常量不能冒充依赖。
    """
    text = " ".join((job.meaning or "", job.rule or "", job.usage or ""))
    stripped = re.sub(r"""'(?:''|[^'])*'|"(?:""|[^"])*" """.strip(), "", text)
    refs = list(dict.fromkeys(_QUALIFIED.findall(stripped)))
    if job.rule and job.rule.strip().startswith("{"):
        # 树只接受已知算子、授权列和纯参数。层级检查不允许明细冒充聚合。
        try:
            tree = Expression.model_validate_json(job.rule)
            tree.validate_level()
        except ValueError:
            return Decision(allowed=False, references=[])
        columns = list(dict.fromkeys(c.value for c in tree.walk() if c.operator == "COLUMN"))
        if not 1 <= len(columns) <= 4 or not all(
            _QUALIFIED.fullmatch(column) for column in columns
        ):
            return Decision(allowed=False, references=[])
        return Decision(allowed=True, references=list(dict.fromkeys(refs + columns)))
    clauses = (
        clause
        for value in [job.meaning, job.rule, job.usage]
        if value
        for clause in _CLAUSES.split(normalize("NFKC", value))
    )
    allowed = job.window is not None and all(
        not _RESTRICTION.search(clause) or independent_note(job.window, clause)
        for clause in clauses
    )
    return Decision(allowed=allowed, references=refs)


class ContentInput(BaseModel):
    """
    仅接收本次确认的表字段信息，不读取样本或凭据。
    """

    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)
    # 是否按字段级要求核实本次内容。
    column: bool
    # 该字段在采集快照中的原生类型。
    nativeType: str | None = None  # noqa: N815
    # 来源对象附带的原始注释。
    comment: str | None = None
    # 本次提交确认的表或字段资料。
    content: dict


class ContentDecision(BaseModel):
    """
    只能指向已知编辑字段，禁止向浏览器回显内部文本。
    """

    model_config = ConfigDict(extra="forbid", strict=True)
    # 当前定义仍需补充的内容项标识。
    missing: list[
        Literal[
            "purpose",
            "rowGrain",
            "meaning",
            "unit",
            "valueDescription",
            "timeSemantics",
            "timeZoneMode",
            "businessTimeZone",
        ]
    ]


def check_content(job: ContentInput) -> ContentDecision:
    """
    表、字段和时间定义使用同一生产准入规则，不能仅凭单位词猜测度量。
    """
    data = job.content

    def known(key: str) -> bool:
        """
        占位文字不能作为已经确认的业务说明。
        """
        value = data.get(key)
        return (
            isinstance(value, str)
            and bool(value.strip())
            and value.strip() not in {"未知", "待确认", "待核实", "待补充", "不适用"}
        )

    if not job.column:
        return ContentDecision(missing=[key for key in ("purpose", "rowGrain") if not known(key)])
    required = ["meaning"]
    role = data.get("fieldRole")
    if data.get("unitRequirement") == "REQUIRED" or (
        role == "MEASURE" and data.get("unitRequirement") != "OPTIONAL"
    ):
        # 有计量角色时须给出单位或明确选填，普通编号不因数值类型承担计量要求。
        required.append("unit")
    description = " ".join(
        [data.get("meaning") or "", data.get("businessName") or "", job.comment or ""]
    )
    if not data.get("valueMappings") and (
        role == "CATEGORY"
        or not role
        and re.search(r"状态|编码|\bstatus\b|\benum\b", description, re.I)
    ):
        # 未分类的旧修订沿用原检查，人工标识列不再靠名称误判为枚举。
        required.append("valueDescription")
    native = (job.nativeType or "").upper()
    if role == "TIME" or "TIME" in native or native == "DATE":
        # 物理时间列不能通过选择其他角色跳过业务时间检查。
        required.append("timeSemantics")
    mode = data.get("timeZoneMode")
    local = mode == "LOCAL" or (not mode and data.get("timeSemantics") in {"无时区", "本地无时区"})
    if local and known("businessTimeZone"):
        # 新旧无时区声明均不得同时带有时区编号。
        required.append("timeZoneMode")
    if mode == "ZONED" or (not local and ("TIMESTAMP" in native or "DATETIME" in native)):
        # 只接受完整的历史无时区声明，否定句不能解除时区要求。
        required.append("businessTimeZone")
    return ContentDecision(
        missing=[key for key in required if key == "timeZoneMode" or not known(key)]
    )
