# DataOcean 文档导航

先选业务模块，再按任务进入页面、接口或验收。跨模块流程见[项目运行图](../prototypes/项目运行图.html#overview)，服务分工见[职责与数据流](architecture/服务职责与数据流.md#已确认的重构边界)。

## 当前阶段

正式工程已覆盖身份权限、数据接入、治理、知识发布、问数、反馈和运营看板。表中链接按职责归类。每个模块的实测环境、已验证能力与缺口由验收页维护。离线样例的覆盖范围单列在[原型状态](frontend/原型状态.md)。

| 业务模块 | 操作页面 | 设计与接口 | 验证范围 |
| --- | --- | --- | --- |
| [人员与功能权限](product/modules/02-people-access.md) | [登录、组织与角色](frontend/pages/people-access.md) | [身份设计](backend/iam/设计.md) · [接口](backend/iam/接口.md) | [身份与审计](backend/iam/验收.md#当前验证范围) |
| [数据源接入](product/modules/03-datasources.md) | [采集与目录](frontend/pages/datasources.md) | [采集设计](backend/datasource/设计.md) · [接口](backend/datasource/接口.md) | [双库对象](backend/datasource/验收.md#本次支持的源对象) · [恢复](backend/datasource/验收.md#停止证据) |
| [访问授权](product/modules/02-people-access.md#审批责任与分派) | [申请与授权](frontend/pages/people-access.md#授权管理) | [规则、审批与来源](backend/access/设计与接口.md) | [访问隔离](backend/access/验收.md#验收结论) |
| [数据治理](product/modules/04-governance.md) | [工作台](frontend/pages/governance.md) | [确认与复核](backend/governance/设计.md) · [接口](backend/governance/接口.md) | [治理与模型](backend/governance/验收.md#当前验证) |
| [知识发布](product/modules/05-knowledge-release.md) | [文档、题单与版本](frontend/pages/knowledge-release.md) | [发布设计](backend/knowledge/设计.md) · [接口](backend/knowledge/接口.md) | [验证与回退](backend/knowledge/验收.md#当前实测) |
| [智能问数](product/modules/06-query.md) | [问数工作台](frontend/pages/query.md) | [数据流](architecture/服务职责与数据流.md#一次问数的数据流) · [接口](backend/query/设计与验收.md) | [准确率要求](product/智能问数准确率提升方案.md) · [实测与缺口](backend/query/设计与验收.md#当前实测) |
| [用户反馈](product/modules/07-feedback.md) | [队列与办理](frontend/pages/feedback.md) | [评价](backend/feedback/评价与入队.md) · [分派](backend/feedback/核查与分派.md) · [复验](backend/feedback/处理结果复验与回告.md) | [服务](backend/feedback/处理结果复验与回告.md#现行反馈流程实跑) · [页面](frontend/pages/feedback.md#现行页面实测) |
| [运营看板](product/modules/08-dashboard.md) | [总览与下钻](frontend/pages/dashboard.md#正式总览) | [接入](backend/datasource/运营统计.md) · [治理](backend/governance/运营统计.md) · [知识](backend/knowledge/运营统计.md) · [反馈](backend/feedback/运营统计.md) | [看板验证](frontend/pages/dashboard.md#验证范围) |
| [模型管理](product/modules/09-models.md) | [节点与调用记录](frontend/pages/models.md#节点列表) | [调用与恢复](backend/Python编码规范.md) · [问数节点](backend/query/设计与验收.md#模型与检索) | [运行与连接验证](backend/运行与验收.md#检查与真实验收) |

## 从问题进入

| 任务 | 入口 |
| --- | --- |
| 理解业务与权限 | [产品方案与章节](product/README.md) · [系统架构](architecture/README.md) · [认证](architecture/认证与身份上下文.md) · [安全与审计](architecture/安全执行与审计.md) |
| 开发界面或调整原型 | [前端必读](frontend/README.md#开发前必读与完成验收) · [页面专题](frontend/pages/README.md) · [运行图维护](frontend/pages/README.md#项目运行图) |
| 修改服务、数据模型或接口 | [后端技术栈](backend/README.md) · [详细设计](backend/详细设计与验收.md) · [数据模型](backend/数据模型设计.md) · [事件契约](architecture/接口与事件契约.md) |
| 定位源码与测试 | [源码地图](source-map/README.md) · [问数入口](source-map/README.md#智能问数) · [工程组织](engineering/工程组织与版本基线.md) |
| 检查编码与项目约定 | [AGENTS](../AGENTS.md) · [三端总则](engineering/代码风格与项目组织规范.md) · [Java](backend/编码规范.md) · [Python](backend/Python编码规范.md) |
| 启动服务与复验 | [依赖环境](engineering/工程组织与版本基线.md#本地运行与依赖环境) · [运行与验收](backend/运行与验收.md) · [验收工具](../tools/acceptance/README.md) |

验收报告、日志和截图留在执行机器。共享文档链接到可复用的检查方法、测试或验收条件，避免依赖某次运行的本机文件。

## 按需求逐层理解

负责人已确认决定优先。方案维护业务规则，页面专题维护界面行为，原型展示交互；三者冲突时先核对决定与实际内容，不能让旧正文推翻新决定，也不能把原型实现偏差当成新规则。无法判断的业务冲突须提出具体差异及影响，其余独立整理继续。

1. 先读[项目定位](product/modules/01-overview.md)，明确项目目的、角色与主链。
2. 从[产品模块](product/README.md#按模块读取)定位业务规则，按模块解说列出的章／节[读取方案原文](product/README.md#按需读取原文)，需要时再补读关联小节和上下游。
3. 前端开发先按[开发前必读路径](frontend/README.md#开发前必读与完成验收)阅读共用总则、设计与交互规范，再进入对应[页面专题](frontend/pages/README.md)，核对入口、操作、状态及上下游衔接。
4. 从页面专题的原型定位进入相关页面及脚本，按[原型状态](frontend/原型状态.md)识别实际覆盖与固定样例边界，再按[验收要求](frontend/验收.md)验证。
5. 后端开发从[详细设计与验收](backend/详细设计与验收.md)定位模块，按实际改动核对接口、数据模型和验收条件。架构设计或涉及跨端职责与协议时，沿[系统架构](architecture/README.md)读取必要上下游与技术专题。实现与重构任务从[源码定位](source-map/README.md)核对当前代码及可复用实现。

模块入口应提供方案的准确章／节、页面、原型、必要依赖和验收位置。按任务选读方案、页面和通用规范的相关小节。

需求理解以已确认方案和原型为主，实际代码与验证结果用于核对实现范围，不能反向改写设计。已有实现随变更同步源码定位、配置和使用说明；尚未实施的模块不预写实现路径。

## 保留 更新 删除

| 内容 | 维护方式 |
| --- | --- |
| 当前生效的业务规则、设计结论、必要理由和约束 | 保留在所属正文，只维护一份，各分类链接引用 |
| 当前状态、未定事项及仍有效的源码和运行事实 | 随相关决定和实际变更更新，不把设计确定当作实现完成 |
| 被替代的设计、重复正文、无用空文件和失效入口 | 先保留仍有效信息并修正引用，再直接删除；不建立“已过期”或历史设计区 |
| 执行日期、联调经过、测试数量和临时排查过程 | 不进入长期正文；必要验证结论只保留当前适用范围和依据 |
| 当前仍使用的接口、配置和安全约束 | 按事实维护，不因系统将重构而当成无用历史删除 |

状态只写现在的覆盖、差距和下一步，不续写开发日记。变更追溯使用 Git，文档只展示当前有效内容。

## 维护权限

判断标准是同步已确认的结论和当前事实，还是改变结论、业务边界或实施权限。已有授权持续有效，不重复请求确认。

| 动作 | 是否需要负责人再次决定 | 边界 |
| --- | --- | --- |
| 修正错字、格式、失效链接，拆分、移动和整理导航 | 不需要，可自主完成 | 保留有效内容并检查引用 |
| 将已确认决定写回正文，同步已授权改动的状态与源码说明 | 不需要，可自主完成 | 以实际实现及验证为依据，不编造完成或验证结果 |
| 删除已明确被替代的规则、重复内容、执行流水和无用入口 | 不需要，可自主完成 | 先确认有效信息已归位；不覆盖用户并行修改 |
| 在已授权页面任务内落实既定控件、对齐、文案和交互规则 | 不需要逐项请示 | 不改变业务含义、既定设计方向或授权范围 |
| 新增或改变产品范围、角色权限、登录方式、默认业务行为或数据保留策略 | 需要明确决定 | 提出具体方案与影响，决定后自主实施和同步文档 |
| 改变已定设计原则、换组件库、正式技术选型、架构或接口边界 | 需要明确决定 | 解释当前选择与事实不需再次决定；改变选择本身需要 |
| 开始真实重构或执行超出当前任务的源码、表结构、运行环境变更 | 需要明确实施任务 | 不从原型或整理文档推定授权；授权范围内的常规实现不重复请示 |
| 暂存、提交、推送或重置工作区；生产 SQL、实际数据删除、服务重启、基础设施替换 | 需要明确授权 | 删除旧文档的许可不延伸到这些操作 |
| 无法确定内容是否仍有效，或资料与已定规则发生实质冲突 | 先只读核实，仍不清楚再问具体问题 | 其他独立工作继续；不能把错误实现回填为新规则 |

## 更新顺序

确定变化所属分类 → 修改现行正文 → 同步实际状态和受影响引用 → 删除被替代内容 → 检查链接与相关事实。业务决定改变时同步方案和相关解说；跨端约束更新共用架构；只改界面则维护前端专题。实现、配置和使用说明随真实代码持续更新，不提前宣称未覆盖能力已完成。
