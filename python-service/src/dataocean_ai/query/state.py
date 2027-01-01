"""
按独立属性更新查询状态。此模块不接收原问、模型或数据库客户端。
"""

from datetime import date, timedelta

from dataocean_ai.query.calendar_scope import CalendarScope
from dataocean_ai.query.contracts import (
    Changes,
    Column,
    Condition,
    Grouping,
    Ranking,
    TimeSelection,
)
from dataocean_ai.query.members import Unresolved


def window(
    change: Changes, field: Column, calendar: CalendarScope, old: TimeSelection | None
) -> TimeSelection:
    """
    起止日期和展示方式独立决定。缺少承接前提时绝不回退到请求日。
    """
    if (calendar.daily and change.grain == "TOTAL") or (
        calendar.total and change.grain == "DAY" and not calendar.daily
    ):
        # 独立识别的展示请求不能被默默改成合计或趋势。
        raise Unresolved("请确认要按日展示还是查看期间合计。")
    if calendar.multiple_windows or calendar.kind in ("INVALID", "COMPARE"):
        raise Unresolved("请明确本次统计的单一时间范围。")
    defaulted = False
    if change.period in ("SAME", "NEXT", "PREVIOUS"):
        # 相邻日必须有单日依据，历史日期列不覆盖新指标日期列。
        if not old or not old.start or not old.end or old.mode == "MONTH_COMPARE":
            raise Unresolved("请明确要沿用哪一段时间。")
        start, end = date.fromisoformat(old.start), date.fromisoformat(old.end)
        if change.period != "SAME":
            if start != end:
                raise Unresolved("请明确要从哪一天平移。")
            start = end = start + timedelta(days=1 if change.period == "NEXT" else -1)
    elif change.period == "GIVEN":
        # 独立日历识别明确边界时必须相符。
        start, end = date.fromisoformat(change.start or ""), date.fromisoformat(change.end or "")
    else:
        # 仅首问未指定时沿用原有业务日默认规则。
        if old or calendar.kind != "NONE":
            raise Unresolved("请明确业务日期。")
        defaulted = True
        end = calendar.anchor
        start = end - timedelta(days=6 if change.grain == "DAY" else 0)
    if (
        start > end
        or (calendar.start and calendar.start != start)
        or (calendar.end and calendar.end != end)
    ):
        raise Unresolved("本次日期与已确认的范围不一致，请明确起止日。")
    mode = "DAY" if start == end else "RANGE"
    if change.grain == "DAY":
        mode = "TREND"
    elif change.grain == "KEEP" and old and old.mode in ("TREND", "TREND_DESC"):
        mode = old.mode
    return TimeSelection(
        field=field, mode=mode, start=start.isoformat(), end=end.isoformat(), defaulted=defaulted
    )


def merge(old: list[Condition], actions: list[tuple[str | None, Condition]]) -> list[Condition]:
    """
    按维度原子合并，重申幂等，替换名单时保留同轮所有新成员。
    """
    result = list(old)
    replaced = []
    for action, item in actions:
        # 删除只作用于实际存在的筛选值。
        matching = [x for x in result if x.field == item.field]
        same = [x for x in matching if x.value == item.value]
        if action == "REMOVE":
            if len(same) != 1:
                raise Unresolved("请明确要移除的已有筛选值。")
            result.remove(same[0])
            continue
        if action == "REPLACE" and item.field not in replaced:
            # 不允许把未定位的替换错当成新增。
            if not matching:
                raise Unresolved("请明确需要替换的原筛选。")
            result = [x for x in result if x.field != item.field]
            replaced.append(item.field)
            same = []
        if same:
            if any(bool(x.exclude) != bool(item.exclude) for x in same):
                raise Unresolved("同一对象同时被包含和排除，请明确范围。")
            continue
        if (
            action is None
            and any(x.field == item.field and not x.exclude for x in old)
            and not item.exclude
        ):
            # 上轮已有同维取值，必须明确是追加还是替换。
            raise Unresolved("本次要追加成员还是替换原有范围？")
        result.append(item)
    return [
        x.model_copy(
            update={
                "member": True
                if not x.exclude and sum(y.field == x.field and not y.exclude for y in result) > 1
                else None
            }
        )
        for x in result
    ]


def reset_history(
    group: Grouping | None,
    filters: list[Condition],
    change: Changes,
    dimension: str | None,
    ranking: Ranking | None,
) -> tuple[Grouping | None, list[Condition]]:
    """先在已剥离指标固定条件的历史范围撤销，随后再核验新维度。"""
    targets = {x.target for x in change.resets or []}
    if "USER_FILTERS" in targets:
        if not filters:
            raise Unresolved("上轮没有可撤销的用户筛选，指标限制仍然生效。")
        filters = []
    if targets & {"GROUP", "ORDER", "LIMIT"}:
        if not group or dimension or ranking or len(targets - {"USER_FILTERS"}) > 1:
            raise Unresolved("请明确要保留的分组和排名方式。")
        if "GROUP" in targets:
            group = None
        elif "ORDER" in targets and group.order:
            group = Grouping(field=group.field)
        elif "LIMIT" in targets and group.limit:
            group = group.model_copy(update={"limit": None})
        else:
            raise Unresolved("上轮没有对应的排序或数量限制。")
    return group, filters
