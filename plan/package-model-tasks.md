# 包模型实施台账（npm 式包、包导入、服务调用）

| 项 | 内容 |
| --- | --- |
| 方案 | `plan/package-model-design.md`（第四稿）。决定做法的是 §3–§7、§10；决定做什么的是 §11；§13 是假设；§15 是核实过的事实 |
| 沿用 | `plan/package-dependencies-plan.md` 的 §3（探针）、§6.3（semver）、§6.4（沙箱映射）、§6.5–6.6（安装计划与事务）、§6.9（端点）、§6.10（协议扩展） |
| 基线 | mod `main@f5c7772` · editor `main@c413ae1` · Docs `master@83ec8b8`（2026-12-05 核对：三仓 HEAD 一致，已跟踪文件无改动；Docs 仓另有一个未跟踪的 `pnpm-lock.yaml`，12-04 遗留，未动） |
| 目标版本 | NeoMacros 0.9.0（硬断裂）；新增脚本 API 一律 `@ApiSince("0.9.0")` |
| 规则 | **本文件是进度的唯一来源**，新会话从这里接着做；项目记忆只记新坑，不记进度 |
| 提交 | 每 Phase 一次提交，`plan/` 被 gitignore，台账与报告 `git add -f`；**不推送**（推送由用户决定）。提交列填该 Phase 提交的 hash；hash 写不进它自己的提交，所以在下一个 Phase 提交时回填 |
| 报告 | `plan/reports/PM-P<阶段号>.md` |

状态取值：`未开始` / `进行中` / `已完成` / `阻塞`。验收里需要真机或用户本人操作的项，在报告里单列，不在这里标成已验证。

基线用例数（干净树，ci.yml 等价命令）：1596 个，0 失败，6 跳过
（doc-api 20 · ports 9 · core 751 · engine 72 · e2e 96 · product 162×4）。
Phase 0 之后：1611 个，0 失败，0 错误，6 跳过（core 761 · engine 73 · product 163×4，其余模块与基线相同）。

## Phase 0 — 主键迁移

| ID | 任务 | 状态 | 提交 | 备注 |
| --- | --- | --- | --- | --- |
| K-1 | `ModuleManager` 及调用方改按 package_id：所有按名查模块的入口接受 package_id | 已完成 | Phase 0 提交（hash 待回填） | 线上显示字段仍是清单 `name`，留给 R-8；旧拼法只在唯一时解析（A-P0-4） |
| K-2 | 持久化表迁移：autoload 键与 storage 文件名自动迁移，旧存档升级后数据不丢 | 已完成 | Phase 0 提交（hash 待回填） | `PackageKeyMigrator` 单测 8 个；`NeoMacrosFabric` 里的接线没有自动化测试，靠真机项 RM-1、RM-2 |
| K-3 | 唯一性检查：只检查 package_id，不同 author 同名可以共存 | 已完成 | Phase 0 提交（hash 待回填） | `discover` / `createMacro` / 市场安装三处；OpenAPI golden 已重录；真实引擎共存用例 1 个 |
| K-4 | 测试夹具的身份经 `slug()` 一类 helper 收口，按 ci.yml 等价命令预演 | 已完成 | Phase 0 提交（hash 待回填） | e2e 收口到 `e2e.harness.ScriptFixtures`（A-P0-5）；预演 1611 / 0 / 6 |

**检查点：Phase 0 结束后停下汇报，等用户确认再进 Phase 1。**（2026-12-05 已汇报，报告 `plan/reports/PM-P0.md`，待确认）

## Phase 1 — 新运行时、旧模型删除、迁移器

X-4 必须与 X-1、R-2 同一次提交落地（删除旧路径的瞬间，带 `config` / `startup` 的夹具都会失败）。

Phase 0 留给本阶段的两个待决项：问题 Q1（`ConsoleEntry.macro` / `NetworkEntry.initiator` / `ScriptMemory.name` 是否并入 R-8，推荐并入）与真机清单 5 项，见 `plan/reports/PM-P0.md`。

| ID | 任务 | 状态 | 提交 | 依赖 |
| --- | --- | --- | --- | --- |
| X-1 | 删除三分类运行时（§10.3 前三行与任务计数）；main 源码里 `ScriptCategory` 零引用 | 未开始 | | K-1 |
| X-2 | 删除「改类型」与分类注入（§10.3 中间三行）；新格式路径去 YAML 与旧文件名 | 未开始 | | X-1 |
| R-1 | 清单：严格 JSON 解析（行列号、注释、尾随逗号、重复键各有报错）；新字段；旧格式识别含 `.yml` 标志；`LegacyManifestParser` | 未开始 | | X-2 |
| R-2 | 加载协议：钩子查找与类型校验；保留名 `startup` / `dispose`；`onInstall` / `onUpdate` 闸门；`onLoad` 通知；引擎「调用导出函数并等待其 Promise」与 `hasExport` | 未开始 | | X-1 |
| R-3 | 激活表：启用状态与原因（`dependency`）持久化；待迁移的包不可启用 | 未开始 | | R-1 |
| R-4 | 顶层不结算的超时提示（§4.2 文案） | 未开始 | | — |
| R-5 | `bindKey` 与按键登记表；删除 `registerKeybind` / `registerKeyPress` | 未开始 | | X-1 |
| R-6 | `neo.package` 命名空间（只有身份字段） | 未开始 | | — |
| R-7 | 运行态登记端点（含钩子列表）：`/runtime/packages/{id}`、`/keybinds` | 未开始 | | R-2、R-5 |
| R-8 | Web 契约：`MacroView`、`POST /macros`、`meta.contract`、`TaskEntry`、OpenAPI golden 重录 | 未开始 | | R-1；待决 Q1（三个 DevTools 显示字段，推荐并入本任务） |
| R-9 | 命令与文案：`list` 分段、去掉 category 参数、启动提示行、lang、MCP 工具描述 | 未开始 | | R-1 |
| R-10 | 官方示例重写（`neomacros.json` 与钩子写法；处置孤儿资源 `example.combo_demo`） | 未开始 | | R-2、R-5 |
| R-12 | `onUnload` 的调用顺序（先于宿主释放）；`onWorldJoin` / `onWorldLeave` 接线 | 未开始 | | R-2 |
| R-13 | 版本表与 `onInstall` / `onUpdate`（`core` 段 `packageVersions`） | 未开始 | | R-2 |
| X-3 | `LegacyMigrator`：产出 `neomacro.json`、重导出行与登记语句、版本表写入、备份、两个端点、`/neomacros migrate` | 未开始 | | R-1、R-2、R-5、R-13 |
| X-4 | 测试夹具重写（清单改为 JSON；e2e 44 / engine 6 / core 9 / product 6 个文件） | 未开始 | | 与 X-1、R-2 同提交。e2e 的 44 个写入点已在 Phase 0 收口到 `ScriptFixtures.write`，本任务只需改这一处（JSON、不追加 `startup`），再逐个删测试源码自带的 `startup` 导出 |
| F-5 | 迁移指南专页与生命周期钩子页（Docs 仓；随 X-3、R-2 一起写） | 未开始 | | X-3、R-2 |

**检查点：Phase 1 结束后停下汇报，等用户确认再进 Phase 2。**

## Phase 2 — 包导入

| ID | 任务 | 状态 | 提交 |
| --- | --- | --- | --- |
| C-1 | `Semver` / `SemverRange`：node-semver 取样向量全过 | 未开始 | |
| C-2 | `DependencyResolver`：闭包、缺失、版本不满足、过深 | 未开始 | |
| C-3 | `ModuleManager` 接入：`load` 前算闭包，缺依赖报结构化错误 | 未开始 | |
| E-1 | SPI 三参 `openSession`、`ScriptSandboxFileSystem` 映射、`exports` 子路径规则 | 未开始 | |
| E-2 | 引擎测试固化探针（上一版 §3 场景 + 本文 §15.3 的 T1–T6） | 未开始 | |
| E-3 | e2e：真实引擎导入普通包与「激活写进 `onLoad`」的双用途包 | 未开始 | |
| E-4 | 导入期间的登记门（§5.4 兜底） | 未开始 | |
| E-5 | 信任哈希覆盖依赖闭包 | 未开始 | |

## Phase 3 — 服务调用通道

| ID | 任务 | 状态 | 提交 | 依赖 |
| --- | --- | --- | --- | --- |
| S-1 | 引擎 SPI：`callExportMember`、`listExportMembers` | 未开始 | | R-2 |
| S-2 | 传输编解码与上限（`TransferCodec`） | 未开始 | | S-1 |
| S-3 | `ServiceRegistry` 与生命周期接线 | 未开始 | | S-1 |
| S-4 | `neo.services` 与 `ServiceError` | 未开始 | | S-3 |
| S-5 | 超时、在途上限、卸载处理 | 未开始 | | S-4 |
| S-6 | 运行态端点：服务列表、调用量 | 未开始 | | S-3 |

## Phase 4 — 市场后端

上一版 Phase 2 的 M-1 至 M-10（见 `plan/package-dependencies-plan.md` §9），其中 M-6 的「`createMacro(library)` 脚手架、禁止移入移出 library」已被 U7 / U11 取代，实施时按新模型（单一「包」、无 `/macros/move`）落地。

| ID | 任务 | 状态 | 提交 |
| --- | --- | --- | --- |
| M-1 | Protocol v1 扩展（`dependencies` / `services` / `keywords` 宽容解析；缺元数据回退解包） | 未开始 | |
| M-2 | `DependencyPlanner`（本地优先、约束统一、陌生源探测、兼容性过滤、计划缓存） | 未开始 | |
| M-3 | 安装事务（并行预取、失败回滚、成功后重载受影响脚本） | 未开始 | |
| M-4 | 更新校验与卸载保护（`in_use` 409 + `force`） | 未开始 | |
| M-5 | API 端点（上一版 §6.9）与 OpenAPI golden 重生成 | 未开始 | |
| M-6 | WebRuntime 适配（按新模型：无 library 类目、无 move） | 未开始 | |
| M-7 | `/neomacros deps` 命令 | 未开始 | |
| M-8 | 配置项 `maxDependencyCount` | 未开始 | |
| M-9 | 保存依赖文件后重载依赖方 | 未开始 | |
| M-10 | 集成测试 | 未开始 | |
| M-11 | 计划器区分 `dependencies`（不激活）与 `services`（激活） | 未开始 | |
| M-12 | `engines` 在所有安装路径校验 | 未开始 | |
| M-13 | 卸载包时清理按键登记表、版本表记录；包脱离「需要迁移」时清理 `core.keybinds` 条目 | 未开始 | |
| M-14 | 索引：`category` 可选且不校验，解析 `keywords` | 未开始 | |
| M-15 | 安装时按 §7.5 识别旧格式并在响应里标记 | 未开始 | |

## Phase 5 — 编辑器

上一版 Phase 3 的 D-1 至 D-9（见 `plan/package-dependencies-plan.md` §9）。

| ID | 任务 | 状态 | 提交 |
| --- | --- | --- | --- |
| D-1 | 类型与 API 客户端 | 未开始 | |
| D-2 | 安装弹窗依赖计划 + 新源同意 | 未开始 | |
| D-3 | 详情「依赖」页签 + 卡片角标 | 未开始 | |
| D-4 | 缺失依赖横幅 + 一键安装 | 未开始 | |
| D-5 | 清单依赖表单（按 D-11 的 JSON 结构化读写落地） | 未开始 | |
| D-6 | 已安装依赖视图 | 未开始 | |
| D-7 | 侧栏与新建向导（按 D-10 的新模型落地） | 未开始 | |
| D-8 | dev-stub（按 D-15 的新模型落地） | 未开始 | |
| D-9 | Playwright 全流程 | 未开始 | |
| D-10 | 新建包向导（去类型、加生命周期与起始片段）；侧栏重分组 | 未开始 | |
| D-11 | 清单表单改为 JSON 结构化读写；删除行级 YAML 工具；为 `neomacro.json` 注册 JSON Schema | 未开始 | |
| D-12 | 运行态页签（含钩子列表） | 未开始 | |
| D-13 | 迁移入口：「需要迁移」横幅、迁移对话框（diff 预览、备注、应用与结果确认） | 未开始 | |
| D-14 | 市场详情：旧格式提示、源码扫描结果、`keywords` 筛选 | 未开始 | |
| D-15 | dev-stub 同步：`JSON.parse` 解析、脚手架、样例宏、市场演示包；补两个旧格式样例 | 未开始 | |
| D-16 | 任务面板与类型清理：`TaskTable`、`stores/filetree.ts:372`、`types/api.ts` | 未开始 | |
| D-17 | 连接门 `meta.contract` | 未开始 | |

## Phase 6 — 文档、官方源、手测用例

上一版 Phase 4 的 F-1 至 F-3。Phase 6 在 Phase 4 定型后开始；F-5 例外，随 X-3 一起写（列在 Phase 1）。

| ID | 任务 | 状态 | 提交 |
| --- | --- | --- | --- |
| F-1 | 指南页与既有页更新（双语） | 未开始 | |
| F-2 | 注册表与生成器 | 未开始 | |
| F-3 | API 文档 / 版本矩阵 | 未开始 | |
| F-4 | 改写 §9.5 列出的十篇指南与五篇示例（en 与 zh-cn），清单示例全部改为 JSON | 未开始 | |
| F-6 | Docs 仓三个 skills 同步 | 未开始 | |
| F-7 | 官方源：示例包重写并新增三类包；`registry.json` 与 `generate-marketplace.mjs` 改为从 JSON 清单产出派生字段与 `keywords` | 未开始 | |
| F-8 | `script-tests`：22 份清单改为 `neomacro.json` | 未开始 | |
| F-9 | `neomacro.schema.json`；CI 用它校验官方源的示例包 | 未开始 | |

## 实施期记下的假设

方案没覆盖、提问未获回答而按推荐项继续的决策。每条写明：问题、采用、备选、首次出现在哪个 Phase。

| # | 问题 | 采用 | 备选 | Phase |
| --- | --- | --- | --- | --- |
| A-P0-1 | `core.keybinds` 覆盖表是否随 autoload 一起迁键 | 迁。它与 autoload 同为按名键控的持久化状态，且 Phase 0 之后仍被 `effectiveKey` 读取；不迁则现有覆盖静默失效 | 不迁（§8.2 表未列） | P0 |
| A-P0-2 | 清单式按键在原版里的映射名 | 改为 `neomacros.script.<package_id>`。否则同名不同 author 的按键包在 `FabricInputPort` 里撞 id | 维持 `neomacros.script.<name>` | P0 |
| A-P0-3 | Phase 0 里线上显示字段用什么 | 保持清单 `name`（`MacroView.name`、`TaskEntry.macro`、`ConsoleEntry.macro`、`ScriptMemory.name`、`EvalExecution.macro`、`NetworkEntry.initiator`）。本阶段只改查找键，不动 web 契约；后三个字段是否改成 package id 是待决问题 Q1，R-8 开工前定 | Phase 0 就把显示字段一并改成 package id | P0 |
| A-P0-4 | 命令与 Web API 收到裸名、`category:name` 这类旧拼法时怎么办 | package id 精确命中优先；旧拼法只在恰好匹配一个脚本时解析，否则视为找不到 | 一律拒绝旧拼法 | P0；R-9 定去留 |
| A-P0-5 | e2e 夹具收口放在哪个任务 | 放在 K-4 提前做：44 个写入点委托 `e2e.harness.ScriptFixtures.write`，直接产出 package_id 格式（原状是 41/42 写旧格式、靠发现期迁移拿身份） | 按 §11 原样留到 X-4 | P0 |

## 需要真机或用户本人操作的验证项

按 Phase 累积。每项写明：要验证什么、怎么验证、对应任务。**状态默认是未验证**，验证过再回填结果。

| # | Phase | 要验证什么 | 怎么验证 | 对应 | 结果 |
| --- | --- | --- | --- | --- | --- |
| RM-1 | P0 | 0.8.x 存档升级后数据不丢 | 拿一份真实 0.8.x 存档（autoload / keybinds 里有裸名键，`storage/` 里有 `<name>.json`），换新构建启动。确认：禁用的包仍禁用、改过的键还在、storage 数据读得到、`config` 里的键变成 package id、`storage/` 下文件已改名 | K-2 | 未验证 |
| RM-2 | P0 | 跳过 0.8.x 的用户：未迁移的旧目录首次发现 | `macros/<裸名>/neomacro.yml`（没有 package_id）在新构建下首次发现。确认：文件夹、autoload、keybinds、storage 一起迁到 package id | K-2 | 未验证 |
| RM-3 | P0 | 清单式按键包改键后重启保留，Controls 里条目不累积 | 改键 → 重启 → 保留；重载包、再改键、卸载包之后条目不累积。注意：开发版玩家在旧键名 `neomacros.script.<name>` 下的改键会失效 | A-P0-2 | 未验证 |
| RM-4 | P0 | 同名不同 author 的两个按键包共存 | 两个都启用，Controls 里各一条、互不覆盖，各自的键触发各自的包 | K-3、A-P0-2 | 未验证 |
| RM-5 | P0 | 命令与对话框的观感 | `/neomacros list`、enable / disable / reload 反馈、权限对话框显示 package id；裸名调用命令在只有一个同名包时仍可用，有两个同名包时看提示 | K-1、A-P0-4 | 未验证 |
