<h1 align="center"><img src="docs/assets/readme-cover.png" alt="DataOcean" width="1200"></h1>

<p align="center"><strong>企业自然语言问数平台</strong>，依据已发布的业务口径，只读查询获准的数据源。</p>

<p align="center">
  <a href="#query-example">问数示例</a> ·
  <a href="#快速开始">快速开始</a> ·
  <a href="#系统结构">系统结构</a> ·
  <a href="README.en.md">English</a>
</p>

<a name="query-example"></a>

## 最近 7 天，1 L 原味燕麦奶的日末可售库存怎么变？

2026 年 11 月 16 日至 22 日，日末可售库存**先升后降，最后两天回升**。<br>
按已发布的口径，**可售库存 = 在库量 − 锁定量**，在途库存不计入。

<p align="center">
  <img src="docs/assets/query-inventory-trend.png" width="840" alt="工作台按日展示 2026 年 11 月 16 日至 22 日的日末可售库存走势，并说明可售库存按在库量减锁定量计算，不计在途库存。">
  <br>
  <sub>超市库存问数示例 · 合成数据</sub>
</p>

[问数工作台原型](prototypes/app/index.html#workbench) · [管理后台原型](prototypes/后台管理/index.html)

## 答案如何得出

**数据管理人员**接入 MySQL 或 PostgreSQL，确认表、字段、关联和指标口径。候选知识用标准题复核后发布，数据访问按业务职责授权。

**业务人员**选择一个获准的数据源提问。平台理解问题、检索已发布知识、校验 SQL，并按当前权限和输出规则交付结果。需要澄清时，补充条件后继续同一轮问数。

<p align="center">
  <a href="docs/assets/query-workflow.svg"><img src="docs/assets/query-workflow.svg" width="760" alt="DataOcean 问数流程图，展示提问、权限核验、知识检索、澄清、SQL 校验、只读执行与结果交付。"></a>
</p>

回答有问题时，反馈可以进入核实与复验。 [问数设计与验收](docs/backend/query/设计与验收.md)

## 快速开始

1. 按[本地环境与依赖](docs/engineering/工程组织与版本基线.md#本地运行与依赖环境)准备 JDK 17、Node.js、Python 3.13 与 uv，以及 Docker 中的 MySQL、Redis、Milvus。按[开发配置](docs/backend/运行与验收.md#开发配置)准备应用参数。
2. 在 Windows PowerShell 7 中，从仓库根目录打开三个终端，分别启动应用。

   ```powershell
   ./tools/dev/start-backend.ps1
   ./tools/dev/start-python.ps1
   ./tools/dev/start-frontend.ps1
   ```

3. 用桌面浏览器打开 [http://127.0.0.1:5173](http://127.0.0.1:5173)。要跑通完整问数，还需配置模型、接入并授权业务源、发布该源的问数知识。治理和索引构建任务的 Worker 启动方式见 [Python 服务说明](python-service/README.md#本地开发)。

[完整运行及验收说明](docs/backend/运行与验收.md)

## 系统结构

浏览器统一访问 Java。Java 管理业务规则、数据权限和源库连接，执行只读 SQL 并负责交付。Python 提供知识检索和模型能力，治理与知识索引任务由独立 Worker 处理。[服务职责与数据流](docs/architecture/服务职责与数据流.md)

<p align="center">
  <img src="docs/assets/system-architecture.svg" width="840" alt="DataOcean 系统结构图，展示 React、Java、Python 与各存储的分工及企业业务库的只读访问路径。">
</p>

## 仓库结构

| 路径                                          | 从这里看                                  |
| --------------------------------------------- | ----------------------------------------- |
| [`frontend/`](frontend/README.md)             | React 问数工作台、管理后台和共用组件      |
| [`backend/`](backend/README.md)               | Spring Boot 业务模块、接口与 Flyway 迁移  |
| [`python-service/`](python-service/README.md) | FastAPI 内部 API、模型适配、检索与 Worker |
| [`prototypes/`](docs/frontend/原型状态.md)    | 产品交互原型及其覆盖范围                  |
| [`docs/`](docs/README.md)                     | 产品方案、架构、开发与验收文档            |
| [`tools/`](tools/acceptance/README.md)        | 本地运行、验证与验收脚本                  |

[文档导航](docs/README.md) · [产品方案](docs/product/README.md) · [源码导航](docs/source-map/README.md) · [项目约定](AGENTS.md) · [MIT 许可证](LICENSE)
