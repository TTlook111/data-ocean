# 前端开发与设计

本目录是 React 正式前端与 HTML 原型共用的开发入口，负责页面结构、交互、视觉、组件使用及各自的实现状态。业务含义来自[产品方案与解说](../product/README.md)，真实服务职责来自[后端设计](../backend/README.md)，跨端约定统一见[系统架构](../architecture/README.md)。

## 开发前必读与完成验收

适用于前端新增、修改、重构、接口接入及共用组件调整。执行者须在写代码前主动完成以下阅读和核对；框架迁移或接入真实接口不改变已确认的界面规则，不等待负责人逐次提醒。

1. 先读[三端共用总则](../engineering/代码风格与项目组织规范.md)，明确代码组织、复用、注释和检查要求；目录及构建定位按[工程基线](../engineering/工程组织与版本基线.md#前端工程)核对。
2. 阅读[设计约定](设计约定.md)、[交互规则](交互规则.md)和[界面规范](界面规范.md)，提取本次涉及的布局、控件、查询、状态、返回与视觉尺度约束；技术实现沿用本页已确认选型。
3. 从[页面专题](pages/README.md)进入本模块，核对对应业务规则、原型页面及脚本，并区分[离线原型覆盖](原型状态.md)与[正式实现范围](#当前实现与验证边界)。正式页面按已确认原型保留导航、主要分区、信息层级、办理流程及页面承载方式。
4. 开发 React 页面前，先从[源码定位](../source-map/README.md)检查同类页面和现有共用组件，再按[组件选型](#组件与配套库)核对 Ant Design 的主题与组件能力。优先复用已有实现；确需新增的业务组件先放在所属模块，有稳定跨模块用途后再提取。修改共用组件时同时核对受影响页面。
5. 新建页面或打磨界面需要设计参考时，按[设计约定](设计约定.md#原型基准与界面打磨)从 Awwwards 查找案例，围绕本次要解决的排版、表格密度、筛选反馈等问题，结合原型和后台规范取舍。
6. 动手前按[验收要求](验收.md)选定本次相关场景；完成前逐项对照规则、原型和实际页面，检查交互、状态与 PC 布局，并按共用总则完成代码自查。构建或测试通过不能代替原型对照和浏览器交互验收。

交付时分别说明静态检查、自动测试、实际 API 与浏览器验证的结果及未覆盖项，界面证据放在 `output/playwright`。发现实现偏差时按既定规则修正；涉及已定设计或业务含义的改变，按[维护权限](../README.md#维护权限)处理，不将偏差回填为新规则。

## 按任务读取

| 问题 | 读取 |
| --- | --- |
| 代码命名、模块目录、依赖、复用、检查和测试原则 | [三端共用总则](../engineering/代码风格与项目组织规范.md) |
| 已确认的仓库、目标目录、构建与测试定位 | [工程组织与版本基线](../engineering/工程组织与版本基线.md) |
| 开始 React 开发、重构或原型调整 | [开发前必读与完成验收](#开发前必读与完成验收) |
| 某模块的页面和按钮 | [页面专题](pages/README.md)，只继续读相关模块 |
| 面包屑、控件、查询、分页及返回 | [交互规则](交互规则.md) |
| 字体、间距、布局和列预算 | [界面规范](界面规范.md) |
| 已有原型和待落实项 | [原型状态](原型状态.md) |
| 检查本次改动 | [验收要求](验收.md) |

## 当前实现与验证边界

React 已接入身份权限、接入与采集、数据访问授权、治理、知识发布、模型配置、问数、反馈与看板。页面和共用组件见[前端源码导览](../../frontend/README.md#源码导览)，跨端职责见[源码定位](../source-map/README.md)。

HTML 原型保留为布局、信息层级与交互的对照基准。各页面按[验收要求](验收.md)核对，离线演示范围见[原型状态](原型状态.md)。

PC 桌面窗口、浏览器原生缩放、鼠标、键盘与焦点恢复分别按[前端验收](验收.md)核对。界面与业务验证按下表进入，不能用原型样例、等效视口或组件测试推断完整业务通过。

| 页面范围 | 交互与验收 |
| --- | --- |
| 登录、人员、部门、角色与审计 | [操作与布局](pages/people-access.md) · [身份验收](../backend/iam/验收.md#当前验证范围) |
| 数据接入、采集与授权 | [接入页面](pages/datasources.md) · [采集验收](../backend/datasource/验收.md#当前验证范围) · [授权验收](../backend/access/验收.md#验收结论) |
| 治理和模型 | [治理页面](pages/governance.md) · [模型节点](pages/models.md#节点列表) · [治理验收](../backend/governance/验收.md#当前验证) |
| 知识文档、题单与发布 | [知识页面](pages/knowledge-release.md) · [发布验收](../backend/knowledge/验收.md#当前实测) |
| 问数与反馈 | [问数工作台](pages/query.md) · [问数验收](../backend/query/设计与验收.md#当前实测) · [反馈办理与验证](pages/feedback.md#正式页面与验收) |
| 运营看板 | [总览、模块概览与下钻](pages/dashboard.md#正式看板共用状态) · [看板验收](pages/dashboard.md#验证范围) |

## 前端技术选型

正式前端采用 React、TypeScript 和 Vite，同一工程包含后台与问数布局，使用 npm 管理依赖；组织方式见[工程基线](../engineering/工程组织与版本基线.md#前端工程)。下列选型已确认，实际接入范围见[当前实现](#当前实现与验证边界)。

当前以本地启动为主，Node 由开发者在宿主机安装，前端通过本地开发服务运行；基础依赖及运行边界见[本地启动约定](../engineering/工程组织与版本基线.md#本地运行与依赖环境)。

当前 HTML 原型使用本地 Vue 3、Element Plus 及 ECharts，版本与许可见[组件资源](../../prototypes/shared/vendor/README.md)。正式页面与原型的对应关系见[设计约定](设计约定.md#原型基准与界面打磨)。

### 组件与配套库

| 范围 | 已确认选择 | 职责与约束 |
| --- | --- | --- |
| 基础组件 | [Ant Design](https://ant.design/docs/react/customize-theme) | 日期、下拉、树、分页、弹窗与抽屉等复用组件库；通过统一主题定制颜色、字体、圆角与尺寸 |
| 路由 | [React Router，Data Mode](https://reactrouter.com/start/modes) | 后台与问数布局、详情地址、导航及未保存离开保护；业务数据缓存统一交给 TanStack Query |
| 客户端共享状态 | [Zustand](https://zustand.docs.pmnd.rs/learn/getting-started/introduction) | 管理确需跨组件共享的交互状态；表单、弹窗等局部状态就近管理，不复制服务端数据缓存 |
| 接口数据状态 | [TanStack Query](https://tanstack.com/query/latest/docs/framework/react/overview) | 列表与详情请求、缓存、加载和错误状态，以及办理后的受影响数据刷新 |
| 表格 | [Ant Design Table](https://ant.design/components/table) | 普通业务列表使用服务端分页、筛选与排序；统一列预算、长文本、操作列、空态与分页 |
| 表单 | [Ant Design Form](https://ant.design/components/form) | 统一字段布局、联动、动态字段与校验反馈，优先使用同一套表单状态及校验机制 |
| 图表 | [Apache ECharts](https://echarts.apache.org/handbook/en/basics/import/) | 覆盖概览与问数图表，按需加载；统一字体、色谱、图例和提示样式 |
| 三维图形 | [Three.js](https://threejs.org/) | 登录页鱼群按需加载，本地打包；WebGL2 不可用时以静态品牌图形呈现 |
| SSE 客户端 | 浏览器 `EventSource` | [问数](../../frontend/src/modules/query/workbenchStream.ts)、[采集](../../frontend/src/modules/datasource/CollectionPage.tsx)、[治理](../../frontend/src/modules/governance/useGenerationTask.ts)和[知识构建](../../frontend/src/modules/knowledge/KnowledgeReleaseBuildPage.tsx)按各自事件回读。依赖清单中的 `eventsource-client` 未用于这四个订阅入口 |
| 样式 | CSS Modules 与统一设计变量 | 页面布局由项目维护，共用尺度集中管理；组件外观优先通过主题与公开配置调整 |

生产构建按页加载登录表单和后台业务页面。应用入口提供 404、登录核验失败和后台导航，404 直接呈现，进入有效入口后再核验身份。后台路由通过权限检查后渲染并按需加载页面。React 运行时单独成块，便于跨业务版本复用缓存。实现见[路由入口](../../frontend/src/app/Application.tsx)和[构建配置](../../frontend/vite.config.ts)。

列表查询区分待提交输入与已应用条件，按[交互规则](交互规则.md#详情回退与筛选联动)恢复查询、页码和每页条数。TanStack Query 管理接口数据；已应用条件参与缓存标识，连续查询只应用最新上下文，不能由多个状态容器各存一份结果。

任务创建、补充与取消通过普通 HTTP 命令完成，SSE 只订阅事件。普通 API 与前端 SSE 统一使用 Cookie 服务端会话，配合 CSRF 保护，凭据不放入 URL；登录失效后停止订阅和自动重连、清除受限展示，规则见[认证方案](../architecture/认证与身份上下文.md)。断线或重新登录后按[调用与任务协议](../architecture/调用与任务协议.md#流式输出与断线恢复)核实原请求并恢复展示。

### 工程版本与验证边界

| 内容 | 已认可的工程基线 | 约束 |
| --- | --- | --- |
| Node.js | 22.22.2+（22.x）或 24.15+（24.x） | 两台设备可分别选择兼容版本；具体补丁及安装路径只记在本机环境说明 |
| npm | 10.9.9 ≤ 版本 < 12 | 使用同一 `package-lock.json` 执行 `npm ci` 安装，不随设备切换改写锁文件 |
| React / React DOM | 19.3.1 | 两者保持相同版本，类型包选择匹配系列 |
| TypeScript | 6.0.3 | 按当前 typescript-eslint 支持范围选择，不仅按最新主版本升级 |
| Vite | 8.3.8 | React 插件和测试工具选择匹配版本并一起锁定 |
| Three.js | 0.180.0 | 类型与运行库固定为同一版本，仅供登录水面场景使用 |
| 代码与格式检查 | ESLint、typescript-eslint、Prettier | 分开代码质量与格式职责，兼容补丁及规则配置随实际检查验证 |
| 组件测试 | Vitest、React Testing Library | 精确依赖随锁文件固定，测试布局见工程基线；浏览器验收仍走 ego-lite |

上述版本是正式前端工程的验证基线，已使用的依赖和精确版本由 [package.json](../../frontend/package.json) 与 [package-lock.json](../../frontend/package-lock.json) 固定，构建和检查入口已建立。新增或调整依赖时核对兼容性，分别验证生产构建、组件交互及实际接入的能力；各模块分别验证订阅中断及权限失效后的回读。版本依据参考 [Node.js 发布状态](https://nodejs.org/en/about/previous-releases)、[React 版本](https://react.dev/versions)、[typescript-eslint 兼容范围](https://typescript-eslint.io/users/dependency-versions/)及 [Vite 要求](https://vite.dev/guide/)。具体版本只在本节维护，其他工程文档引用本页。

仓库不固定某台电脑的 `.node-version` 或 npm 精确补丁；需要时可在本机创建被 Git 忽略的 `frontend/.node-version`。在当前终端通过 nvm、fnm 或已有会话脚本选择项目运行时，先用 `node --version`、`npm --version` 核对实际生效版本，再执行 `npm ci`。保留 `.npmrc` 的 `engine-strict=true`，不满足范围时先切换项目版本，不修改系统其他项目的环境，也不关闭版本检查。跨设备复用代码和锁文件，各自安装 `node_modules`；兼容范围不等于另一台设备已验收，仍须各自完成构建与测试。

## 内容归属

前端文档表达输入、交互和状态反馈，不重新定义权限或业务规则，也不承担真实身份校验和业务执行。新结论更新对应正文，进度只维护当前状态，不写操作流水。
