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
    for name in [
        "QueryMetricOutput",
        "QueryRanking",
        "QueryScopeBinding",
        "QueryRequestedScope",
        "QueryDates",
        "QueryAliases",
    ]:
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


def test_execution_classes_do_not_read_business_text():
    """阻止在 SQL 编译、物理选表、历史资格检查和工作者中重新引入问题解析。"""
    if not (ROOT / "backend").is_dir():
        return
    for name in (
        "QuerySql",
        "QueryWorker",
        "QueryModels",
        "QueryCalendar",
        "QueryTableSelection",
        "QueryContext",
        "QueryHistory",
        "QueryEvidenceRetrieval",
    ):
        code = (JAVA / f"{name}.java").read_text(encoding="utf-8")
        assert "Pattern.compile(" not in code and ".matcher(" not in code, name
        assert not re.search(
            r"(?:question|supplement)(?:\(\))?\.(?:contains|matches|startsWith|endsWith|indexOf|replace)",
            code,
        ), name
    compiler = (JAVA / "QuerySql.java").read_text(encoding="utf-8")
    assert not re.search(r"\b(?:question|supplement|QueryGoal|RequestedTerm|Intent)\b", compiler)
    # 日期证据的业务关系只由 Python 核验，平台动作分派不得反向计算窗口数量。
    for name in ("QueryModels", "QueryWorker"):
        code = (JAVA / f"{name}.java").read_text(encoding="utf-8")
        assert "timeIntent()" not in code, name


def test_no_free_text_recognition_in_approval_or_execution():
    """增加业务含义或取值不能让审批、知识校验和 JDBC 再次解析输入文本。"""
    if not (ROOT / "backend").is_dir():
        return
    modules = JAVA.parents[1]
    for path in (
        "governance/service/RelationWindows.java",
        "governance/service/impl/GovernanceDiscovery.java",
        "governance/service/impl/GovernanceContent.java",
        "knowledge/service/KnowledgeValidationQuery.java",
        "query/service/QuerySql.java",
        "query/service/QueryTextComparison.java",
    ):
        code = (modules / path).read_text(encoding="utf-8")
        assert not re.search(
            r"\.(?:contains|matches|startsWith|endsWith)\(\"[^\"\n]*[一-龥]", code
        ), path
        assert not re.search(r"Pattern\.compile\(\s*\"[^\"\n]*[一-龥]", code), path
        assert not re.search(r"\b(?:QueryGoal|RequestedTerm|Intent)\b", code), path


def test_formal_metric_review_does_not_recompute_business_signatures_in_java():
    """
    平台只提供经核权的正式指标及核查范围，正式判重入口不得重新解释公式或描述。
    """
    if not (ROOT / "backend").is_dir():
        return
    governance = JAVA.parents[1] / "governance/service"
    discovery = (governance / "impl/GovernanceDiscovery.java").read_text(encoding="utf-8")
    review = (governance / "DefinitionReview.java").read_text(encoding="utf-8")
    paging = discovery.split("private List<MetricCheck> metricChecks(", 1)[1].split(
        "private MetricDefinition metricDefinition(", 1
    )[0]
    protocol = review.split("public MetricReviewResult compareMetrics(", 1)[1].split(
        "private <T> T call(", 1
    )[0]
    assert "review.compareMetrics(" in paging and 'call("metric-review"' in protocol
    for block in (paging, protocol):
        # 精确提交内容的幂等键与公式编译均位于独立入口，不能进入正式口径判断。
        assert not re.search(
            r"\b(?:MetricFormula|MetricRules|Pattern\.compile|metricSignature)\b|\.get(?:Meaning|Usage|Rule)\(",
            block,
        )
