# 00 · 源码对齐表（M0）—— 集群 V3 方案 vs 仓内现实

> 状态：已完成（feat/cluster-v3）。
> 依据：《Agent集群最终方案（V3 终版）》§22.1 待仓库源码核验清单。
> 结论回写规则：本表为唯一对齐记录；方案中标注【待仓库源码核验】的条目以本表为准，冲突时以仓内现实为准并同步修订实现。

## 1. 对齐结论总表

| 方案条目 | 仓内现实（已核验） | 实施裁决 |
|---|---|---|
| 真实包名 | 根包 `com.apex.agent`；core 层 `com.apex.agent.core.{engine,tools,llm,code}`；platform 层 `com.apex.agent.platform.*` | 集群域统一 `com.apex.agent.core.cluster.*`；feature 层 `com.apex.agent.feature.cluster`；方案建议的 `com.apex.cluster.slash` 修正为 `com.apex.agent.core.cluster.slash` |
| 模块形态 | 无 build-logic / 无 convention plugin；每个模块独立 build.gradle.kts；core 全部纯 JVM（kotlin.jvm + serialization），Hilt 只在 Android 层 | 9 个新模块沿用「独立 build.gradle.kts」模式；core 保持纯 JVM + 手工构造注入；feature:cluster 为 Android library（Compose + Hilt） |
| DI 风格 | Hilt 2.58（KSP2），`app/di` 聚合，platform 模块自带 Module | `feature/cluster` 自带 Hilt Module；app 侧新增 `ClusterAggregationModule` 只做聚合 |
| 工具目录 | `AgentTool` / `StructuredAgentTool` / `BaseTool`；`DefaultToolRegistry.register`；CORE 无静态清单（ToolModule 命令式注册）；`ToolIdAliases` 兼容层 + `ToolTierPolicy.LEGACY_ALIAS_IDS` 不进提示词 | 集群 58 工具走 `ClusterToolRegistry`（数据驱动 spec → 通用 handler），PascalCase ID，旧点号 ID 经 `LegacyClusterToolIdAlias` 映射且 `deprecated=true` 不进 CORE |
| 工具 ID 门禁 | `scripts/check_tool_ids.py` 扫描固定 SOURCE_ROOTS，无正则门禁 | `core/cluster-tools` 加入 SOURCE_ROOTS；另加 Kotlin 侧 `ToolIdPascalCaseUniqueTest`（唯一性 + `^[A-Z][A-Za-z0-9]*$` + ticker 模板 + 审计声明齐全） |
| 思考逻辑真实符号 | `com.apex.agent.core.engine.ThinkingLevel`、`...engine.thinking.AdaptiveThinkingSelector`、`...code.thinking.CodeThinkingLevel`、`...code.standard.StandardLogicMode`（DEEP_DIVE/STANDARD/LOOM/COURIER） | 上述 FQN 全量写入 `ForbidClusterCognitionReuse` 禁用符号表（CI import 扫描 0 命中） |
| Room / DataStore | 均在 version catalog 声明（room 2.8.5）但全仓零使用；实际持久化为 kotlinx-serialization JSON + SharedPreferences，纪律是「tmp + renameTo 原子写」 | `cluster.db` 以 JSONL 事件日志 + 原子 JSON 快照实现（`ClusterSchemaVersion = 2`，持久化视图与方案表 12 一一对应）；`RoomClusterStore` 升级位保留在 `ClusterEventLog` 端口之后。理由：core 层必须保持纯 JVM 可测（CI mirror-compile 纪律），且仓内无 Room 先例可对齐 |
| cluster_settings 存储 | 无 DataStore；设置用 SharedPreferences + JSON | 独立 JSON 文件 `cluster/cluster_settings.json`（schemaVersion 1，整分区原子替换），不与 Coding 的 SharedPreferences 共享文件 |
| tmux 多会话 | `platform/terminal` 已有 `TmuxSessionManager`（`tmux ls` 为真源）+ `TmuxSessionStore`（JSON 原子写）+ 6 个 Tmux 工具；PR #927 已合入 | 集群不新造 tmux 层：`WorkspaceLease` 端口对接 `TmuxSessionManager` 语义（session 名 `guru-{task8}-{slot8}`），cognition/engine 只见 `WorkspaceLease` 抽象 |
| SSH/SFTP | `RemoteSshFilesystem`（SSHJ，host key 严格校验）+ `TerminalSshFsTool`（13 动作） | `ClusterSyncRemoteArtifact` / `ClusterRunRemoteCommand` 复用该文件系统语义；默认 `dryRun=true`，host key 固定校验 |
| MCP Host token | `McpHostConfig.generateToken()`（SecureRandom 32 字符）+ `McpHostServer.authorized` 用 `MessageDigest.isEqual` 常时比较 + fail-closed；加密存 EncryptedSharedPreferences | 集群服务端 token 管线复用该实现路径（本 PR 不开网络端点，端口预留） |
| 导航 | 无 NavHost；`ApexRoot` 手写 drawer + `NavigationBackStack`；全部页面在 `:app` 的 `ui/screen/*` | 集群入口走 `DrawerDestination.Cluster`（route `cluster`），页面在 `:feature:cluster`，deep link 预留 `apex://cluster` |
| 测试 | JUnit4 + coroutines-test，无 mock 框架，手写 fake，假钟注入 | 全部沿用；集群测试不加新依赖 |
| CI 触发 | `ci.yml`：push main + PR（main 与 feat/**）；`changelog-gate.yml` 强制 `.changelog/unreleased` 片段；app-compile 单条 gradle 命令跑固定测试任务清单 | ci.yml 增加集群模块测试任务；新增 `cluster-architecture.yml`（import 扫描 + 工具 ID 门禁 + 模块测试）；随 PR 提交 changelog 片段 |
| 文件预算 | main ≤1200 行 / test ≤1600 行；禁 printStackTrace / 空 catch / 裸 collectAsState / javaClass.getMethod | 集群代码按职责缝拆文件；Compose 侧统一 `collectAsStateWithLifecycle` |
| targetSdk | 钉死 28（PRoot W^X 红线） | 集群不触碰 targetSdk；ML Kit/ADK 类依赖走动态探测，绝不提升 targetSdk |
| Compose 版本 | BOM 2026.02.00 / Compose 1.10.3 | `basicMarquee` 在 foundation 1.10 稳定可用；卡片/标签用 vendored backdrop 材质（单层 layerBackdrop，blur 12dp） |

## 2. 方案修订记录（以仓内现实为准）

1. **持久化技术选型**：Room → JSONL 事件日志 + 原子 JSON 快照（端口不变）。`ClusterSchemaVersion = 2`，v1 数据读取时包装升级（与方案 §5.8 的 v1→v2 包装语义一致）。
2. **包名**：`com.apex.cluster.slash` → `com.apex.agent.core.cluster.slash`。
3. **模块增补**：方案 9 模块之外增 `core/cluster-tools`（58 工具的 spec 表 + 通用 handler + ticker 文案映射），原因是工具目录 `check_tool_ids.py` 按源码根扫描，独立模块使门禁精确。
4. **设置分区 7**（运行与调度）：按方案附录 E 由 §13.5/§13.12 拆出独立注册表条目实现（队列策略/FGS/唤醒锁/后台限制/通知/续跑策略）。
5. **ADK**：`:core:runtime-adk` 不引入 `com.google.adk:agents` 编译期坐标（本环境仓库白名单无法保证解析），以 `ReflectionBackend + probe` 动态加载实现，不可用即回退 GURU；模块默认不启用（`advanced.adkEnabled=false`）。
6. **A2A 服务端**：v1 默认不暴露网络端点（方案 §9.4 结论），本 PR 交付设置分区与合规字段 + fail-closed token 管线测试，`:server:cluster-a2a` 待书面批准后上线。

## 3. 已核验的上游可复用面（只读引用，不复制）

- 状态语义：`CREATED → PLANNING → AWAITING_CONFIRM → RUNNING → COMPLETED`，分支 `PAUSED → RUNNING`、`ASKING_USER → RUNNING`、拒绝 → `CANCELLED`、`FAILED →（恢复规划）→ RUNNING`。集群态机组合该语义（每 slot 一个 TaskHandle 语义句柄），集群独有态 `VERIFYING / DRAINING / SYNTHESIZING` 不回写上游枚举。
- 压缩水位三级（工具输出截断 → 滑动窗口 → LLM 摘要）与长任务检查点：集群直接组合使用。
- `FailureClassifier` 语义（网络/限流/模型拒绝/工具错误/编译错误/证据缺失/审计缺失）：集群以 `FailureClass` 枚举对齐，恢复动作集群化（同 slot 退避重试 ≤2、换 fallback profile、工具幂等重放、证据缺失禁合成、审计失败 BLOCKED_AUDIT）。
