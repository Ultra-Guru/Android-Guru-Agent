<!-- pr: stream-and-plan-reasoning-fallback -->

- 流式收尾容错（流水式输出）：`[DONE]` 哨兵按 trim 后比对——部分网关发 `"data: [DONE] "`（尾随空格）时旧实现逐字节比对失败被当 JSON 解析失败丢帧，只用 `[DONE]` 收尾不发 `finish_reason` 的网关会被收尾守卫误报「SSE 流意外终止」（整轮完整回答被标为断流错误）。
- SSE 分帧规范补齐：流首 UTF-8 BOM 剥离（不剥则第一个事件整帧静默丢失）+ 无冒号裸 `data` 字段按空值 data 行处理（旧实现当未知行丢弃）。
- 流式末帧正文兜底门控改用 delta 正文（baseText）判定：delta 只带搜索引用、正文挂在末帧 message 的网关形态下，旧门控因 content 已拼入引用而非空而跳过兜底导致正文永久丢失；兜底补正文时保留引用尾巴。
- PLAN 模式 reasoning-only 兜底（EngineReasoningFallback 同族）：思考型模型把计划/反思整体写进 reasoning_content、正文恒空时，旧实现计划解析退化为单步 fallback、反思丢失、思考卡空壳——现以思考通道文本兜底，思考 chunk 流式透传（与 BUILD 循环「只有思考没有回答」修复同一根因的 PLAN 残留通道）。
- 思考信号分析器否定窗口修复：否定线索与风险词共用字的形态（「别删除」——线索「别删」重叠命中「删除」）旧窗口永远差一个字符导致抑制失效被误计分；窗口末端纳入命中词首字符。
- 文档与实现同步：AUTO 选档器评分表补齐 SPE-01 风险分层（强/弱/语境）与多步指示词实际词表；ThinkingModeController 移除已删除的 SPEC 档引用；PRoot MCP 启动器澄清 PROOT_TMP_DIR 容错边界（只补已声明键的目录）。
