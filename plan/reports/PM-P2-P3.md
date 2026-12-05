# PM-P2 — Phase 2：包导入（2026-12-05，提交 `06f9b10`）

方案：`plan/package-model-design.md` §5、§15.3；沿用 `plan/package-dependencies-plan.md` §3（探针）。台账：`plan/package-model-tasks.md`。

## 完成的任务
- **C-1** Semver/SemverRange：Phase 1 已落（node-semver 对齐），Phase 2 直接复用。
- **C-2** `DependencyResolver`：声明序闭包、`requiredBy`、深度上限 16；`dependency_missing`（含未迁移包拒绝）/`dependency_version`/`dependency_depth` 三种结构化失败。用例：core 5（顺序/缺失/范围/深度/环）+ 引擎集成 2。
- **C-3** `ModuleManager.resolvePackages(entry)`：load 前 `DependencyResolver.closure` → 每个依赖转 `ModulePackage`（folder+exports+main）→ 三参 `openSession`。任何缺失/不满足 → 加载失败走 `notifyLoadError`。
- **E-1** `ScriptSandboxFileSystem` 映射：bare specifier（`<id>` / `<id>/<sub>`）→ 包条目（`exports["."]` 优先于 main/index；声明 exports 时子路径只认列出的键）；未知首段 → 歧义提示 `unknown package 'x': not a dependency of this script (local files need './x')`；绝对路径边界扩为 moduleRoot ∪ 映射包目录；`@neomacros` 旧通道提示保持最高优先。
- **E-2** `PackageImportIntegrationTest`（11 用例）：映射命中、子路径、exports 限制（未列出的 secret.js 拒绝）、传递闭包、歧义提示、缺失/版本结构化错误、同上下文单次求值（静态+动态）、`test.lib/../../escape.js` 拒绝、登记门、门关闭。
- **E-3** `PackageImportScenariosTest`（e2e，2 用例）：普通包导入；双用途包（激活在 onLoad）——宿主加载自己的实例，导入方拿到休眠副本（导出可用、无登记）。
- **E-4** 登记门（§5.4 兜底）：gate shim（JS 侧 `new Error().stack` 捕获调用点；命名空间是只读 ProxyObject，改为「shim 成员快照 + 其余成员 getter 实时透传」的普通视图）；`import(main)` 开始到入口结算期间，依赖源文件里的登记（events.on/once/onSync/waitFor、bindKey、thread 定时器、command.register）一律忽略：guest 拿已取消句柄，宿主 warn 带文件:行与依赖包名；入口自己的 `./helper.js` 不受限。
- **E-5** 信任哈希覆盖依赖闭包：`NeoMacrosFabric.trustHash` = 入口文件 + 每个依赖（id|version|全部文件相对路径+内容哈希，排序）一起 SHA-256；无依赖的包哈希不变。

## 验证
- 全量（四节点 build，含 test）：**1757 个，0 失败，6 跳过**（core 859 · engine 92 · e2e 101 · product 169×4）。
- §15.3 探针场景 T2/T5/T6 固化为引擎用例（求值顺序隐含于传递闭包用例、顶层副作用+门、静态+动态单次求值）；T1（import.meta）未测——本设计不依赖 `isMain`，见方案 §5.4。

## 未验证 / 假设
- **A-P2-1**：`waitFor` 在门内被忽略时返回**永不结算**的 Promise（无资源；调用方顶层 await 它会等到 import 超时）。备选：立即异常完成（会打断入口顶层代码语义，弃）。
- **A-P2-2**：门内 `neo.command.register` 被忽略时返回 null（命令名），面板/命令行不会出现该命令。
- **A-P2-3**：caller 归属在服务调用期间设置（AtomicReference + 循环单线程），并发交错时观察到的是最后一次设置的调用方——§6.2 的「不会串」按循环串行化理解。
- 深度上限取 16（§6.5 的 too_deep 对齐）；`exports` 声明了 `.` 但缺失时回退 main/index（方案未明说，取宽容侧）。
- 需要真机：无新增（导入行为已由真引擎集成测试覆盖）。

# PM-P3 — Phase 3：服务调用通道（2026-12-05，提交 `feda4d8`）

方案：`plan/package-model-design.md` §6（6.2 API、6.3 流程、6.4 语义、6.5 错误、6.6 安全、6.7 落点）。台账：`plan/package-model-tasks.md`。

## 完成的任务
- **S-1** 引擎 SPI：`callExportMember(export, member, args)`（服务循环上执行、等 Promise、结果中性化；远端异常 → `ServiceFailure(remote_error)` 带 message+stack）与 `listExportMembers`（{name, function} 描述）。
- **S-2** `TransferCodec`：guest↔中性双向；深度 16、序列化 256 KiB、数组 10000；句柄（__cell/__neoCell/host 对象）、函数与不可执行边界外值 → `not_transferable`。
- **S-3** `ServiceRegistry`：加载时登记（`listExportMembers("service")` 非空且有函数成员）；`call` 全异步：onLoad 结算等待（拒绝也放行，§6.4）→ 投递目标循环 → caller 归属（`AtomicReference`，服务循环单线程）→ 结果回调用方循环；失败统一在 registry 出口重锚到本次调用的 service/method；超时 `orTimeout` → `ServiceFailure(timeout)`；CompletionException 链解包。
- **S-4** `ServicesApi`（neo.services，@ApiSince 0.9.0）：`call`（REST args 经 glue 视图收拢进 List 参数）、`use`（返回描述符，glue 构造门面对象，门面级 timeout 走未暴露的 `callWithTimeout` 成员）、`has`、`list`、`caller`；`not_a_service`/`not_running` 分流靠 ModuleManager 注入的 loaded 查询；拒绝渲染：`invokeAsync` 把 `ServiceFailure`（含同步契约抛错、CompletionException 解包后）经 `__neoServiceError` 变成带 `code/service/method/remote` 的 guest Error。参数校验在 core（JSON 形状+深度+元素数）。
- **S-5** 64 在途/调用方 → `busy`；卸载即移除登记（进行中的调用在结果返回时自然失败）；`caller()` 循环单线程不串值。
- **S-6** `GET /api/v1/runtime/services`（id/methods/calls，注册序）；golden 重录（语义 diff：新增路径 + RuntimeServiceView/RuntimeServicesResponse 两 schema）。

## 验证
- 全量：**1765 个，0 失败，6 跳过**（engine +8）。
- `ServiceCallIntegrationTest`（8 用例，真引擎）：调用跳转+中性返回、门面+caller 可见、remote_error 契约、七种失败码全行为化（not_running / not_a_service / unknown_method / timeout(60ms 门面) / busy(64 在途) / not_transferable(函数实参) / has=false）、卸载后 not_running、onLoad 拒绝不阻塞调用、服务列表+调用量。
- 测试抓到并修掉：服务失败被 CompletionException 包裹后字段丢失（解包）；同步契约抛错（not_transferable）走普通 Error 通道丢字段（补 ServiceFailure 分支）；facade timeout 参数 Double 转换失败（改 Object/Number）。

## 未验证 / 假设
- **A-P3-1**：门面对象由 glue 构造（纯 JS），`use` 在宿主只返回描述符——门面方法枚举来自登记时的 `listExportMembers`，服务重载后旧门面失联（registry 移除）→ not_running，符合 §6.4。
- **A-P3-2**：`callWithTimeout` 成员存在于宿主命名空间但 glue 视图不透出（scripts 只见 call/use/has/list/caller）；直接 `neo.services.callWithTimeout` 不可达。
- **A-P3-3**：并发交错的 caller 归属（同 A-P2-3）：同一服务的两个在途调用在 await 点交错时，`caller()` 读到最后设置的调用方。§6.2 的「上下文循环单线程不会串」按「同一时刻只有一个入站在 CPU 上」理解；调用方严格区分需引擎级 caller 上下文（后续项）。
- **A-P3-4**：`use` 对未运行服务**同步抛**（§6.2 未定义 use 的失败时机；call 已有 not_running，取早失败侧）。
- 需要真机：无新增（通道行为已由真引擎集成覆盖；`/runtime/services` 由集成断言+golden 覆盖）。
