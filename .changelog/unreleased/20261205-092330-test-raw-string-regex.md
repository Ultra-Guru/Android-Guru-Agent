<!-- pr: test-raw-string-regex -->

- 修复 `ToolSystemV4CatalogTest > ref and defs are inlined with cycle cut` 的 CI 红灯：断言正则 `Regex(""""v":"""")` 的四引号 raw string 实际模式是 `"v":`（多吞一个尾引号），对 `"v":{` 永远计 0 —— sanitizer 输出本身正确（双引用各自展开 + 环切断），改用显式转义 `Regex("\"v\":")`
- 同款潜在坑一并消除：`RegexToolTest` 的 `"user":` 计数正则（因 user 值恒为字符串而碰巧通过）
- AGENTS.md Kotlin 陷阱清单追加第 6 条「四引号 raw string 吞引号」
