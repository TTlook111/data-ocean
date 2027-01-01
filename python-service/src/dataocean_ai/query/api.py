"""
统一问数内部端点的认证、参数校验与节点回执。
"""

import re
from collections.abc import Awaitable, Callable
from typing import Literal, override

from fastapi import APIRouter, Depends, HTTPException, Request, Response
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from fastapi.routing import APIRoute

from dataocean_ai.adapters.model_receipts import model_call_scope
from dataocean_ai.governance.security import verify_java
from dataocean_ai.query.binding import Priority, prioritize
from dataocean_ai.query.contracts import (
    Check,
    ContextJob,
    ExplanationJob,
    ExplanationSelection,
    HistorySummary,
    Hit,
    Intent,
    ModelJob,
    Plan,
    RerankJob,
    RerankOrder,
    Retrieval,
)
from dataocean_ai.query.delivery import (
    RequestReview,
    SeriesInput,
    SeriesSummary,
    review_request,
    summarize,
)
from dataocean_ai.query.dispatch import Decision, Observation, next_action
from dataocean_ai.query.expansion import Input as ResolutionInput
from dataocean_ai.query.expansion import Resolution
from dataocean_ai.query.frame import Frame, FrameInput, frame
from dataocean_ai.query.graph_plan import Delivery, Materialized, materialize
from dataocean_ai.query.journal import QueryStepError, journal
from dataocean_ai.query.resolution import resolve
from dataocean_ai.query.roles import ScopeBinding, bind_scope
from dataocean_ai.query.semantic_route import Answer, EngineJob, route_engine, verify_member
from dataocean_ai.query.workflow import run


class QueryRoute(APIRoute):
    """
    内部问数路由只返回固定诊断，避免回显模型凭据和输入。
    """

    @override
    def get_route_handler(self) -> Callable[[Request], Awaitable[Response]]:
        """
        包装同一个参数和身份边界的处理器。
        """
        original = super().get_route_handler()

        async def handle(request: Request) -> Response:
            """
            保留节点回执和校验各自约定的错误字段。
            """
            try:
                return await original(request)
            except QueryStepError as error:
                # Java 依赖该字段区分继续回读、不可恢复与模型失败。
                return JSONResponse(status_code=error.status_code, content={"detail": error.detail})
            except RequestValidationError:
                # 参数校验不回显请求内容。
                return JSONResponse(status_code=422, content={"code": "QUERY_INPUT_INVALID"})

        return handle


router = APIRouter(
    prefix="/internal/v1/query", dependencies=[Depends(verify_java)], route_class=QueryRoute
)


@router.post("/request-review")
async def request_review(job: RequestReview) -> Check:
    """
    在任何模型外发之前核对原话的披露要求。
    """
    return review_request(job)


@router.post("/analysis-result")
async def analysis_result(job: Materialized) -> Delivery:
    """
    只对获准的汇总结果执行已核验运算，无模型、外发或额外取数。
    """
    try:
        return materialize(job)
    except (ValueError, ArithmeticError, TypeError):
        # 禁止将业务值或失败的中间步骤回显。
        raise HTTPException(status_code=422, detail="INVALID_ANALYSIS_RESULT") from None


@router.post("/series-summary")
async def series_summary(job: SeriesInput) -> SeriesSummary:
    """
    只使用内部授权的时间序列。无模型调用、外部请求或持久化副作用。
    """
    return summarize(job)


@router.post("/frame")
async def frame_step(job: FrameInput, request: Request) -> Frame:
    """
    从已冻结的原始上下文确定时间、话题和目标表。
    """
    return await journal(request, job, lambda: frame(job))


@router.post("/engine")
async def semantic_engine(job: EngineJob, request: Request) -> Answer:
    """本轮只允许理解修订定位缺少的概念，确定性计算无需外发。"""
    with model_call_scope("QUERY", "intent", request.headers.get("X-Query-Id", "")):
        return await journal(request, job, lambda: route_engine(job))


@router.post("/engine-member")
async def member_confirmation(job: ResolutionInput, request: Request) -> Answer:
    """核对来源和已冻结的执行条件。"""
    return await journal(request, job, lambda: verify_member(job))


@router.post("/resolve")
async def resolution_step(job: ResolutionInput, request: Request) -> Resolution:
    """
    返回单个封闭的可执行计划或等待决定。
    """
    return await journal(request, job, lambda: resolve(job))


@router.post("/priority")
async def priority(job: Priority, request: Request) -> RerankOrder:
    """
    在原候选范围内按冻结意图保留正式证据。
    """
    return await journal(request, job, lambda: prioritize(job))


@router.post("/scope-binding")
async def scope_binding(job: ScopeBinding, request: Request) -> Intent:
    """
    按本次已验证映射核验初始范围。该步骤不领取新的模型凭据。
    """
    return await journal(request, job, lambda: bind_scope(job))


@router.post("/dispatch")
async def dispatch(job: Observation, request: Request) -> Decision:
    """
    同一轮同一观察只推进一次，恢复时重用原决定。
    """
    return await journal(request, job, lambda: next_action(job))


@router.post("/retrieve")
async def retrieve(job: Retrieval, request: Request) -> list[Hit]:
    """
    把同一原请求的真实检索回执交给持久化边界。
    """
    with model_call_scope("QUERY", "rag-embedding", request.headers.get("X-Query-Id", "")):
        # 查询多个向量修订时，每个实际网络请求各自记录。
        return await journal(request, job, lambda: run("retrieve", job))


@router.post("/rerank")
async def rerank_candidates(job: RerankJob, request: Request) -> RerankOrder:
    """
    根据问数阶段固定模型调用，在恢复时仅回读持久化结果。
    """
    with model_call_scope("QUERY", "rag-rerank", request.headers.get("X-Query-Id", "")):
        # 排序失败也写入对应阶段，外部请求不随恢复重复派发。
        return await journal(request, job, lambda: run("rerank", job))


@router.post("/intent")
async def intent(job: ContextJob, request: Request) -> Intent:
    """
    独立执行问题理解并沿用问数阶段回执去重。
    """
    with model_call_scope("QUERY", "intent", request.headers.get("X-Query-Id", "")):
        # 只有首次实际外发进入提供方客户端，回读不会产生新的模型调用记录。
        step = request.headers.get("x-query-step", "")
        amendment = (
            re.fullmatch(r"supplement-scope(?:-clarified(?:-[1-9][0-9]*)?)?", step) is not None
        )
        return await journal(request, job, lambda: run("amend" if amendment else "intent", job))


@router.post("/history-summary")
async def history_summary(job: ContextJob, request: Request) -> HistorySummary:
    """
    独立统计历史摘要调用，同一请求或澄清重用实际回执。
    """
    with model_call_scope("QUERY", "history-summary", request.headers.get("X-Query-Id", "")):
        # 回读检查点不会调用提供方，也不会产生第二条记录。
        return await journal(request, job, lambda: run("history", job))


@router.post("/model/{step}")
async def model(
    step: Literal["plan", "repair-parameter", "semantic", "semantic-retry", "output"],
    job: ModelJob,
    request: Request,
) -> Plan | Check:
    """
    从同一请求的 Redis 检查点恢复已执行节点。
    """
    node = {
        "plan": "sql-generate",
        "repair-parameter": "sql-repair",
        "semantic": "sql-semantic-check",
        "semantic-retry": "sql-semantic-check",
        "output": "output-meaning",
    }[step]
    with model_call_scope("QUERY", node, request.headers.get("X-Query-Id", "")):
        # 从检查点回读时不会进入提供方客户端，也不会生成新的诊断记录。
        return await journal(request, job, lambda: run(step, job))


@router.post("/explanation")
async def explain(job: ExplanationJob, request: Request) -> ExplanationSelection:
    """
    按原查询和说明修订独立生成，任何路径都不执行 SQL。
    """
    with model_call_scope("QUERY", "result-explanation", request.headers.get("X-Query-Id", "")):
        return await journal(request, job, lambda: run("explain", job))
