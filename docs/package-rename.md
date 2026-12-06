# 包名整体更换：com.apex.agent → com.arox.agent（2026-12）

> 用户指令：「软件整体的包名全部更换，因为仓库名字也换了」（仓库
> Android-Guru-Agent → Aroxagent）。本文说明更换范围、刻意不动的部分、以及
> **对已安装用户的影响**（合入前必须知情）。

## 一、换了什么

| 对象 | 之前 | 现在 | 文件数 |
| --- | --- | --- | --- |
| 应用包名 `applicationId` / `namespace` | `com.apex.agent` | `com.arox.agent` | `app/build.gradle.kts` |
| 插件 APK 包名 | `com.apex.agent.plugin.workflow` 等 | `com.arox.agent.plugin.workflow` 等 | `plugins/`、`playground/` |
| Kotlin 包声明与目录 | `com.apex.agent.*` | `com.arox.agent.*` | 1865 个文件迁移目录，1946 个文件替换内容 |
| 跨 APK 契约常量 | `com.apex.agent.plugin.PLUGIN` 等 action / extra | `com.arox.agent.plugin.PLUGIN` 等 | `PluginContract.kt`、清单、`MainActivity`、`ApexCoreService` |
| AIDL | `package com.apex.agent...` + 目录 | `com.arox.agent...` | 终端服务 / 插件 SDK 共 4 个 |
| JNI 导出符号 | `Java_com_apex_agent_...` | `Java_com_arox_agent_...` | 61 处（`vt-native` / `jni_bridge` / `code_native`）+ 契约测试 |
| 布局里的自定义 View FQN | `com.apex.agent.browser.NeonRingView` | `com.arox.agent.browser.NeonRingView` | `view_cyber_neon_ball.xml` |
| 根工程名 | `apex-agent` | `aroxagent` | `settings.gradle.kts` |
| CI / 脚本里的 FQN 与路径 | `com.apex.agent...` / `com/apex/agent/...` | 同步替换 | workflows、`scripts/`、docs |

纯机械替换（`rename_package.sh` 流程：路径含 `com/apex/agent` 的文件 `git mv`
→ 全仓替换三种子串 → 残留核对），全部静态门禁通过：文件预算 / 注释完整性 /
括号平衡 / i18n 镜像 / 工具 id 唯一性（212 个）/ intents / spec 口径 / workflow
YAML / 反模式 / 测试纪律。

## 二、刻意不动

- **兄弟库的 Maven 坐标**：`com.apex.browser` / `com.apex.workspace` /
  `com.apex.standardkit` / `com.apex.loomkit` / `com.apex.courierkit` /
  `com.apex.memkit` —— 它们属于六个独立仓库（apex-kit-*），改坐标要在各库仓库
  发版并同步锁文件（`gradle/*-kit.lock`）与 `sync-*-kit.yml`，不在本次范围。
  六个库的源码里没有任何 `com.apex.agent` 引用（GitHub code search 核实），所以
  它们不需要为本仓库改名而改动。
- **类名**：`ApexAgentEngine`、`ApexApp`、`ApexAccessibilityService` 等保持原名
  （只换包名）。
- **应用显示名** `app_name = "Apex Agent"`、AccessibilityService 的显示名：
  用户可见的品牌文案，未在指令范围内；要换是一行资源改动。
- `.changelog/released/`（历史归档）、`promo/`（宣传物料）、`vendor/backdrop`
  （第三方包名 `com.kyant.backdrop`）、`ComposeFoundry`（独立工程）。

## 三、对已安装用户的影响（合入前必读）

`applicationId` 是 Android 的应用身份。从 `com.apex.agent` 变成 `com.arox.agent`
之后，系统会把新版本当作**另一个应用**：

1. **不能覆盖升级**：老版本（`com.apex.agent`）不会被更新，新版本并排安装；
   应用内更新链（`patches.json` / VCDIFF）以已安装包名为目标，对老安装失效。
2. **数据不迁移**：Ubuntu rootfs（可达数 GB）、工作区、保险库、记忆库、偏好
   都在 `/data/data/com.apex.agent/` 下，新包名无权读取（两版没有
   `sharedUserId`）。用户需要在新应用里重新初始化环境。
3. **需要重新授权**：无障碍服务组件名随包名变化（需在系统设置里重新开启）、
   Shizuku 授权按包名发放（需重新允许）、悬浮窗 / 通知等运行时权限重新申请。
4. **已安装的插件 APK** 通过新的 action 字符串发现；用旧 action 字符串编译的
   第三方插件需要重新编译（本仓内置的 workflow 插件已同步）。

**如果这次只想换代码包名、保留应用身份**：把 `app/build.gradle.kts` 里的
`applicationId` 改回 `"com.apex.agent"`（`namespace` 保持 `com.arox.agent`
即可——两者本就允许不同），上面四条影响全部消失；插件 APK 的 applicationId
同理。这一行 revert 不影响其它任何改动。

建议的发布方式：作为**新应用首发**（主版本号抬升），老版本保留一个「迁移到
新版本」的说明页；后续若要做数据迁移，可在老版本里加「导出到公共目录」、在
新版本里加「从公共目录导入」。
