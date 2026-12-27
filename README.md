<h1 align="center">
  <img src="frontend/public/dataocean-mark.png" width="26" align="absmiddle" alt=""> DataOcean
</h1>

<p align="center">
  <strong>企业自然语言问数平台</strong><br>
  业务人员直接提问，平台按已发布的指标口径生成 SQL，在授权范围内只读查询。
</p>

<p align="center">
  <a href="#核心功能">核心功能</a> &nbsp;·&nbsp;
  <a href="#快速开始">快速开始</a> &nbsp;·&nbsp;
  <a href="#系统结构">系统结构</a> &nbsp;·&nbsp;
  <a href="docs/README.md">项目文档</a> &nbsp;·&nbsp;
  <a href="README.en.md">English</a>
</p>

<a name="query-example"></a>

## 问数示例

**过去 7 天，1 升装原味燕麦奶的可售库存怎么变了？**<br>
日末可售库存从 11 月 18 日的峰值 155 箱降到 20 日的 85 箱，随后两天**回升了 30 箱**。

<p align="center">
  <img src="docs/assets/inventory-week.svg" width="100%" alt="11 月 16 日至 22 日，每天的日末可售库存依次为 123、136、155、142、85、98、115 箱。">
  <br>
  <sub>超市库存 · 合成数据（箱） · 2026 年 11 月 16 日至 22 日 · <a href="docs/assets/query-inventory-trend.png">查看工作台示例</a></sub>
</p>

**在途的也算吗？**<br>
不算。按《连锁超市日末库存口径》r1，**可售库存 = 在库量 − 锁定量**。

## 核心功能

平台可接入多个业务库，每次只查一个已授权的数据源。知识发布与数据授权相互独立。

| 环节 | 平台能力 | 以超市库存为例 |
| --- | --- | --- |
| [数据接入](docs/frontend/pages/datasources.md) | 采集 MySQL 或 PostgreSQL 元数据 | 找到商品表与每日库存快照 |
| [数据治理](docs/frontend/pages/governance.md) | 审核 AI 建议，确认字段、关联和指标 | 区分在库、锁定和在途数量 |
| [知识发布](docs/frontend/pages/knowledge-release.md) | 用标准题验证口径，发布后可回退 | 核对 11 月 20 日是否为 85 箱 |
| [访问授权](docs/frontend/pages/people-access.md#授权管理) | 按职责设置访问范围和输出限制 | 店员能查库存，看不到采购成本 |
| [智能问数](docs/frontend/pages/query.md) | 补充条件、追问、看图和导出明细 | 追问「11 月 18 日有几箱？」 |
| [反馈复验](docs/frontend/pages/feedback.md) | 分派处理，用原问题复验并回告 | 报表对不上时核对口径和源数据 |

管理员可以按任务[分配模型](docs/frontend/pages/models.md)，通过[运营看板](docs/frontend/pages/dashboard.md)跟踪问数、治理、知识发布和反馈处理情况。

<details>
<summary>查看问数流程与权限检查</summary>

只问定义时，系统核验并返回已发布的章节原文，不执行 SQL。下图展示需要查询数据的路径。既问定义又要数值时，两者使用同一发布章节。

[![数据查询流程。Java 先核权，Python 检索和规划，条件不明时回到原轮补答。Java 编译并校验 SQL，Python 独立复核通过后才由 Java 只读执行，交付前再次核权。](docs/assets/query-workflow.svg)](docs/assets/query-workflow.svg)

[交互流程图](prototypes/项目运行图.html#query) · [问数设计与验收](docs/backend/query/设计与验收.md) · [安全执行与审计](docs/architecture/安全执行与审计.md)

</details>

## 快速开始

### 离线体验

下载仓库后，用桌面浏览器直接打开以下 HTML 文件。原型使用示例数据，无需启动服务。

[项目运行图](prototypes/项目运行图.html#overview) &nbsp;·&nbsp; [七天库存示例](prototypes/inventory-story.html) &nbsp;·&nbsp; [问数工作台](prototypes/app/index.html) &nbsp;·&nbsp; [管理后台](prototypes/后台管理/index.html) &nbsp;·&nbsp; [原型覆盖范围](docs/frontend/原型状态.md)

### 本地运行（Windows）

1. **准备环境**　安装 JDK 17、[Node.js 和 npm](docs/frontend/README.md#工程版本与验证边界)、Python 3.13 和 uv。按[环境说明](docs/engineering/工程组织与版本基线.md#本地运行与依赖环境)准备 Docker 中的 MySQL、Redis 和 Milvus。
2. **配置应用**　填写 [`application-local.yml`](docs/backend/运行与验收.md#开发配置)，准备 [Python 的 `.env` 和服务密钥](python-service/README.md#本地开发)。在 `frontend/` 下执行 `npm ci`。
3. **启动服务**　在仓库根目录打开三个 PowerShell 7 终端，各运行一条命令。

   ```powershell
   ./tools/dev/start-backend.ps1
   ./tools/dev/start-python.ps1
   ./tools/dev/start-frontend.ps1
   ```

用桌面浏览器打开[本地工作台](http://127.0.0.1:5173)。生成治理建议、构建和验证知识索引需另启 [Python Worker](python-service/README.md#本地开发)。

**首次问数前**，请配置模型、接入业务库、为提问人授权，并发布该数据源的问数知识。[运行与验收](docs/backend/运行与验收.md)

## 系统结构

浏览器统一访问 Java 后端。自动治理、知识文档和智能问数的业务口径均由 Python 解释、选择和核验。问数时，Python 理解问题，检索获准的已发布知识，以 JSON 返回章节引用或查询计划。Java 校验协议、授权、版本、物理引用与输出限制。需要取数时，Java 编译参数化 SQL，待 Python 语义复核及必要的输出复核通过后使用只读 JDBC 查询。业务库凭据只由 Java 持有。

[![系统架构。React 访问 Java，Java 管理平台 MySQL、OSS 附件和只读业务库连接。Python 访问 Milvus 和模型服务，向 Java 回写调用回执。Redis 分别承载登录会话、任务队列和检查点。](docs/assets/system-architecture.svg)](docs/assets/system-architecture.svg)

[服务职责与数据流](docs/architecture/服务职责与数据流.md) · [当前实现与验收范围](docs/README.md#当前阶段)

## 仓库结构

| 目录 | 主要内容 | 开发入口 |
| --- | --- | --- |
| [`frontend/`](frontend/) | React + TypeScript 工作台与管理后台 | [页面与组件](frontend/README.md) |
| [`backend/`](backend/) | Spring Boot 业务接口、权限校验与 Flyway 迁移 | [后端模块](backend/README.md) |
| [`python-service/`](python-service/) | FastAPI 内部接口、LangGraph 编排与 Worker | [AI 服务](python-service/README.md) |
| [`prototypes/`](prototypes/) | 离线交互原型与业务流程图 | [页面索引](docs/frontend/pages/README.md) |
| [`tools/`](tools/) | 本地启动、代码检查与验收脚本 | [验收命令](tools/acceptance/README.md) |
| [`docs/`](docs/) | 产品方案、系统设计与工程规范 | [文档导航](docs/README.md) |

[产品方案](docs/product/README.md) · [源码地图](docs/source-map/README.md) · [项目约定](AGENTS.md) · [MIT 许可证](LICENSE)
