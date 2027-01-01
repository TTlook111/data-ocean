"""
用明确的实体身份和有效期解释快照、版本与变动量。日期为业务日，区间左闭右开。
"""

from datetime import date, timedelta
from decimal import Decimal

from dataocean_ai.query.calendar_scope import CalendarScope
from dataocean_ai.query.contracts import Changes, Plan, QueryGoal, RequestedTerm
from dataocean_ai.query.members import Unresolved
from dataocean_ai.query.state import window
from dataocean_ai.query.terms import Evidence


def state_plan(
    evidence: list[Evidence],
    goal: QueryGoal,
    change: Changes,
    terms: list[RequestedTerm],
    calendar: CalendarScope,
) -> Plan:
    """
    只从同一正式表的完整角色集合绑定状态计算，禁止借用同名的其他时钟。
    """
    if goal.link or terms or goal.dimension or not goal.measure or change.period != "GIVEN":
        raise Unresolved("状态计算需要一个明确的观察范围与已确认的余额字段。")
    options = {}
    for item in evidence:
        concepts = (item.snippet.get("semantic") or {}).get("concepts", [])
        for fact in concepts:
            if fact["kind"] != "COLUMN" or fact.get("businessName") != goal.measure:
                continue
            facts = {v["path"]: v["value"] for v in fact.get("usageFacts", [])}
            mode = facts.get("usageRule")
            if (
                mode not in {"SNAPSHOT", "VERSION", "DELTA"}
                or facts.get("fieldRole") != "MEASURE"
                or not facts.get("unit")
                or (change.unit and change.unit != facts["unit"])
            ):
                continue
            field = item.fields.get(fact["id"])
            if not field or not fact.get("objectId"):
                continue
            roles = {}
            has_grain = False
            for ref in concepts:
                # 所有角色必须共享版次和表身份。
                if ref.get("objectId") != fact["objectId"]:
                    continue
                if ref["kind"] == "TABLE" and ref.get("grain"):
                    has_grain = True
                if ref["kind"] != "COLUMN" or ref["id"] not in item.fields:
                    continue
                props = {v["path"]: v["value"] for v in ref.get("usageFacts", [])}
                role = props.get("usageRule")
                if role in {"ENTITY_KEY", "OBSERVED_DAY", "VALID_FROM", "VALID_TO", "EVENT_DAY"}:
                    col = item.fields[ref["id"]]
                    if col.table != field.table:
                        continue
                    if role == "ENTITY_KEY":
                        if props.get("fieldRole") != "IDENTIFIER":
                            continue
                    elif col not in item.dates or not props.get("timeSemantics"):
                        continue
                    roles.setdefault(role, []).append(col)
            required = {
                "SNAPSHOT": ["ENTITY_KEY", "OBSERVED_DAY"],
                "VERSION": ["ENTITY_KEY", "VALID_FROM", "VALID_TO"],
                "DELTA": ["ENTITY_KEY", "EVENT_DAY"],
            }[mode]
            if not has_grain or any(len(roles.get(role, [])) != 1 for role in required):
                continue
            cols = [field] + [roles[role][0] for role in required]
            if len(set(c.column for c in cols)) != len(cols):
                continue
            when = window(change, cols[2], calendar, None)
            when = when.model_copy(update={"mode": mode})
            identity = (item.snippet["binding"], fact["id"], fact.get("revision"))
            options[identity] = Plan(
                decision="READY",
                binding=identity[0],
                operation=change.output,
                metric=goal.measure,
                unit=facts["unit"],
                fields=cols,
                time=when,
            )
    if len(options) != 1:
        raise Unresolved("缺少唯一的状态字段、实体键、观察日或完整有效期间。")
    return next(iter(options.values()))


def balance(rows: list[list[str | None]], start: date, end: date, average: bool) -> Decimal:
    """
    核对每个观察日都有唯一有效状态，不允许重复实体或空值改变分母。
    """
    values = {}
    for row in rows:
        if len(row) != 3 or not row[0] or row[2] != "1" or row[1] is None:
            raise ValueError("存在重复身份、空度量或未覆盖的状态")
        day = date.fromisoformat(row[0])
        if day in values or not start <= day <= end:
            raise ValueError("日期重复或越界")
        value = Decimal(row[1])
        if not value.is_finite():
            raise ValueError("状态值无效")
        values[day] = value
    days = (end - start).days + 1
    if days < 1 or days > 366 or end not in values:
        raise ValueError("缺少期末状态")
    if not average:
        return values[end]
    if any(start + timedelta(days=i) not in values for i in range(days)):
        raise ValueError("缺失观察日")
    return sum(values.values()) / days
