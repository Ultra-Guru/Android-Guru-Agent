---
title: Compose 嵌套滚动约束防线审计 —— 现存代码零违规
severity: none
category: ui
---

## 背景

`java.lang.IllegalStateException: Vertically scrollable component was measured with an infinity maximum height constraints` 是 Compose 的运行时约束检查崩溃：垂直滚动容器（LazyColumn/LazyVerticalGrid）在高度未约束的父布局（典型：另一个 `Column(verticalScroll)` 内，或 `wrapContentSize(unbounded=true)`）中被测量为无限最大高度。

## 审计结论（2026-11-28，main @ 964c02a）

全量排查 `verticalScroll` × `Lazy*` 共现的 6 个文件，**均无现存违规**：

- `CodeToolDetailSheet.kt`：`GrepDetailBody` 的 LazyColumn 已有 `heightIn(max = 480.dp)`；流式窗口位于 `heightIn(max = 480.dp)` 的 Box 内
- `CodeLongTaskSheet.kt`：`CheckpointTimeline` / `CopyOptionsDialog` 滚动区为叶子文本内容，无 Lazy 嵌套
- `UbuntuEnvironmentScreen.kt`：`LogPane` 为独立滚动叶子；主 LazyColumn 无滚动父容器
- `MarketDialogs.kt`：表单滚动区为表单叶子；两个 LazyColumn 均在 Dialog 直属作用域
- `StorageScreen.kt` / `TerminalView.kt`：仅单一滚动域

仓库中亦无 `wrapContentSize(unbounded = true)` 使用点。

## 防线清单（回归守护）

1. 永不在垂直滚动的父布局中直接嵌套另一个垂直滚动的子布局；头部内容作为 `item()` 放入 Lazy 作用域
2. 非滚动父容器内的可滚动子组件必须给明确高度约束（`heightIn(max=...)` / `fillMaxHeight()` / `weight()`）
3. 不使用 `Modifier.wrapContentSize(unbounded = true)` 包裹垂直滚动组件
4. LinearLayout 中的 ComposeView 必须在滚动层次上给出确定高度（勿依赖 weight 语义）

新增 Lazy* 组件时按本清单自查；若出现该崩溃，优先按清单逐条定位。
