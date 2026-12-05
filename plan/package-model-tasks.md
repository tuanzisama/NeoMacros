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
Phase 1 之后：1739 个，0 失败，0 错误，6 跳过（doc-api 20 · ports 9 · core 854 · engine 81 · e2e 99 · product 169×4）。
Phase 2 之后：1757 个，0 失败，0 错误，6 跳过（core 859 · engine 92 · e2e 101 · product 169×4）。
Phase 3 之后：1765 个，0 失败，0 错误，6 跳过（engine +8 服务通道用例）。
Phase 4 之后：1777 个，0 失败，0 错误，6 跳过（product 26.3 181，+12 计划器/事务/依赖用例；四节点 compileJava 全过）。
最终（Phase 6 后）：1813 个，0 失败，0 错误，6 跳过（engine 100、product 181×4；ci.yml 等价全量）。

## Phase 0 — 主键迁移

| ID | 任务 | 状态 | 提交 | 备注 |
| --- | --- | --- | --- | --- |
| K-1 | `ModuleManager` 及调用方改按 package_id：所有按名查模块的入口接受 package_id | 已完成 | `9d0c0fc` | 线上显示字段仍是清单 `name`，留给 R-8；旧拼法只在唯一时解析（A-P0-4） |
| K-2 | 持久化表迁移：autoload 键与 storage 文件名自动迁移，旧存档升级后数据不丢 | 已完成 | `9d0c0fc` | `PackageKeyMigrator` 单测 8 个；`NeoMacrosFabric` 里的接线没有自动化测试，靠真机项 RM-1、RM-2 |
| K-3 | 唯一性检查：只检查 package_id，不同 author 同名可以共存 | 已完成 | `9d0c0fc` | `discover` / `createMacro` / 市场安装三处；OpenAPI golden 已重录；真实引擎共存用例 1 个 |
| K-4 | 测试夹具的身份经 `slug()` 一类 helper 收口，按 ci.yml 等价命令预演 | 已完成 | `9d0c0fc` | e2e 收口到 `e2e.harness.ScriptFixtures`（A-P0-5）；预演 1611 / 0 / 6 |

**检查点：Phase 0 结束后停下汇报，等用户确认再进 Phase 1。**（2026-12-05 已汇报，报告 `plan/reports/PM-P0.md`；用户回复「按照推荐开发」，已确认）

## Phase 1 — 新运行时、旧模型删除、迁移器

X-4 必须与 X-1、R-2 同一次提交落地（删除旧路径的瞬间，带 `config` / `startup` 的夹具都会失败）。

Phase 0 留给本阶段的事项：Q1 已由用户在 2026-12-05 裁定（「按照推荐开发」）——`ConsoleEntry.macro` / `NetworkEntry.initiator` / `ScriptMemory.name` 并入 R-8，改为 package id；真机清单 5 项（RM-1 至 RM-5）仍未验证，见 `plan/reports/PM-P0.md`。

| ID | 任务 | 状态 | 提交 | 依赖 |
| --- | --- | --- | --- | --- |
| X-1 | 删除三分类运行时（§10.3 前三行与任务计数）；main 源码里 `ScriptCategory` 零引用 | 已完成 | `a2ec0cc` | K-1。`ScriptCategory`/`MacroConfig`/`ModuleManager.trigger`/`subscribeManifestEvents`/`countTrigger` 全删；main 源码 `git grep` 零引用 |
| X-2 | 删除「改类型」与分类注入（§10.3 中间三行）；新格式路径去 YAML 与旧文件名 | 已完成 | | X-1。`moveMacro`/`/macros/move`/`MoveMacroRequest`/`MacroCategory`/`rewriteManifestFor`/`scaffoldConfig` 删除；extractor 不收 `expectedCategory`；`InstalledScriptStore` 去 category；`MANIFEST_FILE = neomacro.json` |
| R-1 | 清单：严格 JSON 解析（行列号、注释、尾随逗号、重复键各有报错）；新字段；旧格式识别含 `.yml` 标志；`LegacyManifestParser` | 已完成 | | X-2。`StrictJson`、`ManifestJson`（写出键排序，见报告「修掉的实现 bug」）、`core/module/legacy/LegacyManifestParser`；用例 ManifestParser/StrictJson/ManifestJson/LegacyManifestParser/ModuleManager 五套 |
| R-2 | 加载协议：钩子查找与类型校验；保留名 `startup` / `dispose`；`onInstall` / `onUpdate` 闸门；`onLoad` 通知；引擎「调用导出函数并等待其 Promise」与 `hasExport` | 已完成 | | X-1。`ModuleManager.load` / `LifecycleHook` / `GraalJsEngine.invokeExportAwait`·`hasExport`·`exportKind`；闸门失败不记版本、hooks 只在闸门通过后挂 |
| R-3 | 激活表：启用状态与原因（`dependency`）持久化；待迁移的包不可启用 | 已完成 | | R-1。`ActivationTable`（autoload+deactivatedBy）；autoload 过滤器、命令与面板的 enable/disable、市场安装均走表；待迁移包 load 动作 409 `needs_migration` |
| R-4 | 顶层不结算的超时提示（§4.2 文案） | 已完成 | | `GraalJsEngine` 超时文案指向 `neo.thread.every` / onLoad；engine 测试覆盖 |
| R-5 | `bindKey` 与按键登记表；删除 `registerKeybind` / `registerKeyPress` | 已完成 | | X-1。`InputApi.bindKey`→Subscription、`KeybindRegistryStore`（keybinds.json）、`NeoMacrosFabric.preRegisterKeyMappings`（含 A-P1-1 的旧映射保留）、`FabricInputPort` 重写、`KeybindLabelMixin`（A-P1-4）；默认键变更规则有测试 |
| R-6 | `neo.package` 命名空间（只有身份字段） | 已完成 | | core `PackageApi`，mod 与 e2e harness 均登记 |
| R-7 | 运行态登记端点（含钩子列表）：`/runtime/packages/{id}`、`/keybinds` | 已完成 | | R-2、R-5。core `RuntimeRegistry`；`LoadedModule` 记录 keybindings/commands/订阅；`CommandApi` 归属到加载中的包 |
| R-8 | Web 契约：`MacroView`、`POST /macros`、`meta.contract`、`TaskEntry`、OpenAPI golden 重录 | 已完成 | | R-1；含 Q1 三个 DevTools 显示字段（`ConsoleEntry.macro` / `NetworkEntry.initiator` / `ScriptMemory.name` = package id）。golden 重录 + 逐 path 语义比对（报告有清单） |
| R-9 | 命令与文案：`list` 分段、去掉 category 参数、启动提示行、lang、MCP 工具描述 | 已完成 | | R-1。list 三段 + migrate 提示行 + `/neomacros migrate [confirm]` + 启动聊天提示行；lang en/zh +13 键 -1 键；MCP `list_modules` 描述改包口径 |
| R-10 | 官方示例重写（`neomacros.json` 与钩子写法；处置孤儿资源 `example.combo_demo`） | 已完成 | | R-2、R-5。三示例（bindKey / 事件订阅 / `neo.thread.every`）+ `combo_demo` 删除 |
| R-12 | `onUnload` 的调用顺序（先于宿主释放）；`onWorldJoin` / `onWorldLeave` 接线 | 已完成 | | R-2。`LoadedModule.close` 先 `onUnload`；wiring 顺序=钩子→阶段→同名事件；`world` 包收不到会话钩子；e2e `LifecycleHooksScenariosTest` 时序用例 |
| R-13 | 版本表与 `onInstall` / `onUpdate`（`core` 段 `packageVersions`） | 已完成 | | R-2。`ConfigVersionTable`；首次/升级/降级/失败重试/重载不触发有用例；`deleteMacro` 清记录；迁移写旧版本 |
| X-3 | `LegacyMigrator`：产出 `neomacro.json`、重导出行与登记语句、版本表写入、备份、两个端点、`/neomacros migrate` | 已完成 | | R-1、R-2、R-5、R-13。纯函数 JUnit 32 用例（含 quick_kit/coord_hud 逐字断言、四种无法迁移）；`migrationPlan`/`applyMigration`（备份在 `migration-backup/<package_id>/<时间戳>/`）；三类旧宏迁移后真引擎可用（e2e） |
| X-4 | 测试夹具重写（清单改为 JSON；e2e 44 / engine 6 / core 9 / product 6 个文件） | 已完成 | | 与 X-1、R-2 同提交。core/engine/e2e/product 六套全部重写；最终 1739 / 0 / 6 |
| F-5 | 迁移指南专页与生命周期钩子页（Docs 仓；随 X-3、R-2 一起写） | 已完成 | Docs `93b6f1d` | X-3、R-2。Docs 仓单独提交：`1.guide/13.lifecycle-hooks.md` + `4.migration/2.migrating-to-packages.md`（en/zh）+ 两语言 overview 加行 |

**检查点：Phase 1 结束后停下汇报，等用户确认再进 Phase 2。**（2026-12-05 用户改为「继续开发，直到开发完毕」，后续 Phase 连续推进，每 Phase 提交一次）

## Phase 2 — 包导入

| ID | 任务 | 状态 | 提交 |
| --- | --- | --- | --- |
| C-1 | `Semver` / `SemverRange`：node-semver 取样向量全过 | 已完成 | `06f9b10`（Phase 1 已落，SemverRangeTest 对齐 node-semver） |
| C-2 | `DependencyResolver`：闭包、缺失、版本不满足、过深 | 已完成 | `06f9b10`。闭包/缺失/版本/深度/环 5 用例 + 引擎集成（缺失/版本） |
| C-3 | `ModuleManager` 接入：`load` 前算闭包，缺依赖报结构化错误 | 已完成 | `06f9b10`。`resolvePackages` → 三参 `openSession`；`dependency_missing`/`dependency_version`/`dependency_depth` |
| E-1 | SPI 三参 `openSession`、`ScriptSandboxFileSystem` 映射、`exports` 子路径规则 | 已完成 | `06f9b10`。bare specifier→包条目（exports["."] 优先）、`<id>/<sub>` 限定 exports 键、unknown-package 歧义提示、绝对路径限 moduleRoot∪映射包 |
| E-2 | 引擎测试固化探针（上一版 §3 场景 + 本文 §15.3 的 T1–T6） | 已完成 | `06f9b10`。`PackageImportIntegrationTest` 11 用例（映射/子路径/exports 限制/传递/歧义/结构化错误/单次求值/逃逸拒绝/登记门/门关闭） |
| E-3 | e2e：真实引擎导入普通包与「激活写进 `onLoad`」的双用途包 | 已完成 | `06f9b10`。`PackageImportScenariosTest` 2 用例（普通导入；双用途包导出可用、导入方副本不激活） |
| E-4 | 导入期间的登记门（§5.4 兜底） | 已完成 | `06f9b10`。gate shim 捕获调用点（JS `new Error().stack`，命名空间只读→建视图 shim）；gate 活跃期依赖源内登记返回已取消句柄 + warn(文件:行)；入口自己的 helper 不受限；结算后不设限 |
| E-5 | 信任哈希覆盖依赖闭包 | 已完成 | `06f9b10`。`NeoMacrosFabric.trustHash`：入口 + 每个依赖包全文件（排序）一起哈希；无依赖包哈希不变 |

## Phase 3 — 服务调用通道

| ID | 任务 | 状态 | 提交 | 依赖 |
| --- | --- | --- | --- | --- |
| S-1 | 引擎 SPI：`callExportMember`、`listExportMembers` | 已完成 | `feda4d8` | R-2。成员调用等 Promise、结果/实参中性编解码、远端异常带 message+stack |
| S-2 | 传输编解码与上限（`TransferCodec`） | 已完成 | `feda4d8` | S-1。JSON 形状限定（深度 16 / 256 KiB / 10000 元素；句柄、函数拒绝 not_transferable） |
| S-3 | `ServiceRegistry` 与生命周期接线 | 已完成 | `feda4d8` | S-1。加载登记（exportKind(service)==VALUE 且有函数成员）、卸载移除、caller 按调用期间设置（AtomicReference，循环单线程）、入站调用等 onLoad 结算（拒绝也放行） |
| S-4 | `neo.services` 与 `ServiceError` | 已完成 | `feda4d8` | S-3。call/use/has/list/caller；use 经 glue 门面（内建 timeout 走未暴露的 callWithTimeout）；拒绝渲染为带 code/service/method/remote 的 guest Error（同步契约抛错同形） |
| S-5 | 超时、在途上限、卸载处理 | 已完成 | `feda4d8` | S-4。orTimeout → timeout；64 在途 → busy；卸载即登记移除 → not_running；ServiceRegistry.call 失败统一重锚到本调用的 service/method |
| S-6 | 运行态端点：服务列表、调用量 | 已完成 | `feda4d8` | S-3。`GET /runtime/services`；golden 重录（新增路径+两 schema） |

## Phase 4 — 市场后端

上一版 Phase 2 的 M-1 至 M-10（见 `plan/package-dependencies-plan.md` §9），其中 M-6 的「createMacro(library) 脚手架、禁止移入移出 library」已被 U7 / U11 取代，实施时按新模型（单一「包」、无 `/macros/move`）落地。

| ID | 任务 | 状态 | 提交 |
| --- | --- | --- | --- |
| M-1 | Protocol v1 扩展（dependencies / services / keywords 宽容解析；缺元数据回退解包） | 已完成 | `a71fdb8`。VersionItem 带 dependencies/services（范围式；长式 url 仅本地清单支持，见 A-P4-1）、ScriptItem.keywords |
| M-2 | DependencyPlanner（本地优先、约束统一、陌生源探测、兼容性过滤、计划缓存） | 已完成 | `a71fdb8`。Context 驱动；Kahn 拓扑序；计划缓存 5min/32 条；DependencyPlannerTest 11 用例 |
| M-3 | 安装事务（并行预取、失败回滚、成功后重载受影响脚本） | 已完成 | `a71fdb8`。顺序预取（偏差 A-P4-2）→ 依赖在前提交；替换包备份/回滚、新装包逆序卸载、installedStore 快照还原 |
| M-4 | 更新校验与卸载保护（in_use 409 + force） | 已完成 | `a71fdb8`。扫本地清单 dependencies+services → dependents[] |
| M-5 | API 端点（上一版 §6.9）与 OpenAPI golden 重生成 | 已完成 | `a71fdb8`。resolve/locate/installed dependents/catalog dependencyCount/detail dependencies/macros dependencies 三端点/validate；golden 重录 |
| M-6 | WebRuntime 适配（按新模型：无 library 类目、无 move） | 已完成 | Phase 1 已做，核实 |
| M-7 | `/neomacros deps` 命令 | 已完成 | `a71fdb8`。list/install（plan 预览→confirm→confirm sources），en/zh 文案 |
| M-8 | 配置项 maxDependencyCount | 已完成 | `a71fdb8`（默认 32，planner 超限 too_many） |
| M-9 | 保存依赖文件后重载依赖方 | 已完成 | `a71fdb8`。folderChanged/hotReload 算已加载包闭包命中即重载（无自动化测试，真机项 RM-12） |
| M-10 | 集成测试 | 已完成 | `a71fdb8`。MarketplaceApiIntegrationTest 全链新增（事务回滚、in_use、locate、validate、engines、plan_stale、consent） |
| M-11 | 计划器区分 dependencies（不激活）与 services（激活） | 已完成（偏差） | `a71fdb8`。依赖步骤一律 inactive 提交，services 依赖不自动激活（A-P4-3），ActivationTable.DEPENDENCY 留待编辑器使用流 |
| M-12 | engines 在所有安装路径校验 | 已完成 | `a71fdb8`。install/install-url/事务每步，engines_unsatisfied 422 |
| M-13 | 卸载包时清理按键登记表、版本表记录；包脱离「需要迁移」时清理 core.keybinds 条目 | 已完成 | Phase 1 已做（deleteMacro/applyMigration），核实 |
| M-14 | 索引：category 可选且不校验，解析 keywords | 已完成 | Phase 1/4 |
| M-15 | 安装时按 §7.5 识别旧格式并在响应里标记 | 已完成 | Phase 1 已做（compat=legacy_manifest 不加载），集成测试覆盖 |

## Phase 5 — 编辑器

上一版 Phase 3 的 D-1 至 D-9（见 `plan/package-dependencies-plan.md` §9）。

| ID | 任务 | 状态 | 提交（编辑器仓） |
| --- | --- | --- | --- |
| D-1 | 类型与 API 客户端 | 已完成 | `e00143a`。types/api+marketplace、endpoints（删 move，增 migration/runtime/deps/validate） |
| D-2 | 安装弹窗依赖计划 + 新源同意 | 已完成 | `e00143a`。打开即 resolve，步骤表+权限并集+同意勾选，planId 随确认 |
| D-3 | 详情「依赖」页签 + 卡片角标 | 已完成 | `e00143a`。依赖页签+locate 跳转；「依赖 N」「被 N 个脚本使用」 |
| D-4 | 缺失依赖横幅 + 一键安装 | 已完成 | `e00143a`。dependencies/plan+install |
| D-5 | 清单依赖表单（按 D-11 的 JSON 结构化读写落地） | 已完成 | `e00143a`。dependencies/engines 表格 |
| D-6 | 已安装依赖视图 | 已完成 | `e00143a`。installed dependents/usedByCount |
| D-7 | 侧栏与新建向导（按 D-10 的新模型落地） | 已完成 | `e00143a`。三段分组+迁移横幅 |
| D-8 | dev-stub（按 D-15 的新模型落地） | 已完成 | `e00143a`（dev-stub 不入库） |
| D-9 | Playwright 全流程 | 未做 | 留给用户手测（真机项 RM-14） |
| D-10 | 新建包向导（去类型、加生命周期与起始片段）；侧栏重分组 | 已完成 | `e00143a`。六种起始片段 |
| D-11 | 清单表单改为 JSON 结构化读写；删除行级 YAML 工具；为 neomacro.json 注册 JSON Schema | 已完成 | `e00143a`。内嵌 schema，.json 按 JSON 高亮 |
| D-12 | 运行态页签（含钩子列表） | 已完成 | `e00143a`。RuntimePanel（包注册/键位表/服务） |
| D-13 | 迁移入口：「需要迁移」横幅、迁移对话框（diff 预览、备注、应用与结果确认） | 已完成 | `e00143a`。MigrationDialog（双 diff 页签+notes+409 分支） |
| D-14 | 市场详情：旧格式提示、源码扫描结果、keywords 筛选 | 已完成（部分） | `e00143a`。依赖页签/角标/in_use 已做；源码扫描提示待后端字段（后续项） |
| D-15 | dev-stub 同步：JSON.parse 解析、脚手架、样例宏、市场演示包；补旧格式样例 | 已完成 | `e00143a`。含 legacy.old_welcome 旧格式样例 |
| D-16 | 任务面板与类型清理：TaskTable、stores/filetree、types/api | 已完成 | `e00143a` |
| D-17 | 连接门 meta.contract | 已完成 | `e00143a`。contract<2 → 「请更新到 0.9.0 或更高」 |

## Phase 6 — 文档、官方源、手测用例

上一版 Phase 4 的 F-1 至 F-3。Phase 6 在 Phase 4 定型后开始；F-5 例外，随 X-3 一起写（列在 Phase 1）。

| ID | 任务 | 状态 | 提交 |
| --- | --- | --- | --- |
| F-1 | 指南页与既有页更新（双语） | 已完成 | Docs `1f6cfc2`（10 页指南 + 5 页示例，en+zh） |
| F-2 | 注册表与生成器 | 已完成 | Docs `1f6cfc2`（JSON.parse + Draft-07 校验 + 新产出字段） |
| F-3 | API 文档 / 版本矩阵 | 已完成 | Docs `1f6cfc2`（831 页重生成；bindKey 0.9.0 徽章；package/services 新页；api-examples 补两页） |
| F-4 | 改写 §9.5 列出的十篇指南与五篇示例（en 与 zh-cn），清单示例全部改为 JSON | 已完成 | 同 F-1 |
| F-5 | 迁移指南专页与生命周期钩子页 | 已完成 | Phase 1，Docs `93b6f1d` |
| F-6 | Docs 仓三个 skills 同步 | 已完成 | Docs `1f6cfc2`（scripting 7 / migration 4 / api 4） |
| F-7 | 官方源：示例包重写并新增三类包；registry.json 与 generate-marketplace.mjs 改为从 JSON 清单产出派生字段与 keywords | 已完成 | Docs `1f6cfc2`（+sample_lib/price_api/greeter） |
| F-8 | script-tests：22 份清单改为 neomacro.json | 已完成 | mod `f8b807a`（23 目录改名 + s1v2_input 改 bindKey + api2-smoke 补清单，见 A-P6-1） |
| F-9 | neomacro.schema.json；CI 用它校验官方源的示例包 | 已完成 | Docs `1f6cfc2`（生成器内置校验，坏清单非零退出） |

## 实施期记下的假设

方案没覆盖、提问未获回答而按推荐项继续的决策。每条写明：问题、采用、备选、首次出现在哪个 Phase。

| # | 问题 | 采用 | 备选 | Phase |
| --- | --- | --- | --- | --- |
| A-P0-1 | `core.keybinds` 覆盖表是否随 autoload 一起迁键 | 迁。它与 autoload 同为按名键控的持久化状态，且 Phase 0 之后仍被 `effectiveKey` 读取；不迁则现有覆盖静默失效 | 不迁（§8.2 表未列） | P0 |
| A-P0-2 | 清单式按键在原版里的映射名 | 改为 `neomacros.script.<package_id>`。否则同名不同 author 的按键包在 `FabricInputPort` 里撞 id | 维持 `neomacros.script.<name>` | P0 |
| A-P0-3 | Phase 0 里线上显示字段用什么 | 保持清单 `name`（`MacroView.name`、`TaskEntry.macro`、`ConsoleEntry.macro`、`ScriptMemory.name`、`EvalExecution.macro`、`NetworkEntry.initiator`）。本阶段只改查找键，不动 web 契约。后三个字段已由用户裁定并入 R-8（改为 package id） | Phase 0 就把显示字段一并改成 package id | P0 |
| A-P0-4 | 命令与 Web API 收到裸名、`category:name` 这类旧拼法时怎么办 | package id 精确命中优先；旧拼法只在恰好匹配一个脚本时解析，否则视为找不到 | 一律拒绝旧拼法 | P0；R-9 定去留 |
| A-P0-5 | e2e 夹具收口放在哪个任务 | 放在 K-4 提前做：44 个写入点委托 `e2e.harness.ScriptFixtures.write`，直接产出 package_id 格式（原状是 41/42 写旧格式、靠发现期迁移拿身份） | 按 §11 原样留到 X-4 | P0 |
| A-P1-1 | 待迁移按键包的旧映射名是否继续登记 | 继续预登记 `neomacros.script.<id>`（只登记、不挂回调），迁移完成后停止。原版只对已登记的 KeyMapping 保存/恢复键位（§15.1），不登记则升级后第一次 `options.save()` 就把玩家改键抹掉，§10.4「迁移读到原版现值」的前提被破坏 | 不登记，接受改键丢失 | P1 |
| A-P1-2 | `legacy_startup`（清单 current、入口仍导出 startup/dispose）的迁移计划按什么语义改写 | 按 services 语义：清单不动，`export { startup as onLoad }` + dispose→onUnload。清单是 current 就没有清单式触发；旧宿主对这类包的唯一行为就是加载后调用 startup 不等待 | 让用户手改（拒收 `startup_not_found` 之类的外无此状态） | P1 |
| A-P1-3 | `InputPort` 新登记方法的命名 | `ensureKeyMapping`（草案 `registerKeyMapping`）。buildSrc 给 pre-1.21.11 节点做 fabric-api token 改名 `registerKeyMapping→registerKeyBinding`（NeomacrosNode.kt:67），端口方法撞名会被整文件改名，接口与实现脱节 | 避开改名规则改 `KeyMappingHelper` 那行（侵入构建脚本） | P1 |
| A-P1-4 | Controls 里包键位的显示名 | `KeybindLabelMixin` 挂 `ClientLanguage.getOrDefault`：包声明的 `label` 优先，否则 `<package_id>/<name>`；非 `neomacros.key.*` 键不受影响。方案只定了 translation key | 显示原始 translation key | P1 |
| A-P1-5 | 旧 `neomacro.yml` 在文件 API 里的保护级别 | 与 manifest 同等保护（禁删禁移），但包内已有合法 current `neomacro.json` 时允许删——否则迁移器自己删不了它、用户也无法手动改格式 | 一律禁删（迁移器走内部通道绕过） | P1 |
| A-P1-6 | 迁移/待迁移的错误码 | 409 `needs_migration`（enable/start/reload/stop on 待迁移包）、409 `migration_not_needed`（对 current 包调迁移）、409 `migration_not_applicable`（计划不可应用）。§9.3 只定了 needs_migration | 复用 `conflict` 一个码 | P1 |
| A-P4-1 | 索引依赖不带 url | VersionItem.dependencies 定为范围式 Map，§6.10 长式 url 仅本地清单支持；远端无 url 依赖回退官方源 | 扩 core M-1 形状携带 url | P4 |
| A-P4-2 | 事务预取顺序 | 顺序预取全部→提交（预取阶段零磁盘变更，失败无需回滚）；§6.6 写并行预取 | 并行预取 | P4 |
| A-P4-3 | 依赖安装激活语义 | 依赖步骤一律 inactive 提交，services 依赖不自动激活（§7.2 区分留待编辑器使用流，ActivationTable.DEPENDENCY 已备） | services 依赖自动激活 | P4 |
| A-P4-4 | 计划期 local_modified | 规划器无文件哈希访问，改提交时检测（force 透传） | 计划期标注 | P4 |
| A-P4-5 | dependencies/install 加可选 force | 替换本地有修改的依赖包需要它 | — | P4 |
| A-P5-1 | 迁移指南链接占位 https://neomacros.tuanzi.ink/guide/migration | 占位可用，生产站实际路径未回对 | 回对路径 | P5 |
| A-P5-2 | 「提供服务」片段假设 export const service = {...} | 与 Phase 3 实现一致 | — | P5 |
| A-P6-1 | script-tests 转换超出字面：suite/ 第 23 份与 api2-smoke 一并转换、补缺失清单；s1v2_input 的 registerKeyPress 探针改 bindKey | 不转则 runner 死清单/目录名非法/旧 API 已删 | 仅转 22 份 | P6 |
| A-P6-2 | registry category 保留中性展示值（hud/utility/starter/library） | 协议仍带 category 字段，旧三类值不再出现 | 删字段 | P6 |

## 需要真机或用户本人操作的验证项

按 Phase 累积。每项写明：要验证什么、怎么验证、对应任务。**状态默认是未验证**，验证过再回填结果。

| # | Phase | 要验证什么 | 怎么验证 | 对应 | 结果 |
| --- | --- | --- | --- | --- | --- |
| RM-1 | P0 | 0.8.x 存档升级后数据不丢 | 拿一份真实 0.8.x 存档（autoload / keybinds 里有裸名键，`storage/` 里有 `<name>.json`），换新构建启动。确认：禁用的包仍禁用、改过的键还在、storage 数据读得到、`config` 里的键变成 package id、`storage/` 下文件已改名 | K-2 | 未验证 |
| RM-2 | P0 | 跳过 0.8.x 的用户：未迁移的旧目录首次发现 | `macros/<裸名>/neomacro.yml`（没有 package_id）在新构建下首次发现。确认：文件夹、autoload、keybinds、storage 一起迁到 package id | K-2 | 未验证 |
| RM-3 | P0 | 清单式按键包改键后重启保留，Controls 里条目不累积 | 改键 → 重启 → 保留；重载包、再改键、卸载包之后条目不累积。注意：开发版玩家在旧键名 `neomacros.script.<name>` 下的改键会失效 | A-P0-2 | 未验证 |
| RM-4 | P0 | 同名不同 author 的两个按键包共存 | 两个都启用，Controls 里各一条、互不覆盖，各自的键触发各自的包 | K-3、A-P0-2 | 未验证 |
| RM-5 | P0 | 命令与对话框的观感 | `/neomacros list`、enable / disable / reload 反馈、权限对话框显示 package id；裸名调用命令在只有一个同名包时仍可用，有两个同名包时看提示 | K-1、A-P0-4 | 未验证 |
| RM-6 | P1 | `bindKey` 改键后重启保留；重载/卸载包后 Controls 条目不累积 | 绑定→Controls 改键→重启→键保留；反复 reload / unload 后数 Controls 条目 | R-5 | 未验证 |
| RM-7 | P1 | Controls 里包键位的显示名与 label | 看 `neomacros.key.<package_id>.<name>` 条目显示为 `<package_id>/<name>` 或 options.label；中文 label 正常 | R-5、A-P1-4 | 未验证 |
| RM-8 | P1 | 迁移读到原版 Controls 现值；迁移后旧条目消失、新条目保留玩家的键 | 给旧格式按键包在 Controls 改键→迁移→bindKey 行里的键 = 玩家的键；Controls 里旧 `neomacros.script.*` 消失、新条目在同一键上 | X-3、A-P1-1 | 未验证 |
| RM-9 | P1 | `/neomacros list` 三段、`/neomacros migrate` 观感、启动提示行 | 造一个旧格式包，看三段列表、迁移命令输出、聊天提示行点击跳转 | R-9 | 未验证 |
| RM-10 | P1 | 三个官方示例在真机上加载运行 | 全新 `macros/` 启动：J 键聊天、进世界问候、每 5 分钟 uptime | R-10 | 未验证 |
| RM-11 | P1 | 编辑器连新 mod 的实际行为 | 编辑器还没实现 `meta.contract` 门（Phase 5 D-17），连接后行为待观察 | R-8 | 未验证 |
| RM-12 | P4 | /neomacros deps 子命令观感；保存依赖包文件后依赖方自动重载 | 造依赖链：deps list/install；改依赖包文件看依赖方重载 | M-7、M-9 | 未验证 |
| RM-13 | P4 | 市场依赖安装全链（resolve→同意新源→事务→回滚）真机表现 | 用带依赖的源走一遍，含故意失败 | M-3 | 未验证 |
| RM-14 | P5 | 编辑器 Playwright 全流程（D-9） | 连真机 mod：迁移对话框、依赖安装、运行态页签 | D-9 | 未验证 |
| RM-15 | P5 | 迁移指南占位链接回对 | 确认生产站实际路径并替换 | A-P5-1 | 未验证 |
