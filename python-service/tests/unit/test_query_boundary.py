"""
跨端职责回归。禁止恢复已经移除的二次解释路径或指示规划节点向 Java 转交判断。
"""

import re
from pathlib import Path
from xml.etree import ElementTree

from dataocean_ai.query.planning import CHECK_PROMPTS, PLAN_PROMPT

ROOT = Path(__file__).resolve().parents[3]
JAVA = ROOT / "backend/src/main/java/com/dataocean/module/query/service"


def test_no_business_decisions_delegated_by_prompts():
    """
    模型收到的实际指令与仓库规范一致。
    """
    for prompt in [PLAN_PROMPT, *CHECK_PROMPTS.values()]:
        assert "Java" not in prompt


def test_contract_and_implementation_share_the_boundary():
    """
    跨端仓库检查源码与开发入口，独立 Python 发布不要求附带 Java 文件。
    """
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


def _readme_architecture_prose(doc: str, heading: str) -> str:
    """
    读取架构章节的正文，忽略资源链接与换行，防止正确描述旁边再出现相反职责。
    """
    marker = f"\n## {heading}\n"
    assert marker in doc, heading
    section = doc.split(marker, 1)[1].split("\n## ", 1)[0].strip()
    prose = (paragraph for paragraph in section.split("\n\n") if not paragraph.startswith("["))
    return " ".join(" ".join(prose).split())


def test_chinese_readme_describes_query_responsibilities():
    """
    中文项目入口明确语义核验、受控执行和业务库凭据的归属。
    """
    # 独立发布的 Python 包不包含仓库入口文档。
    if not (ROOT / "backend").is_dir():
        return
    doc = (ROOT / "README.md").read_text(encoding="utf-8")
    expected = (
        "浏览器统一访问 Java 后端。"
        "自动治理、知识文档和智能问数的业务口径均由 Python 解释、选择和核验。"
        "问数时，Python 理解问题，检索获准的已发布知识，以 JSON 返回章节引用或查询计划。"
        "Java 校验协议、授权、版本、物理引用与输出限制。"
        "需要取数时，Java 编译参数化 SQL，待 Python 语义复核及必要的输出复核通过后"
        "使用只读 JDBC 查询。业务库凭据只由 Java 持有。"
    )
    assert "".join(_readme_architecture_prose(doc, "系统结构").split()) == "".join(expected.split())


def test_english_readme_describes_query_responsibilities():
    """
    英文项目入口独立核对同一职责，阻止业务口径核验重新归入 Java。
    """
    # 独立发布的 Python 包不包含仓库入口文档。
    if not (ROOT / "backend").is_dir():
        return
    doc = (ROOT / "README.en.md").read_text(encoding="utf-8")
    # 在同一语句内识别直接归给 Java 的业务解释、选择或核验职责。
    assert not re.search(
        r"\bJava(?:\s+backend)?\b[^.!?]*\b(?:checks|validates|verifies|reviews|selects|interprets)"
        r"\s+(?:the\s+)?(?:published\s+)?business\s+(?:definitions?|semantics|meaning)\b",
        doc,
        re.IGNORECASE,
    ), "README.en.md 将业务口径判断归给 Java"
    expected = (
        "The browser connects to the Java backend. Python interprets, selects, and verifies "
        "business definitions across automated governance, knowledge drafting, and querying. "
        "Python interprets each question, retrieves published knowledge the user can access, "
        "and returns a section reference or a query plan as structured JSON. "
        "Java checks the protocol, permissions, versions, physical references, and output "
        "restrictions. When data is needed, Java compiles parameterized SQL and uses read-only "
        "JDBC after Python completes semantic review and any required disclosure review. "
        "Only Java holds the business database credentials."
    )
    assert _readme_architecture_prose(doc, "System architecture") == expected


def test_readme_diagrams_describe_query_responsibilities():
    """
    中英文入口图的可见文字、标题和无障碍标签同步表达知识规划与平台执行职责。
    """
    # 独立发布的 Python 包不包含仓库入口图。
    if not (ROOT / "backend").is_dir():
        return
    cases = {
        "system-architecture.svg": [
            ("backend", "Java 业务后端", "权限、业务记录、只读执行", "架构组件"),
            ("ai", "Python AI 服务", "检索、业务规划与语义复核", "架构组件"),
        ],
        "system-architecture.en.svg": [
            ("backend", "Java backend", "Access, records, read-only SQL", "Architecture component"),
            (
                "ai",
                "Python AI service",
                "Retrieval, plans, semantic review",
                "Architecture component",
            ),
        ],
        "query-workflow.svg": [
            ("understand", "理解与规划", "检索知识、核验口径", "Python · 业务语义"),
            ("review", "独立语义复核", "对照原问与实际计划", "Python · 业务语义"),
            ("authorize", "核对访问权限", "要求当前用户获准", "Java · 受控执行"),
            ("validate", "编译并校验 SQL", "协议及输出限制", "Java · 受控执行"),
            ("execute", "只读执行", "Python 语义复核通过", "Java · 受控执行"),
        ],
        "query-workflow.en.svg": [
            (
                "understand",
                "Interpret and plan",
                "Retrieve, verify definitions",
                "Python · Semantics",
            ),
            ("review", "Semantic review", "Match plan to intent", "Python · Semantics"),
            ("authorize", "Check access", "Verify user permission", "Java · Execution"),
            (
                "validate",
                "Compile and check SQL",
                "Protocol and output limits",
                "Java · Execution",
            ),
            (
                "execute",
                "Read-only execution",
                "Python review passed",
                "Java · Execution",
            ),
        ],
    }
    for path, nodes in cases.items():
        # 核实入口文档引用了对应语言的图示，再检查实际节点及其可见泳道。
        readme = ROOT / ("README.en.md" if path.endswith(".en.svg") else "README.md")
        asset = re.escape(f"docs/assets/{path}")
        assert re.search(
            rf"\[!\[[^\]]+\]\({asset}\)\]\({asset}\)", readme.read_text(encoding="utf-8")
        ), path
        diagram = ElementTree.parse(ROOT / "docs/assets" / path)
        visible_text = {text.text for text in diagram.findall(".//{*}text")}
        for node_id, label, sublabel, context in nodes:
            # 核对实际节点的可见文字、交互数据和无障碍描述。
            node = diagram.find(f".//{{*}}g[@data-node-id='{node_id}']")
            assert node is not None, (path, node_id)
            assert node.get("data-node-label") == label
            assert node.get("data-node-sublabel") == sublabel
            assert node.get("data-node-context") == context
            assert [text.text for text in node.findall("{*}text")] == [label, sublabel]
            assert f"{label} · {sublabel} · {context}" == node.findtext("{*}title", "")
            assert all(part in node.get("aria-label", "") for part in (label, sublabel, context))
            # 泳道标题和节点服务归属须一致，防止执行节点被标到 Python 端。
            if path.startswith("query-workflow"):
                lane = "02" if node_id in {"understand", "review"} else "03"
                assert f"{lane} / {context}" in visible_text, (path, node_id)
        # 核对实际箭头，保证浏览器与业务库连接归属和受控执行路径不被图示绕开。
        edges = {
            (edge.get("data-edge-from"), edge.get("data-edge-to"))
            for edge in diagram.findall(".//{*}path[@data-edge-from]")
        }
        if path.startswith("system-architecture"):
            # 业务连接、附件与平台数据归 Java，知识检索和模型调用只来自 Python。
            assert {target for source, target in edges if source == "web"} == {"backend"}
            for store in ("source", "mysql", "oss"):
                # 浏览器或 AI 服务均不能越过 Java 直接读写业务资源。
                assert {source for source, target in edges if target == store} == {"backend"}
            for service in ("milvus", "model"):
                # 知识检索和模型调用由 Python 承接。
                assert {source for source, target in edges if target == service} == {"ai"}
            assert {source for source, target in edges if target == "redis"} == {"ai", "backend"}
            assert {("backend", "ai"), ("ai", "backend")} <= edges
        else:
            # 串联编译和语义复核。任何直达执行或从失败节点重新进入主线的路径都必须被拒绝。
            main_path = (
                "ask",
                "authorize",
                "understand",
                "validate",
                "review",
                "execute",
                "answer",
            )
            for previous, step in zip(main_path, main_path[1:], strict=False):
                # 补答只能回到理解步骤，不能绕过审核后直达执行。
                expected = {previous, "clarify"} if step == "understand" else {previous}
                assert {source for source, target in edges if target == step} == expected, (
                    path,
                    step,
                )
            assert {
                ("validate", "blocked"),
                ("review", "blocked"),
                ("authorize", "denied"),
            } <= edges
            assert not any(source in {"denied", "blocked"} for source, _ in edges)
            assert ("understand", "clarify") in edges
            # 服务逻辑图例同时适用于 Python 规划和 Java 的只读执行。
            legend = diagram.find(".//{*}g[@data-legend-semantic-kind='backend']/{*}text")
            assert legend is not None
            assert legend.text == ("Service logic" if path.endswith(".en.svg") else "服务逻辑")


def test_execution_classes_do_not_read_business_text():
    """
    阻止在 SQL 编译、物理选表、历史资格检查和工作者中重新引入问题解析。
    """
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
    """
    增加业务含义或取值不能让审批、知识校验和 JDBC 再次解析输入文本。
    """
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
