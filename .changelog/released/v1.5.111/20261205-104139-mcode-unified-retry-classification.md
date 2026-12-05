<!-- pr: mcode-unified-retry-classification -->

- FailureClassifier 结构化错误码优先（Spec 2.2 B2：失败分解唯一输入 = 统一错误表）：`ToolResult.render` 的 `Error: <slug>:` 前缀命中已知 ToolErrorCode 即经 ErrorTaxonomy 归并到 CauseCode 后确定性分类；启发式词表降为兜底 —— 工具说 `not found` 是确定性失败，自由文本里的 "host not found" 仍可能是瞬时 DNS
- `timeout` slug 直接给 TIMEOUT 类（保留重试阶梯 extraTimeoutRetries 语义）；`cancelled` → FATAL（取消绝不重放）；`sandbox_violation` → PERMISSION（比旧的 FATAL 兜底更准确）
- `ReasonCodeBridge.toFailureClass` 按重试语义重排：PERCEPTION / BUDGET 归 FATAL（重新接地与预算耗尽都不是重放同一调用能解决的）
- 新增 `FailureClassifierStructuredCodeTest`（6 项）：slug 提取、结构化优先于启发式、timeout flag 仍最高、未知前缀落回启发式、限流守卫不受影响、ToolErrorCode 全量巡检（除 TIMEOUT 外无任何结构化码触发盲重试）
