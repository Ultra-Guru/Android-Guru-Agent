# Spec Canon — 口径单一真源治理规则

> 规格收口：**让数字有唯一出处，让漂移在 CI 里当场红灯**。
> 背景见《核查报告与新方案》（2026-11-28）：同一份 README 里 `230+` 与
> `238` 并存、README `v1.5.59` 与 `.changelog/released/` 实际 `v1.5.9x`
> 相差 34+ 个版本位、About 描述 `109 tools`、workflow 写 18 实际 19 个
> 文件（`gate0.yml` 漏表即人工同步必然漏项的实证）。任何写死在
> README / 徽章 URL / About 里的数字，从落笔那一刻起就开始漂移——
> 治标做法（改对一次）只能保证当天正确。

## 1. 架构

```
                ┌──────────────────────────────┐
                │ .spec/spec_canon.json        │  唯一真源（人工评审后才改）
                │ 228 / 77 / 48 / SDK / 描述  │
                └──────────────┬───────────────┘
    ┌─────────────────────────┼─────────────────────────┐
    ▼                         ▼                         ▼
.changelog/released/    .github/workflows/        GitHub About（API 只读）
 max(semver) → v1.5.9x   count → 19               description 校验
    └─────────────────────────┼─────────────────────────┘
                              ▼
              scripts/check_spec_canon.py
              · 违禁硬编码字面量扫描（230+ / 230%2B）
              · 版本槽 / workflow 计数 / 工具数分项求和
              · SDK 不变式 / About 一致性（C15）
                              ▼
          quality-gate.yml「spec-canon 口径门禁」步骤
          push / PR 命中即校验，红灯阻断合并
```

数字分两类，治理方式不同：

| 类别 | 例子 | 真源 | README 合规形态 |
|------|------|------|----------------|
| **可推导** | 发布线版本、workflow 计数 | `.changelog/released/` max(semver)、`.github/workflows/*.yml` 计数 | `{{LATEST_RELEASE}}` / `{{WORKFLOW_COUNT}}` 占位符，或恰好相等的字面值；**过期字面值即红灯** |
| **需评审** | 静态注册工具数、CORE 数、规划可见数、browser 族数、别名数、targetSdk/compileSdk、About 文案 | `.spec/spec_canon.json` | 等值复述；**改数必须先改 canon（走 PR 评审）** |

## 2. 语义名（禁止裸写数字）

| 语义名 | 值 | 含义 |
|--------|-----|------|
| `static_tool_count` | 228 | 静态注册总数，含 4 个兼容别名，不含动态注册 |
| `core_tool_count` | 77 | 常驻 CORE 工具 |
| `planner_visible_tool_count` | 48 | 规划提示词工具清单条数预算（ToolRequestBudget.MAX_TOOLS），**不是**静态注册总数 |
| `browser_tool_count` | 41 | 浏览器工具族 |
| `compat_alias_count` | 4 | 旧工具 id 兼容别名（注册但不下发） |

- `48` 与 `228` 是**两个不同的量**：前者是规划提示词的条数预算（#826/#957
  收敛后与请求侧同口径），后者是静态注册总数；#589 删除 10 个旧工具类
  后 static_tool_count 恰降到 228，与旧 planner 快照值撞号，C14 拒绝相等，
  故 planner 改锚代码真源 MAX_TOOLS=48。引用时必须带语义名，禁止裸写。
- 测试用例数（372 → 5,434 之类）属于时间漂移快照，不进 canon：README
  只需同一时刻自洽，不锁历史数字。

## 3. 校验入口

```bash
# 校验（quality-gate.yml 已接；本地同款）
python3 scripts/check_spec_canon.py --root . --canon .spec/spec_canon.json

# 机械同步 README（违禁字面量 / 版本槽 / workflow 计数 / 源码基线）
python3 scripts/check_spec_canon.py --sync            # 版本槽写实际值
python3 scripts/check_spec_canon.py --sync --placeholder  # 版本槽写占位符

# 迁移期 About 描述漂移只告警（P0，跑一周后移除）
python3 scripts/check_spec_canon.py --warn-description \
  --description-file /tmp/repo_description.txt
```

15 项检查（C01–C14 常驻 + C15 About 可选）见脚本头注释。验收用例
（AC-01…AC-07）对照《核查报告与新方案》§5.4。

## 4. 发版流水线自动渲染（AC-04 的另一半）

`release.yml`「消费 changelog 片段」步骤在归档片段的同一提交里，把
README 的发布线槽位渲染为本版 tag：

```
发布线已滚动至 **{{LATEST_RELEASE}}**   →（发版消费片段时）→  发布线已滚动至 **v1.5.96**
```

- 渲染是 **best-effort**：失败绝不阻断发布（发布列车绝不断）；漂移由
  下个 PR 的 spec-canon 门禁红灯兜底（`--sync` 一键修复）。
- 渲染只在本版产生了 `.changelog/released/<tag>/` 目录时发生——canon
  的「发布线真源」就是该目录的 max(semver)，二者天然一致。

## 5. 变更纪律

1. **改口径先改 canon**：数字的语义与值都在 `.spec/spec_canon.json`，
   改它必须走 PR 评审（canon 改动本身就会被 spec-canon 门禁全量复核）。
2. **新增 workflow**：必须同 PR 补 README CI/CD 表格行 + 三处计数位点
   （`--sync` 或手改），否则 C09/C10 红灯。
3. **改 targetSdk（28）**：这是架构约束不是口径问题——PRoot guest 的
   `exec()` 依赖 `app_data_file` 执行权，`targetSdk ≥ 29` 落
   `untrusted_app` 域（Android 10 起 W^X 禁 exec → Ubuntu rootfs 必死，
   Termux 同因钉 28）。C11 红灯时会附这段说明。
4. **About 描述**：CI 只读校验（C15），绝不自动改写；一次性对齐用
   `gh api -X PATCH repos/Ultra-Guru/Android-Guru-Agent -f description="… 228 tools …"`。
5. **工具全景表**是 `static_tool_count` 的推导真源：分项相加必须等于
   合计等于 canon（C05 双向锁）。

## 6. 迁移路线（P0 → P1 → P2）

- **P0（本 PR）**：交付三件套（canon / check 脚本 / 门禁步骤）+ README
  首次同步 12 处 + gate0 补表 + About 一次性 PATCH；门禁带
  `--warn-description` 跑一周防误伤。
- **P1（一周内）**：去掉 `--warn-description`；发版渲染链路跑稳。
- **P2（第二阶段）**：spec 三件套（requirements / design / tasks）与
  canon 语义名对齐，架构决策（如 targetSdk 28）补 ADR。
