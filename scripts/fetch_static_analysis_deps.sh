#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# fetch_static_analysis_deps.sh —— static-analysis job 的 Maven 依赖拉取
#
# 单一事实源是 scripts/static-analysis-deps.txt（每行 `<Maven 坐标> <期望 sha256>`）。
# 本脚本只做三件事：
#   1) 逐行读清单，已在 /tmp/apex-libs 的 jar 校验指纹后跳过下载（缓存命中
#      路径零网络）；
#   2) 缺的用 curl 拉，失败即 exit 1（绝不带病继续编译）；
#   3) 每个就位的 jar 都过 sha256 校验，不匹配即 exit 1（#789）。
#
# 为什么要独立成脚本（#353-⑤）：
#   - 旧实现把 jar 清单写死在 ci.yml 的两处（缓存命中检查 + 下载循环），
#     加一个 jar 要同步改两处，且 actions/cache 的 key 是静态字符串
#     `kotlinc-2.3.21-libs-v1` —— 忘了 bump 就永远命中旧缓存、每次都重下；
#   - 现在 key 用 hashFiles('scripts/static-analysis-deps.txt')，清单变则
#     key 变；清单与循环同源，不存在「两处不同步」。
#
# 为什么要 sha256 校验（#789）：
#   - 旧实现只有 `[ -s ]` 非空检查：HTTP 200 但内容是错误页 / 被劫持镜像
#     篡改的 jar 照样非空，会被直接喂给 kotlinc —— 静态分析的供应链完整性
#     完全取决于「下载恰好没坏」；
#   - actions/cache 里的 /tmp/apex-libs 不受 git 管：缓存被污染（同 key 不同
#     字节）时必须当场红灯，而不是继续消费；因此校验对「刚下载」与「缓存
#     命中」一视同仁 —— 都与清单指纹比对。
#   - 指纹本身在清单里随仓库走 review（hashFiles 顺带让指纹变化失效旧缓存）。
#
# 用法：scripts/fetch_static_analysis_deps.sh [目标目录]
#       目标目录缺省 /tmp/apex-libs
# 退出码：0 全部就绪且指纹一致；1 清单缺失/为空/格式错/下载失败/指纹不符
# ─────────────────────────────────────────────────────────────────────────────
set -euo pipefail

MANIFEST="$(cd "$(dirname "$0")" && pwd)/static-analysis-deps.txt"
DEST="${1:-/tmp/apex-libs}"
REPO_BASE="${MAVEN_BASE:-https://repo1.maven.org/maven2}"

fail() { echo "[static-analysis-deps] ❌ $*" >&2; exit 1; }

[ -f "$MANIFEST" ] || fail "manifest not found: $MANIFEST"

# 读清单：去注释 / 去空行 / 去行尾空白（CRLF 兼容）
mapfile -t DEPS < <(sed -e 's/\r$//' -e 's/[[:space:]]*$//' "$MANIFEST" \
  | grep -v -e '^[[:space:]]*#' -e '^[[:space:]]*$')
[ "${#DEPS[@]}" -gt 0 ] || fail "manifest has no entries: $MANIFEST"

mkdir -p "$DEST"

missing=0
for line in "${DEPS[@]}"; do
  dep="${line%% *}"
  sha="${line##* }"
  # #789：缺指纹列（单列行）或指纹不是 64 位小写十六进制 → 清单格式错，
  # 拒绝执行 —— 无指纹即无校验，等于把单一事实源退回「裸坐标」时代。
  # 多列行同理：中间列会被静默丢弃，hex 校验（或后续下载）必红，fail-closed。
  if [ "$dep" = "$line" ]; then
    fail "manifest line missing sha256 column (expect '<coord> <sha256>'): $line"
  fi
  if ! [[ "$sha" =~ ^[0-9a-f]{64}$ ]]; then
    fail "malformed sha256 (expect 64 lowercase hex): $line"
  fi

  fname="$(basename "$dep")"
  if [ ! -f "$DEST/$fname" ]; then
    missing=$((missing + 1))
    echo "[static-analysis-deps] downloading $fname"
    curl -fsSL --retry 5 --retry-delay 5 --connect-timeout 30 \
      "$REPO_BASE/$dep" -o "$DEST/$fname" \
      || fail "download failed: $REPO_BASE/$dep"
  fi
  # 空文件是典型的「HTTP 200 但内容是错误页」——必须拦住
  [ -s "$DEST/$fname" ] || fail "downloaded file is empty: $fname"
  # #789：指纹校验（下载 / 缓存命中一视同仁）。sha256sum 输出 `<hash>  <file>`，
  # 只取第一列；不匹配即 fail —— 镜像投毒、缓存污染都在这里当场红灯。
  actual="$(sha256sum "$DEST/$fname" | cut -d' ' -f1)"
  if [ "$actual" != "$sha" ]; then
    fail "sha256 mismatch: $fname (expected=$sha actual=$actual) —— 清单指纹与实际构件不符，拒绝带病编译"
  fi
done

if [ "$missing" -eq 0 ]; then
  echo "[static-analysis-deps] ✅ all ${#DEPS[@]} jars restored from cache (sha256 verified)"
else
  echo "[static-analysis-deps] ✅ ${#DEPS[@]} jars ready ($missing downloaded, sha256 verified)"
fi
