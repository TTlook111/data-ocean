# 真实服务验收

跨行业问数使用[300 题自动化评测](cross_industry/README.md)。支持生成合成库、用两个数据库引擎核对标准结果、在隔离服务执行、独立读取查询台账、逐题判分与汇总。

本目录验证已运行的正式 Java 应用、平台 MySQL 和会话 Redis。它不会创建容器或重置数据库。先阅读[本地运行](../../docs/backend/运行与验收.md)及 `.dataocean/local-environment.md`（若存在），确认新平台开发库可以保留合成验收数据。

## 组合部署验收

先运行 `./tools/check.ps1 -Install`。从检查入口打印的 `output/check` 子目录取 `java` 下的 JAR，安装 `python-service/dist` 的 wheel 后启动 Python API 和 Worker，再以 `frontend/dist` 提供页面和 `/api` 代理。核对独立平台库、业务只读账号、会话和任务前缀、检查点和向量索引前缀。验收只访问传入的回环地址。普通 IAM 用例会改变隔离管理员会话。

```powershell
node tools/acceptance/deployment.mjs --java-url http://127.0.0.1:18240 `
  --python-url http://127.0.0.1:18241 --web-url http://127.0.0.1:15240 `
  --report-dir output/acceptance/isolated-deployment
```

默认检查两个后端的健康接口、前端生产页面与 API 代理，并执行普通 IAM 真接口。按隔离环境已准备的能力添加以下选项。

| 验收选项 | 环境与范围 |
| --- | --- |
| `--query-models` | 按[新问数使用的节点](../../docs/backend/query/设计与验收.md#模型与检索)检查问题理解、向量检索、语义复核及已分配的输出复核。每个修订只做一次连接测试，会产生合成模型调用及测试记录。选用零售问数且向量存储检查通过时自动执行，也可单独指定。 |
| `--milvus-url` | 指定实际使用的 Milvus 管理地址，读取 `/healthz` 和 `/metrics`。选用零售问数时自动检查，默认 `http://127.0.0.1:9091`，端口映射不同须显式指定。向量服务不可达、无法识别活动 WAL、Woodpecker 本地日志盘预警、拒写或缺少状态时阻断零售问数。 |
| `--data-access rules` | 使用下述 B 批连接参数，只跑授权与输出限制预览。 |
| `--data-access full` | 执行完整 B 批。附件场景需要可读写的隔离 OSS 前缀。 |
| `--retail-source`、`--retail-user`、`--retail-oracle` | 三项一起提供，分别使用已发布合成来源的 ID、验收用户名和独立 SQL TSV 路径。通过 `DATAOCEAN_RETAIL_ACCEPTANCE_PASSWORD` 提供验收口令。该项通过可验证 Worker 消费及问数交付。 |
| `--redis-checkpoint redis://127.0.0.1:6380/0` | 指向已核实的本机独立检查点 Redis，启用 Python 当前问数日志测试中的真实 Redis 用例。 |

`deployment.json` 逐项记录 `passed`、`failed`、`blocked` 或 `not_run`，已有业务报告保存在同一证据目录内。执行失败或已选场景缺少前置条件时退出非零。未选择的可选项记录为 `not_run`。浏览器交互、数据库迁移和未选的服务验收有各自的证据。

仅检查本机向量存储时可从仓库根目录单独执行以下只读命令。它不执行组合验收中的 IAM 写入或模型调用。该检查适用于本地 RocksMQ 和使用本地日志盘的 Woodpecker；它不验证集合加载、检索结果或业务交付。

```powershell
node --input-type=module -e "import { checkQueryStorage } from './tools/acceptance/query-storage.mjs'; console.log(await checkQueryStorage('http://127.0.0.1:9091'))"
```

## 普通接口

应用启动后从仓库根目录执行 `node tools/acceptance/iam-api.mjs`。默认地址为 `http://127.0.0.1:18080`，可用 `DATAOCEAN_ACCEPTANCE_URL` 覆盖，也可用 `DATAOCEAN_IAM_REPORT_DIR` 独立保留证据。脚本使用项目内开发账号约定，每次创建独立前缀的数据，保留真实审计，不清空已有人员、部门和角色。

## B 批授权、资料与数据源退出

只核对输出限制的可执行性与授权影响时，沿用下方连接参数执行 `node tools/acceptance/data-access.mjs --rule-preview`。该专项覆盖两类引用、已结束的来源、联合授权待生效及暂停恢复，结果保存为 `rule-preview.json`。

从仓库根目录运行，应用应已加载 Flyway V9。脚本复用已核实的本机测试容器，只在带独立前缀的合成业务库创建测试表和专用只读账号。平台测试数据通过正常业务 API 写入并保留，现有源配置仅用于读取连接类型及端点。确认容器归属、宿主机回环端口和目标后设置：

```powershell
$env:DATAOCEAN_ACCEPTANCE_URL = 'http://127.0.0.1:18083'
$env:DATAOCEAN_B_FIXTURE = 'mysql-loopback'
$env:DATAOCEAN_B_SOURCE_ID = '<本机已核实的 MySQL 合成数据源 ID>'
node tools/acceptance/data-access.mjs
```

PostgreSQL 使用 `DATAOCEAN_B_FIXTURE=postgres-loopback` 并设置 `DATAOCEAN_B_POSTGRES_CONTAINER` 和对应的 PostgreSQL 测试源 ID。Docker 在 WSL 上运行时设置 `DATAOCEAN_B_DOCKER_DISTRO`。隔离管理员已改密时，通过当前进程的 `DATAOCEAN_B_ADMIN_PASSWORD` 提供该验收口令。

接口证据默认写入 `output/acceptance/data-access/api-report.json`。双库各跑一轮，通过 `DATAOCEAN_B_REPORT_DIR` 分别保留报告。复验范围与浏览器证据见 [B 批验收](../../docs/backend/access/验收.md)。

### 附件永久删除验收

完整 B 批会留下本轮合成说明及第一版历史附件。确认应用连接本轮隔离平台库、OSS 测试前缀，Bucket 未启用版本控制后，使用同一次的 `api-report.json` 继续验收。

```powershell
node tools/acceptance/business-note-deletion.mjs output/acceptance/data-access/api-report.json output/acceptance/data-access/attachment-deletion.json
```

脚本核对当前服务、独立合成来源和资料标题，先将实际下载的原件摘要写入新的报告文件，再执行删除并检查当前详情、旧修订及旧下载地址均失效。验证对象实际删除时，用隔离平台库的附件行定位本轮对象，在操作前后独立调用 OSS 读取，确认原件摘要一致以及删除后的 `NoSuchKey`。附件元数据和后台清理任务也应清空。对象键、会话及签名凭据留在验收进程。

## 业务指标发布验算

在已经治理并确认相应文档的合成验收源中，通过「标准题单 → 业务指标（自动）」录入下面的独立期望。指标、筛选字段、文档和修订从当前来源选择。每题分别填写数据依据，由具备该源访问资格的审核人审核，随后在发布任务中构建候选。

| 业务题 | 固定范围和独立预期 |
| --- | --- |
| 装配区在 2026-11-20 的净能耗是多少？ | 按业务日期和区域名筛选。源台账为 −4.250 和 13.500 kWh，预期为 9.250 kWh。 |
| SKU-1001 在 2026-11-16 至 22 日的日末可售库存是多少？ | 按商品编码筛选，每日汇总在库量减锁定量，单位为箱。18、19、20 日依次为 136、155、85，其余四天均为无记录。 |

在隔离候选中把 20 日改成 86 箱，确认该题失败、实测仍为 85 箱，发布和人工改判均被阻断。修正题目、重新审核并构建新候选后，比对原运行与新运行的期望和实测。逐题接口见[标准题单](../../docs/backend/knowledge/接口.md#标准题单)。

## 零售销量与销售额

在本机隔离 MySQL 的空白合成业务库执行 [retail-sales-fixture.sql](retail-sales-fixture.sql)，并用该库的专用只读账号执行 [retail-sales-oracle.sql](retail-sales-oracle.sql)，以 UTF-8 保存带列名的批处理 TSV。真值先于知识构建固定。日期按销售和退款的入账业务日，未入账或取消的流水剔除，差价退款只扣金额，同额交易逐笔累计。

将这个库以「零售销量销售额回归库」接入隔离平台，采集后确认销售流水到商品主档的多对一关系，以及商品到标签的一对多关系。确认净销量、净销售额和已入账销售商品种数三个指标，再发布相应知识。主数据品类筛选为「配件」，标签反例使用「促销」。指标按 `business_day` 统计，固定筛选 `posting_state = POSTED`，商品种数另筛 `event_type = SALE`。

通过当前进程的 `DATAOCEAN_RETAIL_ACCEPTANCE_PASSWORD` 提供具备这个来源问数和 SQL 查看权限的验收账号口令，再运行：

```powershell
node tools/acceptance/retail-sales.mjs http://127.0.0.1:18240 <来源编号> <验收账号> <独立对账.tsv> <逐轮报告.json>
```

净销量和净销售额的单日题分别使用「品类名称」和「商品品类」，核对首次交付、相同 SQL 模板和同一知识修订。逐轮报告保留实际结果与执行状态。标签反例以源端独立 SQL 证明直接联接会放大流水，并核对正式问数在无法证明粒度时没有派发 SQL。

双源对照在独立 PostgreSQL Schema 执行同一份零售夹具，再执行 [PostgreSQL 对照流水](retail-sales-postgresql-difference.sql)。该笔只在 PostgreSQL 存在。同样用专用只读账号在两侧分别取得 SQL TSV，核对两源 11 月 20 日的独立真值分别为 MySQL 的 8 件、195.00 元和 PostgreSQL 的 10 件、245.00 元。按实际发布的 PostgreSQL 来源名称追加第六个参数，使用独立来源编号、已授权验收账号和报告路径。

```powershell
node tools/acceptance/retail-sales.mjs http://127.0.0.1:18240 <PostgreSQL来源编号> <验收账号> <PostgreSQL独立对账.tsv> <PostgreSQL报告.json> '零售销量销售额回归库（PostgreSQL）'
```

## 平台探针

深层场景需要当前机器的真实连接配置。将 `DATAOCEAN_LOCAL_CONFIG` 指向 `application-local.yml` 的绝对路径，配置须包含可直接读取的本机 MySQL/Redis 连接值，不能提交或打印文件内容。`JAVA_HOME` 选择项目 JDK；Maven Wrapper、Node 与版本要求见各端工程入口。

```powershell
# 准备运行期依赖列表和探针，编译中间文件统一进入 target。
New-Item -ItemType Directory -Force backend/target/acceptance/probes | Out-Null
./backend/mvnw.cmd -f backend/pom.xml -s backend/.mvn/settings.xml compile
./backend/mvnw.cmd -f backend/pom.xml -s backend/.mvn/settings.xml dependency:build-classpath '-DincludeScope=runtime' '-Dmdep.outputFile=target/acceptance/backend-classpath.txt'
$dependencies = [System.IO.File]::ReadAllText((Join-Path $PWD 'backend/target/acceptance/backend-classpath.txt')).Trim()
& "$env:JAVA_HOME/bin/javac.exe" -encoding UTF-8 -cp "backend/target/classes$([IO.Path]::PathSeparator)$dependencies" -d backend/target/acceptance/probes tools/acceptance/java/VerificationEnvironment.java tools/acceptance/java/DatabaseProbe.java tools/acceptance/java/SessionClockProbe.java

# 指向已核实的新平台配置，不在命令行写连接密码。
$env:DATAOCEAN_LOCAL_CONFIG = (Resolve-Path backend/src/main/resources/application-local.yml).Path
node tools/acceptance/iam-security-boundaries.mjs
node tools/acceptance/iam-transactions.mjs
node tools/acceptance/iam-dependency-faults.mjs
```

三组按顺序运行，避免相互改变安全版本。安全边界组验证真实会话时限、并发认证、最后恢复途径、历史恢复及组合权限；其中管理员停用／恢复会使已有浏览器会话失效。事务组只为自己的命令临时创建具名失败 CHECK，`finally` 移除同名约束，验证审计和 Outbox 失败时整笔回滚；不删除业务表、不修改已有约束或数据库全局开关。租约测试直接通过应用构建产物调用正式 OutboxMapper.delivered，不复制另一套 SQL。

角色编辑锁内复核可在完成同一探针准备后单独运行 `node tools/acceptance/iam-role-edit-race.mjs`。探针锁住本轮合成角色的一条授权记录。管理员收权请求先持有授权锁，编辑请求在通过 Controller 后等待该锁。脚本通过 `INFORMATION_SCHEMA.PROCESSLIST` 确认两个请求均已到达预期 SQL，再释放探针行锁。它验证收权提交、编辑被拒绝、角色完整详情不变且无成功审计，并归档合成记录。该用例使用应用账号观察自身数据库连接，宜在开发库没有其他 IAM 写入验收时单独执行。

依赖故障组在 `18082` 启动独立正式应用，以 `13307`、`16379` 本地代理连接当前配置中的 MySQL、Redis，使用独立会话命名空间。仅切断本次代理连接，不停止共享服务；结束时关闭自己的进程和代理。端口占用时先核对归属，不终止未知进程。

会话标识、核对凭据和密码只保留在当前进程中；数据库探针只输出计数、状态和错误分类。报告分别保存在 `output/acceptance/iam-first-stage`。浏览器通过 ego-lite 单独操作，证据放 `output/playwright`；API 和数据库通过不代表界面、原生缩放或后续 AI/SSE 已验收。

各类原始证据齐备后运行 `node tools/acceptance/report.mjs` 汇总，缺少必要证据或存在失败会中止生成，不把未执行场景写成通过。

## 问数回执对照

在仓库根目录运行 `python-service/.venv/Scripts/python.exe tools/acceptance/query-replay.py 基线/audit.json 候选/audit.json`。两份文件均使用按题号保存的问数台账，包含实际计划、执行许可、权限比对、结果和会话引用。工具报告差异，排序、单位和物理绑定变化需逐项核对。相同回执的自检只能证明结构与许可一致，不能替代独立只读 SQL 或真实问数验收。

纯知识答复台账使用 `KNOWLEDGE_DELIVERED`，保留 `binding`、`plan.section`、`evidence.fragment`、`evidence.revisionId` 和实时核权结果。回放同时核对无业务执行许可、无 SQL、无结果行，以及与基线一致的发布和章节。
