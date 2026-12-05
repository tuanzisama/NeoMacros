# PM-P1 — Phase 1：新运行时、旧模型删除、迁移器（2026-12-05）

方案：`plan/package-model-design.md`（第四稿）。台账：`plan/package-model-tasks.md`。
范围：mod 仓 Phase 1 全部任务（X-1…X-4、R-1…R-13）+ Docs 仓 F-5（迁移指南与生命周期钩子两页，双语）。

## 完成的任务

| ID | 状态 | 落点（摘要） |
| --- | --- | --- |
| X-1 | 完成 | `ScriptCategory` / `MacroConfig` / 三类运行时全删；main 源码 `ScriptCategory` 零引用（`git grep` 核过）。`ModuleManager.trigger`、`subscribeManifestEvents`、`validateEventNames`、`countTrigger`、`ScriptTask.category`、`TaskEntry.category/triggers` 全部移除 |
| X-2 | 完成 | `WebRuntime.moveMacro` / `rewriteManifestFor` / `scaffoldConfig` / `/macros/move` / `MoveMacroRequest` / `MacroCategory` 删除；`CategoryFolderMigrator` 不再注入 category；`TarGzPackageExtractor.inspect` 不收 `expectedCategory`；`MarketplaceIndex` 不校验 category；`InstalledScriptStore` 去 category（旧文件里的该键忽略）；`ManifestParser` 只认严格 JSON；`WebRuntime.MANIFEST_FILE = neomacro.json`（`neomacro.yml` 同样受保护，见 A-P1-6） |
| R-1 | 完成 | `StrictJson`（行列号、注释、尾随逗号、重复键各有报错）；`MacroManifest` 新字段（exports/lifecycle/dependencies/services/engines/keywords）；`ManifestJson` 写出（B35：2 空格缩进、FIELD_ORDER、**map 键排序写出**——见「修掉的实现 bug」）；`core/module/legacy/LegacyManifestParser`；`ModuleManager.inspect` 三分类发现 |
| R-2 | 完成 | 加载协议：`rejectReservedExports`（startup/dispose → `legacy_startup`，随即卸载）→ `readHooks`（非函数导出 → 加载失败）→ `passVersionGate`（onInstall/onUpdate 等待 ≤30s，失败不记版本）→ 记录版本 → `onLoad` 通知（不等待，失败记运行时错误）。引擎侧 `hasExport` / `exportKind` / `invokeExportAwait`（等 Promise） |
| R-3 | 完成 | `ActivationTable`（`core.autoload` + `core.deactivatedBy`，`user`/`dependency` 两原因）；`ModuleManager.withAutoloadFilter` 接表；enable/disable（命令与面板）走表；待迁移包 enable/start/reload 409 `needs_migration` |
| R-4 | 完成 | `GraalJsEngine` 超时文案：`top-level await never finished — do not await an endless loop at the module top level; use neo.thread.every(...), start it without await, or put it in onLoad(...)` |
| R-5 | 完成 | `InputApi.bindKey(name, key, handler, options)` → `Subscription`；`KeybindRegistryStore`（`config/NeoMacros/keybinds.json`，`<package_id>/<name>` 主键，`neomacros.key.<package_id>.<name>` 映射名）；`NeoMacrosFabric.preRegisterKeyMappings` 初始化期预登记；默认键变更规则（玩家仍在旧默认上则跟随新默认）有测试；`registerKeybind`/`registerKeyPress` 删除；`FabricInputPort` 重写（映射表 + handler 表 + tick 排空 consumeClick + fireRawKey 边沿匹配 + rebind 时 `options.save()`）；Controls 显示名 `KeybindLabelMixin`（A-P1-5） |
| R-6 | 完成 | `PackageApi`（`neo.package`：id/name/version/author/lifecycle，`@ApiSince 0.9.0`），mod 与 e2e harness 均登记 |
| R-7 | 完成 | `RuntimeRegistry`（core）；`GET /runtime/packages/{id}`、`GET /keybinds`（hooks/keybindings/events/commands/dependencies/services）；`LoadedModule` 记录 keybindings/commands/eventSubscriptions，`CommandApi.register/unregister` 归属到加载中的包 |
| R-8 | 完成 | `MacroView`（id=packageId、compat、legacy、keywords、triggers）；`POST /macros`（author/name/description/lifecycle）；`meta.contract: 2`；`TaskEntry` 去 category/triggers（`macro` = package id）；`ScriptMemory` 去 category（`name` = package id）；`ConsoleEntry.macro` 与 `NetworkEntry.initiator` 改为 package id（Q1 裁定）；`MarketplaceInstalledItem` 去 category；OpenAPI golden 重录并语义比对（见下） |
| R-9 | 完成 | `/neomacros list` 三段（运行中/已停止/需要迁移）+ migrate 提示行；`/neomacros migrate <id> [confirm]`；启动时待迁移包聊天提示行（可点击跳 list）；enable/disable/reload 拒绝待迁移包；`SUGGEST_CATEGORY` 与 category 参数删除；lang en/zh 新增 13 键、删 `unknown_category`；MCP `list_modules` 描述改包口径 |
| R-10 | 完成 | 三个播种示例重写为 `neomacro.json` + `onLoad` 钩子写法（hello_key=bindKey、hello_world=事件订阅、uptime=`neo.thread.every`），讲解性注释在入口文件头；孤儿资源 `example.combo_demo` 删除 |
| R-12 | 完成 | `LoadedModule.close`：先 `onUnload`（≤5s）→ 摘登记 → 关上下文；`PortEventWiring`：`onWorldJoin → loadPhase(WORLD) → world:join 事件`、`onWorldLeave → fireSessionHook → world:leave 事件 → unloadPhase(WORLD)`；`fireSessionHook` 跳过 `world` 包（B32）；e2e `LifecycleHooksScenariosTest` 时序用例 |
| R-13 | 完成 | `ConfigVersionTable`（`core.packageVersions`，copy-on-write）；首次/升级/降级/失败重试/重载不触发在 `ModuleManagerTest`；`WebRuntime.deleteMacro` 清版本记录；迁移把旧版本写入表（X-3） |
| X-3 | 完成 | `LegacyMigrator.plan`（纯函数）：清单重序列化（不带入 category/config，engines>=0.9.0）、`export` 去除、bindKey/events 行追加、services 重导出、实际生效键（vanilla > core.keybinds 覆盖 > 清单）、四种无法迁移原因；`WebRuntime.migrationPlan/applyMigration`（备份到 `config/NeoMacros/migration-backup/<package_id>/<时间戳>/`、版本表写入、core.keybinds 条目清除、deactivateAfter、扫描+公告）；`GET/POST /macros/{id}/migration`；`/neomacros migrate`。JUnit 32 用例 + 三类旧宏迁移后真引擎可用（e2e） |
| X-4 | 完成 | core 9 个、engine 6 个测试夹具改严格 JSON 并删除空 `startup`；e2e `ScriptFixtures.write` 只写身份+可选 JSON 字段行；product 6 个文件重写（WebRuntimeFilesTest / WebApiIntegrationTest / MarketplaceApiIntegrationTest / OpenApiGoldenTest / CommandOffloadTest / McpServerTest） |
| F-5 | 完成 | Docs 仓：新增 `1.guide/13.lifecycle-hooks.md`（六钩子、顶层分工、调用顺序、版本表）与 `4.migration/2.migrating-to-packages.md`（识别、迁移、实际生效键、副作用、四种无法迁移），en + zh-cn；两语言的 `4.migration/00.overview.md` 页面表加行 |

## 验证（ci.yml 等价）

- 编译：`:doc-api :ports :core :engine :e2e :product:1.21.6 :product:26.1.2 :product:26.2 :product:26.3` 的 `build`（含 test）最终一次全绿。
- 用例数（最终全量跑）：**1739 个，0 失败，6 跳过**（doc-api 20 · ports 9 · core 854 · engine 81 · e2e 99 · product 169×4）。Phase 0 之后是 1611，本阶段净增 128（LegacyMigratorTest 32、LifecycleHooksScenariosTest 3、product 迁移/运行态/keybinds 端点用例、StrictJson/ManifestJson/KeybindRegistryStore/InputApiBindKey 等）。
- editor：`mise exec -- pnpm build` 零错误（编辑器代码本阶段未改，仅确认基线）。
- OpenAPI golden：`JAVA_TOOL_OPTIONS` 刷新后用 `golden_diff.py` 做逐 JSON-path 语义比对（非字节目检）：`/macros/move` 与 `MoveMacroRequest` 删除；`migration`、`runtime/packages/{id}`、`keybinds` 三条路径与 MigrationPlan/MigrationResult/RuntimePackage/KeybindingView/KeybindsResponse/LegacyView/TriggerSummary/DependencyView/EventSubscriptionView/MacroCompat schema 新增；`category` 从 MacroView/TaskEntry/ScriptMemory/CreateMacroRequest/MarketplaceInstalledItem 移除；`meta.contract` 新增；tags 13→14。与 §9.3 表逐条相符。
- `LegacyMigrator` 与官方示例：设计 §10.4 的 `tuanzi.quick_kit`（按键）与 `tuanzi.coord_hud`（服务）逐字断言（清单前后文本、入口前后文本与设计文档代码块一致）；三类旧宏（按键/事件/服务）迁移后在真实引擎上按原语义工作（e2e 真引擎用例）；四种无法迁移各有用例。
- 引擎探针（§15.3 T1–T6）在 R-2 的 `LifecycleExportTest` / `ScriptLoadIntegrationTest` 覆盖。

## 未验证 / 需要真机或用户本人操作

| # | 项 | 怎么验 |
| --- | --- | --- |
| RM-6 | `bindKey` 改键后重启保留；重载包、卸载包后 Controls 条目不累积 | 真机：绑定→在 Controls 改键→重启→键保留；反复 reload/unload 后数 Controls 条目 |
| RM-7 | Controls 里包键位的显示名与 label | 真机：看 `neomacros.key.<package_id>.<name>` 条目显示为 `<package_id>/<name>` 或 options.label；中文 label 显示正常 |
| RM-8 | 迁移读到原版 Controls 现值；迁移后旧条目消失、新条目保留玩家的键 | 真机：给一个旧格式按键包在 Controls 改键→迁移→核对 bindKey 行里的键 = 玩家的键；Controls 旧 `neomacros.script.*` 条目消失、新条目在同一键上 |
| RM-9 | `/neomacros list` 三段、`/neomacros migrate` 观感、启动提示行 | 真机：造一个旧格式包，看三段列表、迁移命令输出、聊天提示行点击跳转 |
| RM-10 | 三个官方示例在真机上加载运行 | 真机：全新 `config/neomacros/macros/` 启动，三个示例包加载（J 键聊天、进世界问候、每 5 分钟 uptime） |
| RM-11 | 编辑器连新 mod 的实际行为 | 真机：编辑器尚未实现 `meta.contract` 门（Phase 5 D-17），连接后行为待观察 |
| — | §14.1 的 Playwright 全流程 | 依赖 Phase 5 的编辑器适配（迁移横幅、运行态页签、新建向导），本阶段无法走查；mod 端契约已由 WebApiIntegrationTest 覆盖 |

## 与方案的偏差 / 新假设（已同步到台账「实施期记下的假设」）

- **A-P1-1（采用）**：待迁移按键包在初始化期继续预登记旧映射名 `neomacros.script.<id>`（只登记、不挂回调）。理由：原版只对已登记的 KeyMapping 保存/恢复键位（§15.1），0.9 不再登记旧映射名的话，升级后第一次 `options.save()` 会把玩家的改键从 `options.txt` 里抹掉，迁移就读不到现值（§10.4 的前提被破坏）。迁移完成后停止登记（`WebRuntime`/`NeoMacrosFabric` 只对 `entry.legacy() != null` 的按键包登记）。备选：接受改键丢失，让玩家迁移后重绑（否——正是 §10.4 要保的东西）。
- **A-P1-2（采用）**：`legacy_startup`（清单已是 current、入口仍导出 startup/dispose）的迁移计划按 services 语义改写（不改清单；`export { startup as onLoad }` + dispose→onUnload）。理由：清单是 current 就没有清单式触发；旧宿主对这类包的唯一行为就是「加载后调用 startup 不等待」，与 services 相同。按键/事件类不可能落到这个状态（它们的触发声明在旧清单里）。
- **A-P1-3（采用）**：`InputPort` 的新方法名用 `ensureKeyMapping`（设计草案中的 `registerKeyMapping`）。理由：buildSrc 给 pre-1.21.11 节点做了 fabric-api token 改名 `registerKeyMapping→registerKeyBinding`（NeomacrosNode.kt:67），端口方法撞名会被整文件改名，导致接口与实现脱节。
- **A-P1-4（采用）**：Controls 里包键位的显示名经 `KeybindLabelMixin`（挂 `ClientLanguage.getOrDefault`）解析：包声明的 `label` 优先，否则 `<package_id>/<name>`；非 `neomacros.key.*` 的键不受影响（原版翻译照旧，含待迁移包的旧映射名）。方案只定了 translation key，没定显示名。
- **A-P1-5（采用）**：旧 `neomacro.yml` 在文件 API 里与 manifest 同等受保护（禁删禁移），但一旦包内有合法的 current `neomacro.json` 就可以删——否则迁移完成前用户无法手动改格式，且迁移器自己要删它。
- **A-P1-6（采用）**：迁移端点的错误码：409 `migration_not_needed`（包已是 current）/ 409 `migration_not_applicable`（计划不可应用）；加载动作在待迁移包上是 409 `needs_migration`（§9.3 只定了后者）。
- **提前完成（非偏差）**：M-15 的一半（安装响应里标记旧格式 `compat=legacy_manifest` 且不加载）随 extractor 改造顺手落地；Phase 4 只剩 §7.5 的完整安装路径识别。
- **契约命名**：`macroAction` 在待迁移包上 `stop` 也返回 409 `needs_migration`——stop 对未加载包本来就是 409 conflict 语义，统一归入 needs_migration 更明确（实现如此，测试如此）。

## 修掉的实现 bug（测试抓到）

- `ManifestJson.write` 的 exports/dependencies/services 键序随内存 map 的构造方式漂移（`Map.of` 的 hash 序 vs 解析的文档序），违反 B35「固定键序」：写出时排序（`.` 最前，其余字典序），写出文本只由内容决定。
- `LegacyMigrator` 对 `registerKeybind(K, H)` 的改写曾把「方法名+闭括号」替换成 `bindKey('<name>',`，丢掉了原键实参（生成 `bindKey('<name>', onR)`）；改为替换 `[方法名起 .. 处理函数实参前)` 为 `bindKey('<name>', '<key>', `，键字面量原样保留（含引号形式）。

## 提交

- mod 仓：Phase 1 一次提交（hash 见台账；不推送）。
- Docs 仓：F-5 一次提交（不推送）。
