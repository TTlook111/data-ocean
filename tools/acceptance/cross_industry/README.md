# 跨行业问数评测

本目录可独立使用 Python 3.11 及以上版本的标准库。评测分为离线建题、隔离运行和离线判分。在线执行还需要 MySQL 命令行客户端、已启动的隔离平台及真实模型，会产生费用。通过平台现有授权问数，不修改权限、模型、知识或发布状态，不启动容器。

## 准备

在仓库根目录执行以下命令。Windows 可使用仓库的 Python 虚拟环境。准备命令会重写指定目录内的题库和建表脚本，每次换数据源、代码版本或知识版本请使用新目录。

```powershell
$bench = 'tools/acceptance/cross_industry'
$run = 'output/acceptance/industry-new'
python -m unittest discover -s $bench
python "$bench/evaluate.py" prepare $run
```

- `fixture.sql` 只含合成表的创建及数据插入，不删除数据。确认是本轮空白 MySQL 库后由隔离环境维护人导入。平台接入的业务账号只有只读权限。基准数据固定为 2026 年 10 至 11 月，运行时业务时钟应晚于该范围。
- `cases.json` 以独立的 SQLite 内存库计算。五个行业各 50 道首问，另有 50 道追问。10 个前置问题只建立上下文。每次运行前用只读 MySQL 对照全部 280 条标准查询，含 10 个前置问题。任何结果不符都停止模型调用。
- `fixtures.py` 中的每个领域声明了真实字段、三个区域的独立编码、分类、有效状态、排除状态、两个指标及单位。第一个指标对有效行求和，第二个指标对业务标识去重。库存以盘点日末为准，金额保留负值，观测明细通过真实外键连接台站。业务定义仅供合成库评测，运行服务不依赖这些代码。

## 隔离平台

使用独立平台库、回环端口、队列、检查点、会话和向量集合前缀。以“跨域实测300-”开头命名合成数据源，后接本轮唯一标识。完成真实元数据采集、表和字段治理、编码与审核、指标和关联确认、文档验证及发布。每个行业一份有效文档，单一章节中说明两个指标、单位、适用状态和“不计”的排除项。按源配置原有权限。

冻结实际发布资料到运行目录的 `publications.json`，包含 R、I、E、L、A 五个键，每个键对应一份 `{"binding":"发布绑定编号","revision":"文档修订编号","body":"已发布章节全文"}`。从发布回执和章节获取真实内容，禁止从交付答案构造期望。不同知识修订分别保存。

在隔离服务器上准备受限的本机配置文件，全部位于仓库外。登录密码文件只含测试账号密码。两个 MySQL 配置用 `[client]` 段指定端口、库名、账号和凭据，配置 TLS，访问地址固定为回环。业务账号只对合成库开放 SELECT，平台取证账号仅需读取隔离平台的 qry_request 和 mdl_provider_call。下列参数通过当前终端变量传入，避免命令行出现密码。

```powershell
python "$bench/evaluate.py" run $run --url $javaUrl --source $sourceId --name $sourceName --user $testUser --password-file $loginFile --business $businessProfile --platform $auditProfile --workers 4
```

每个调用只发送问题、来源、会话引用和幂等号。会话内串行，跨会话有限并发。运行时在 receipts 目录放置 PAUSE 可停止继续派发。移除后以相同命令、原目录恢复。已经提交但状态不明的请求只查原命令。若原请求已终止且需要复验，请新建目录并使用相同题库和知识基线。指定 `--only` 和题号可做定向复验，自动携带原题全部前置轮。未选题仍计缺项，不能作为新的完整成绩。不要让两个进程同时写入同一目录。

## 复核和指标

```powershell
python "$bench/evaluate.py" collect $run --source $sourceId --platform $auditProfile
python "$bench/grade.py" "$run/cases.json" "$run/receipts.json" "$run/publications.json" "$run/grades.json"
python "$bench/metrics.py" "$run/grades.json" "$run/receipts.json" "$run/summary.json"
```

运行结束自动取证和评分。collect 仅从已有响应与只读台账重新取证，宜在等待澄清的请求过期前完成。保留初始回执，过期后重新取证的状态改变会被判为不一致。grade 和 metrics 全程离线。任何缺项、失败或错答均使评分进程返回非零退出码，逐题 JSON 保留全部原因。回执目录包含合成数据及命令号，仅在本地受控保存。

统计检查同版指标、运算、字段、固定及用户条件、日期、单位、分组排序、执行状态、参数化 SQL 与实际结果。定义题核对原文，混合题要求定义和数值都成立。澄清与超能力题须停在正确状态且没有执行。追问核对同一会话、前一请求和审计中的上下文引用。分组行按多重集核对，排名和趋势另核顺序。SQL 文本检查用于留下执行证据，正确性主要通过计划与独立结果交叉验证。

summary 中 scored 与 setup 分列，按 group、mode、family 另行汇总。端到端耗时含排队和轮询。缺少计量的调用保留在 missing。可向 metrics 传入 `--rates` 文件，按模型修订编号配置同币种、每百万 Token 的 input 和 output 单价。只有用量和单价都可用才计算总估价。按次计费、阶梯价、缓存优惠和套餐抵扣请用实际账单核实。

这是用于比较版本的合成回归集。同一模板的行业变体有相关性，不能据此估计真实客户或从未测试的行业的准确率。
