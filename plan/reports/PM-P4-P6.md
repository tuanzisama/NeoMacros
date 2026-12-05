# PM-P4/P5/P6 — Phase 4 市场后端、Phase 5 编辑器、Phase 6 文档与官方源（2026-12-05/06）

方案：`plan/package-model-design.md` §6/§7/§9.1/§9.2/§9.5；沿用 `plan/package-dependencies-plan.md` §6.5–§6.11。台账：`plan/package-model-tasks.md`。

## 提交

| 仓 | 提交 | 内容 |
| --- | --- | --- |
| mod | `a71fdb8` | Phase 4 全部（M-1…M-15） |
| mod | `f8b807a` | Phase 6 的 F-8（script-tests → 0.9 包） |
| editor | `e00143a` | Phase 5 全部（D-1…D-17，D-9 Playwright 留手测） |
| Docs | `1f6cfc2` | Phase 6 全部（F-1…F-4、F-6…F-9；F-5 已随 Phase 1 的 `93b6f1d`） |
| mod | `452569a` | 台账/报告（P2/P3） |

均未推送（推送由用户决定）。

## Phase 4 — 市场后端（子代理实施，已验收）

- **M-2/M-11** `DependencyPlanner`：Context 驱动；本地优先（满足全部累积范围即复用）、Kahn 拓扑序（被依赖者先装）、replace 做其它依赖方范围冲突检查（`dependency_conflict`）、陌生源一次性探测进 `newSources`（安装需同意）、计划缓存 5min/32 条、`too_many` 超 maxDependencyCount。子代理另修复两处规划正确性：远程根包入队、拓扑序产出。
- **M-3** 安装事务：planId 重放（过期/涉及版本已变 → 409 `plan_stale`）、同意门（`source_consent_required`）、预取全部→按序提交（依赖在前根最后）、替换包备份进事务 backupDir、失败回滚（新装逆序卸载 + 替换包移回 + installedStore 快照还原）。
- **M-4** 卸载保护：被任何本地清单引用 → 409 `in_use`+`dependents[]`，`force` 覆盖。
- **M-5** 端点：resolve / locate / installed(dependents,usedByCount) / catalog(dependencyCount) / detail+版本 dependencies / macros 依赖三端点 / validate；golden 重录。
- **M-7** `/neomacros deps list|install`；**M-9** 保存依赖文件→重载依赖方；**M-12** engines 全安装路径校验（`engines_unsatisfied`）。
- 偏差与假设见台账 A-P4-1…5（顺序预取、索引依赖无 url、依赖一律不激活、计划期 local_modified 改提交时检测、install 加 force）。

## Phase 5 — 编辑器（子代理实施，已验收）

pnpm build 零错误；dev-stub 冒烟通过（contract:2、三段分组、needs_migration 409、迁移 GET/POST、runtime/keybinds、resolve→planId 安装、in_use+force、validate）。
连接门 contract、侧栏三段分组+迁移入口、迁移对话框（双 diff+notes+409 分支）、新向导（生命周期+六种起始片段）、清单 JSON 表单+内嵌 schema、运行态页签、任务面板清理、市场依赖 UI（计划/locate/in_use/force）。

## Phase 6 — 文档与官方源（子代理实施，已验收）

- **F-4/F-1** 15 页指南/示例双语改写（JSON 清单、onLoad 分工、依赖安装流、三分类排障）；旧 API 非迁移语境 0 残留。
- **F-3** API 文档重生成 831 页：bindKey 0.9.0 徽章、package/services 新页、api-examples 补齐；`neomacros.d.ts` 再生。
- **F-6** skills 三套 15 篇同步。
- **F-7** 官方源：生成器 JSON.parse+Draft-07 校验（坏清单非零退出）；示例重写 + 新增 sample_lib/price_api/greeter；registry 六条目更新。
- **F-9** `neomacro.schema.json`。
- **F-8** script-tests 23 目录转 0.9 包（mod 仓 `f8b807a`），s1v2_input 探针改 bindKey。

## 验证

- 最终 ci.yml 等价全量（四节点 build 含 test）：**1813 个，0 失败，0 错误，6 跳过**（doc-api 20 · ports 9 · core 859 · engine 100 · e2e 101 · product 181×4）。
- editor：`pnpm build` 零错误（vue-tsc + vite）。
- Docs：generate-marketplace 6 包产出 + 负向校验非零退出；python jsonschema 全部示例 PASS；旧 API grep 非迁移语境 0 命中；en/zh 一一对应。
- script-tests：24 份清单 JSON.parse 全过、目录名=package_id、无 yml、无 startup 导出。

## 未验证 / 需要真机或用户

- RM-12 `/neomacros deps` 观感 + 保存依赖文件后重载依赖方（无自动化测试）。
- RM-13 市场依赖安装全链真机表现（含回滚）。
- RM-14 编辑器 Playwright 全流程（D-9）。
- RM-15 迁移指南占位链接回对生产站路径。
- RM-1…RM-11（Phase 0/1 遗留）仍未验证。

## 已知后续项（不阻塞 0.9.0 开发完毕）

- M-11 完整语义（services 依赖自动激活）待编辑器使用流；`ActivationTable.DEPENDENCY` 已备。
- D-14 源码扫描提示待后端扫描结果字段。
- 索引依赖长式 url、事务并行预取（A-P4-1/2）。
- script-tests 的 s1v2 系列（s1v2-input 已修；若还有其它 s1v2 用例引用旧 API，运行时才暴露——手动套件不在 CI 内）。
- Docs 生成页 input.md 的 options 描述有 `{@link}` 渲染截断尾巴（源自 mod javadoc，builder 在禁写范围）。
