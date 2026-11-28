<!-- pr: spec-canon-single-source -->

- 口径单一真源（Spec Canon）落地：新增 `.spec/spec_canon.json`（238 / 77 / 228 / 41 / 14 / SDK 不变式的唯一出处）与 `scripts/check_spec_canon.py`（15 项检查，quality-gate 门禁执行）—— README / 徽章 / changelog / GitHub About 的口径漂移从「靠人肉同步必漏项」变成「CI 当场红灯」
- README 首次同步 12 处机械替换：工具数 230+ → 238（正文 7 处 + 徽章 URL / alt）、发布线 v1.5.59 → `{{LATEST_RELEASE}}` 槽位、workflow 计数 18 → 19（3 处）、gate0.yml 补进 CI/CD 表格——历史片段与 changelog 的 228 补语义名标注（规划可见数 ≠ 静态注册总数）
- 发版流水线在消费 changelog 片段的同一提交里渲染 README「发布线」槽位为本版 tag——版本口径从此由发版流程自动同步（best-effort，渲染失败由下个 PR 的 spec-canon 门禁红灯兜底）
- GitHub About 描述一次性对齐（109 → 238 tools；CI 只读校验 C15，迁移期 `--warn-description` 只告警）
