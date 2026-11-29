<!-- pr: issue-268-status-hex-sweep -->

- #268 语义状态色收编：反馈 SUCCESS/ERROR 容器入主题成对档（successContainer/onSuccessContainer 新入 ExtendedColors，error 复用 colorScheme.error/onError，深色白字改深字，对比度 3.7→5.9）；舰船浮层 11 枚状态 hex 换 StatusColors 语义档（成功/失败/超时/中性/运行中 primary）；市场能量条两处 10 枚分级色换语义档（健康绿/正常蓝/低能琥珀/危险红，≥8 结晶档对齐结晶徽章 tertiary 同族）；diff 新增行走 statusSuccess（与 REMOVE 的 error 成对同构）；胶囊 APPLIED 蓝换 statusInfo；Star 琥珀与烟花琥珀粒换 statusWarning
- 终端族例外成文：CodeTerminalPanel / CodeStreamingWindow / CodeToolDetailSheet / TerminalGlass 固定色阶（恒深终端底 + VT 风格亮变体）、语法配色板（CodeEditorPanel）、工具族识别色（CodeCapsule）、玻璃霜面固定色相（GlassStyle）、日志 FATAL 紫对 —— 均注明保留理由（非语义状态色）
