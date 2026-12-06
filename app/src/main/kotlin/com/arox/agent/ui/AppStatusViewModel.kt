package com.arox.agent.ui

import androidx.lifecycle.ViewModel
import com.arox.agent.github.GithubTokenManager
import com.arox.agent.net.NetworkMonitor
import com.arox.agent.ui.screen.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/**
 * 全局状态数据源（ApexRoot / ApexDrawerContent 消费）。
 *
 * Agent 聊天屏移除后，原先由 AgentChatViewModel 兼职承载的全局状态
 * （网络监测 / 设置快照 / GitHub token 算）由本轻量 VM 承载：
 * - 离线横幅（ApexRoot）← [networkMonitor]；
 * - 启动更新检查与 Changelog 门控（ApexRoot）← [settingsRepository]；
 * - 抽屉 GitHub 连接状态徽标（ApexDrawerContent）← [githubTokenManager]；
 * - 重看新手引导（关于页入口，Onboarding v3）→ [replayOnboarding]（写设置仓库）。
 *
 * 纯透传（三个 @Inject 单例），无 init 协程、无自有状态。
 */
@HiltViewModel
class AppStatusViewModel @Inject constructor(
    /** 网络状态源（离线横幅）。 */
    val networkMonitor: NetworkMonitor,
    /** GitHub token 管理器（抽屉连接徽标 / 默认仓库）。 */
    val githubTokenManager: GithubTokenManager,
    /** 设置仓库（agentSettings 快照：autoUpdateCheck 等全局开关）。 */
    val settingsRepository: SettingsRepository,
) : ViewModel() {

    /**
     * 重看新手引导（关于页「重新查看新手引导」入口，Onboarding v3）。
     *
     * 回滚完成标记与版本（onboardingCompleted = false / onboardingVersion = 0）：
     * MainActivity 门控监听同一 StateFlow，下一帧即从主界面切回引导页；走完
     * 引导后 onFinished 重新落 onboardingCompleted = true + 当前版本，主界面
     * 随之恢复。引导每页都可跳过，不改动任何其他设置。
     */
    fun replayOnboarding() {
        settingsRepository.updateAgentSettings {
            copy(onboardingCompleted = false, onboardingVersion = 0)
        }
    }
}
