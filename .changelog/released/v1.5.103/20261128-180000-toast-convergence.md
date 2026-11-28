<!-- pr: toast-convergence -->

- 反馈通道收敛闭环（#780）：组合内 10 处裸 Toast.makeText 迁移统一 Snackbar 通道（LocalFeedbackController）—— 单模型提示 / MCP token 复制 / 更新下载开始与失败 / 关于页彩蛋 / 无浏览器提示（AboutScreen 与 ChangelogDialog 的 openUrl/openInBrowser 加可选 feedback 参数，孤立复用回退 Toast 不静默）/ APK 安装启动 / 上下文复制 / 长任务导出失败（走 VM 层 showError，顺带消化两处硬编码文案）
- 非组合宿主保留 Toast 的三个合法例外（注释说明）：FileOpener（静态 util 无组合宿主）、CyberNeonBallManager（悬浮球非 Compose 树）、ChangelogDialog openInBrowser 未传 feedback 的回退分支
