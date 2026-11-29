#!/usr/bin/env python3
# ═══════════════════════════════════════════════════════════════════════════════
# test_fetch_static_analysis_deps.py —— static-analysis 依赖清单契约回归
#
# 背景（#353-⑤）：旧实现把 Maven jar 清单写死在 ci.yml 两处（缓存命中检查 +
#   下载循环），且 actions/cache 的 key 是静态字符串 —— 加一个 jar 却忘了 bump
#   版本号时，缓存永远命中旧内容、新 jar 每次 run 重新下载，且两处列表不同步
#   不会报错。现在清单收敛到 scripts/static-analysis-deps.txt（单一事实源），
#   ci.yml 用 hashFiles() 拼 key、用 fetch_static_analysis_deps.sh 下载。
#
# 背景（#789）：清单只有「裸坐标」时，下载完整性完全取决于网络恰好没坏 ——
#   HTTP 200 的错误页 / 被劫持镜像篡改的 jar 只要非空（[ -s ] 检查）就会被
#   喂给 kotlinc。现在清单每行是 `坐标 期望 sha256` 两列，fetch 脚本对下载
#   与缓存命中的 jar 一律做指纹校验（fail closed）。
#
# 本套件锁五条不变量：
#   1. 清单文件存在且每行都是 `<Maven 坐标> <64 位小写十六进制 sha256>`（无
#      CRLF）；文件名与坐标尾部一致（artifact-version.jar）；
#   2. fetch 脚本确实做 sha256 校验（含不匹配即失败退出）—— 只加指纹列、
#      删校验逻辑的回退必须红灯；
#   3. modelscope-transaction.yml 的内联清单同样带 sha256 并在下载后校验
#      （#789 覆盖面：该工作流不经 fetch 脚本，自建下载循环）；
#   4. 内联清单与清单文件共用 jar 的指纹必须一致 —— 两处各写一份指纹时，
#      漂移必须被门禁抓住，而不是等到运行期 sha256 红灯才发现；
#   5. ci.yml 的 cache key 含 hashFiles('scripts/static-analysis-deps.txt')、
#      下载只经 fetch_static_analysis_deps.sh，且不再出现第二份手写 jar
#      清单或静态 key —— 单一事实源不可回退。
#
# 用法：python3 scripts/test_fetch_static_analysis_deps.py
# 退出码：0 通过 / 1 违反契约
# ═══════════════════════════════════════════════════════════════════════════════
import pathlib
import re
import sys

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
MANIFEST = REPO_ROOT / "scripts" / "static-analysis-deps.txt"
FETCHER = REPO_ROOT / "scripts" / "fetch_static_analysis_deps.sh"
CI = REPO_ROOT / ".github" / "workflows" / "ci.yml"
MODELSCOPE = REPO_ROOT / ".github" / "workflows" / "modelscope-transaction.yml"

# 清单行：`Maven 坐标 期望 sha256`（group/path/.../artifact/version/a-v.jar + 64 位小写 hex）
ENTRY = re.compile(
    r"^(?P<coord>[A-Za-z0-9_.\-]+(?:/[A-Za-z0-9_.\-]+)+/[A-Za-z0-9_.\-]+\.jar) (?P<sha>[0-9a-f]{64})$"
)
# modelscope-transaction.yml 内联清单行：引号包裹的同款两列
INLINE_ENTRY = re.compile(
    r'"(?P<coord>[A-Za-z0-9_./\-]+\.jar) (?P<sha>[0-9a-f]{64})"'
)

failures = []


def check(name: str, ok: bool, detail: str = "") -> None:
    if ok:
        print(f"  ✓ {name}")
    else:
        print(f"  ✗ {name}" + (f"\n      {detail}" if detail else ""))
        failures.append(name)


def manifest_entries() -> list[str]:
    raw = MANIFEST.read_text(encoding="utf-8")
    return [
        line.strip()
        for line in raw.splitlines()
        if line.strip() and not line.lstrip().startswith("#")
    ]


def main() -> int:
    print("static-analysis 依赖清单契约：")

    check("清单文件存在", MANIFEST.is_file(), str(MANIFEST))
    if not MANIFEST.is_file():
        return 1

    entries = manifest_entries()
    check("清单非空", len(entries) > 0, "清单没有任何条目行")

    bad = [e for e in entries if not ENTRY.match(e)]
    check("每行都是 `<Maven 坐标> <sha256>` 两列格式", not bad,
          f"非法行（期望 `坐标 64 位小写 hex`）：{bad[:3]}")

    # 文件名与坐标尾部必须一致（`a/v/a-v.jar`），否则下载后 basename 对不上
    mismatched = []
    for e in entries:
        m = ENTRY.match(e)
        coord = m.group("coord") if m else e
        parts = coord.split("/")
        if len(parts) < 3:
            mismatched.append(e)
            continue
        artifact, version, fname = parts[-3], parts[-2], parts[-1]
        if fname != f"{artifact}-{version}.jar":
            mismatched.append(e)
    check("文件名与坐标尾部一致（artifact-version.jar）", not mismatched,
          f"不一致：{mismatched[:3]}")

    check("无 CRLF（清单按 LF 提交）",
          "\r" not in MANIFEST.read_bytes().decode("utf-8", "replace"),
          "发现 \\r，Windows 编辑器可能改了行尾")

    # ── fetch 脚本：下载后必须校验，不匹配必须失败退出（#789）────────────
    check("下载脚本存在", FETCHER.is_file(), str(FETCHER))
    if FETCHER.is_file():
        fetcher = FETCHER.read_text(encoding="utf-8", errors="replace")
        check("fetch 脚本含 sha256 校验（sha256sum）", "sha256sum" in fetcher,
              "fetch_static_analysis_deps.sh 未调用 sha256sum —— 指纹列成了摆设")
        check("fetch 脚本指纹不符即失败退出",
              re.search(r"sha256 mismatch", fetcher) is not None,
              "找不到 sha256 mismatch 的 fail 分支 —— 坏 jar 会静默放行")

    # ── modelscope-transaction.yml：内联清单同样要有指纹 + 校验（#789）────
    check("modelscope-transaction.yml 存在", MODELSCOPE.is_file(), str(MODELSCOPE))
    if MODELSCOPE.is_file():
        ms = MODELSCOPE.read_text(encoding="utf-8", errors="replace")
        inline = {m.group("coord"): m.group("sha") for m in INLINE_ENTRY.finditer(ms)}
        check("modelscope 内联清单每条带 sha256", len(inline) > 0,
              "未找到 `\"坐标 指纹\"` 形态的内联条目")
        check("modelscope 下载后做 sha256sum -c 校验",
              "sha256sum -c" in ms,
              "modelscope-transaction.yml 下载循环未校验指纹（#789）")

        # 共用 jar 的指纹漂移防护：两处清单同坐标必须同指纹
        manifest_map = {}
        for e in entries:
            m = ENTRY.match(e)
            if m:
                manifest_map[m.group("coord")] = m.group("sha")
        drift = [
            f"{coord}: manifest={want} modelscope={inline[coord]}"
            for coord, want in manifest_map.items()
            if coord in inline and inline[coord] != want
        ]
        check("共用 jar 指纹与清单文件一致", not drift, f"指纹漂移：{drift[:3]}")

    check("ci.yml 存在", CI.is_file(), str(CI))
    if not CI.is_file():
        return 1
    ci = CI.read_text(encoding="utf-8", errors="replace")

    check(
        "cache key 含清单哈希（清单变则缓存失效）",
        "hashFiles('scripts/static-analysis-deps.txt')" in ci,
        "ci.yml 里找不到 hashFiles('scripts/static-analysis-deps.txt')",
    )

    check(
        "下载经统一脚本（单一事实源）",
        "scripts/fetch_static_analysis_deps.sh" in ci,
        "ci.yml 未调用 scripts/fetch_static_analysis_deps.sh",
    )

    # 反例：第二份手写 jar 清单（旧实现的 `for jar in kotlin-stdlib-...`）
    check(
        "ci.yml 无第二份手写 jar 清单",
        not re.search(r"for jar in kotlin-stdlib", ci),
        "发现 `for jar in kotlin-stdlib...` —— 手写清单回退，必须删掉改用清单文件",
    )

    # 反例：静态 key（不含 hashFiles 的 kotlinc-...-libs-vN）
    static_key = re.search(r"key:\s*kotlinc-[0-9.]+-libs-v\d+", ci)
    check(
        "无静态版本化 cache key",
        static_key is None,
        f"发现静态 key：{static_key.group(0) if static_key else ''}",
    )

    print()
    if failures:
        print(f"❌ {len(failures)} 项不通过")
        return 1
    print(f"✅ 全部通过（{len(entries)} 个依赖坐标，均带 sha256 指纹）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
