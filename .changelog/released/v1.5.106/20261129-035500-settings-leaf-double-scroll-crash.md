<!-- pr: settings-leaf-double-scroll -->

- 修复设置页闪退（crash-1795883379953）：模型与连接 / 通知 / 记忆 / 更新 四个叶子页被套了两层 `Column(verticalScroll)`，外层把 `maxHeight = Infinity` 传给内层，Compose 在 `ScrollNode.measure(Scroll.kt:440)` 抛 `IllegalStateException` 崩掉整屏
- 设置路由层不再二次包裹自带滚动容器的页面（`NotificationsPage` / `MemoryCaptureSection` / `UpdatePage` 直接挂载），一个区域只保留一个滚动源
- `SettingsLeafColumn` 增加嵌套兜底：检测到已在叶子滚动容器内时降级为普通列（保留 12dp 分组间距），同类误用不再整屏崩溃
