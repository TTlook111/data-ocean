# 源码定位

这里定位当前正式实现，供开发与运行维护查询。业务与设计依据分别见[产品方案](../product/README.md)、[前端开发入口](../frontend/README.md#开发前必读与完成验收)、[后端设计](../backend/README.md)和[系统架构](../architecture/README.md)，不能用源码偏差改写已确认规则。

各端 README 维护实际模块和文件职责。本页按业务串联各端入口。新增、移动、拆分或删除模块及关键文件时，同步更新所属 README 和受影响的跨端链接。

## 首批正式实现

| 范围 | 实际入口 |
| --- | --- |
| 应用入口与公共能力 | [React 应用入口](../../frontend/README.md#应用入口)、[共用组件与请求](../../frontend/README.md#共用组件与请求)、[Java 应用入口与公共基础](../../backend/README.md#应用入口与公共基础) |
| 登录、人员、部门、角色与审计 | [React 人员与权限](../../frontend/README.md#人员与权限)、[Java 人员与权限](../../backend/README.md#人员与权限)、[Java 审计](../../backend/README.md#审计)、[配置与迁移](../../backend/README.md#配置迁移与测试) |
| Python 正式 API 及公共能力 | [Python 源码导览](../../python-service/README.md#源码导览) |

以上仅说明已存在的源码位置，不代表逐接口、界面或跨端链路全部验收通过。离线原型的定位仍由[页面专题](../frontend/pages/README.md#原型定位与衔接)维护。

身份与权限专题见[用户与认证](001-user.md)及[人员、角色与功能权限](007-iam-s1.md)。

## 数据源接入与采集

| 范围 | 入口 |
| --- | --- |
| 连接配置、采集任务、目录、结构变化和企业业务说明 | [React 页面](../../frontend/README.md#数据源接入与采集)、[Java 业务及接口入口](../../backend/README.md#数据源接入与采集)、[表结构](../backend/datasource/表结构.md) |

真实覆盖见[数据源验收](../backend/datasource/验收.md#当前验证范围)。

## 数据访问授权

输出限制配置预览与问数执行共用 [OutputRuleSupport](../../backend/src/main/java/com/dataocean/module/access/service/OutputRuleSupport.java) 判断拟提交的正文，逐源引用来自[授权读取](../../backend/src/main/java/com/dataocean/module/access/mapper/AccessReadMapper.java)。

| 范围 | 入口 |
| --- | --- |
| 审批责任、输出限制、部门初始配置、申请审批及访问范围 | [React 页面](../../frontend/README.md#数据访问授权)、[Java 业务及接口入口](../../backend/README.md#数据访问授权)、[授权设计与接口](../backend/access/设计与接口.md) |

当前验证见[授权验收](../backend/access/验收.md)。

## 模块定位专题

发布前核对业务指标的题单编辑及逐日结果回看见[前端知识模块](../../frontend/README.md#知识文档与发布准备)，候选编译、只读实测与独立预期比较见[知识发布验证](../../backend/README.md#知识文档与发布验证)。

表说明与字段治理已接入正式 [React 工作台](../../frontend/README.md#表说明与字段治理)与 [Java 治理模块](../../backend/README.md#表说明与字段治理)。Python 生成入口见[表说明和字段解释](../../python-service/README.md#表说明和字段解释)。当前实测范围见[C 批验收](../backend/governance/验收.md)。

知识文档、标准题、整批发布和回退的实现见 [React 知识页面](../../frontend/README.md#知识文档与发布准备)和 [Java 知识模块](../../backend/README.md#知识文档与发布验证)。正式版本的隔离恢复与解除限制由 [KnowledgeRecoveryService](../../backend/src/main/java/com/dataocean/module/knowledge/service/KnowledgeRecoveryService.java) 编排，并沿用候选验证的执行事实与证据校验。实际范围见[D 批验收](../backend/knowledge/验收.md)。

治理、知识规划及问数共同使用[确认语义目录](../../backend/src/main/java/com/dataocean/module/governance/service/SemanticCatalog.java)及其[Python 协议](../../python-service/src/dataocean_ai/semantics.py)。[问数工作流](../../python-service/src/dataocean_ai/query/workflow.py)处理答复分流和补充目标，Java [问数工作者](../../backend/src/main/java/com/dataocean/module/query/service/QueryWorker.java)按阶段核验并交付。

第七版查询由[语义路由](../../python-service/src/dataocean_ai/query/semantic_route.py)统一接收，按[结构化展开](../../python-service/src/dataocean_ai/query/expansion.py)确定计算。基础查询从[角色与变更提取](../../python-service/src/dataocean_ai/query/reading.py)进入[同版指标展开](../../python-service/src/dataocean_ai/query/engine.py)。[成员绑定](../../python-service/src/dataocean_ai/query/members.py)和[历史状态合并](../../python-service/src/dataocean_ai/query/state.py)分别核实字段与修改范围。[编译前后核对](../../python-service/src/dataocean_ai/query/consistency.py)与[参数化编译](../../backend/src/main/java/com/dataocean/module/query/service/QuerySql.java)共同约束执行。[分析计划](../../python-service/src/dataocean_ai/query/graph_plan.py)按[通用运算](../../python-service/src/dataocean_ai/query/analysis.py)推导结果的粒度和单位。[状态计算](../../python-service/src/dataocean_ai/query/temporal.py)核对快照和历史区间。范围与验收见[实施计划](../architecture/智能问数重构实施计划.md)。

工作台的会话搜索、回执核实和结果展示见[问数前端](../../frontend/README.md#问数与反馈)。[问题理解](../../python-service/src/dataocean_ai/query/understanding.py)、[历史回指](../../python-service/src/dataocean_ai/query/history.py)和[指标绑定](../../python-service/src/dataocean_ai/query/binding.py)在 Python 问数图中处理，Java 保存并核实原执行血缘。反馈复验与办理人会话的衔接见[问数与反馈服务](../../backend/README.md#问数与反馈)。

正式问数由 [React 问数工作台](../../frontend/src/modules/query/QueryWorkbench.tsx)、[Java 问数接口](../../backend/src/main/java/com/dataocean/module/query/controller/QueryController.java)和 [Python 内部路由](../../python-service/src/dataocean_ai/query/api.py)衔接。Java 请求与回看由 [QueryService](../../backend/src/main/java/com/dataocean/module/query/service/QueryService.java) 处理，后台领取、执行和交付由 [QueryWorker](../../backend/src/main/java/com/dataocean/module/query/service/QueryWorker.java) 负责。[QueryEvidenceRetrieval](../../backend/src/main/java/com/dataocean/module/query/service/QueryEvidenceRetrieval.java) 核对本轮可用的历史、正式候选和重排回执，[QueryRunAccess](../../backend/src/main/java/com/dataocean/module/query/service/QueryRunAccess.java) 核对原发起人权限。[QueryJoinPath](../../backend/src/main/java/com/dataocean/module/query/service/QueryJoinPath.java) 核对关联适用期和聚合粒度，[QueryCandidate](../../backend/src/main/java/com/dataocean/module/query/service/QueryCandidate.java) 比较候选的实际执行口径。Python 的[传输契约](../../python-service/src/dataocean_ai/query/contracts.py)由路由和执行模块共用，[检索和重排](../../python-service/src/dataocean_ai/query/retrieval.py)、[原词和字段核验](../../python-service/src/dataocean_ai/query/terms.py)、[执行计划绑定](../../python-service/src/dataocean_ai/query/resolution.py)与[模型计划及复核](../../python-service/src/dataocean_ai/query/planning.py)按职责维护。当前覆盖见[问数验收](../backend/query/设计与验收.md)。

工作台的来源和可见轮次由同一次读取核对，当前问题的进度订阅负责触发回读和断线恢复。 [窗口核权](../../frontend/src/modules/query/workbenchRefresh.ts) · [进度订阅](../../frontend/src/modules/query/workbenchStream.ts)

F 批评价、入队和分派由 [React 回答评价](../../frontend/src/modules/query/AnswerRating.tsx)、[问题队列](../../frontend/src/modules/feedback/FeedbackQueue.tsx)、[事项详情](../../frontend/src/modules/feedback/FeedbackIssuePage.tsx)和 [Java 反馈接口](../../backend/src/main/java/com/dataocean/module/feedback/controller/FeedbackController.java)组成。问数的实际引用由 [QueryUsage](../../backend/src/main/java/com/dataocean/module/query/service/QueryUsage.java)生成，表结构见 [V38 入队迁移](../../backend/src/main/resources/db/migration/V38__feedback_rating_intake.sql)和 [V39 核查迁移](../../backend/src/main/resources/db/migration/V39__feedback_issue_triage.sql)。

正式总览由 [React 总览](../../frontend/src/modules/dashboard/DashboardOverview.tsx)、[总览接口](../../backend/src/main/java/com/dataocean/module/dashboard/controller/DashboardOverviewController.java)及[汇总服务](../../backend/src/main/java/com/dataocean/module/dashboard/service/impl/DashboardOverviewServiceImpl.java)组成。[V53 迁移](../../backend/src/main/resources/db/migration/V53__query_delivery_overview.sql)为问数记录固定交付时点，四个模块沿用原统计和下钻，见[正式总览](../frontend/pages/dashboard.md#正式总览)。

反馈概览由 [React 反馈概览](../../frontend/src/modules/feedback-overview/FeedbackOverview.tsx)、[概览接口](../../backend/src/main/java/com/dataocean/module/feedback/controller/FeedbackOverviewController.java)及[统计 SQL](../../backend/src/main/java/com/dataocean/module/feedback/mapper/FeedbackOverviewMapper.java)组成。[V49 迁移](../../backend/src/main/resources/db/migration/V49__feedback_overview_history.sql)记录状态覆盖起点，详见[反馈运营统计](../backend/feedback/运营统计.md)。

接入概览由 [React 接入概览](../../frontend/src/modules/datasource/SourceOverview.tsx)、[概览接口](../../backend/src/main/java/com/dataocean/module/datasource/controller/SourceOverviewController.java)和[统计 SQL](../../backend/src/main/java/com/dataocean/module/datasource/mapper/SourceOverviewMapper.java)组成。图表共用 [React 看板组件](../../frontend/src/modules/overview/OverviewPanel.tsx)，分组共用 [统计区间](../../backend/src/main/java/com/dataocean/common/overview/OverviewPeriod.java)，口径见[接入运营统计](../backend/datasource/运营统计.md)。

治理概览由 [React 治理概览](../../frontend/src/modules/governance/GovernanceOverview.tsx)、[概览接口](../../backend/src/main/java/com/dataocean/module/governance/controller/GovernanceOverviewController.java)、[确认 SQL](../../backend/src/main/java/com/dataocean/module/governance/mapper/GovernanceOverviewMapper.java)与[历史进度 SQL](../../backend/src/main/java/com/dataocean/module/governance/mapper/GovernanceProgressMapper.java)组成。见[治理运营统计](../backend/governance/运营统计.md)。

知识概览由 [React 知识概览](../../frontend/src/modules/knowledge/KnowledgeOverview.tsx)、[概览接口](../../backend/src/main/java/com/dataocean/module/knowledge/controller/KnowledgeOverviewController.java)、[期间活动 SQL](../../backend/src/main/java/com/dataocean/module/knowledge/mapper/KnowledgeOverviewMapper.java)与[期末可用性](../../backend/src/main/java/com/dataocean/module/knowledge/service/impl/KnowledgeOverviewHistory.java)组成。见[知识运营统计](../backend/knowledge/运营统计.md)。
