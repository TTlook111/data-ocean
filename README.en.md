<h1 align="center">
  <img src="frontend/public/dataocean-mark.png" width="26" align="absmiddle" alt=""> DataOcean
</h1>

<p align="center">
  <strong>Natural language queries for enterprise data</strong><br>
  Ask in plain language. DataOcean runs read-only SQL using published metrics and your access rules.
</p>

<p align="center">
  <a href="#features">Features</a> &nbsp;·&nbsp;
  <a href="#quickstart">Quickstart</a> &nbsp;·&nbsp;
  <a href="#system-architecture">Architecture</a> &nbsp;·&nbsp;
  <a href="docs/README.md">Documentation</a> &nbsp;·&nbsp;
  <a href="README.md">简体中文</a>
</p>

<a name="query-example"></a>

## Example query

**How did sellable stock of 1 L original oat milk change over the last seven days?**<br>
Closing stock peaked at 155 cases on November 18, fell to 85 on November 20, then **rose by 30 cases** in two days.

<p align="center">
  <img src="docs/assets/inventory-week.svg" width="100%" alt="Daily closing stock from November 16 to 22, in cases, was 123, 136, 155, 142, 85, 98, and 115.">
  <br>
  <sub>Retail inventory · Synthetic data (cases) · November 16–22, 2026 · <a href="docs/assets/query-inventory-trend.png">Workbench preview (Chinese)</a></sub>
</p>

**Does that include stock in transit?**<br>
No. The retailer’s inventory policy (r1) defines **sellable stock = on-hand stock − reserved stock**.

## Features

Connect multiple databases and query one authorized source at a time. Publishing metrics does not grant access.

| Stage | What you can do | Retail example |
| --- | --- | --- |
| [Connect](docs/frontend/pages/datasources.md) | Read MySQL or PostgreSQL metadata. | Find products and daily stock snapshots. |
| [Define](docs/frontend/pages/governance.md) | Review AI suggestions for fields and metrics. | Distinguish reserved stock from stock in transit. |
| [Publish](docs/frontend/pages/knowledge-release.md) | Test with standard questions. Roll back if needed. | Verify the 85 cases on November 20. |
| [Authorize](docs/frontend/pages/people-access.md#授权管理) | Set access and output rules for each team. | Show stock levels and hide purchase costs. |
| [Query](docs/frontend/pages/query.md) | Ask follow-ups, view charts, and export results. | “How many cases were left on the 18th?” |
| [Verify](docs/frontend/pages/feedback.md) | Assign fixes, retest, and notify the user. | Reconcile the answer with a stock report. |

Administrators [assign models to tasks](docs/frontend/pages/models.md) and use [dashboards](docs/frontend/pages/dashboard.md) to track queries, governance, knowledge releases, and feedback.

<details>
<summary>Explore the query workflow and access checks</summary>

For a definition alone, DataOcean verifies and returns the published passage without running SQL. The diagram below shows the data path. When a question asks for both a definition and a number, both use the same published section.

[![Java checks access. Python retrieves knowledge, plans the query, and requests clarification if needed. Java compiles SQL and waits for Python's independent semantic review before read-only execution. Java checks access again before delivery.](docs/assets/query-workflow.en.svg)](docs/assets/query-workflow.en.svg)

[Interactive workflow](prototypes/项目运行图.html#query) · [Query design and verification](docs/backend/query/设计与验收.md) · [Execution controls and auditing](docs/architecture/安全执行与审计.md)

</details>

## Quickstart

### Explore offline

Download the repository and open any of these HTML files in a desktop browser. The prototypes use sample data and run without the backend.

[System workflows](prototypes/项目运行图.html#overview) &nbsp;·&nbsp; [Seven-day inventory example](prototypes/inventory-story.html) &nbsp;·&nbsp; [Query workbench](prototypes/app/index.html) &nbsp;·&nbsp; [Admin console](prototypes/后台管理/index.html) &nbsp;·&nbsp; [Prototype coverage](docs/frontend/原型状态.md)

### Run locally on Windows

1. **Install** JDK 17, [Node.js and npm](docs/frontend/README.md#工程版本与验证边界), Python 3.13, and uv. Follow the [environment guide](docs/engineering/工程组织与版本基线.md#本地运行与依赖环境) to set up MySQL, Redis, and Milvus in Docker.
2. **Configure** [`application-local.yml`](docs/backend/运行与验收.md#开发配置) and [the Python `.env` file and service keys](python-service/README.md#本地开发). Run `npm ci` in `frontend/`.
3. **Start the services** in three PowerShell 7 terminals. Run one command per terminal from the repository root.

   ```powershell
   ./tools/dev/start-backend.ps1
   ./tools/dev/start-python.ps1
   ./tools/dev/start-frontend.ps1
   ```

Open the [local workbench](http://127.0.0.1:5173) in a desktop browser. Start the [Python worker](python-service/README.md#本地开发) separately for governance suggestions, index builds, and validation.

**Before your first query**, configure the models, connect a business database, grant access, and publish the definitions for that source. [Full setup and verification guide](docs/backend/运行与验收.md)

## System architecture

The browser connects to the Java backend. Python interprets, selects, and verifies business definitions across automated governance, knowledge drafting, and querying. Python interprets each question, retrieves published knowledge the user can access, and returns a section reference or a query plan as structured JSON. Java checks the protocol, permissions, versions, physical references, and output restrictions. When data is needed, Java compiles parameterized SQL and uses read-only JDBC after Python completes semantic review and any required disclosure review. Only Java holds the business database credentials.

[![React connects to Java, which manages platform records in MySQL, attachments in OSS, and read-only access to business databases. Python queries Milvus, calls models, and reports calls to Java. Redis stores sessions, queues, and checkpoints.](docs/assets/system-architecture.en.svg)](docs/assets/system-architecture.en.svg)

[Service responsibilities and data flow](docs/architecture/服务职责与数据流.md) · [Implementation and verification status](docs/README.md#当前阶段)

## Repository layout

| Directory | Contents | Guide |
| --- | --- | --- |
| [`frontend/`](frontend/) | React and TypeScript workbench and admin console | [UI components](frontend/README.md) |
| [`backend/`](backend/) | Spring Boot APIs, access checks, and Flyway migrations | [Java modules](backend/README.md) |
| [`python-service/`](python-service/) | Internal FastAPI endpoints, LangGraph workflows, and worker | [AI service](python-service/README.md) |
| [`prototypes/`](prototypes/) | Offline prototypes and workflow diagrams | [Page index](docs/frontend/pages/README.md) |
| [`tools/`](tools/) | Development, code checks, and verification scripts | [Verification](tools/acceptance/README.md) |
| [`docs/`](docs/) | Product plan, system design, and engineering standards | [Documentation](docs/README.md) |

[Product plan](docs/product/README.md) · [Source map](docs/source-map/README.md) · [Project guidelines](AGENTS.md) · [MIT license](LICENSE)
