<p>
  <img src="frontend/public/dataocean-mark.png" width="17" height="26" align="absmiddle" alt="">
  <strong>DataOcean</strong>&emsp;
  <a href="#quickstart">Quickstart</a> ·
  <a href="#system-architecture">Architecture</a> ·
  <a href="docs/README.md">Documentation</a> ·
  <a href="README.md">简体中文</a>
</p>

# Query enterprise data in plain language

Run read-only queries against data sources you are authorized to access, using published business definitions.

<a name="query-example"></a>

<table width="100%">
  <tr>
    <td width="42%" valign="middle">
      <p><strong>Query example</strong></p>
      <h2>How did sellable inventory for 1 L original oat milk change over 7 days?</h2>
      <p><strong>Inventory rose, then fell, and recovered over the last two days.</strong></p>
      <p>Sellable inventory = on-hand stock − reserved stock<br>Stock in transit is excluded.</p>
    </td>
    <td width="58%" valign="middle" align="right">
      <img src="docs/assets/query-inventory-chart.en.png" width="540" alt="End-of-day sellable inventory for November 16–22, 2026. Inventory peaked on November 18, fell through November 20, and then recovered over the last two days.">
      <br>
      <sub>November 16–22, 2026 · Synthetic retail inventory data</sub>
    </td>
  </tr>
</table>

[Query workbench prototype](prototypes/app/index.html#workbench) · [Administration prototype](prototypes/后台管理/index.html)

## Quickstart

1. **Prepare the environment**<br>
   Set up JDK 17, Node.js, Python 3.13 and uv, plus MySQL, Redis, and Milvus in Docker. Follow the [environment guide](docs/engineering/工程组织与版本基线.md#本地运行与依赖环境) and [development configuration](docs/backend/运行与验收.md#开发配置).
2. **Start the services**<br>
   From the repository root, run each command in a separate Windows PowerShell 7 terminal.

   ```powershell
   ./tools/dev/start-backend.ps1
   ./tools/dev/start-python.ps1
   ./tools/dev/start-frontend.ps1
   ```

3. **Open the workbench**<br>
   Open [http://127.0.0.1:5173](http://127.0.0.1:5173) in a desktop browser. For an end-to-end query, configure models, connect and authorize a business source, and publish its query knowledge.

   The [Python service guide](python-service/README.md#本地开发) covers the separate worker for governance and indexing tasks.

[Full setup and verification guide](docs/backend/运行与验收.md)

## How DataOcean gets the answer

**Data teams** connect MySQL or PostgreSQL and define what tables, fields, relationships, and metrics mean. They validate candidate releases with standard questions before publishing query knowledge. Data access is granted according to business responsibilities.

**Employees** choose one authorized source and ask a question. DataOcean interprets it, retrieves published knowledge, validates SQL, and checks current permissions and output rules before returning the result. If DataOcean asks for clarification, employees can add details and continue the same request.

<details>
<summary>View the full query workflow</summary>

[<img src="docs/assets/query-workflow.en.svg" width="760" alt="DataOcean query workflow showing access checks, retrieval, clarification, SQL validation, read-only execution, and result delivery.">](docs/assets/query-workflow.en.svg)

</details>

Users can report problems with an answer for investigation and verification. [Query design and verification](docs/backend/query/设计与验收.md)

## System architecture

The browser connects to Java. Java owns business rules, permissions, and business database connections. It executes read-only SQL and delivers results. Python provides retrieval and model integration, with a separate worker for governance and index builds.

<img src="docs/assets/system-architecture.en.svg" width="840" alt="DataOcean architecture showing React, Java, Python, and their storage and read-only database connections.">

[Service responsibilities and data flow](docs/architecture/服务职责与数据流.md)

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
