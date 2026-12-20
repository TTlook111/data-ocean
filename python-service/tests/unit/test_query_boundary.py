"""跨端职责回归。禁止恢复已经移除的二次解释路径或指示规划节点向 Java 转交判断。"""

import re
from pathlib import Path

from dataocean_ai.query.planning import CHECK_PROMPTS, PLAN_PROMPT

ROOT = Path(__file__).resolve().parents[3]
JAVA = ROOT / "backend/src/main/java/com/dataocean/module/query/service"


def test_no_business_decisions_delegated_by_prompts():
    """模型收到的实际指令与仓库规范一致。"""
    for prompt in [PLAN_PROMPT, *CHECK_PROMPTS.values()]:
        assert "Java" not in prompt


def test_contract_and_implementation_share_the_boundary():
    """跨端仓库检查源码与开发入口，独立 Python 发布不要求附带 Java 文件。"""
    if not (ROOT / "backend").is_dir():
        return
    assert JAVA.is_dir()
    for path in [
        "AGENTS.md",
        "README.md",
        "docs/backend/编码规范.md",
        "docs/backend/Python编码规范.md",
        "docs/backend/query/设计与验收.md",
        "docs/architecture/服务职责与数据流.md",
    ]:
        doc = (ROOT / path).read_text(encoding="utf-8")
        assert not re.search(
            r"Java (?:按已发布的业务口径|以用户原话|核对业务口径"
            r"|核验计划所依据的业务定义)|业务口径与权限核验",
            doc,
        ), path
    for name in ["QueryMetricOutput", "QueryRanking", "QueryScopeBinding"]:
        assert not (JAVA / f"{name}.java").exists()
    code = "\n".join(file.read_text(encoding="utf-8") for file in JAVA.glob("*.java"))
    for retired in [
        "requireShareEvidence",
        "checkCalculation",
        "completeMetricFields",
        "qualifiedShareName",
        "agreesWithQuestion",
        "restoreFullName",
        "sameFilteredCount",
    ]:
        assert retired not in code
    # 平台保存诊断码，不能再通过传入原话或计划自行决定运算。
    enum = (JAVA / "QueryCalculation.java").read_text(encoding="utf-8")
    assert not re.search(r"\b(?:Pattern|Plan|question|QueryGoal)\b", enum)
