pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // NIA（android/nowinandroid）同款纪律：google() 只解析 Google 系 group，
        // 防止其它坐标误走 google() 拉到非预期构件，同时减少无谓元数据请求。
        // 本仓全部依赖核实过归属：androidx/com.android/com.google 走 google()，
        // 其余全在 mavenCentral，EasyFloat 独走 JitPack 白名单。
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        // 仅允许 EasyFloat 所在 group 走 JitPack，避免其它依赖误查 JitPack（按需构建不稳定源）
        exclusiveContent {
            forRepository {
                maven("https://jitpack.io")
            }
            filter {
                includeGroup("com.github.princekin-f")
            }
        }
    }
}

// NIA 同款前置检查：JDK 不满足直接给人话报错，而不是等 AGP 在配置中期
// 抛晦涩异常（本仓 JDK 17 起步，与 CI setup-java 对齐）。
check(JavaVersion.current().isCompatibleWith(JavaVersion.VERSION_17)) {
    "Android Guru Agent requires JDK 17+ (current: ${JavaVersion.current()}). " +
        "Set JAVA_HOME to a JDK 17+ installation. CI reference: .github/workflows (setup-java temurin 17)."
}

rootProject.name = "apex-agent"

// ── 浏览器库 composite build（拆库 E1 迁移期）─────────────────────────────
// apex-kit-browser 从本仓库抽出为独立库（com.apex.browser:{core,engine,chrome}）。
// 兄弟目录存在时自动接入 composite build：本地开发「改一处两边生效」；
// CI 由 workflow 把库检出为兄弟目录（ci.yml / apk.yml / release.yml 的
// sibling checkout 步骤）。目录不存在时跳过 —— 走远端 Maven 坐标（E3 稳定期
// GitHub Packages 发布后切换）。子目录兜底位供 consumer-check 等双仓布局复用。
val browserKitSibling = file("../apex-kit-browser")
val browserKitNested = file("apex-kit-browser")
when {
    browserKitSibling.isDirectory -> includeBuild(browserKitSibling)
    browserKitNested.isDirectory -> includeBuild(browserKitNested)
}

// ── 标准任务循环库 composite build（同款拆库模式）─────────────────────────
// apex-kit-standard 从本仓库抽出为独立库（com.apex.standardkit:standard-loop ——
// Coding「标准思考逻辑线」的循环内核：画像/权限门/压缩/子代理/并行工具/
// 续跑语义/MCP 指引）。兄弟目录存在时自动接入（本地开发改一处两边生效）；
// CI 由 workflow 按 gradle/standard-kit.lock 锁定版本检出（ci.yml / apk.yml /
// release.yml 的 pinned checkout 步骤）；目录不存在时跳过 —— 走远端
// Maven 坐标。子目录兜底位供库仓 consumer-check 双仓布局复用。
val standardKitSibling = file("../apex-kit-standard")
val standardKitNested = file("apex-kit-standard")
when {
    standardKitSibling.isDirectory -> includeBuild(standardKitSibling)
    standardKitNested.isDirectory -> includeBuild(standardKitNested)
}

// ── 织造循环库 composite build（同款拆库模式）───────────────────────────
// apex-kit-loom 从本仓库抽出为独立库（com.apex.loomkit:loom-weave ——
// Coding「织造思考逻辑线」的循环内核：in-band 标记协议/梭回合机/权限
// 三态门/子线程群/织造包/digest 压缩）。接线方式与 apex-kit-standard
// 完全同构：兄弟目录本地开发、嵌套目录 CI consumer-check 兜底、目录
// 不存在时走远端 Maven 坐标。库仓库：Ultra-Guru/apex-kit-loom（含独立
// CI + 宿主 consumer-check）。
val loomKitSibling = file("../apex-kit-loom")
val loomKitNested = file("apex-kit-loom")
when {
    loomKitSibling.isDirectory -> includeBuild(loomKitSibling)
    loomKitNested.isDirectory -> includeBuild(loomKitNested)
}

// ── 信使调度库 composite build（同款拆库模式）───────────────────────────
// apex-kit-courier 从本仓库抽出为独立库（com.apex.courierkit:courier-dispatch
// —— Coding「信使思考逻辑线」的循环内核：收发匣 steer/queue 投递/趟次步进
// 机/勘合门/档房卷宗压缩/示廊公告/下站前哨）。接线方式与 apex-kit-loom
// 完全同构：兄弟目录本地开发、嵌套目录 CI consumer-check 兜底、目录
// 不存在时走远端 Maven 坐标。库仓库：Ultra-Guru/apex-kit-courier（含独立
// CI + 宿主 consumer-check）。
val courierKitSibling = file("../apex-kit-courier")
val courierKitNested = file("apex-kit-courier")
when {
    courierKitSibling.isDirectory -> includeBuild(courierKitSibling)
    courierKitNested.isDirectory -> includeBuild(courierKitNested)
}

// ── 工作区浏览器库 composite build（拆库 E1 迁移期）───────────────────────
// apex-kit-workspace（com.apex.workspace:{core,explorer}）：Coding 模式
// 全屏工作区浏览器（文件树 / 多格式预览 / Git 面板 / 变更和产物 / 实时跟随）。
// 接线方式与 apex-kit-browser 完全同构：兄弟目录本地开发、嵌套目录 CI
// consumer-check 兜底、目录不存在时走远端 Maven 坐标。
// 库仓库：Ultra-Guru/apex-kit-workspace（含独立 CI + 宿主 consumer-check）。
val workspaceKitSibling = file("../apex-kit-workspace")
val workspaceKitNested = file("apex-kit-workspace")
when {
    workspaceKitSibling.isDirectory -> includeBuild(workspaceKitSibling)
    workspaceKitNested.isDirectory -> includeBuild(workspaceKitNested)
}

// ── 认知记忆库 composite build（同款拆库模式）─────────────────────────────
// apex-kit-memory 从本仓库抽出为独立库（com.apex.memkit:memory-core ——
// 统一旧 cs-mem（UI 轨迹/FSM 宏）与 builtin/memory（聊天记忆/知识图谱）
// 双轨记忆域：会话键控情景 / 差分摄取 / 入口指纹集合宏匹配 / 蒸馏纪律 /
// 能量衰减 / 拓扑别名 / 隔离防护）。接线方式与 apex-courier-kit 完全同构：
// 兄弟目录本地开发、嵌套目录 CI consumer-check 兜底、目录不存在时走远端
// Maven 坐标。库仓库：Ultra-Guru/apex-kit-memory（含独立 CI）。
val memoryKitSibling = file("../apex-kit-memory")
val memoryKitNested = file("apex-kit-memory")
when {
    memoryKitSibling.isDirectory -> includeBuild(memoryKitSibling)
    memoryKitNested.isDirectory -> includeBuild(memoryKitNested)
}

// 主APK
include(":app")

// Liquid Glass 底层引擎 —— vendored kyant0/AndroidLiquidGlass（上游 tag 1.0.0
// 血统 + 本仓 diag-20261011 热修 + PR #364 彩色 DefaultHighlight，Apache-2.0）。
// 工具链（Kotlin 2.3.21 / BOM 2026.02.00）已具备消费 Maven 线
// io.github.kyant0:backdrop 的能力，但上游 1.0.6 二进制不含 diag-20261011
// 两项 internal 级热修 —— 去 vendored 化在 PR #362 合并时显式回退，
// 详见 vendor/backdrop/README.md。
include(":vendor:backdrop")

// ══ 集群域（V3 终版 §4.2：9 模块，认知与编排物理隔离）════════════════════
// 集群思考逻辑不复用 agent 思考逻辑：cluster-cognition 实现专属八相循环；
// 全部 core 层模块纯 JVM（CI mirror-compile 纪律），DI 只在 feature/app 层聚合。
include(":core:cluster-model")          // ID/枚举/data class/错误/StreamEvent schema
include(":core:cluster-bus")            // mailbox/blackboard/artifact/checkpoint/事件日志
include(":core:cluster-verification")   // disjoint audit/本地门禁/证据包/串行合并
include(":core:cluster-cognition")      // 八相认知/策略选择/仲裁/停止条件（集群大脑）
include(":core:cluster-engine")         // 集群/子任务状态机/DAG/恢复/合并调度
include(":core:model-profile")          // Profile 解析/方言/Key 池/热切换/预算会计
include(":core:ondevice-runtime")       // 多后端推理/模型池/KV fork/温控降档
include(":core:runtime-adk")            // ADK 可选后端适配（条件，默认关）
include(":core:cluster-tools")          // 58 个集群专属工具（PascalCase + ticker 文案）
include(":feature:cluster")             // nav/ViewModel/流水 UI/卡片标签/细化设置

// 核心引擎（纯Kotlin JVM，零Android依赖）
include(":core:agent-engine")
include(":core:llm-adapter")
include(":core:tool-registry")
include(":core:logging")
include(":core:su")  // shared, side-effect-free su candidate registry for terminal + privilege

// Coding 模式（与 Agent 模式同级别）：编码工具集 + 编码引擎
include(":core:code-tools")
include(":core:code-engine")

// 标准任务循环文本加速核（C++17 JNI：token 估算 / 行级 diff / 模糊定位；
// 算法层 host 可测，JNI 桥 Android 平台——与 :terminal-native 同款接线）
include(":core:code-native")

// Android平台层
include(":platform:privilege")
include(":platform:terminal")
// 认知记忆宿主层（apex-kit-memory 的平台端口 / DI / 旧存储迁移 / WorkManager
// 维护调度 / 记忆召回工具 —— 取代旧 :platform:cs-mem）
include(":platform:memory-host")
include(":platform:code-workspace")
// 浏览器自动化大功能：browser_* 工具协议 + apex-kit-browser 库 DI 接线
include(":platform:browser-agent")

// 逆向 MCP Host（#173）：手机作为 MCP Server，PC 端 AI 经 streamable HTTP 控制手机
include(":platform:mcp-host")

// Terminal Runtime 2.0 — vendored VT100/ANSI emulator (ATR Phase 2)
include(":terminal-emulator")

// Terminal native hot path — vendored apex-native-vt C++17 VT engine (JNI)
// 上游：Ultra-Guru/apex-native-vt（129 项奇偶校验测试 + NDK CI）
include(":terminal-native")

// Terminal view — T88 Termux 级自定义 View 渲染层（Canvas 网格 / 滚动 / 选择 / IME）
// 依赖 :terminal-emulator 的纯数据模型（RenderCell/TerminalRenderSnapshot），不依赖 Compose
include(":terminal-view")


// 插件SDK
include(":plugin-sdk:plugin-api")
include(":plugin-sdk:plugin-host")

// 插件APK
include(":plugins:plugin-workflow")
