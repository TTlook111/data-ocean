<h1 align="center"><img src="docs/assets/readme-cover.png" alt="DataOcean" width="1200"></h1>

<p align="center"><strong>Natural-language queries for enterprise data</strong>, with read-only access and published business definitions.</p>

<p align="center">
  <a href="#query-example">Query example</a> ·
  <a href="#quickstart">Quickstart</a> ·
  <a href="#system-architecture">Architecture</a> ·
  <a href="README.md">简体中文</a>
</p>

<a name="query-example"></a>

## How did sellable inventory for 1 L original oat milk change over 7 days?

From November 16 to 22, 2026, end-of-day inventory **rose, fell, and recovered over the last two days**.<br>
**Sellable inventory = on-hand stock − reserved stock**. Stock in transit is excluded.

<p align="center">
  <img src="docs/assets/query-inventory-trend.png" width="840" alt="The workbench shows daily end-of-day sellable inventory from November 16 to 22, 2026. The definition subtracts reserved stock from on-hand stock and excludes stock in transit.">
  <br>
  <sub>Retail inventory example · Synthetic data</sub>
</p>

[Query workbench prototype](prototypes/app/index.html#workbench) · [Administration prototype](prototypes/后台管理/index.html)

## How DataOcean gets the answer

**Data teams** connect MySQL or PostgreSQL and define what tables, fields, relationships, and metrics mean. They validate candidate releases with standard questions before publishing query knowledge. Data access is granted according to business responsibilities.

**Employees** choose one authorized source and ask a question. DataOcean interprets it, retrieves published knowledge, validates SQL, and checks current permissions and output rules before returning the result. Clarifications continue the same request.

<p align="center">
  <a href="docs/assets/query-workflow.en.svg"><img src="docs/assets/query-workflow.en.svg" width="760" alt="DataOcean query workflow showing access checks, retrieval, clarification, SQL validation, read-only execution, and result delivery."></a>
</p>

Users can report problems with an answer for investigation and verification. [Query design and verification](docs/backend/query/设计与验收.md)

## Quickstart

1. Set up JDK 17, Node.js, Python 3.13 and uv, plus MySQL, Redis, and Milvus in Docker. Follow the [environment guide](docs/engineering/工程组织与版本基线.md#本地运行与依赖环境) and [development configuration](docs/backend/运行与验收.md#开发配置).
2. From the repository root, run each command in a separate Windows PowerShell 7 terminal.

   ```powershell
   ./tools/dev/start-backend.ps1
   ./tools/dev/start-python.ps1
   ./tools/dev/start-frontend.ps1
   ```

3. Open [http://127.0.0.1:5173](http://127.0.0.1:5173) in a desktop browser. For an end-to-end query, configure models, connect and authorize a business source, and publish its query knowledge. The [Python service guide](python-service/README.md#本地开发) covers the separate worker for governance and indexing tasks.

[Full setup and verification guide](docs/backend/运行与验收.md)

## System architecture

The browser connects to Java. Java owns business rules, data access, business database connections, SQL execution, and result delivery. Python provides retrieval and model integration, with a separate worker for governance and index builds. [Service responsibilities and data flow](docs/architecture/服务职责与数据流.md)

<p align="center">
  <img src="docs/assets/system-architecture.en.svg" width="840" alt="DataOcean architecture showing React, Java, Python, and their storage and read-only database connections.">
</p>

## Repository layout

| Path                                          | What lives here                                                    |
| --------------------------------------------- | ------------------------------------------------------------------ |
| [`frontend/`](frontend/README.md)             | React workbench, administration UI, and shared components          |
| [`backend/`](backend/README.md)               | Spring Boot business modules, APIs, and Flyway migrations          |
| [`python-service/`](python-service/README.md) | Internal FastAPI endpoints, model adapters, retrieval, and workers |
| [`prototypes/`](docs/frontend/原型状态.md)    | Interaction prototypes and their coverage                          |
| [`docs/`](docs/README.md)                     | Product plan, architecture, development, and verification guides   |
| [`tools/`](tools/acceptance/README.md)        | Local development and verification scripts                         |

[Documentation](docs/README.md) · [Product plan](docs/product/README.md) · [Source map](docs/source-map/README.md) · [Project instructions](AGENTS.md) · [MIT license](LICENSE)
