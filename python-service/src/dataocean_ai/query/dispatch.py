"""
跨阶段调度。只读取本轮已验证的观察结果，不持有模型配置和服务凭据。
"""

from typing import Literal, TypedDict

from langgraph.graph import END, START, StateGraph
from langsmith import tracing_context
from pydantic import BaseModel, ConfigDict, Field

# 边界是需要 Java 重新核权、提供一个工具或保存一个业务事实的位置。
type Stage = Literal[
    "OPEN", "HISTORY", "INTENT", "HITS", "EVIDENCE", "INVALID", "COMPILED", "REVIEW_ERROR"
]
type Fact = Literal[
    "EARLIER",
    "FIXED",
    "MEMBERS_MISSING",
    "VALUE_CANDIDATE",
    "RERANK_AVAILABLE",
    "MULTIPLE",
    "AMBIGUOUS",
    "INHERIT",
    "EXPANDED",
    "REPAIR_AVAILABLE",
    "PARAMETER_MISMATCH",
    "OUTPUT_REQUIRED",
    "FORMAT_CONFIRMED",
]
type Action = Literal[
    "SUMMARY",
    "UNDERSTAND",
    "RECALL",
    "WAIT",
    "RERANK",
    "USE_HITS",
    "PLAN",
    "REUSE",
    "EXPAND",
    "REPAIR",
    "STOP",
    "REVIEW",
    "DUAL_REVIEW",
    "RETRY_REVIEW",
]


class Observation(BaseModel):
    """
    平台只陈述事实，不能向调度图传入可执行命令。
    """

    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)
    # 启动时冻结的问数调度协议版本。
    version: Literal[3]
    # 平台已经核实的当前执行阶段。
    stage: Stage
    # 本轮可以参与调度判断的执行事实。
    facts: list[Fact] = Field(max_length=12)


class Decision(BaseModel):
    """
    返回下一项工具请求，不能要求直接交付或执行 SQL。
    """

    model_config = ConfigDict(extra="forbid")
    # 当前调度决定所对应的处理阶段。
    stage: Stage
    # 允许平台继续办理的下一步动作。
    action: Action


class State(TypedDict, total=False):
    """
    每次进入只推进到下一个需独立授权的动作。
    """

    # 当前调度节点接收的平台状态。
    observation: Observation
    # 根据本轮事实选择的后续动作。
    action: Action


def prepare(state: State) -> State:
    """
    长会话先收敛历史，纯时间承接无需重做意图识别。
    """
    job = state["observation"]
    if job.stage == "OPEN" and "EARLIER" in job.facts:
        return {"action": "SUMMARY"}
    return {"action": "RECALL" if "FIXED" in job.facts else "UNDERSTAND"}


def retrieve(state: State) -> State:
    """
    缺名单时只为可由原筛选提取的短答继续检索。
    """
    facts = state["observation"].facts
    if "MEMBERS_MISSING" in facts and "VALUE_CANDIDATE" not in facts:
        return {"action": "WAIT"}
    return {"action": "RECALL"}


def rank(state: State) -> State:
    """
    没有足够候选或没有已分配模型时保持原始次序。
    """
    facts = state["observation"].facts
    return {"action": "RERANK" if {"RERANK_AVAILABLE", "MULTIPLE"} <= set(facts) else "USE_HITS"}


def bind(state: State) -> State:
    """
    在已验证继承、实际缺项和新规划之间选择。
    """
    facts = state["observation"].facts
    if "EXPANDED" in facts:
        # 正式定义展开不占用历史复用或模型提案的身份。
        return {"action": "EXPAND"}
    if "INHERIT" in facts:
        return {"action": "REUSE"}
    return {"action": "WAIT" if "AMBIGUOUS" in facts else "PLAN"}


def repair(state: State) -> State:
    """
    只有明确参数错误且存在独立修正配置时才能修正一次。
    """
    facts = set(state["observation"].facts)
    return {"action": "REPAIR" if {"PARAMETER_MISMATCH", "REPAIR_AVAILABLE"} <= facts else "STOP"}


def review(state: State) -> State:
    """
    语义和披露复核先后独立，未知回执不能触发重试。
    """
    job = state["observation"]
    if job.stage == "REVIEW_ERROR":
        return {"action": "RETRY_REVIEW" if "FORMAT_CONFIRMED" in job.facts else "STOP"}
    return {"action": "DUAL_REVIEW" if "OUTPUT_REQUIRED" in job.facts else "REVIEW"}


def build_dispatch():
    """
    由当前观察位置进入图，回执由调用入口按轮次和阶段保存。
    """
    graph = StateGraph(State)
    routes = {
        "OPEN": "prepare",
        "HISTORY": "prepare",
        "INTENT": "retrieve",
        "HITS": "rank",
        "EVIDENCE": "bind",
        "INVALID": "repair",
        "COMPILED": "review",
        "REVIEW_ERROR": "review",
    }
    for node in (prepare, retrieve, rank, bind, repair, review):
        # 图返回工具请求后暂停，工具执行完再以新的已核验事实进入。
        graph.add_node(node.__name__, node)
        graph.add_edge(node.__name__, END)
    graph.add_conditional_edges(START, lambda state: state["observation"].stage, routes)
    return graph.compile()


dispatcher = build_dispatch()


async def next_action(job: Observation) -> Decision:
    """
    调度无外部副作用，恢复只回读原始响应。
    """
    with tracing_context(enabled=False):
        state = await dispatcher.ainvoke({"observation": job})
    return Decision(stage=job.stage, action=state["action"])
