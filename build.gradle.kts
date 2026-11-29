plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    // #266：根项目钉住插件类路径（NIA 同款纪律）—— 所有子项目构建脚本
    // 共享同一插件版本，防传递依赖版本漂移。
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.ksp) apply false
}

// ── 依赖锁定全模块闭环（#791）────────────────────────────────────────────
//
// 现状修复：原先 lockAllConfigurations 仅 :app 启用且锁文件从未入库 ——
// 注释宣称的「防 JitPack/EasyFloat 解析漂移」在 PR 验证链路并未被防住。
// 现全模块启用；锁文件经 CI（ci.yml app-compile 的 --write-locks 调用 +
// dependency-lockfiles 工件）生成后提交入库，入库即 strict 强制：
//   - 解析与锁文件不一致 → 构建直接红（这正是要的强制力）；
//   - 依赖升级 / kit 锁 bump 引入新传递依赖 → 重跑 app-compile 取新锁
//     文件（dependency-lockfiles 工件）随同一 PR 提交；
//   - 本地等价命令：./gradlew :app:assembleDebug --write-locks
// （composite build 的 kit 子项目不属本构建，由各自仓库管理。）
allprojects {
    dependencyLocking {
        lockAllConfigurations()
    }
}
