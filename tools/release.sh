#!/bin/sh
# release.sh —— 一个版本出包的完整流程（纯 POSIX sh，电脑 / 手机都能跑）
#
# 步骤（每步都可单独跳过，见下面的开关）：
#   1. 体检        check-sync.sh：版本号一致 / 两仓干净 / 共用文件一致
#   2. 编译        四项编译校验（= run-compile.sh 的内容）
#   3. 单测        单测（= run-tests.sh 的内容）
#   4. 打包        build-apk.sh → output/<name>.apk + apk-archive/<ver>/SHA256SUMS
#   5. 提交        源码仓提交一次并推送
#   6. 发版        过「线上守卫」后 gh release create / upload → APK 作 Release 附件
#                   （守卫见第 6 步开头：已发布且内容不同必须 --force，绝不静默覆盖）
#
# 用法：
#   sh release.sh                 # 全流程
#   sh release.sh --no-test       # 跳过单测
#   sh release.sh --no-build      # 只体检 + 提交 + 发版（APK 已打好时）
#   sh release.sh --no-release    # 到提交为止，不碰 GitHub
#   sh release.sh --dry-run       # 只打印将要做什么，不改任何东西（含守卫预演，不联网）
#   sh release.sh --force         # 允许覆盖已发布的同名附件 / 跳过 versionCode 闸门
#   sh release.sh --stable        # 强制发成正式版（默认由 dshVersion 有无 -SNAPSHOT 决定）
#   sh release.sh --prerelease    # 强制发成预发布（覆盖 --stable 的自动判定）
#   sh release.sh -m "提交说明"    # 自定义提交说明
#
# 发布类型：dshVersion 带 `-SNAPSHOT` ⇒ Pre-release，否则 ⇒ 正式版。
#   为什么要自动判：仓库曾把 --prerelease 写死在 create 的两条分支里，结果**每一个**
#   release 都是 Pre-release，`/releases/latest` 404 —— 正式版永远发不出去。
#   现状复验：
#     gh api "repos/sqkl520/dsh-fcl-android-launcher/releases?per_page=100" --jq '[.[]|select(.prerelease==false)]|length'
#   判定只在 create/edit 那一刻生效，不会回改历史记录。
#
# 退出码（前两个是历史约定，其余是本轮加固新增）：
#   0 成功（含「线上内容与本次完全一致，无需重发」）
#   1 既有的前置校验失败（体检 / 正文抽取 / 产物缺失 / 签名与文件操作）
#   2 参数错误，或线上状态无法确认（fail-closed：不确定就什么都不动）
#   3 线上已有该 release，且同名附件内容不同 —— 没有 --force
#   5 versionCode 没有严格大于线上最大值 —— 没有 --force
#   6 不在 main 分支上（提交会留在别的分支、push origin main 变空操作）
#
# 前置：电脑上先 `gh auth login`（已登录则跳过）；手机端若不发版用 --no-release。
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
# ★ TOOLS：同族脚本都住在 tools/ 里（2026-11-23「工作流脚本纳入源码仓」之后）。
#   本脚本自身就在 tools/ 下，所以直接用它自己的目录 —— 不要再用 $ROOT/xxx.sh：
#   根目录一个 .sh 都没有，那样写会让第 1 步就 exit 1，而且报错文案是"体检未通过"，
#   把"脚本不存在"误报成"体检不合格"（R49 BUILD 审查发现，这是 release.sh 原先完全跑不起来的原因）。
TOOLS=$(cd "$(dirname "$0")" && pwd)
if [ -n "${SRC:-}" ]; then SRC="$SRC"; elif [ -f "$ROOT/settings.gradle.kts" ]; then SRC="$ROOT"; else SRC="$ROOT/dsh-fcl-android-launcher"; fi
[ -d "$SRC/FCL" ] || { echo "!! 找不到源码仓库：$SRC（用 SRC=<路径> 指定）"; exit 1; }

# 2026-11-23：快照仓已删除，只保留源码仓（见 check-sync.sh 顶部说明）

DO_TEST=1; DO_BUILD=1; DO_RELEASE=1; DRY=0; MSG=""; FORCE=0; PRE_OVERRIDE=""
while [ $# -gt 0 ]; do
  case "$1" in
    --no-test)    DO_TEST=0 ;;
    --no-build)   DO_BUILD=0 ;;
    --no-release) DO_RELEASE=0 ;;
    --dry-run)    DRY=1 ;;
    --force)      FORCE=1 ;;
    --prerelease) PRE_OVERRIDE=prerelease ;;
    --stable)     PRE_OVERRIDE=stable ;;
    -m)           shift; MSG="${1:-}" ;;
    *) echo "未知参数：$1"; exit 2 ;;
  esac
  shift
done

VER=$(sed -n 's/^dshVersion=//p' "$SRC/gradle.properties" | tr -d '\r' | head -1)
[ -n "$VER" ] || { echo "!! gradle.properties 里没有 dshVersion="; exit 1; }
# ★ R16/fix4：显示用 fix 标签（dshFixLabel，空=正式包）—— fix 包的 tag/附件名/Release
#   标题与注记段都要带它（tag v0.1.6-SNAPSHOT-fix4、附件 …-fix4-arm64.apk、
#   RELEASES.md 里取 `## 0.1.6-SNAPSHOT（fix4，…）` 那一段）。此前这些步骤靠手动，
#   fix2/fix3 的 release.sh 都发到了 base 的 tag 上（REPOS.md §5 有教训记录）。
FIX_LABEL=$(sed -n 's/^dshFixLabel=//p' "$SRC/gradle.properties" | tr -d '\r' | head -1)
RELVER="${VER}${FIX_LABEL:+-$FIX_LABEL}"
NAME="dsh-fcl-android-launcher-${RELVER}-arm64"
# ★ 附件名单独一个变量：NAME 是 output/ 里的**文件名主干**（不含扩展名），ASSET 是
#   **线上附件名**（含 .apk），两者用途不同 —— 前者拼本地路径与标题，后者给 gh 比对、
#   删除、回读校验用。分开写是为了让"同一个名字在不同场景被隐式补不同后缀"这件事消失，
#   而不是因为 `"$NAME.apk"` 有什么解析陷阱（POSIX 变量名是字母数字下划线的最长前缀，
#   不含点，所以 `.apk` 是字面量，`echo "$NAME.apk"` 输出就是 foo.apk）。
ASSET="dsh-fcl-android-launcher-${RELVER}-arm64.apk"
APK="$ROOT/output/${NAME}.apk"

# ★ 「这个包是不是预发布」必须由**版本串自己**决定，不能写死。
#   原来三处命令都硬编码 `--prerelease`（dry-run 回显、create 的两条分支），
#   于是：① 正式版（dshVersion 不带 -SNAPSHOT）也会被标成 Pre-release，
#            永远进不了仓库首页的「Latest」和 /releases/latest；
#         ② 想发正式版时没有任何开关能改，只能手改脚本。
#   实测当前仓库：所有 release **全部** prerelease=true，`/releases/latest` 返回 404
#   —— 也就是说用户从 /releases/tag 之外任何入口（Latest 徽章、releases/latest 重定向）
#   都拿不到包。复验：
#     gh release list -R sqkl520/dsh-fcl-android-launcher --limit 60 | grep -c Pre-release
#     gh api "repos/sqkl520/dsh-fcl-android-launcher/releases?per_page=100" --jq '[.[]|select(.prerelease==false)]|length'   # 预期 0
#     gh api repos/sqkl520/dsh-fcl-android-launcher/releases/latest >/dev/null 2>&1; echo $?   # 预期非 0（404）
#
#   判据用 SemVer 的 -SNAPSHOT 后缀：它就是「这是预发布」的标准写法，
#   而本仓 dshVersion 的正式/预发布区别恰好只体现在这一个后缀上。
#   覆盖开关：--prerelease / --stable（两者互斥，后写的生效）。
PRE_FLAG="--prerelease"
case "$VER" in
  *-SNAPSHOT*) PRE_FLAG="--prerelease" ;;
  *)           PRE_FLAG="" ;;
esac
if [ "${PRE_OVERRIDE:-}" = "stable" ]; then PRE_FLAG=""; fi
if [ "${PRE_OVERRIDE:-}" = "prerelease" ]; then PRE_FLAG="--prerelease"; fi
# gh release create/edit 的显式取值形式：要「不是预发布」就得写 =false，
# 不能靠省略 —— edit 一条已经是 prerelease 的记录时，省略参数等于「保持原样」，
# 那样正式版永远翻不了身（存量 release 全是预发布却长期无人察觉，就是这个机制）。
if [ -n "$PRE_FLAG" ]; then PRE_VAL="true"; else PRE_VAL="false"; fi
# ★ dshVersionCode 是发版闸门的核心输入（第 6 步用它和线上最大值比），
#   原来本脚本只是把它写在 gradle.properties 里给人看，代码路径一次都没读过。
CODE=$(sed -n 's/^dshVersionCode=//p' "$SRC/gradle.properties" | tr -d '\r' | head -1)
case "$CODE" in ''|*[!0-9]*)
  echo "!! gradle.properties 里的 dshVersionCode= 缺失或不是数字（读到 '$CODE'）"
  echo "   发版闸门要靠它判断新包能不能装到已装旧包的设备上，缺了就无法判定。"
  exit 1 ;;
esac
# aapt2 只在第 6 步读 versionCode 时用。找不到不算错 —— 手机沙箱常常没有 SDK，
# 那种情况下第 6 步会明确说「读不到本地 versionCode，闸门无法执行」并让人 --force 或补 SDK，
# 不会静默放行（与 build-apk.sh 出货三查的取舍一致：工具缺失要有声音）。
AAPT2=""
for c in ${ANDROID_HOME:-}/build-tools/*/aapt2 "${SDK:-}/build-tools/"*/aapt2.exe "${SDK:-}/build-tools/"*/aapt2; do
  [ -x "$c" ] && { AAPT2="$c"; break; }
done
if [ -z "$AAPT2" ]; then
  # SDK 路径从 local.properties 兜一层（build-apk.sh 用的是同一个来源，见其第 27 行附近）
  SDK2=$(sed -n 's/^sdk\.dir=//p' "$SRC/local.properties" 2>/dev/null | tr -d '\r' | head -1)
  for c in "${SDK2:-}/build-tools/"*/aapt2.exe "${SDK2:-}/build-tools/"*/aapt2; do
    [ -x "$c" ] && { AAPT2="$c"; break; }
  done
fi
[ -z "$MSG" ] && MSG="release: ${RELVER} 出包"

REPO="sqkl520/dsh-fcl-android-launcher"

# 只用 POSIX sh 的普通函数 + 全局变量回传：本仓要在手机沙箱的 busybox sh 与 Git Bash
# 里都能跑，`local` 不在 POSIX 里（tools/ 下也一个都没用过）。
tmp_dir() { # 回传 TMPD；mktemp -d 失败时退回手拼目录 + mkdir
  if TMPD=$(mktemp -d 2>/dev/null) && [ -d "$TMPD" ]; then return 0; fi
  TMPD="${TMPDIR:-/tmp}/dsh-rel.$$"
  mkdir -p "$TMPD" || return 1
}
by_digest() { # $1 = sha256（不带 sha256: 前缀）；回传 BY_HIT（命中个数）与 BY_NAME
  BY_HIT=0; BY_NAME=""
  [ -f "$TMPD/assets.txt" ] || return 0
  BY_HIT=$(awk -F'\t' -v d="sha256:$1" '$2 == d' "$TMPD/assets.txt" | wc -l | tr -d ' ')
  [ "$BY_HIT" = "0" ] || BY_NAME=$(awk -F'\t' -v d="sha256:$1" '$2 == d { print $1; exit }' "$TMPD/assets.txt")
}
apk_code() { # $1 = apk 路径；回传 APK_CODE
  APK_CODE=""
  [ -f "$1" ] || return 1
  # aapt2 可以解未签名 / 改签名过的包，apksigner 不行；这里只要 versionCode。
  [ -x "$AAPT2" ] || return 1
  APK_CODE=$("$AAPT2" dump badging "$1" 2>/dev/null | sed -n "s/^package:.*versionCode='\([0-9]*\)'.*/\1/p" | head -1) || true
  [ -n "$APK_CODE" ]
}

# ★ 线上 versionCode 是「发布侧唯一单调量」，撞号的失败形态在用户端是
#   INSTALL_FAILED_VERSION_DOWNGRADE / UPDATE_INCOMPATIBLE（要用户卸载丢数据），
#   而 release.sh 原来从头到尾没读过 dshVersionCode（`grep -n versionCode` 零命中）。
#
# ★ 为什么不逐个下载线上 APK 用 aapt2 读：releases API 不返回 versionCode，
#   每个附件约 159MB（`gh api repos/$REPO/releases?per_page=1 --jq '.releases[0].assets[].size'`
#   量），几十个逐个下载不现实。这里取线上 **tag 指向的那个提交**里的
#   gradle.properties —— 不需要联网（tag 已经在本地），也不受 output/ 里的旧包影响。
#   已知偏差：base tag v0.1.6-SNAPSHOT 的 gradle.properties 写 107 而线上 base APK
#   实际是 106（tag 是事后回的填），差 1。方向上只会让闸门更严，不会放行撞号。
online_max_code() { # $1 = 线上 tag 名列表文件；回传 MAXC / MAXT / MISSINGT / ONLINECODE_ERR
  MAXC=0; MAXT=""; MISSINGT=""; ONLINECODE_ERR=""
  [ -f "$1" ] || return 0
  # 逐个 `git show` 在 Windows 上有进程启动开销，所以走 `git grep <tag>:gradle.properties`
  # 一次扫完。输出形如 `v0.1.6-SNAPSHOT-fix22:gradle.properties:dshVersionCode=132`，
  # tag 名里没有 ':'，所以从右边切最安全。
  LIST=$(sed 's|$|:gradle.properties|' "$1" | tr '\n' ' ')
  [ -n "$LIST" ] || return 0
  # ★ 这里的退出码必须接住。`git grep` 只要有一个 tag 在本地不存在就整体以 128 中止，
  #   并且**一个字节的 stdout 都不输出**。原来写成 `| tr | while ... done > codes.txt || true`：
  #   管道的状态是最后那个 while，`|| true` 又把它吃掉 ⇒ codes.txt 空 ⇒ MAXC 掉回 0 ⇒
  #   第 460 行 `[ "$APK_CODE" -le "$MAXC" ]` 对任何 code 都成立 ⇒ **闸门静默放行**。
  #   实测：LIST 里塞一个不存在的 tag，codes.txt 就是 0 字节。
  #   现在把错误标志回传给调用方，由它决定 fail-closed（与文件自己 383 行的"无法确认就不猜"
  #   一致）。判据是"拿到了完整的 code 集合"，不是"命令没把脚本炸掉"。
  set +e
  RAWCODES=$(git -C "$SRC" grep -H '^dshVersionCode=' $LIST 2>"$TMPD/codes.err")
  GRC=$?
  set -e
  if [ "$GRC" -ne 0 ]; then
    ONLINECODE_ERR="git grep 扫描线上 tag 失败（rc=$GRC）：$(tr -d '\r' < "$TMPD/codes.err" 2>/dev/null | head -1)"
    return 0
  fi
  printf '%s\n' "$RAWCODES" | tr -d '\r' \
  | while IFS= read -r l; do
      t=${l%%:gradle.properties:*}
      v=${l##*dshVersionCode=}
      case "$v" in ''|*[!0-9]*) continue ;; esac
      echo "$v $t"
    done > "$TMPD/codes.txt"
  # 没匹配到任何 code 的线上 tag 也要点名（本地可能有 tag 但没有那一行，或者根本没 fetch 下来）。
  # ★ 这里同样不能每个 tag 起一次外部命令（Windows/Cygwin 上外部命令启动开销比匹配本身贵得多），
  #   全部改成 shell 内建匹配。
  git -C "$SRC" for-each-ref --format='%(refname:short)' refs/tags 2>/dev/null | tr -d '\r' > "$TMPD/localtags.txt" || : > "$TMPD/localtags.txt"
  CODES=$(tr '\n' '|' < "$TMPD/codes.txt" 2>/dev/null || true)   # 形如 "132 t1|131 t2|"
  while IFS= read -r t; do
    [ -n "$t" ] || continue
    hit_local=0; hit_code=0
    while IFS= read -r lt; do
      [ "$lt" = "$t" ] && { hit_local=1; break; }
    done < "$TMPD/localtags.txt"
    if [ "$hit_local" = "0" ]; then
      MISSINGT="$MISSINGT $t"
    else
      case "|$CODES" in
        *"|$t|"*) hit_code=1 ;;
        *"|"*" $t|"*) hit_code=1 ;;
      esac
      [ "$hit_code" = "1" ] || MISSINGT="$MISSINGT $t(无code)"
    fi
  done < "$1"
  # 取最大值：
  while read -r v t; do
    [ -n "$v" ] || continue
    case "$v" in ''|*[!0-9]*) continue ;; esac
    if [ "$v" -gt "$MAXC" ]; then MAXC=$v; MAXT=$t; fi
  done < "$TMPD/codes.txt"
}

# 覆盖前留证据：线上旧附件叫什么、摘要是什么、什么时候被谁替换。
# 只取两行到几行摘要，绝不能把整个 release 响应导出来 —— 里面含正文，
# 而正文里可能带着当年被误粘进去的东西。写进 output/（已 gitignore，也不在 APK 里）。
write_audit() { # $1 = tag，其余从调用处的全局变量取
  ALOG="$ROOT/output/release-overwrite-$1-$(date +%Y%m%d-%H%M%S).log"
  mkdir -p "$ROOT/output" 2>/dev/null || true
  {
    echo "# release.sh 覆盖线上正式发布物的留痕"
    echo "time      : $(date -u '+%Y-%m-%dT%H:%M:%SZ')"
    echo "repo      : $REPO"
    echo "tag       : $1"
    echo "url       : https://github.com/$REPO/releases/tag/$1"
    echo "local apk : $APK"
    echo "local sha : $SUM"
    echo "local code: ${APK_CODE:-?}（gradle.properties dshVersionCode=${CODE:-?}）"
    echo
    echo "# 覆盖前的线上附件（每行「名字<制表符>摘要」）"
    while IFS= read -r line; do [ -n "$line" ] && echo "$line"; done < "$TMPD/assets.txt"
    echo
    echo "# 线上内容相同的其它附件（新 APK 若用新名字上传，RELEASES.md 里的旧链接会指向错文件）"
    if [ "$BY_HIT" = "0" ]; then echo "（无）"; else echo "$BY_NAME"; fi
  } > "$ALOG"
  echo "   覆盖留痕：$ALOG"
}

run() { echo "+ $*"; [ "$DRY" = "1" ] || "$@"; }

echo "############################################################"
echo "# release: $RELVER"
echo "#   源码仓 = $SRC"
echo "############################################################"

echo
echo "== 1/6 一致性体检 =="
if [ "$DRY" = "1" ]; then echo "+ sh $TOOLS/check-sync.sh"; else sh "$TOOLS/check-sync.sh" || { echo "!! 体检未通过，先修上面的 FAIL"; exit 1; }; fi

# 体检之后，源码仓必须是干净的 —— 否则"提交"那步会把你没想提交的东西一起提交
# ★ 退出码不能取自管道末端（tr 恒 0）；git 在非仓库目录上返回 128 且 stdout 为空，
#   那样「不是仓库」会被读成「干净」，接着一路往下走。同一个坑在 check-sync.sh:2 段。
set +e
DIRTY_S=$(git -C "$SRC" status --porcelain 2>/dev/null)
DIRTY_S_RC=$?
set -e
DIRTY_S=$(printf '%s' "$DIRTY_S" | tr -d '\r')
if [ "$DIRTY_S_RC" -ne 0 ]; then
  echo "!! 读不出源码仓的 git 状态（git status 退出码 $DIRTY_S_RC）：$SRC 不是一个 git 仓库？"
  [ "$DRY" = "1" ] || exit 1
elif [ -n "$DIRTY_S" ]; then
  echo "!! 出包要求先把手上的改动提交掉（release 只提交它自己产生的东西）："
  echo "   源码仓："; echo "$DIRTY_S" | sed 's/^/     /'
  echo "   （或加 --dry-run 先看看流程）"
  [ "$DRY" = "1" ] || exit 1
fi

echo
echo "== 2/6 编译校验 =="
if [ "$DRY" = "1" ]; then echo "+ sh $TOOLS/run-compile.sh"; else sh "$TOOLS/run-compile.sh"; fi

if [ "$DO_TEST" = "1" ]; then
  echo
  echo "== 3/6 单测 =="
  # ★ 必须带 --ci：run-tests.sh 默认容忍「脚本自检文件缺失」而不失败（文件不在就只警告
  #   跳过——历史上它只存在于作者本机，PR #7 起进了 git，但误删/检出不全仍会静默降级）。
  #   但发版是最高风险的路径 —— 这批脚本自检如果静默没跑，Release 正文里写的基线数字就是假的。
  #   （条数不在这里写死：跑一次 `sh dsh-launcher-poc/scripts/test-scripts-posix.sh | tail -1`
  #    看它打印的「结果: PASS=N FAIL=M」。）
  #   发版机器的前置条件本来就比 clone 高（gh 登录、SDK、output/ 旧包），
  #   多这一条不构成额外门槛；缺文件时它会明说缺什么。
  if [ "$DRY" = "1" ]; then echo "+ sh $TOOLS/run-tests.sh --ci"; else sh "$TOOLS/run-tests.sh" --ci; fi
else
  echo; echo "== 3/6 单测（--no-test 跳过）=="
fi

echo
if [ "$DO_BUILD" = "1" ]; then
  echo "== 4/6 打包 =="
  if [ "$DRY" = "1" ]; then echo "+ sh $TOOLS/build-apk.sh"; else sh "$TOOLS/build-apk.sh"; fi
else
  echo "== 4/6 打包（--no-build 跳过）=="
fi

echo
echo "== 5/6 提交源码仓 =="
# ★ 这一步既「在当前分支提交」又「硬编码 push origin main」（原来是
#   `... commit -m "$MSG" && git push origin main`）。在 release/x 之类的分支上跑，
#   提交落在 x、push main 是空操作（git 打印 Everything up-to-date，退出码仍是 0），
#   脚本照旧打印「源码仓已推送」—— 包发出去，源码却没进 main，而且全程无声。
#   这里在动手前先拦住，而不是靠后面 push 报错碰运气。
BRANCH=$(git -C "$SRC" rev-parse --abbrev-ref HEAD 2>/dev/null | tr -d '\r')
if [ "$BRANCH" != "main" ]; then
  echo "!! 当前源码仓在分支 '$BRANCH'，不是 main。"
  echo "   本步骤会在当前分支提交、却只推送 main —— 那样提交会静默留在 '$BRANCH' 上，"
  echo "   发出去的包对应的源码进不了 main。请先切回 main 再发版："
  echo "     git -C \"$SRC\" switch main"
  [ "$DRY" = "1" ] || exit 6
fi
if [ "$DRY" = "1" ]; then
  echo "+ (源码仓，分支 $BRANCH) git add -A && git commit -m \"$MSG\" && git push origin main"
else
  # ★ 这里必须重新取当前工作区状态，不能用第 260 行附近的 $DIRTY_S：
  #   那个快照是在体检之前取的，而体检要求工作区干净，所以它恒为空。
  #   更关键的是 build-apk.sh 会往 tracked 文件（apk-archive/<ver>/SHA256SUMS）追加行，
  #   那个改动只在打包之后才出现 —— 用旧快照会让这一步永远跳过，
  #   结果 apk-archive 的校验值一直没被提交（R49 全项目审查 P0 发现）。
  set +e
  DIRTY_NOW=$(git -C "$SRC" status --porcelain 2>/dev/null)
  DIRTY_NOW_RC=$?
  set -e
  DIRTY_NOW=$(printf '%s' "$DIRTY_NOW" | tr -d '\r')
  if [ "$DIRTY_NOW_RC" -ne 0 ]; then
    echo "!! 提交前读不出 git 状态（退出码 $DIRTY_NOW_RC）—— 不敢盲目 add -A，中止。"
    exit 1
  fi
  if [ -n "$DIRTY_NOW" ]; then
    git -C "$SRC" add -A && git -C "$SRC" -c core.autocrlf=false commit -m "$MSG" && git -C "$SRC" push origin main
    echo "   源码仓已推送"
  else
    echo "   源码仓没有改动，跳过"
  fi
fi

if [ "$DO_RELEASE" = "1" ]; then
  echo
  echo "== 6/6 发 GitHub Release（APK 作附件）=="
  [ -f "$APK" ] || [ "$DRY" = "1" ] || { echo "!! 找不到 $APK（先去掉 --no-build 打包）"; exit 1; }
  TAG="v${RELVER}"
  NOTES="$ROOT/output/release-notes-${RELVER}.md"
  if [ "$DRY" = "1" ]; then
    # ★ dry-run 不能只打印 `gh release create`：那条命令在「TAG 已存在」时根本不会执行，
    #   真正会发生的是「覆盖」—— 而覆盖是不可逆的对外动作。以前的 dry-run 把这件事
    #   藏起来了，等于让人以为一切正常。这里把守卫的判断依据（本地 versionCode、
    #   线上最大值、目标是新建还是覆盖、要不要 --force）全部摆出来，但不联网、不改任何东西。
    #
    # ★ 不联网就不知道「这个 tag 线上到底有没有、旧附件是什么摘要」，所以这里**不打印**
    #   线上摘要，只如实说「真跑时会去取」—— 编一个 sha256 出来比不打印糟糕得多。
    apk_code "$APK" || true
    if [ -n "${APK_CODE:-}" ]; then
      echo "   本地 versionCode：$APK_CODE（gradle.properties dshVersionCode=$CODE）"
      # ★ 产物比真源旧是最容易被忽略的一种状态：gradle.properties 抬过 code，
      #   但 output/ 里那个 APK 是抬高之前打的。这时第 6 步会拿旧 code 的包去发版。
      if [ "$APK_CODE" != "$CODE" ]; then
        echo "   !! 注意：产物里的 code（$APK_CODE）与真源（$CODE）不一致 ——"
        echo "      output/ 里这个 APK 是旧包，真跑会发出去的正是它。请重新打包。"
      fi
    else
      echo "   本地 versionCode：读不到（$APK 缺失或找不到 aapt2）—— 真跑时第 6 步会因为无法出示 code 而中止"
    fi
    # ★ 这一段必须与实跑用**同一个判据**，否则 dry-run 就失去意义 —— 它的全部卖点是把
    #   真正会发生的事摆出来。原来这里用 `git rev-parse refs/tags`（本地判据）、却无条件
    #   打印 `--verify-tag`，而实跑（下方 gh release create 那段）用的是 `git ls-remote`
    #   （远端判据），且远端没有 tag 时**不带** --verify-tag。本仓的常态恰恰是"本地有、远端
    #   没有" ⇒ dry-run 与实跑在"最关键的那一个 flag"上相反，而且原来那句"拿不到 tag 就中止"
    #   与实跑分支的注释（"fix01~fix22 都是让 gh 自己造的 tag"）自相矛盾。
    #   ls-remote 只是读远端，不发任何东西，所以 dry-run 用它不违反"不联网不改动"。
    HGTTAG=$(git ls-remote --tags origin "refs/tags/$TAG" 2>/dev/null | head -1)
    if [ -n "$HGTTAG" ]; then
      echo "   远端已有 tag $TAG → 实跑用它发版（--verify-tag），tag 指向的树即出包源码"
      VERIFY_FLAG="--verify-tag"
    else
      echo "   远端还没有 tag $TAG → 实跑会**不带** --verify-tag，让 gh 按默认分支 HEAD 自动造一个。"
      echo "   也就是说这个 tag 不标记「出这份 APK 的源码」；要精确溯源请先手动："
      echo "     git tag -a \"$TAG\" -m \"$RELVER\" && git push origin \"$TAG\""
      VERIFY_FLAG=""
    fi
    echo "   gh release create $TAG \"$APK\" --title \"$RELVER\" --notes-file <docs/RELEASES.md 的本版段落> \\"
    echo "     ${PRE_FLAG:-（正式版，不加 --prerelease）} ${VERIFY_FLAG}"
    echo "   （发布类型由 dshVersion 的 -SNAPSHOT 后缀决定；--stable / --prerelease 可覆盖）"
    echo "   （线上已有同名 release 时改为 upload；同名附件内容不同则要求 --force，当前 --force=$FORCE）"
  else
    # Release 正文取自**面向用户**的 docs/RELEASES.md 里本版那一段。
    #
    # ★ 为什么不从 CHANGELOG 抠：仓库根还有一份只在本机工作区存在的 CHANGELOG（内部流水账，
    #   里面写着工作区机制、双仓布局、审查记录这些东西），那是给**我们自己**看的。
    #   公开仓面向用户，Release 页面更是用户第一眼看到的东西 —— 两者必须分开。
    #   所以：内部流水账归 CHANGELOG，公开发布说明归 docs/RELEASES.md（两仓共用、会推到公开仓）。
    # ★ R16/fix4：fix 段的标题格式是 `## <版本>（fixN，…）`（全角括号），不是 `-fixN` ——
    #   有标签时按 `## <版本>（<标签>` 精确锁定那一段；无标签（正式包）按 `## <版本>` 前缀。
    #   段的结束一律是**下一个 `## ` 标题**（此前用"前缀不匹配才停"的口径，
    #   同一版本的多段 fix 标题共享前缀，会把后面几段全部吞进来）。
    # 去掉段落末尾的 `---` 分隔线与空行：GitHub 自己会在正文与附件区之间画分隔线，
    # 我们再加一条就成了两条。同时去掉首尾空行，避免正文顶部/底部多出一截空白。
    # ★ 段标题就是产物版本串本身：`## 0.1.6-SNAPSHOT-fix26`，与 tag / APK 文件名完全同源
    #   （= dshVersion + "-" + dshFixLabel）。同源就没有「改名改一半」的对不上风险。
    if [ -n "$FIX_LABEL" ]; then SEC_PREFIX="## ${RELVER}"; else SEC_PREFIX="## ${VER}"; fi
    # ★ 必须**精确匹配整行**，不能用前缀。
    #   事故记录：原来写 `index($0,v)==1`（前缀匹配），而 `## …-fix2` 恰好是 `## …-fix26` 的
    #   前缀，于是抽 fix2 时把 fix26~fix20 七段全抽了出来、抽 fix1 时抽出 fix19~fix10 十段，
    #   线上那两个 Release 的正文因此是别的版本堆栈，用户找不到自己下载的那个包。
    #   判定：整行 == v，或 v 之后紧跟全角括号注释（`## 0.1.6-SNAPSHOT-fix9（已由…）`）。
    awk -v v="$SEC_PREFIX" '
      {
        hit = 0
        if ($0 == v) hit = 1
        else if (index($0, v) == 1 && index(substr($0, length(v)+1), "（") == 1) hit = 1
      }
      hit { f=1 }
      f && /^## / && !hit { exit }
      f { lines[++n] = $0 }
      END {
        last = n
        while (last > 0 && (lines[last] ~ /^[[:space:]]*$/ || lines[last] ~ /^-{3,}[[:space:]]*$/)) last--
        first = 1
        while (first < last && lines[first] ~ /^[[:space:]]*$/) first++
        for (i = first; i <= last; i++) print lines[i]
      }' "$SRC/docs/RELEASES.md" > "$NOTES"
    # ★ R49 修正：抽不到本版段落 ⇒ **中止**，不许发占位文案。
    #
    #   原来这里是 `|| printf '# %s\n\n（docs/RELEASES.md 里没有 %s 段落）\n' > "$NOTES"`
    #   —— 写一行"没找到段落"然后**照常发布**。这是一条静默失败路径：正文抽空了，
    #   流程不报警、不退出，用户看到的就是一句"没有段落"。
    #
    #   真实事故形态：用一段临时代码抽正文时版本串拼错（拼成 `0.1.6-SNAPSHOT-0.1.6-SNAPSHOT-fixNN`），
    #   13 个 release 的正文全空。当时若走的是这个脚本，13 个都会发成"没有段落"。
    #   发布是不可随意重来的对外动作，宁可停下来让人补文档。
    if [ ! -s "$NOTES" ]; then
      echo "!! 在 docs/RELEASES.md 里找不到 $SEC_PREFIX 的段落（版本串 $RELVER）" >&2
      echo "   发布中止。请先补上该版本的说明，或用 grep 确认段落标题写法：" >&2
      echo "     grep -n '^## ' \"$SRC/docs/RELEASES.md\" | head" >&2
      echo "   注意标题必须是 '## $RELVER'（与 gradle.properties 的 dshVersion + dshFixLabel 同源）。" >&2
      exit 1
    fi

    # ★ 只附一行 sha256 —— 学 Aegis / NewPipe 的做法：正文里不再重复文件名和体积。
    #   APK 附件就在本页面上（GitHub 自己会列出文件名与大小），再写一遍纯属噪音；
    #   校验值本身有用（防止下到半截的包），保留但压成一行。
    SUM=$(sha256sum "$APK" 2>/dev/null | awk '{print $1}')
    if [ -n "$SUM" ]; then
      printf '\n---\n\nsha256: `%s`\n' "$SUM" >> "$NOTES"
    fi
    if command -v gh >/dev/null 2>&1; then
      # ================================================================
      # 线上守卫：发版是全流程里唯一「删不掉重来」的一步
      # ================================================================
      #
      # 原来的写法（本轮修掉的）：
      #   if gh release view "$TAG" ... >/dev/null 2>&1; then
      #     gh release edit ... --notes-file; gh release upload "$TAG" ... --clobber
      #   else gh release create ...; fi
      # 三个毛病：
      #   ① 「已存在」= 一行 echo 之后直接 clobber。gh release upload --help 原文：
      #      "existing assets are deleted before new assets are uploaded.
      #       If the upload fails, the original assets will be lost."
      #      —— 先删线上附件再传，传到一半断网就没有这个附件了。
      #   ② `gh release view >/dev/null 2>&1` 把「404 不存在」和「网络抖动 / 未登录 / 401」
      #      混成同一个假分支，于是 gh 出故障时会去走 release create。
      #   ③ 完全不看线上同名附件的内容、也不看 versionCode，于是 0.1.6-SNAPSHOT-fix22 这个
      #      带 fix 标签的 tag 可以在内容不同的情况下被静默顶掉（线上 fix22 是 code 132
      #      的包，本地 output/ 里同名的是 code 128 的包）。
      #
      # 现在的规矩（退出码见文件头）：
      #   线上状态**无法确认** → 什么都不动，exit 2（fail-closed，不再猜）
      #   线上已有 + 同名附件内容**不同** → 只有 --force 才放行，否则 exit 3
      #   线上已有 + 内容**完全相同** → 不重传（重传没有意义，还多一次 --clobber 风险窗口）
      #   versionCode 不严格大于线上最大值 → 只有 --force 才放行，否则 exit 5
      #
      # ★ 为什么用 tag 里的 dshVersionCode 当线上基准，而不是下载 APK 用 aapt2 读：
      #   releases API 不返回 versionCode，每个附件约 159MB，逐个下载不现实。
      #   代价是 base tag 的 tag 内 code(107) 与线上真包(106) 差 1（tag 是事后回填的），
      #   这一点偏差只会让闸门更严，不会放过撞号。
      tmp_dir || { echo "!! 无法创建临时目录，守卫无法执行"; exit 1; }
      # ★ 清理与"中止"必须分成两条路径。原来写成 `trap 'rm -rf "$TMPD"' EXIT HUP INT TERM`：
      #   handler 只删临时目录、**不 exit**，dash 从 handler 返回后继续往下跑 —— 实测 SIGTERM
      #   之后仍然执行到 `gh release upload`。而这段正是文件自己标注为"唯一删不掉重来的一步"
      #   （下面 delete-asset 之后才 upload，两步之间中断线上会缺这个附件）。
      #   换句话说，那个 trap 把"信号 = 中止"改成了"信号 = 清理完继续干"。
      trap 'rm -rf "$TMPD"' EXIT
      trap 'rm -rf "$TMPD"; exit 130' HUP INT TERM

      # --- 1) 三态探测：把「不存在」和「问不到」彻底分开 ---
      set +e
      PROBE=$(gh api "repos/$REPO/releases/tags/$TAG" \
                --jq '.assets[]? | "\(.name)\t\(.digest)"' 2>&1)
      PRC=$?
      set -e
      if [ "$PRC" -eq 0 ]; then
        STATE=present
        printf '%s\n' "$PROBE" | tr -d '\r' > "$TMPD/assets.txt"
      elif printf '%s' "$PROBE" | grep -q 'HTTP 404'; then
        STATE=absent
        : > "$TMPD/assets.txt"
      else
        STATE=unknown
      fi

      if [ "$STATE" = "unknown" ]; then
        echo "!! 无法确认线上 $TAG 的状态，本次不发版（线上一个字节都没动）。" >&2
        printf '%s\n' "$PROBE" | head -5 | sed 's/^/     /' >&2
        echo "   常见原因：未 gh auth login / 令牌过期 / 网络不通 / API 限流。" >&2
        echo "   确认网络与登录后重跑；若确实要跳过检查，用 --force（不建议）。" >&2
        [ "$FORCE" = "1" ] || exit 2
        echo "   --force：把未知状态当作「不存在」继续（风险自负）"
        STATE=absent
      fi

      # --- 2) versionCode 闸门：装得上才不会要用户卸载 ---
      apk_code "$APK" || true
      if [ -n "${APK_CODE:-}" ]; then
        # 线上 tag 名列表：只有这一步联网，随后算 code 全靠本地 tag（见 online_max_code）。
        #
        # ★ 这里必须显式接住 gh 的退出码。写成 `gh ... | tr -d '\r' > file` 时，
        #   管道的状态是 tr 的，gh 失败也返回 0、文件变空、MAXC=0，
        #   于是「线上最大 code」被算成 0，闸门对任何 code 都放行 —— 那是 fail-open。
        set +e
        ONLINE_TAGS=$(gh api --paginate "repos/$REPO/releases?per_page=100" --jq '.[].tag_name' 2>&1)
        TRC=$?
        set -e
        if [ "$TRC" -ne 0 ]; then
          echo "!! 取不到线上 release 列表，无法计算线上最大 versionCode。" >&2
          printf '%s\n' "$ONLINE_TAGS" | head -3 | sed 's/^/     /' >&2
          echo "   没有这个数就无法判断新包能不能覆盖安装，本次不发版（线上未改动）。" >&2
          [ "$FORCE" = "1" ] || exit 2
          echo "   --force：跳过 versionCode 闸门（风险自负）"
          ONLINE_TAGS=""
        fi
        printf '%s\n' "$ONLINE_TAGS" | tr -d '\r' > "$TMPD/online-tags.txt"
        online_max_code "$TMPD/online-tags.txt"
        # ★ 扫描失败必须 fail-closed。MAXC 在失败时是 0，而 0 会让下面那条
        #   `APK_CODE -le MAXC` 判据对任何 code 都放行 —— "没算出来"绝不能等于"没有更大的"。
        if [ -n "$ONLINECODE_ERR" ]; then
          echo "!! 无法确认线上的 versionCode 最大值：$ONLINECODE_ERR" >&2
          echo "   读不出线上最大 code 就无法判断新包能不能覆盖安装。" >&2
          echo "   线上未改动。先修好 tag（git fetch --tags / 检查本地是否缺 tag）再发版。" >&2
          [ "$FORCE" = "1" ] || exit 2
          echo "   --force：跳过 versionCode 闸门（风险自负）"
          APK_CODE=0; MAXC=0
        fi
        if [ -n "$MISSINGT" ]; then
          # 线上存在但本地没 fetch 的 tag，其 code 拿不到 —— 说出来，别让它静默拉低 MAXC。
          echo "   [warn] 这些线上 tag 本地没有（git fetch --tags），其 versionCode 未计入：$MISSINGT"
        fi
        echo "   versionCode：本地 $APK_CODE / 线上最大 $MAXC${MAXT:+（$MAXT）}"
        # 产物 code 与真源不一致时，闸门拿出来比较的其实是旧包 —— 一定要说出来，
        # 否则「本地 133 > 线上 132，放行」这种结论会建立在过期产物上。
        if [ "$APK_CODE" != "$CODE" ]; then
          echo "   [warn] 产物 code（$APK_CODE）与 gradle.properties 的 dshVersionCode（$CODE）不一致："
          echo "          要发的这个 APK 是旧包（code 还是上一次打包时的值）。"
        fi
        if [ "$APK_CODE" -le "$MAXC" ] && [ "$FORCE" != "1" ]; then
          echo "!! 本地 versionCode=$APK_CODE 没有严格大于线上最大 $MAXC${MAXT:+（$MAXT）}" >&2
          echo "   这样发出去，已装 $MAXT 的设备升级会失败：" >&2
          echo "     INSTALL_FAILED_VERSION_DOWNGRADE（新包 code 不大于已装）" >&2
          echo "     INSTALL_FAILED_UPDATE_INCOMPATIBLE（同 code 不同签名）" >&2
          echo "   两种都要用户先卸载，等于丢数据。请先把 gradle.properties 的" >&2
          echo "   dshVersionCode 抬高到 $((MAXC + 1)) 或以上，再重新打包。" >&2
          exit 5
        fi
      else
        echo "!! 读不到 $APK 的 versionCode（文件缺失或找不到 aapt2），无法执行 versionCode 闸门。" >&2
        echo "   这一条正是用来挡 INSTALL_FAILED_VERSION_DOWNGRADE 的，不能静默跳过。" >&2
        echo "   装好 Android SDK build-tools（aapt2）后重跑；确知无需检查时用 --force。" >&2
        [ "$FORCE" = "1" ] || exit 1
      fi

      # --- 3) 内容比对：按**摘要**而不是文件名/大小（同尺寸不同内容确实存在） ---
      by_digest "$SUM"
      if [ "$STATE" = "present" ] && [ "$BY_HIT" != "0" ]; then
        echo "   线上已有内容完全相同的附件：$BY_NAME（sha256 一致）"
        echo "   不重传 —— 重传只会多一次「先删后传」的风险窗口，内容不会变。"
        echo "   若只是想更新 Release 正文，下面仍会执行 release edit。"
        SKIP_UPLOAD=1
      else
        SKIP_UPLOAD=0
      fi

      # --- 4) 覆盖一个内容不同的已发布物：认内容，不认 tag 名 ---
      #
      # ★ 为什么不在「线上已有该 tag」时一律拒绝：本项目的历史工作流就是「同一版本重发修好的包」
      #   （fix01~fix22 全这么来的，原脚本那段注释也写着「覆盖附件与说明」）。拿 tag 存在与否
      #   当闸门，等于把正常流程逼成每次无脑加 --force。
      # ★ 也不能反过来「名字一样就认了」：线上 fix22 是 code 132 的包，本地同名的是 code 128，
      #   名字一样、内容两回事。
      #   所以闸门落在「内容是否相同」上：相同 → 放行且不重传；不同 → 必须 --force。
      #
      # ★ 真正的不可逆风险在 --clobber 的「先删后传」，本脚本堵不了（gh 的实现）。
      #   能做的是：①内容相同的重发直接跳过，少一次风险窗口；②覆盖前把旧摘要落盘留痕。
      if [ "$STATE" = "present" ] && [ "$SKIP_UPLOAD" = "0" ]; then
        echo "   线上 $TAG 已存在，且同名附件内容与本次不同（或换了附件名）："
        while IFS= read -r line; do [ -n "$line" ] && printf '     线上：%s\n' "$(printf '%s' "$line" | tr '\t' ' ')"; done < "$TMPD/assets.txt"
        echo "     本次：$ASSET  sha256:$SUM"
        if [ "$FORCE" != "1" ]; then
          echo "!! 拒绝覆盖已发布的线上附件（线上未改动）。" >&2
          echo "   确认这就是要顶掉旧包的重发，再显式加 --force：" >&2
          echo "     sh tools/release.sh --force" >&2
          exit 3
        fi
        write_audit "$TAG"
        # 换了附件名（例如整理过版本串）时，线上旧名附件会在 upload 之后**留着**——
        # 同一个 Release 下挂两个 APK，用户很可能下错那个旧的。这里点名提醒。
        OLD_ONLINE=$(awk -F'\t' -v n="$ASSET" '$1 != n { print $1; exit }' "$TMPD/assets.txt" 2>/dev/null || true)
        if [ -n "$OLD_ONLINE" ]; then
          echo "   注意：本次附件名 $ASSET 与线上旧附件名 $OLD_ONLINE 不同；"
          echo "         上传后旧附件仍会留在页面上（内容不同！）。需要清掉请手动到 Release 页面删，"
          echo "         否则文档里指向旧名的下载链接会拿到旧包。"
        fi
      fi

      if [ "$STATE" = "present" ]; then
        # 正文更新照旧（--notes-file 覆盖正文）。附件只在内容不同时传。
        #
        # ★ 这里必须显式带 --prerelease=$PRE_VAL：`gh release edit` 不带这个参数时
        #   是「保持原样」，而存量 release 全是 prerelease=true。若只在 create 时设、
        #   edit 时不设，正式版第一次发布后哪怕重新 edit 正文也永远翻不成正式版
        #   （`gh release edit --help` 里 --prerelease 是 `--prerelease[=true|false]`
        #   布尔开关，支持显式 false）。
        gh release edit "$TAG" -R "$REPO" --notes-file "$NOTES" --prerelease="$PRE_VAL" >/dev/null
        if [ "$SKIP_UPLOAD" = "0" ]; then
          # 注意：gh 没有「原子替换」。这里删旧名 + 传新名，两步之间若中断，
          # 线上会暂时没有这个附件（内容本身有本地 output/ 与覆盖留痕日志可查）。
          # 想彻底避开这个窗口只能「先传临时名、再改名」，gh 不支持改名，故未采用。
          if awk -v n="$ASSET" -F'\t' '$1 == n { found=1 } END { exit !found }' "$TMPD/assets.txt" 2>/dev/null; then
            echo "   删除线上同名旧附件 $ASSET"
            gh release delete-asset "$TAG" "$ASSET" -R "$REPO" --yes >/dev/null
          fi
          gh release upload "$TAG" "$APK" -R "$REPO"
        fi
      else
        # ★ 不无条件加 --verify-tag：本项目每次新 fix 都是全新 tag，本地有、远端没有，
        #   硬要求远端先有 tag 会把正常流程全部挡死（fix01~fix22 都是让 gh 自己造的 tag）。
        #   但 gh 自己造 tag 时是**按默认分支 HEAD** 指过去，与本地产物是哪棵树无关 ——
        #   这个事实必须说出来，不能让人以为 tag 就是出这份 APK 的源码。
        HGTTAG=$(git ls-remote --tags origin "refs/tags/$TAG" 2>/dev/null | head -1)
        if [ -n "$HGTTAG" ]; then
          gh release create "$TAG" "$APK" -R "$REPO" \
            --title "$RELVER" --notes-file "$NOTES" --prerelease="$PRE_VAL" --verify-tag
        else
          echo "   远端还没有 tag $TAG：gh 会按**默认分支当前 HEAD** 自动创建一个。"
          echo "   也就是说这个 tag 不标记「出这份 APK 的源码」，要精确溯源请先手动："
          echo "     git tag -a \"$TAG\" -m \"$RELVER\" && git push origin \"$TAG\""
          gh release create "$TAG" "$APK" -R "$REPO" \
            --title "$RELVER" --notes-file "$NOTES" --prerelease="$PRE_VAL"
        fi
      fi

      # ★ 正向验证：发完必须回读线上附件摘要与本地比对。
      #   原来这段代码只写不查 —— 存量线上 release 的正文里一次 sha256 都没有，
      #   说明「正文带校验值」这条能力从未被验证过是否真的生效。
      #   复验：gh api "repos/$REPO/releases?per_page=100" --jq '[.[]|select(.body|test("sha256"))]|length'
      set +e
      VOUT=$(gh api "repos/$REPO/releases/tags/$TAG" \
               --jq ".assets[]? | select(.name == \"$ASSET\") | .digest" 2>&1)
      VRC=$?
      set -e
      VSUM=$(printf '%s' "$VOUT" | tr -d '\r' | sed 's/^sha256://' | head -1)
      if [ "$VRC" -ne 0 ] || [ "$VSUM" != "$SUM" ]; then
        echo "!! 发布后回读校验未通过：线上 $ASSET 的 sha256 读作 '$VOUT'，本地是 $SUM" >&2
        echo "   附件可能没传上去或传坏了，请立刻到 Release 页面核对：" >&2
        echo "     https://github.com/$REPO/releases/tag/$TAG" >&2
        exit 1
      fi
      echo "   回读校验：线上 $ASSET sha256 = $VSUM（与本地一致）"
      echo "   https://github.com/$REPO/releases/tag/$TAG"
    else
      echo "!! 找不到 gh（GitHub CLI）。APK 已就绪，手动发版："
      echo "   1) 打开 https://github.com/$REPO/releases/new?tag=$TAG"
      echo "   2) 标题填 $RELVER，说明用 $NOTES，附件选 $APK"
      echo "   3) 发版前请先确认线上没有内容不同的同名附件（本脚本的守卫此时没有生效）"
    fi
  fi
else
  echo; echo "== 6/6 发版（--no-release 跳过）=="
  echo "   APK：$APK"
fi

if [ "$DRY" = "1" ]; then
  echo; echo "== DRY-RUN 结束：以上是完整流程，什么都没改 =="
fi
