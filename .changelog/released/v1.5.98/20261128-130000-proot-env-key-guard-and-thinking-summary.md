<!-- pr: proot-env-key-guard-and-thinking-summary -->

- PRoot 沙箱环境变量键守卫统一：`PRootEnvTrampoline` 新增 `isLegalKey` 单一事实源；MCP 沙箱启动器对配置里不合 trampoline 语法的键（含 `-`/`.` 等）以 `McpException` 显式失败——旧实现放行后由内部 `require` 抛 `IllegalArgumentException` 穿透异常契约，配置错误被当成内部错误上报。
- TerminalExec Ubuntu 通道请求 env 键/值双守卫：键不合 trampoline 语法与值含换行/NUL 一致走诚实过滤并 WARN 留痕（旧实现只过滤值，非法键会以未捕获异常炸掉 spawn）。
- 内置顺序思考 MCP 收束语义：完成消息的步数改用思考链实际条数（`ThoughtChain.size`）——`totalThoughts` 是模型计划且允许中途调整，旧实现以最后一次声明的总步数收束会出现「共 5 步」却列出 3 条的自相矛盾摘要并写进对话上下文。
