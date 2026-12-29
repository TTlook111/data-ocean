# DataOcean Python AI 工程

正式包为 `src/dataocean_ai`，使用同一份 `pyproject.toml` 和 `uv.lock` 构建。版本与工具要求见[后端基线](../docs/backend/README.md#版本基线与验证边界)。内部 API 与 AI Worker 共用此包，分进程运行。

当前公共基线包括集中配置、UTC 日志、明确类型的普通 JSON 返回、校验后的 `X-Trace-Id` 诊断关联及可运行的 `/health`。健康接口只报告本进程可响应，不代表 Redis、Milvus、模型或执行器已经就绪；浏览器业务仍统一由 Java 提供，Python 不管理人员、角色或平台 MySQL 事实。

## 源码导览

| 文件 | 职责 |
| --- | --- |
| [dataocean_ai/__init__.py](src/dataocean_ai/__init__.py) | 声明正式 Python 包 |
| [api/__init__.py](src/dataocean_ai/api/__init__.py) | 声明内部 HTTP API 子包 |
| [api/app.py](src/dataocean_ai/api/app.py) | 创建并启动 FastAPI 应用，提供健康接口、请求追踪和基本错误响应 |
| [core/__init__.py](src/dataocean_ai/core/__init__.py) | 声明共用运行能力子包 |
| [core/config.py](src/dataocean_ai/core/config.py) | 读取并校验正式应用的运行参数 |
| [core/logging.py](src/dataocean_ai/core/logging.py) | 配置共用的 UTC 进程日志 |
| [core/result.py](src/dataocean_ai/core/result.py) | 定义普通 JSON 接口的泛型返回结构 |
| [core/text.py](src/dataocean_ai/core/text.py) | 按 UTF-16 单元计算证据位置、知识章节长度与问数摘要上限，与 Java 和浏览器一致 |
| [governance/queue.py](src/dataocean_ai/governance/queue.py)、[worker.py](src/dataocean_ai/governance/worker.py) | 幂等接收、独立消费和结果交付 |
| [governance/table_description.py](src/dataocean_ai/governance/table_description.py) | 组织固定来源和输入预算，执行结构化生成并验证建议引用 |
| [governance/discovery.py](src/dataocean_ai/governance/discovery.py)、[metric_review.py](src/dataocean_ai/governance/metric_review.py) | 按本轮同源完整键和可定位资料发现关联，核对日期端点，按正式定义核验指标重复性 |
| [governance/suggestion_agent.py](src/dataocean_ai/governance/suggestion_agent.py) | 按需取用目录、资料和 Java 提供的少量字段样本，每轮调用前向 Java 核对权限 |
| [adapters/chat.py](src/dataocean_ai/adapters/chat.py)、[probe.py](src/dataocean_ai/adapters/probe.py) | 双协议模型调用及受认证的合成连接测试 |
| [adapters/model_receipts.py](src/dataocean_ai/adapters/model_receipts.py) | 为生成、向量和重排请求登记和结算调用。响应不完整时按原编号回写未知结果 |
| [semantics.py](src/dataocean_ai/semantics.py) | 核对确认目录、缺失依赖、表达式和稳定字段编号 |
| [query/dispatch.py](src/dataocean_ai/query/dispatch.py)、[frame.py](src/dataocean_ai/query/frame.py)、[clarification.py](src/dataocean_ai/query/clarification.py) | 决定下一步工具、话题边界、日期和历史承接，合并最新答复 |
| [query/binding.py](src/dataocean_ai/query/binding.py)、[resolution.py](src/dataocean_ai/query/resolution.py) | 正式指标、结果单位和范围绑定，返回可执行计划或缺项决定 |
| [governance/definition.py](src/dataocean_ai/governance/definition.py) | 表字段缺项、业务定义中的技术引用与关系适用限制 |
| [query/workflow.py](src/dataocean_ai/query/workflow.py) | 按已授权步骤进入 LangGraph，合并补充目标，选择知识章节或数据计划并核对答复类型 |
| [query/api.py](src/dataocean_ai/query/api.py)、[contracts.py](src/dataocean_ai/query/contracts.py)、[journal.py](src/dataocean_ai/query/journal.py) | 问数内部路由、传输模型及 Redis 检查点，按请求和步骤恢复已有回执 |
| [query/understanding.py](src/dataocean_ai/query/understanding.py)、[retrieval.py](src/dataocean_ai/query/retrieval.py)、[planning.py](src/dataocean_ai/query/planning.py)、[explanation.py](src/dataocean_ai/query/explanation.py) | 提取原问、回指和补充条件，检索与重排，生成和复核计划，整理已交付结果的说明 |
| [knowledge/planning.py](src/dataocean_ai/knowledge/planning.py)、[draft_generation.py](src/dataocean_ai/knowledge/draft_generation.py) | 规划知识范围，按章节组织已确认事实和必要依赖，生成可供人工采纳的建议 |
| [knowledge/index.py](src/dataocean_ai/knowledge/index.py)、[validation.py](src/dataocean_ai/knowledge/validation.py)、[readback.py](src/dataocean_ai/knowledge/readback.py) | 候选索引构建、逐题验证和发布索引回读 |
| [feedback/similarity.py](src/dataocean_ai/feedback/similarity.py) | 对 Java 按权限选出的反馈候选计算相似度 |
| 向量存储连接 | [adapters/milvus.py](src/dataocean_ai/adapters/milvus.py) 统一读取部署配置并归还客户端，各业务入口自行确定操作超时与证据校验。 |
| [test_foundation.py](tests/unit/test_foundation.py) | 验证健康接口、追踪标识、错误响应和配置校验 |
| [pyproject.toml](pyproject.toml)、[uv.lock](uv.lock) | 声明正式包的构建、启动入口及工具配置，锁定实际依赖 |

## 表说明和字段解释

`dataocean_ai.governance` 通过 Redis Streams 接收表说明、字段解释、关联和指标建议任务。LangGraph 编排固定目录、模型调用和建议校验。现有依据不足时，Agent 可向 Java 请求当前表的少量字段样本。API 和 Worker 分别由 `dataocean-ai-api`、`dataocean-ai-worker` 启动，模型回执经 Java 落库复核。

`dataocean_ai.knowledge` 复用上述队列、租约及内部身份，按 Java 固定的确认片段构建独立索引。Worker 从 `AI_MILVUS_URI` 与 `AI_MILVUS_TOKEN` 读取获准存储连接，按 Strong 回读正文和治理修订后交付结果。模型由候选固定，真实向量配置从 Java 当次领取。

[章节核对](src/dataocean_ai/knowledge/draft_generation.py) 从本节确切治理修订派生正文和检索文本，复用[定义检查](src/dataocean_ai/governance/definition.py)核对计量限制。检索用[已发布索引](src/dataocean_ai/knowledge/index.py)的冻结表达，旧代次保留原输入。问数验证复用正式问数工作流，参考计划与审核期望不进入 Agent。

在系统「模型配置」中新增模型，填写协议、服务 URL、型号和 API 凭据。保存后可在模型详情测试连接，或在「节点列表」给「表说明生成」分配模型。测试使用固定合成请求，结果绑定保存的配置修订。Java 在保存和调用时校验 HTTPS 地址，任务使用固定的配置修订。更换主机时须在后台重新填写对应凭据。工作者外发前以当前任务和执行代次取得凭据，LangChain 适配器按当次协议调用。服务身份文件和模型凭据按[私有配置约定](../docs/architecture/认证与身份上下文.md#凭据注入与保存)维护。

## 本地开发

从仓库根目录执行。首次配置复制完整的 Python 启动模板，已有 `.env` 时按模板核对本机值。示例中的密钥路径指向已配对的 Java 公钥和 Python 服务私钥。

```powershell
# 首次配置本机启动参数。
if (-not (Test-Path python-service/.env)) {
    Copy-Item python-service/.env.example python-service/.env
}

# 初始化 Java 和 Python 的内部服务身份。
./tools/dev/init-ai-service-identity.ps1

# 使用已验证的 Python 3.13 安装锁定依赖。
uv --directory python-service sync --locked --python 3.13
uv --directory python-service build

# 检查正式源码和与其对应的单元测试。
uv --directory python-service run --locked ruff check src/dataocean_ai tests/unit
uv --directory python-service run --locked ruff format --check src/dataocean_ai tests/unit
uv --directory python-service run --locked pytest

# 本地内部 API 默认监听 127.0.0.1:18090。
./tools/dev/start-python.ps1

# 启用治理 AI 时在独立进程启动 Worker，读取同一份启动参数。
uv --directory python-service run --locked --python 3.13 --env-file .env dataocean-ai-worker
```

`--directory` 以 Python 工程作为工作目录，密钥相对路径也从这里计算。[Python 配置示例](.env.example)列出 API 与 Worker 的全部启动参数，并示例独立检查点 Redis 和 RAG 的 Milvus 连接。治理建议共用治理队列，检查点和 RAG 示例随相应工作流启用。Java 侧参照 [application-local.example.yml](../backend/src/main/resources/application-local.example.yml) 配置内部地址、签名与验签文件。根目录模板供 Docker Compose 使用。

进程日志默认写标准输出，可用 `AI_LOG_OUTPUT=stderr` 改写。需要本地文件时将进程输出重定向至 `output/dev`。

Redis 检查点集成探针需将 `LANGGRAPH_TEST_REDIS_URL` 指向专用验收实例，并显式运行 [test_langgraph_checkpointer_integration.py](tests/test_langgraph_checkpointer_integration.py)。
