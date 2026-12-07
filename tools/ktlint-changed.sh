#!/bin/sh
# ktlint 按行检查（只查本次改动新增/修改的 .kt 行）
#
# 为什么不用 --baseline：ktlint 的 baseline 按 file+line+source 匹配。
# 实测在文件顶部插 5 行，13 条存量违规立刻以新行号重新报出——baseline 只
# 在「没人动过文件」时有效，而门禁恰恰只在有人动文件时才跑。
#
# 为什么不用 --relative 按文件查：本仓存量 197 个 .kt 里 199 个有违规（8644 条），
# 按文件查等于「谁碰谁红」，越该修的文件越进不去。实测 PR #8 净减少 129 条
# 违规（251→122），按文件查照样被拦。
#
# 判据：git diff -U0 给出**精确新增行区间**（-U0 没有上下文行，+c,d 就是新增），
# 把 ktlint 输出按行号过滤，只有落在新增区间里的才算违规。
#
# 用法：sh tools/ktlint-changed.sh <base-commit>
#   base 省略时：PR 用 GITHUB_BASE_SHA，否则 HEAD~1
set -u

BASE="${1:-}"
if [ -z "$BASE" ]; then
  if [ -n "${GITHUB_BASE_SHA:-}" ]; then
    BASE="$GITHUB_BASE_SHA"
  elif [ -n "${GITHUB_EVENT_PULL_REQUEST_BASE_SHA:-}" ]; then
    BASE="$GITHUB_EVENT_PULL_REQUEST_BASE_SHA"
  else
    BASE=$(git rev-parse HEAD~1 2>/dev/null || git rev-parse HEAD)
  fi
fi

KTJAR="${KTLINT_JAR:-$HOME/.ktlint/ktlint-1.5.0.jar}"
if [ ! -f "$KTJAR" ]; then
  echo "!! 找不到 ktlint: $KTJAR"
  echo "   下载：curl -fsSL -o \"$KTJAR\" https://github.com/pinterest/ktlint/releases/download/1.5.0/ktlint"
  exit 2
fi

CHANGED=$(git diff --name-only --diff-filter=ACMR "$BASE" HEAD -- '*.kt' '*.kts' 2>/dev/null || true)
if [ -z "$CHANGED" ]; then
  echo "本次改动没有 Kotlin 文件，跳过"
  exit 0
fi

echo "基线提交: $BASE"
echo "改动的 Kotlin 文件："
echo "$CHANGED"
echo

TMPD=$(mktemp -d)
trap 'rm -rf "$TMPD"' EXIT

FAILED=0
TOTAL_NEW=0
for f in $CHANGED; do
  [ -f "$f" ] || continue    # 被删掉的文件 diff-filter 已排除，这里兜底

  # ① 新增行区间：-U0 时 hunk 头 `@@ -a,b +c,d @@` 里的 c,d 就是精确新增段。
  #    ⚠️ -U0 必须写在 commit 之前（`git diff -U0 <base> -- <path>`）。
  #    写成 `git diff <base> -- <path> -U0` 时 git 把 -U0 当成 pathspec，
  #    静默退化成默认 3 行上下文——实测因此把存量行误判成新增行。
  git diff -U0 "$BASE" HEAD -- "$f" | awk '
    /^@@ / {
      match($0, /\+[0-9]+(,[0-9]+)?/)
      spec = substr($0, RSTART + 1, RLENGTH - 1)
      n = split(spec, parts, ",")
      start = parts[1] + 0
      count = (n > 1) ? parts[2] + 0 : 1
      if (count > 0) print start, start + count - 1
    }
  ' > "$TMPD/ranges"

  if [ ! -s "$TMPD/ranges" ]; then
    continue    # 纯删除，没有新增行
  fi

  # ② 对该文件跑 ktlint（--log-level=error 去掉 JVM 的 WARNING 噪音）
  java -jar "$KTJAR" --relative --log-level=error "$f" 2>/dev/null > "$TMPD/lint" || true

  # ③ 只保留落在新增区间里的违规
  awk -v ranges="$TMPD/ranges" '
    BEGIN {
      while ((getline line < ranges) > 0) {
        split(line, a, " ")
        rs[++n] = a[1]; re[n] = a[2]
      }
    }
    {
      if (match($0, /:[0-9]+:[0-9]+:/)) {
        spec = substr($0, RSTART + 1, RLENGTH - 2)
        split(spec, p, ":")
        ln = p[1] + 0
        for (i = 1; i <= n; i++) {
          if (ln >= rs[i] && ln <= re[i]) { print; next }
        }
      }
    }
  ' "$TMPD/lint" > "$TMPD/new-violations"

  if [ -s "$TMPD/new-violations" ]; then
    echo "== $f：新增行里有违规 =="
    sed 's/^/  /' "$TMPD/new-violations"
    TOTAL_NEW=$((TOTAL_NEW + $(wc -l < "$TMPD/new-violations")))
    FAILED=1
  fi
done

echo
if [ "$FAILED" -eq 0 ]; then
  echo "ktlint: OK（只检查本次改动新增的行，存量违规不计）"
  exit 0
fi
echo "ktlint: FAIL —— 本次改动新增了 $TOTAL_NEW 条违规"
echo "  修法：ktlint --format 只跑这些文件会重排存量，请手工按上面的行号修"
exit 1
