# PM-P0 主键迁移（Phase 0）

- 状态: done（按约定停下，等用户确认后进 Phase 1）
- 分支: main，基线 `f5c7772` 之上的一次提交，**未推送**
- 日期: 2026-12-05
- 依据: `plan/package-model-design.md` §8.2、§11 Phase 0；台账 `plan/package-model-tasks.md`

## 结论

- 运行时主键从清单 `name` 换成 `package_id`，K-1 至 K-4 四项做完。
- ci.yml 等价的两条命令全绿：**1611 用例，0 失败，0 错误，6 跳过**（基线 1596 / 0 / 6；新增 15 个用例）。
- editor 仓零改动，`pnpm build` 退出码 0、零错误。Docs 仓零改动，未构建。
- 自动化覆盖不到的有 7 项（见「未验证」）；另有 5 项需要真机或用户本人操作才能确认（见对应小节）。**这些都没有验证。**
- 与方案不一致或方案没写明的处理有 7 条（见「偏离与判断」）；需要用户裁决的问题 1 个（见「问题」）。

## 交付清单

### K-1 `ModuleManager` 及调用方改按 package_id

| 层 | 改动 |
| --- | --- |
| core 模块 | `ScriptMeta` 改为 `record(packageId, name, version, lifecycle, permissions)`，`id()` 即 package id；`ScriptEntry` 去掉 `name()`，新增 `packageId()`，`id()` 即 package id；`LoadedModule.id()`。`ModuleManager` 的已加载表按 package id 键控，`loadById` 取代 `loadByName`，`unload` / `reload` / `loaded` / `trigger` / `reloadAll` / `checkForChanges` 一律按 id，autoload 过滤器收到的是 package id，报错与告警里的身份也是 package id |
| core API | `HudApi`（`OwnerScope.id()` 取代 `name()`）、`RenderApi`（图层键 `owner.id() + ":" + publicId`）、`PerformanceApi.touch/drop(packageId)`、`PermissionApi`（按 owner id 提交）、`StorageApi` 与 `ScriptApiEnvironment.storageFor(packageId)`、`PermissionViewResolver.resolve(packageId, declared)` |
| core 安全 | `TrustManager`（`TrustPrompt.packageId`、`viewFor(packageId, …)`）、`PermissionRequests`（`PermissionRequest.packageId`、`submitLoad`、`cancelFor`） |
| core 任务 | `ScriptTask.packageId()`、`TaskRegistry.start(packageId, macro, category, startedBy)`、`Snapshot.packageId` |
| ports | `InputPort.registerScriptBinding(packageId, …)` / `unregisterScriptBinding(packageId)` |
| product | `NeoMacrosFabric`（信任、autoload、监听器、按键登记、`resolveScript`、reload / enable / disable / permission 命令、补全）；`WebRuntime`（错误表、宏操作、任务启停、eval、文件操作、创建 / 移动 / 删除）；`MarketplaceService.findLocalMacro(packageId)`；`FabricInputPort`（登记 id `script:<package_id>`） |
| MCP 工具 | 代码未改。`list_modules` / `start_module` / `stop_module` 走 `backend.macroAction`，`eval_script` 走 `target`，都经 `WebRuntime.resolve`：package id 精确匹配优先；工具描述原本就写的是 package id |
| MemoryCenter | 只读 `meta().name()` 填 `ScriptMemory` 的显示字段，留给 R-8（见偏离 1） |

`WebRuntime.resolve` 与命令的 `resolveScript`：package id 精确命中优先；裸名和 `category:name`、`category/name` 这类旧拼法仍接受，但**只在恰好匹配一个脚本时**才解析（偏离 4）。

### K-2 持久化表迁移

- 新增 `core/module/manifest/PackageKeyMigrator`：
  - `onDiscovered(entries)`：每个包每次会话在首次发现时，把 `core.autoload`、`core.keybinds` 里它的裸名键搬到 package id；package id 下已有条目时以它为准。
  - `onFolderMigrated(oldName, newName, packageId)`：旧文件夹首次拿到 package id 时，原始名与 slug 名两种旧键都搬。
  - 存储文件 `<name>.json` → `<package_id>.json`，仅当目标不存在时移动；移动失败只告警，不丢数据。
- 接线在 `NeoMacrosFabric`：`modules.onDiscovered(...)` 与 `modules.withMigrationListener(...)`，有变化就 `configManager.save()`。
- `CoreOptions` 两个选项的说明、`ModuleStorage` 的文件名说明同步改成按 package id。

### K-3 唯一性检查

- `ModuleManager.discover()` 只按 package id 查重（`duplicate package_id`）。
- `WebRuntime.createMacro` 与 `MarketplaceService` 安装冲突只比较 package id。
- `ApiV1` 的 409 描述、`CreateMacroRequest.name` 的描述改成新口径；OpenAPI golden 已重录。
- 引擎层面核实：`createContext` 的上下文按数字 id 存，name 只当事件循环线程名；`importModule` 的模块名只进错误信息，导入按文件 URI。没有按裸名共享的状态。

### K-4 测试夹具的身份

- e2e：新增 `e2e.harness.ScriptFixtures`，44 个测试文件的夹具写入点全部委托给它（42 个私有 `fixture()` + `AdvancementStatsScenariosTest`、`InteractionOverrideScenariosTest` 两处内联）。夹具直接产出 package_id 格式（`e2e.<slug>`），不再依赖发现期迁移。断言里的 owner 前缀改为 `ScriptFixtures.packageId("…")`。`E2ERuntime.loadScript` 先按 package id 或入口文件精确匹配，再退到裸名。
- engine：`ScriptLoadIntegrationTest.writeEntry` 增加 author 参数，身份经 `PackageIdMigrator.slug()` 得出。
- product：`WebRuntimeFilesTest.writeMacro(root, category, name, author)`；`WebApiIntegrationTest` 夹具按 package id 编写。

## 验证结果

| # | 命令 | 实际结果 |
| --- | --- | --- |
| 1 | `./gradlew :doc-api:build :ports:build :core:build :engine:build :e2e:build :product:1.21.6:build :product:26.1.2:build :product:26.2:build :product:26.3:build --continue --console=plain` | `BUILD SUCCESSFUL`，退出码 0 |
| 2 | `./gradlew :doc-api:test :ports:test :core:test :engine:test :e2e:test --console=plain` | `BUILD SUCCESSFUL`，退出码 0 |
| 3 | `JAVA_TOOL_OPTIONS="-Dneomacros.refreshGolden=true -Dneomacros.goldenPath=<绝对路径>/product/src/test/resources/web/openapi-golden.json" ./gradlew :product:26.3:test --tests "ink.tuanzi.neomacros.fabric.web.OpenApiGoldenTest"` | `BUILD SUCCESSFUL` |
| 4 | editor 仓：`mise exec -- pnpm build` | 退出码 0，零错误，工作区仍干净 |

命令 1、2 的用例数（最后一轮，改完引擎用例之后重跑的）：

| 模块 | 用例 | 失败 | 错误 | 跳过 | 相对基线 |
| --- | --- | --- | --- | --- | --- |
| doc-api | 20 | 0 | 0 | 0 | — |
| ports | 9 | 0 | 0 | 0 | — |
| core | 761 | 0 | 0 | 0 | +10 |
| engine | 73 | 0 | 0 | 0 | +1 |
| e2e | 96 | 0 | 0 | 2 | — |
| product ×4 节点 | 163 ×4 | 0 | 0 | 1 ×4 | +1 ×4 |
| **合计** | **1611** | **0** | **0** | **6** | **+15** |

golden 的语义比对（旧版与 HEAD 比，逐个 JSON 路径）：只有两处不同，都是 K-3 的文案。

- `/components/schemas/CreateMacroRequest/properties/name/description`：`The macro name ([a-z0-9_], 1-64 chars, unique across categories)` → `The macro name ([a-z0-9_], 1-64 chars); the composed package_id author.name must be unique`
- `/paths//api/v1/macros/post/responses/409/description`：`A macro with this name or package_id already exists` → `A macro with this package_id already exists (the bare name may repeat across authors)`

没有预演的：CI 的 `lint` job（actionlint，本次没改 workflow 文件）；§14.1 的 Playwright 走查（见「未验证」第 7 项）。

## 测试覆盖

新增 15 个用例：

- `PackageKeyMigratorTest`（8 个）：键与存储文件迁移、package id 条目优先、没有旧键时不动、相同键与空键忽略、同名不同 author 不重复继承、空表容忍、每会话每包只搬一次、文件夹迁移覆盖原始名与 slug 名。
- `ModuleManagerTest`（+2）：`differentAuthorsMayShareABareName`、`discoveryListenersSeeTheValidEntriesOnEveryScan`。
- `ScriptLoadIntegrationTest`（+1）：`twoAuthorsSharingABareNameLoadSideBySide`，真实 GraalJS 引擎里 `alice.shared` 与 `bob.shared` 同时加载，各读各的存储，没有裸名存储文件。
- `WebRuntimeFilesTest`（+1，四节点各跑一次）：`bareNameResolvesOnlyWhileItIdentifiesOneMacro`。

改写而非新增的断言，都是因为运行时身份变了：`HudApiTest`、`TaskRegistryTest`、`PermissionApiTest`、`PermissionRequestsTest`、`ModuleManagerTest` 的键；engine 5 个集成测试的查找；e2e 8 个文件里的 owner 前缀断言；`WebApiIntegrationTest`、`WebRuntimeFilesTest`、`MarketplaceApiIntegrationTest`。没有为了迁就实现而放松的断言。

## 未验证

1. **`PackageKeyMigrator` 在 `NeoMacrosFabric` 里的接线**没有自动化测试（该类需要 MC 引导）。只做了读代码核对：`discover()` 不加载任何东西，监听器在它末尾触发，加载在其后，所以键与存储文件的迁移先于脚本首次访问存储；storage 目录与 `ScriptApiEnvironment.installStorage` 用的是同一个 `configDir/storage`。
2. `ModuleManager.discover()` 的 `duplicate package_id` 分支没有用例。文件夹名必须等于 package id，文件系统上造不出两个同 id 的有效条目，这行是防御性代码。
3. `PackageKeyMigrator.move` 里存储文件移动失败（IOException → 告警）的分支没有用例。
4. 游戏内文案没在游戏里看过：`/neomacros list`、enable / disable / reload 的反馈、权限对话框现在显示的都是 package id。
5. `FabricInputPort` 的翻译键改名后，Controls 菜单里的表现没在游戏里看过。
6. CI 的 `lint` job 没有本地预演。
7. §14.1 的 Playwright 走查没做。它走的是新建包 → 清单表单 → 运行态页签 → 迁移全流程，这些功能到 Phase 5 才有；Phase 0 的 editor 仓零改动，现在走没有意义。计划在 Phase 5 做完整走查，之后每个 Phase 结束各走一遍。

## 需要真机或用户本人操作的验证项

均未验证。对应任务和步骤如下：

| # | 验证什么 | 怎么验证 | 对应 |
| --- | --- | --- | --- |
| 1 | 0.8.x 存档升级后数据不丢 | 拿一份真实 0.8.x 存档（`config` 的 autoload / keybinds 里有裸名键，`storage/` 里有 `<name>.json`），换新构建启动。确认：原先禁用的包仍禁用、改过的键还在、脚本的 storage 数据读得到、`config` 里的键已变成 package id、`storage/` 下文件已改名 | K-2 |
| 2 | 跳过 0.8.x 的用户：未迁移的旧目录首次发现 | `macros/<裸名>/neomacro.yml`（没有 package_id）在新构建下首次发现。确认：文件夹、autoload、keybinds、storage 一起迁到 package id | K-2 |
| 3 | 清单式按键包改键后重启保留，条目不累积 | 改键 → 重启 → 保留；重载包、再改键、卸载包之后，Controls 菜单里条目不累积。注意：开发版玩家在旧键名 `neomacros.script.<name>` 下的改键会失效（A-P0-2） | A-P0-2 |
| 4 | 同名不同 author 的两个按键包共存 | 两个都启用，Controls 里各一条、互不覆盖，各自的键触发各自的包 | K-3、A-P0-2 |
| 5 | 命令与对话框的观感 | `/neomacros list`、enable / disable / reload 反馈、权限对话框显示 package id；用裸名调用命令，只有一个同名包时仍可用，有两个同名包时看提示 | K-1 |

## 偏离与判断

1. **Web 契约在本阶段没动。** 线上字段里文档写「manifest name」的仍是清单 `name`：`MacroView.name`、`TaskEntry.macro`、`ConsoleEntry.macro`、`ScriptMemory.name`、`EvalExecution.macro`、`NetworkEntry.initiator`，上下文标签也是。按名查模块的入口都已接受 package id，显示字段留给 R-8 / D-16。后果：两个同名包同时加载时，DevTools 控制台、网络面板、内存面板靠 `macro` / `initiator` / `name` 分不清来源（问题 1）。
2. **e2e 夹具收口提前到 K-4。** 方案把夹具重写放在 X-4。实际现状是 42 个 `fixture()` 里有 41 个写的是旧格式清单（没有 `package_id`），身份靠发现期迁移才得到。K-4 要求「身份经 helper 收口」，所以现在就把 44 个写入点收到 `ScriptFixtures.write`，并直接产出 package_id 格式。清单仍是 YAML、入口仍追加空的 `startup`，这两点留给 X-4。结果是 X-4 的 e2e 部分缩成改 `ScriptFixtures.write` 一处，再加上逐个处理测试源码里自带的 `startup` 导出。
3. **`ScriptMeta.from(...)` 提前一个 Phase 删除**（原属 X-1）。改 record 形状时它挡路，主源码与测试里零调用。
4. **旧拼法只在唯一时解析。** 方案没写命令与 Web API 对裸名、`category:name` 的处理。现在的做法是：package id 优先，旧拼法只在恰好匹配一个脚本时解析。R-9 重做命令时一并定去留。
5. **`MarketplaceApiIntegrationTest` 的 autoload 键**从 `coord_hud` 改成 `tuanzi.coord_hud`。原断言用的键在 Phase 0 之后没有人读，留着是通过了但什么都没测。这是让断言重新有效，不是迁就实现。
6. **A-P0-1**：`core.keybinds` 覆盖表随 autoload 一起迁键（§8.2 的表没列它，不迁则现有改键静默失效）。
7. **A-P0-2**：清单式按键在原版里的翻译键改为 `neomacros.script.<package_id>`（不改则同名不同 author 的按键包在 `FabricInputPort` 里撞 id）。语言文件里没有这个前缀的固定条目，不需要跟着改。

另：Docs 仓未跟踪的 `pnpm-lock.yaml`（12-04 遗留）没动。

## 问题

**Q1. `ConsoleEntry.macro`、`NetworkEntry.initiator`、`ScriptMemory.name` 要不要并入 R-8，一并改成 package id？**

- 现状：这三个是显示字段，方案 R-8 / D-16 的清单里没有它们。两个同名包同时加载时，DevTools 控制台、网络面板、内存面板靠它们分不清来源。
- 推荐：并入 R-8，三个字段改为 package id，D-16 同步；editor 里按 `macro` / `initiator` 过滤的地方一并核对。
- 备选：保持清单 `name`，接受同名包在这三个面板里不可区分。
- 未回答则按推荐项进行，并在台账记为假设。

## 留给后续 Phase 的注意点

- X-4：`ScriptFixtures.write` 改成写 JSON 清单并去掉追加的 `startup`；各测试源码里自带的 `export function startup() {}` 仍要逐个删，依赖旧模型的断言要重写。
- R-8：见问题 1；`MacroView.name` 等显示字段的去留。
- R-9：`list` 现在只打印 package id；命令对旧拼法的回退（偏离 4）在这里定去留。
- M-13：卸载或移走包时清理 `core.keybinds` 条目（现在 `deleteMacro` 已经按 package id 清 autoload 与 keybinds）。
- 真机清单 5 项在用户确认 Phase 0 时一并过目，验证结果请回填到台账。
