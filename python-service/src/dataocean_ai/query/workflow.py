"""问数工作流在每次需要新权限、模型或数据库工具时交还控制，恢复不重放模型。"""

from typing import Any, TypedDict

from langgraph.graph import END, START, StateGraph
from langgraph.runtime import Runtime
from langsmith import tracing_context

from dataocean_ai.adapters.chat import ModelFailure
from dataocean_ai.query.contracts import (
    ContextJob,
    ExplanationJob,
    Intent,
    ModelJob,
    QueryGoal,
    RerankJob,
    Retrieval,
)
from dataocean_ai.query.explanation import explain_result
from dataocean_ai.query.planning import decide
from dataocean_ai.query.retrieval import rank_documents, recall
from dataocean_ai.query.understanding import (
    confirm_ranking,
    grounded_goal,
    select_history,
    stated_numbers,
    understand_question,
)


class State(TypedDict, total=False):
    """仅保存当前获准步骤的业务判断，不持有提供方凭证。"""

    phase: str
    result: Any


class Context(TypedDict):
    """各节点只能取得本次外发许可覆盖的配置和依据。"""

    job: ContextJob | ModelJob | Retrieval | RerankJob | ExplanationJob


async def understand(state: State, runtime: Runtime[Context]) -> State:
    """首问和补充单独记账，同一段原话仅理解一次。"""
    return {"result": await understand_question(runtime.context["job"], state["phase"] == "amend")}


def merge_goal(job: ContextJob, amendment: Intent) -> Intent:
    """增量合并已有目标。新值必须能在用户原话中定位，追问提示本身不算证据。"""
    if job.prior is None or not job.originalQuestion or job.memberCount:
        return amendment
    source = "\n".join([job.originalQuestion, *job.prior.answers, job.question])
    previous = job.prior.goal or QueryGoal()
    delta = grounded_goal(amendment.goal, source)
    if delta is None:
        # 只改筛选不删除统计目的。没有原话支持的目标不能视为已消解。
        if amendment.goal and amendment.resolvesClarification:
            return amendment.model_copy(
                update={"ambiguous": True, "resolvesClarification": False, "goal": previous}
            )
        return amendment.model_copy(update={"goal": job.prior.goal})
    updates = delta.model_dump(exclude_none=True)
    if (
        previous.ranking
        and previous.ranking.order != "NONE"
        and delta.ranking
        and delta.ranking.order == "NONE"
    ):
        # 补充里的缺省排序不取消原问题明确指定的排序。
        updates.pop("ranking", None)
    merged = QueryGoal.model_validate(previous.model_dump() | updates)
    return confirm_ranking(amendment.model_copy(update={"goal": merged}), stated_numbers(source))


def reconcile(state: State, runtime: Runtime[Context]) -> State:
    """跨轮目标与最新补充只合并一次，筛选的出处留待 Java 核实。"""
    return {"result": merge_goal(runtime.context["job"], state["result"])}


async def recall_evidence(state: State, runtime: Runtime[Context]) -> State:
    """只在本轮已授权、已固定版本的集合上搜索。"""
    return {"result": await recall(runtime.context["job"])}


async def sort_evidence(state: State, runtime: Runtime[Context]) -> State:
    """重排只产生片段次序，不增补授权范围。"""
    return {"result": await rank_documents(runtime.context["job"])}


async def summary(state: State, runtime: Runtime[Context]) -> State:
    """历史摘要仅选择可追溯轮次。"""
    return {"result": await select_history(runtime.context["job"])}


async def propose(state: State, runtime: Runtime[Context]) -> State:
    """规划、参数修正及独立复核沿用分开的实际模型修订。"""
    return {"result": await decide(state["phase"], runtime.context["job"])}


def validate_plan(state: State, runtime: Runtime[Context]) -> State:
    """已消解的澄清经一次受限校正后仍未能绑定，不能让用户重复作答。"""
    job = runtime.context["job"]
    result = state["result"]
    if result.decision == "KNOWLEDGE":
        # 知识选择不携带 SQL 运算、模型正文、筛选或合成的跨章引用。
        selected = [
            item
            for item in job.evidence
            if item.get("binding") == result.binding
            and item.get("section") == result.section
            and item.get("text")
        ]
        if (
            state["phase"] != "plan"
            or result.section is None
            or not result.binding
            or len(selected) != 1
            or result.fields
            or result.filters
            or result.operation
            or result.metric
            or result.clarification
            or result.grouping
            or result.time
            or result.unit
        ):
            raise ModelFailure("QUERY_PLAN_INVALID")
    elif result.section is not None:
        raise ModelFailure("QUERY_PLAN_INVALID")
    if result.decision == "CLARIFY" and job.resolvedClarification:
        raise ModelFailure("QUERY_BINDING_CONFLICT")
    if result.decision == "READY" and any("semantic" in item for item in job.evidence):
        # Java 编译器仍将独立核对物理字段、操作和执行权限。
        if not any(item.get("binding") == result.binding for item in job.evidence):
            raise ModelFailure("QUERY_PLAN_INVALID")
    return {"result": result}


async def explain(state: State, runtime: Runtime[Context]) -> State:
    """交付后的解释只能使用已准入的事实。"""
    return {"result": await explain_result(runtime.context["job"])}


def build_workflow():
    """每次进入一个已重新核权的阶段，只有在阶段内才允许自主推进。"""
    graph = StateGraph(State, context_schema=Context)
    nodes = {
        "history": summary,
        "intent": understand,
        "amend": understand,
        "retrieve": recall_evidence,
        "rerank": sort_evidence,
        "plan": propose,
        "repair-parameter": propose,
        "semantic": propose,
        "semantic-retry": propose,
        "output": propose,
        "explain": explain,
    }
    for name, action in nodes.items():
        # 跨许可边界不预取凭据，返回前完成阶段内部的语义核验。
        graph.add_node(name, action)
        if name == "amend":
            graph.add_edge(name, "reconcile")
        elif name in {"plan", "repair-parameter"}:
            graph.add_edge(name, "validate")
        else:
            graph.add_edge(name, END)
    graph.add_node("reconcile", reconcile)
    graph.add_node("validate", validate_plan)
    graph.add_edge("reconcile", END)
    graph.add_edge("validate", END)
    graph.add_conditional_edges(START, lambda state: state["phase"], {name: name for name in nodes})
    return graph.compile()


# 与回执存储分离，不把模型许可或业务资料写到额外检查点。
workflow = build_workflow()


async def run(phase: str, job: ContextJob | ModelJob | Retrieval | RerankJob | ExplanationJob):
    """仅由已登记首次派发调用，恢复直接读取脱敏结果。"""
    with tracing_context(enabled=False):
        result = await workflow.ainvoke({"phase": phase}, context={"job": job})
        return result["result"]
