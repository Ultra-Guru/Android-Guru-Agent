#!/usr/bin/env python3
# ═══════════════════════════════════════════════════════════════════════════════
# check_spec_canon.py —— 口径单一真源（Spec Canon）校验 / 同步
#
# 背景与规格：《核查报告与新方案》§5 方案 A —— 让数字有唯一出处，让漂移在
# CI 里当场红灯。同一份 README 里 230+ 与 238 并存、README v1.5.59 与
# .changelog/released v1.5.9x 打架、About 描述 109 tools 三套口径，靠人肉
# 同步必然漏项（gate0.yml 没进表格即是实证）。本脚本把「真源」钉死：
#
#   • 可推导的数字（发布线版本 / workflow 计数）由脚本从仓库事实算出，
#     README 只接受 {{LATEST_RELEASE}} / {{WORKFLOW_COUNT}} 占位符或等值
#     字面量，硬编码过期即红灯；
#   • 需评审的数字（静态注册工具数 / CORE 数 / 规划可见数 / SDK 不变式）
#     锁进 .spec/spec_canon.json，改 canon 必须走 PR 评审；
#   • 违禁字面量（230+ / 230%2B 等旧口径写法）直接扫描，命中即红灯。
#
# 15 项检查（前 14 项常驻；第 15 项 About 描述仅在 --description-file 提供
# 时运行）：
#   C01 canon-schema               canon 可解析且语义结构齐备
#   C02 readme-tool-literals       README 违禁旧口径字面量扫描（230+ / 230%2B）
#   C03 readme-badge-tool-count    徽章 URL 与 alt 文本 = static_tool_count
#   C04 readme-tool-prose          正文锚定位点的工具数 = static_tool_count
#   C05 readme-tool-domain-sum     工具全景表分项求和 = 合计 = canon
#   C06 readme-core-tool-count     「N 个 CORE 常驻」= core_tool_count
#   C07 readme-latest-release      发布线槽位 = max(.changelog/released) 或占位符
#   C08 readme-source-baseline     源码基线 versionName/Code = gradle.properties 键值
#   C09 readme-workflow-count      三处 workflow 计数 = 实际 yml 文件数
#   C10 readme-workflow-coverage   每个 workflow 文件都进了 CI/CD 表格
#   C11 sdk-target-invariant       targetSdk = 28（PRoot exec() 依赖，动即红灯）
#   C12 sdk-compile-invariant      各模块 compileSdk = 36
#   C13 readme-no-bare-planner     README 不得裸写 planner_visible_tool_count
#   C14 canon-distinct-semantics   228 ≠ 238 等语义隔离（防「强行统一」制造新错）
#   C15 github-about-description   About 描述含 static_tool_count（--warn-description 降级告警）
#
# 用法：
#   校验（quality-gate.yml 已接）：
#     python3 scripts/check_spec_canon.py --root . --canon .spec/spec_canon.json
#   首次同步 README 机械数字（工具数 / 版本槽 / workflow 计数 / 源码基线）：
#     python3 scripts/check_spec_canon.py --root . --canon .spec/spec_canon.json --sync
#   迁移期 About 描述漂移只告警不红灯：
#     python3 scripts/check_spec_canon.py --warn-description --description-file /tmp/d.txt
#   版本槽写 {{LATEST_RELEASE}} 占位符而非实际值（发版流程 release.yml 会渲染）：
#     python3 scripts/check_spec_canon.py --sync --placeholder
#
# 纯标准库（Python 3.8+），零第三方依赖；退出码 0 = 通过 / 1 = 有违规 /
# 2 = 调用错误（绝不静默放行）。
# ═══════════════════════════════════════════════════════════════════════════════
import argparse
import json
import re
import sys
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):   # 中文输出在 Windows 控制台默认 GBK 会炸
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")

DEFAULT_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_CANON = Path(".spec") / "spec_canon.json"

PH_LATEST = "{{LATEST_RELEASE}}"
PH_WF = "{{WORKFLOW_COUNT}}"


class CheckResult:
    """单项检查的结果与证据。"""

    def __init__(self, cid, name):
        self.cid = cid
        self.name = name
        self.ok = True
        self.evidence = []      # 命中详情（行号等）
        self.message = ""       # 违规说明 / 通过说明

    def fail(self, message, evidence=None):
        self.ok = False
        self.message = message
        if evidence:
            self.evidence = list(evidence)

    def note(self, message):
        self.message = message


# ─────────────────────────── 小工具 ───────────────────────────

def read_lines(path):
    return path.read_text(encoding="utf-8").splitlines()


def line_of(lines, idx):
    return "L{}".format(idx + 1)


def find_all(pattern, lines, flags=0):
    """返回 [(行号0基, match)] 的全量扫描。"""
    rx = re.compile(pattern, flags)
    hits = []
    for i, line in enumerate(lines):
        for m in rx.finditer(line):
            hits.append((i, m))
    return hits


def latest_released(released_dir):
    """max(.changelog/released/vX.Y.Z) —— 发布线的唯一真源。"""
    tuples = _version_tuples(released_dir)
    if not tuples:
        return None, []
    best = max(tuples)
    return best[1], [v[1] for v in sorted(tuples)]


def _version_tuples(released_dir):
    if not released_dir.is_dir():
        return []
    out = []
    for child in released_dir.iterdir():
        if not child.is_dir():
            continue
        m = re.fullmatch(r"v(\d+)\.(\d+)\.(\d+)", child.name)
        if m:
            out.append(((int(m.group(1)), int(m.group(2)), int(m.group(3))), child.name))
    return out


def workflow_count(workflows_dir):
    if not workflows_dir.is_dir():
        return 0, []
    names = sorted(
        p.name for p in workflows_dir.iterdir()
        if p.is_file() and p.suffix in (".yml", ".yaml")
    )
    return len(names), names


def gradle_properties_versions(props_path):
    """gradle.properties 的 apexVersionName / apexVersionCode（版本号唯一出处，#792）。"""
    text = props_path.read_text(encoding="utf-8") if props_path.is_file() else ""
    name_m = re.search(r"^apexVersionName\s*=\s*(.+?)\s*$", text, re.MULTILINE)
    code_m = re.search(r"^apexVersionCode\s*=\s*(\d+)\s*$", text, re.MULTILINE)
    return (name_m.group(1) if name_m else None,
            int(code_m.group(1)) if code_m else None)


def expand_braces(text):
    """把 sync-{a,b,c}-kit.yml 这类模板展开成具体文件名（覆盖检查用）。"""
    m = re.search(r"\{([A-Za-z0-9_,\s\-]+)\}", text)
    if not m:
        return [text]
    alts = [a.strip() for a in m.group(1).split(",") if a.strip()]
    return [text[:m.start()] + a + text[m.end():] for a in alts]


# ─────────────────────────── 15 项检查 ───────────────────────────

def c01_canon_schema(canon, ctx):
    r = CheckResult("C01", "canon-schema")
    if not canon:
        r.fail("canon 文件缺失或不可解析：{}（真源不在，门禁必须红）".format(ctx.canon_path))
        return r
    numbers = canon.get("numbers", {})
    required = ["static_tool_count", "core_tool_count", "planner_visible_tool_count"]
    missing = [k for k in required if not isinstance(numbers.get(k), int)]
    inv = canon.get("invariants", {})
    if not isinstance(inv.get("target_sdk"), int) or not isinstance(inv.get("compile_sdk"), int):
        missing.append("invariants.target_sdk/compile_sdk")
    if missing:
        r.fail("canon 语义结构缺项：{}".format(", ".join(missing)))
        return r
    r.note("canon v{} 就绪：static={} core={} planner={}".format(
        canon.get("canon_version"), numbers["static_tool_count"],
        numbers["core_tool_count"], numbers["planner_visible_tool_count"]))
    return r


def c02_tool_literals(canon, readme_lines):
    r = CheckResult("C02", "readme-tool-literals")
    banned = canon.get("banned_readme_literals", []) if canon else ["230+", "230%2B"]
    hits = []
    for lit in banned:
        for i, line in enumerate(readme_lines):
            if lit in line:
                hits.append("{} 含 {}".format(line_of(readme_lines, i), lit))
    if hits:
        r.fail("README 存在违禁旧口径字面量（{}）—— 工具数唯一口径是 "
               "static_tool_count（canon），同步：--sync".format("、".join(banned)),
               hits)
    else:
        r.note("无违禁字面量（{}）".format("、".join(banned) or "无配置"))
    return r


def c03_badge(canon, readme_lines):
    r = CheckResult("C03", "readme-badge-tool-count")
    want = canon["numbers"]["static_tool_count"] if canon else None
    url_hits = find_all(r"badge/🧰_内置工具-([^\-\"]+)(?:-[0-9A-Fa-f]{6})?\"", readme_lines)
    alt_hits = find_all(r'alt="(\d+)\+?\s*Tools"', readme_lines)
    problems = []
    for i, m in url_hits:
        got = m.group(1)
        if got == PH_WF or got == str(want):
            continue
        problems.append("{} 徽章 URL 段 {} ≠ {}".format(line_of(readme_lines, i), got, want))
    for i, m in alt_hits:
        got = m.group(1)
        if got == str(want):
            continue
        problems.append("{} alt=\"{} Tools\" ≠ {} Tools".format(line_of(readme_lines, i), got, want))
    if problems:
        r.fail("徽章口径漂移 —— 徽章是 README 第一屏数字，必须与 canon 同步", problems)
    else:
        r.note("徽章 = {} Tools".format(want))
    return r


PROSE_PATTERNS = [
    # 只锁「静态注册总数」的锚定形态。工具族子数（浏览器 41 / Shrimp 16 / REA 207 /
    # 记忆 6）是合法独立口径，禁止被泛式「N 工具」误伤。
    ("正文「N 个静态注册工具」", r"(\d+)\+?\s*个静态注册工具"),
    ("导航「工具全景（N）」", r"工具全景（(\d+)\+?）"),
    ("标题「工具全景（N 个静态注册）」", r"工具全景（(\d+)\s*个静态注册）"),
    ("正文「N 个工具注册点」", r"(\d+)\+?\s*个工具注册点"),
    ("正文「N 个工具不挤爆」", r"(\d+)\+?\s*个工具不挤爆"),
    ("兼容矩阵「+ N 工具 +」", r"\+\s*(\d+)\+?\s*工具\s*\+"),
    ("对比表「**N 工具**」", r"\*\*(\d+)\+?\s*工具\*\*"),
    ("架构图「N 内置 +」", r"(\d+)\s*内置\s*\+"),
]


def c04_tool_prose(canon, readme_lines):
    r = CheckResult("C04", "readme-tool-prose")
    want = canon["numbers"]["static_tool_count"] if canon else None
    problems, stale = [], []
    for label, pat in PROSE_PATTERNS:
        for i, m in find_all(pat, readme_lines):
            got, raw = m.group(1), m.group(0)
            if re.search(r"\d\+", raw):
                stale.append("{} {}（230+ 旧写法）".format(line_of(readme_lines, i), label))
            elif got != str(want):
                problems.append("{} {} = {} ≠ {}".format(line_of(readme_lines, i), label, got, want))
    if problems or stale:
        r.fail("正文工具数口径漂移 —— 唯一口径 static_tool_count={}".format(want),
               problems + stale)
    else:
        found = sum(len(find_all(p[1], readme_lines)) for p in PROSE_PATTERNS)
        r.note("正文锚定位点 {} 处全部 = {}".format(found, want))
    return r


def c05_domain_sum(canon, readme_lines):
    r = CheckResult("C05", "readme-tool-domain-sum")
    want = canon["numbers"]["static_tool_count"] if canon else None
    rows, total_cell, header_idx, total_idx = [], None, None, None
    for i, line in enumerate(readme_lines):
        if re.match(r"^\|\s*能力域\s*\|\s*数量\s*\|", line):
            header_idx = i
        if header_idx is not None and "**合计**" in line:
            m = re.search(r"\*\*合计\*\*\s*\|\s*\*\*(\d+)\*\*", line)
            if m:
                total_cell, total_idx = int(m.group(1)), i
            break
    if header_idx is None or total_cell is None:
        r.fail("工具全景表结构未识别（能力域表头 / 合计行缺失）—— 表格是 "
               "static_tool_count 的推导来源，改表格结构必须同步 canon")
        return r
    for line in readme_lines[header_idx + 1:total_idx]:
        m = re.match(r"^\|[^|]+\|\s*(\d+)\s*\|", line)
        if m:
            rows.append((line, int(m.group(1))))
    domain_sum = sum(n for _, n in rows)
    problems = []
    if domain_sum != want:
        problems.append("分项求和 {} ≠ canon static_tool_count {}".format(domain_sum, want))
    if total_cell != want:
        problems.append("合计行 {} ≠ canon {}".format(total_cell, want))
    if canon:
        for key, label in (("browser_tool_count", "浏览器自动化"),
                            ("compat_alias_count", "兼容别名")):
            want_v = canon["numbers"].get(key)
            hit = [n for ln, n in rows if label in ln]
            if want_v is not None and hit and hit[0] != want_v:
                problems.append("「{}」分项 {} ≠ canon {}={}".format(label, hit[0], key, want_v))
    if problems:
        r.fail("工具全景表与 canon 不一致 —— 表格是推导真源，二选一改齐", problems)
    else:
        r.note("分项 {} 项求和 = 合计 = canon = {}".format(len(rows), want))
    return r


def c06_core_count(canon, readme_lines):
    r = CheckResult("C06", "readme-core-tool-count")
    want = canon["numbers"]["core_tool_count"] if canon else None
    hits = find_all(r"(\d+)\s*个\s*CORE\s*常驻", readme_lines)
    problems = ["{} CORE={} ≠ canon {}".format(line_of(readme_lines, i), m.group(1), want)
                for i, m in hits if m.group(1) != str(want)]
    if problems:
        r.fail("CORE 常驻数口径漂移 —— 唯一口径 core_tool_count={}".format(want), problems)
    else:
        r.note("CORE 常驻 = {}（{} 处）".format(want, len(hits)))
    return r


def c07_latest_release(canon, readme_lines, released_dir):
    r = CheckResult("C07", "readme-latest-release")
    latest, all_v = latest_released(released_dir)
    if latest is None:
        r.fail(".changelog/released/ 无版本目录 —— 发布线真源缺失")
        return r
    hits = find_all(r"发布线已滚动至\s*\*\*([^\*]+)\*\*", readme_lines)
    if not hits:
        r.fail("README 发布线槽位未找到 —— 槽位形态见 canon derived_slots.LATEST_RELEASE"
               "（发布线已滚动至 **{{LATEST_RELEASE}}**）；槽位被删除也属口径漂移")
        return r
    problems = []
    for i, m in hits:
        got = m.group(1).strip()
        if got == PH_LATEST:
            continue
        if got != latest:
            got_t = tuple(int(x) for x in got.lstrip("v").split(".")) \
                if re.fullmatch(r"v\d+\.\d+\.\d+", got) else None
            gap = (sum(1 for t, _ in _version_tuples(released_dir) if got_t and t > got_t)
                   if got_t else None)
            problems.append("{} README {} ≠ released 最大 {}{}".format(
                line_of(readme_lines, i), got, latest,
                "（差 {} 个版本位）".format(gap) if gap else ""))
    if problems:
        r.fail("发布线口径漂移 —— 真源是 .changelog/released/ 的 max(semver)={}".format(latest),
               problems)
    else:
        r.note("发布线槽位合规（resolved = {}；共 {} 个已发布版本）".format(latest, len(all_v)))
    return r


def c08_source_baseline(canon, readme_lines, root):
    r = CheckResult("C08", "readme-source-baseline")
    props = root / "gradle.properties"
    name_v, code_v = gradle_properties_versions(props)
    if name_v is None or code_v is None:
        r.fail("gradle.properties 的 apexVersionName/apexVersionCode 未识别 —— "
               "版本号单一事实源（#792）不可读，门禁必须红")
        return r
    hits = find_all(r"源码基线\s*`([0-9.]+)`\s*（versionCode\s*(\d+)）", readme_lines)
    if not hits:
        r.fail("README「版本口径」行的源码基线槽位未找到 —— 真源是 gradle.properties 的 "
               "apexVersionName/apexVersionCode（versionName {} / versionCode {}）".format(name_v, code_v))
        return r
    problems = []
    for i, m in hits:
        if m.group(1) != name_v or int(m.group(2)) != code_v:
            problems.append("{} 源码基线 {}（versionCode {}）≠ gradle.properties {}（{}）".format(
                line_of(readme_lines, i), m.group(1), m.group(2), name_v, code_v))
    if problems:
        r.fail("源码基线口径漂移 —— --sync 或手改对齐 gradle.properties 键值", problems)
    else:
        r.note("源码基线 = {} / versionCode {} 与 gradle.properties 一致".format(name_v, code_v))
    return r


WORKFLOW_SITES = [
    # 接受等值字面量与 {{WORKFLOW_COUNT}} 占位符两种合规形态（canon derived_slots）
    ("导航「CI/CD（N 流水线）」", r"CI/CD（([^）]+?)\s*流水线）"),
    ("标题「CI/CD 流水线（N 条 workflow）」", r"CI/CD 流水线（([^）]+?)\s*条 workflow）"),
    ("结构表「CI workflow | N 条」", r"\|\s*CI workflow\s*\|\s*([^|]+?)\s*条\s*\|"),
]


def _site_value_ok(got, actual):
    got = got.strip()
    if got == PH_WF:
        return True, got
    if got.isdigit():
        return int(got) == actual, got
    return False, got


def c09_workflow_count(canon, readme_lines, workflows_dir):
    r = CheckResult("C09", "readme-workflow-count")
    actual, names = workflow_count(workflows_dir)
    problems = []
    seen = 0
    for label, pat in WORKFLOW_SITES:
        for i, m in find_all(pat, readme_lines):
            seen += 1
            ok, got = _site_value_ok(m.group(1), actual)
            if not ok:
                problems.append("{} {} = {} ≠ 实际 {} 个 workflow 文件".format(
                    line_of(readme_lines, i), label, got, actual))
    if seen == 0:
        r.fail("README 三处 workflow 计数位点未识别 —— 槽位是 canon 派生口径的一部分")
        return r
    if problems:
        r.fail("workflow 计数口径漂移 —— 真源是 .github/workflows/*.yml 计数 = {}".format(actual),
               problems)
    else:
        r.note("workflow 计数 {} 处位点 = 实际 {} 个文件".format(seen, actual))
    return r


def c10_workflow_coverage(canon, readme_lines, workflows_dir):
    r = CheckResult("C10", "readme-workflow-coverage")
    actual, names = workflow_count(workflows_dir)
    start, end = None, None
    for i, line in enumerate(readme_lines):
        if start is None and "## " in line and "CI/CD" in line:
            start = i
        elif start is not None and (line.startswith("## ") or "返回顶部" in line):
            end = i
            break
    if start is None or end is None:
        r.fail("README CI/CD 章节未识别 —— 表格覆盖检查无从下手")
        return r
    section = "\n".join(readme_lines[start:end])
    expanded = set()
    for line in readme_lines[start:end]:
        for variant in expand_braces(line):
            expanded.add(variant)
    blob = section + "\n" + "\n".join(sorted(expanded))
    # 表格里既有带 .yml 后缀的行（ci.yml），也有省略后缀的合并行
    # （guard-rails / changelog-gate / …）—— 两种形态都算入表。
    missing = [n for n in names
               if n not in blob and Path(n).stem not in blob]
    if missing:
        r.fail("workflow 文件未进 README CI/CD 表格 —— 历史上 gate0.yml 漏项即此因；"
               "新增 workflow 必须同时补表 + 改计数", ["缺表：{}".format(", ".join(missing))])
    else:
        r.note("{} 个 workflow 全部在表".format(actual))
    return r


def c11_target_sdk(canon, root):
    r = CheckResult("C11", "sdk-target-invariant")
    want = canon["invariants"]["target_sdk"] if canon else None
    gradle = root / "app" / "build.gradle.kts"
    text = gradle.read_text(encoding="utf-8") if gradle.is_file() else ""
    m = re.search(r"targetSdk\s*=\s*(\d+)", text)
    got = int(m.group(1)) if m else None
    if got != want:
        reason = (canon or {}).get("invariants", {}).get("target_sdk_reason", "")
        r.fail("targetSdk = {} ≠ canon 不变式 {} —— 这是架构约束不是口径问题：{}".format(
            got, want, (reason[:120] + "…") if len(reason) > 120 else reason))
    else:
        r.note("targetSdk = {}（PRoot exec() 不变式锁死）".format(want))
    return r


def c12_compile_sdk(canon, root):
    r = CheckResult("C12", "sdk-compile-invariant")
    want = canon["invariants"]["compile_sdk"] if canon else None
    problems, seen = [], 0
    for gradle in sorted(root.glob("*/build.gradle.kts")):
        text = gradle.read_text(encoding="utf-8")
        for m in re.finditer(r"compileSdk\s*=\s*(\d+)", text):
            seen += 1
            if int(m.group(1)) != want:
                problems.append("{} compileSdk={} ≠ {}".format(
                    gradle.relative_to(root), m.group(1), want))
    if seen == 0:
        r.fail("未发现任何 compileSdk 声明 —— compileSdk=36 不变式无从校验")
        return r
    if problems:
        r.fail("compileSdk 口径漂移 —— 唯一口径 canon compile_sdk={}".format(want), problems)
    else:
        r.note("{} 处 compileSdk = {} 全一致".format(seen, want))
    return r


def c13_no_bare_planner(canon, readme_lines):
    r = CheckResult("C13", "readme-no-bare-planner")
    pv = canon["numbers"]["planner_visible_tool_count"] if canon else None
    pat = r"(?<![0-9]){}(?![0-9])\s*(?:个)?\s*工具".format(pv) if pv is not None else None
    hits = [line_of(readme_lines, i) for i, line in enumerate(readme_lines)
            if pat and re.search(pat, line)]
    if hits:
        r.fail("README 裸写 {} —— planner_visible_tool_count 是「规划提示词可见数」"
               "【不是】静态注册总数 {}，裸写必被误读为总数；引用请带语义名"
               "（.spec/spec_canon.json number_semantics）".format(pv, canon["numbers"]["static_tool_count"]),
               hits)
    else:
        r.note("README 无裸 {}（planner 可见数不进 README 正文）".format(pv))
    return r


def c14_distinct(canon):
    r = CheckResult("C14", "canon-distinct-semantics")
    if not canon:
        r.fail("canon 缺失 —— 语义隔离无从校验")
        return r
    n = canon["numbers"]
    problems = []
    if n["planner_visible_tool_count"] == n["static_tool_count"]:
        problems.append("planner_visible_tool_count 与 static_tool_count 被「统一」成 {} —— "
                        "两者是不同量，统一即制造新错误".format(n["static_tool_count"]))
    for key in ("core_tool_count", "browser_tool_count", "compat_alias_count"):
        if not (0 < n[key] < n["static_tool_count"]):
            problems.append("{}={} 越界（应 0 < x < static={}）".format(
                key, n[key], n["static_tool_count"]))
    if problems:
        r.fail("canon 语义结构自相矛盾 —— 评审口径时按 number_semantics 逐条核对", problems)
    else:
        r.note("static={} / core={} / planner={} / browser={} / alias={} 语义隔离成立".format(
            n["static_tool_count"], n["core_tool_count"], n["planner_visible_tool_count"],
            n["browser_tool_count"], n["compat_alias_count"]))
    return r


def c15_about_description(canon, description_file, warn_only):
    r = CheckResult("C15", "github-about-description")
    if not description_file:
        return None
    text = description_file.read_text(encoding="utf-8").strip() if description_file.is_file() else ""
    if not text:
        r.note("描述文件为空 —— 跳过 About 校验（本地/网络降级场景）")
        return r
    must = canon["github_about"]["description_must_contain"] if canon else "238 tools"
    tools_claim = re.search(r"(\d+)\s*tools", text)
    if must in text and tools_claim and tools_claim.group(1) == str(canon["numbers"]["static_tool_count"]):
        r.note("About 描述口径一致（{}）".format(must))
        return r
    hint = (canon or {}).get("github_about", {}).get("sync_hint",
           "gh api -X PATCH repos/… -f description=…")
    msg = "About 描述与 canon 漂移：期望含「{}」，实际「{}…」 —— 一次性 PATCH：{}".format(
        must, text[:60], hint)
    if warn_only:
        r.warn = True
        r.note("⚠️ （迁移告警，不红灯）" + msg)
        # warn 模式：不算违规，但保留在输出里提醒
        r.ok = True
        r.message = "⚠️ " + msg
        return r
    r.fail(msg)
    return r


# ─────────────────────────── --sync 机械同步 ───────────────────────────

def sync_readme(readme_path, canon, root, use_placeholder):
    lines = read_lines(readme_path)
    original = list(lines)
    static = str(canon["numbers"]["static_tool_count"])
    n_replaced = 0

    def sub_line(idx, pattern, repl, count=1):
        nonlocal n_replaced
        new, k = re.subn(pattern, repl, lines[idx], count=count)
        if k and new != lines[idx]:
            lines[idx] = new
            n_replaced += k

    # 1) 违禁旧口径字面量 → static_tool_count（含徽章 URL 的 230%2B 与 alt 的 230+）
    for lit in canon.get("banned_readme_literals", ["230+", "230%2B"]):
        for i, line in enumerate(lines):
            if lit in line:
                lines[i] = line.replace(lit, static)
                n_replaced += 1
                line = lines[i]

    # 2) 发布线槽位 → 实际值（或占位符）
    latest, _ = latest_released(root / ".changelog" / "released")
    slot_value = PH_LATEST if (use_placeholder and latest) else (latest or PH_LATEST)
    for i, line in enumerate(lines):
        if "发布线已滚动至" in line:
            sub_line(i, r"(发布线已滚动至\s*\*\*)[^\*]+(\*\*)",
                     r"\g<1>" + slot_value + r"\g<2>")

    # 3) workflow 计数三处 → 实际计数
    actual, _ = workflow_count(root / ".github" / "workflows")
    for i, line in enumerate(lines):
        if "CI/CD（" in line and "流水线）" in line:
            sub_line(i, r"(CI/CD（)\d+(\s*流水线）)", r"\g<1>{}\g<2>".format(actual))
        if "CI/CD 流水线（" in line:
            sub_line(i, r"(CI/CD 流水线（)\d+(\s*条 workflow）)", r"\g<1>{}\g<2>".format(actual))
        if re.search(r"\|\s*CI workflow\s*\|", line):
            sub_line(i, r"(\|\s*CI workflow\s*\|\s*)\d+(\s*条\s*\|)",
                     r"\g<1>{}\g<2>".format(actual))

    # 4) 源码基线 → gradle.properties 键值（捕获组必须含尾部的全角括号，否则替换会把它吞掉）
    name_v, code_v = gradle_properties_versions(root / "gradle.properties")
    if name_v and code_v:
        for i, line in enumerate(lines):
            if "源码基线" in line and "versionCode" in line:
                sub_line(i, r"(源码基线\s*`)[0-9.]+(`\s*（versionCode\s*)\d+(）)",
                         "\\g<1>{}\\g<2>{}\\g<3>".format(name_v, code_v))

    if lines != original:
        readme_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return n_replaced


# ─────────────────────────── 主流程 ───────────────────────────

def run_checks(root, canon_path, description_file, warn_description):
    canon = None
    if canon_path.is_file():
        try:
            canon = json.loads(canon_path.read_text(encoding="utf-8"))
        except (ValueError, OSError) as exc:
            print("::error::canon 解析失败：{}".format(exc))
    readme = root / "README.md"
    readme_lines = read_lines(readme) if readme.is_file() else []
    workflows_dir = root / ".github" / "workflows"
    released_dir = root / ".changelog" / "released"

    results = [
        c01_canon_schema(canon, {"canon_path": canon_path}),
        c02_tool_literals(canon, readme_lines),
        c03_badge(canon, readme_lines),
        c04_tool_prose(canon, readme_lines),
        c05_domain_sum(canon, readme_lines),
        c06_core_count(canon, readme_lines),
        c07_latest_release(canon, readme_lines, released_dir),
        c08_source_baseline(canon, readme_lines, root),
        c09_workflow_count(canon, readme_lines, workflows_dir),
        c10_workflow_coverage(canon, readme_lines, workflows_dir),
        c11_target_sdk(canon, root),
        c12_compile_sdk(canon, root),
        c13_no_bare_planner(canon, readme_lines),
        c14_distinct(canon),
    ]
    desc = c15_about_description(canon, description_file, warn_description)
    if desc is not None:
        results.append(desc)

    total = len(results)
    violations = [r for r in results if not r.ok]
    print()
    for r in results:
        if r.ok:
            print("  ✓ {} {} —— {}".format(r.cid, r.name, r.message))
        else:
            print("  ✗ {} {} —— {}".format(r.cid, r.name, r.message))
            for ev in r.evidence[:8]:
                print("      · {}".format(ev))
            if len(r.evidence) > 8:
                print("      · … 另有 {} 处".format(len(r.evidence) - 8))
    print()
    print("Spec Canon：{} 项检查 / {} 项违规 / 退出码 {}".format(
        total, len(violations), 1 if violations else 0))
    if not violations:
        print("口径单一真源成立：README / 徽章 / 表格 / released / workflows / SDK 全部"
              "与 .spec/spec_canon.json 对齐。")
    return 1 if violations else 0


def main():
    ap = argparse.ArgumentParser(description="口径单一真源（Spec Canon）校验 / 同步")
    ap.add_argument("--root", default=str(DEFAULT_ROOT), help="仓库根目录")
    ap.add_argument("--canon", default=str(DEFAULT_CANON),
                   help="canon 路径（相对 --root，默认 .spec/spec_canon.json）")
    ap.add_argument("--sync", action="store_true",
                   help="同步 README 机械数字（违禁字面量 / 发布线槽 / workflow 计数 / 源码基线）")
    ap.add_argument("--placeholder", action="store_true",
                   help="与 --sync 连用：发布线槽位写 {{LATEST_RELEASE}} 占位符（发版流程渲染）")
    ap.add_argument("--description-file", type=Path, default=None,
                   help="GitHub About 描述文本文件（用于 C15 只读校验）")
    ap.add_argument("--warn-description", action="store_true",
                   help="迁移期：About 描述漂移只告警不红灯（跑一周后移除，P1）")
    args = ap.parse_args()

    root = Path(args.root).resolve()
    canon_path = (root / args.canon).resolve() if not Path(args.canon).is_absolute() \
        else Path(args.canon).resolve()

    if not (root / "README.md").is_file():
        print("::error::{} 下无 README.md".format(root))
        return 2
    if not canon_path.is_file():
        print("::error::canon 不存在：{}（--sync 前必须先落 .spec/spec_canon.json）".format(canon_path))
        return 2
    canon = None
    try:
        canon = json.loads(canon_path.read_text(encoding="utf-8"))
    except ValueError as exc:
        print("::error::canon JSON 解析失败：{}".format(exc))
        return 2

    if args.sync:
        n = sync_readme(root / "README.md", canon, root, use_placeholder=args.placeholder)
        print("✅ 同步完成：{} 处机械替换（发布线槽位 = {}）".format(
            n, PH_LATEST if args.placeholder else "实际值"))

    return run_checks(root, canon_path,
                      args.description_file, args.warn_description)


if __name__ == "__main__":
    sys.exit(main())
