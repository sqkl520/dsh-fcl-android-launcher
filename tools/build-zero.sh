#!/bin/sh
# build-zero.sh —— 按补零编号 fix01~fix22 重建全部 APK
#
# 背景：GitHub Releases 按 tag 名的**字符串**降序排列，fix9 > fix8 > … > fix22
# （字符 '9' 比 '2' 大）。补零后 fix22 > fix21 > … > fix01，字符串序等于数字序。
#
# 为什么必须**重新出包**而不是改包里的字符串：versionName 是编译进
# AndroidManifest.xml（二进制 AXML）和 classes.dex 的，fix1 → fix01 长度变了，
# 不能用等长替换改包。
#
# ★ 这个脚本是可复现的：映射（fix 号 ↔ versionCode ↔ 源码提交）全部从 git tag 现推，
#   不依赖任何临时文件。上一版依赖 /tmp/final-map.txt —— 那个文件是当次会话的产物，
#   会话结束就没了，脚本因此变成跑不起来的死代码。
#
# 用法：sh tools/build-zero.sh [输出目录]
#       默认输出到**仓库内**的 output/_zero/（已被 .gitignore 忽略）
#
# ★ 2026-12-05 事故教训：这个脚本原来默认输出 `D:\Projects\_zero`、worktree 建在
#   `D:\Projects\_z-*` —— 全在仓库外。结果另一轮"清理残留"把它们当无主垃圾永久删了
#   （_zero 3.34 GB 没进回收站）。仓库外的目录在 `git status` 里不显示、也没 ignore 标记，
#   从任何清理脚本的视角看都和垃圾没区别。
#   现在固定放仓库内：output/_zero 已随 output/ 一起被忽略；
#   worktree 放 build/_zwork（build/ 也是既有的忽略项）。
#   **不要再把产物写出仓库。**
set -eu

MAIN=$(cd "$(dirname "$0")/.." && pwd)
OUT=${1:-$MAIN/output/_zero}
WORKROOT=$MAIN/build/_zwork
mkdir -p "$OUT" "$WORKROOT"

cd "$MAIN"

# fail-fast：fix02~fix05 打 fordebug 变体，签名配置 FCLDebugKey 指向 debug-key.jks
# （fix02~05 的 tag 树解析到 worktree 根、现行 main 解析到 .config/——见 prep 段注释；
# *.jks 被 .gitignore 排除，worktree 里天然没有，由 prep 段从 $MAIN/.config/ 拷贝）。
# 主仓没有这份密钥时这四个目标必然在签名阶段失败，与其烧完 22 个 worktree 再从一堆
# FAIL 里找根因，不如现在就报清楚。
if [ ! -f "$MAIN/.config/debug-key.jks" ]; then
  echo "!! 缺少 $MAIN/.config/debug-key.jks —— fix02~fix05 的 fordebug 变体签名要用它。"
  echo "!! 请把 debug-key.jks 放到 $MAIN/.config/ 后重跑。中止（fix02~05 必挂，跑了也是白烧）。"
  exit 1
fi
echo "debug-key.jks 就绪（fix02~05 的 fordebug 签名用）"

for tag in $(git tag --list "v0.1.6-SNAPSHOT-fix*" | sort); do
  # 从 tag 名取补零编号（fix01 → 01）
  ZERONUM=${tag##*-fix}
  # tag 指向的提交（annotated tag 要解引用到 commit）
  COMMIT=$(git rev-parse "refs/tags/$tag^{commit}")
  # versionCode 从该提交的 gradle.properties 读 —— 它是版本号的唯一真源
  CODE=$(git show "$COMMIT:gradle.properties" | sed -n 's/^dshVersionCode=//p')
  [ -n "$CODE" ] || { echo "!! $tag: 读不到 dshVersionCode，跳过"; continue; }

  echo "════ fix$ZERONUM (code $CODE, commit $COMMIT) ════"
  # worktree 放仓库内（build/ 已被忽略），别放 D:\Projects 根下
  WT="$WORKROOT/_z-$ZERONUM"
  git worktree remove "$WT" --force >/dev/null 2>&1 || true
  rm -rf "$WT"
  git worktree add --detach "$WT" "$COMMIT" >/dev/null 2>&1

  # 不入 Git 的大件：SDK 路径、rootfs、签名密钥
  cp "$MAIN/local.properties" "$WT/" 2>/dev/null || true
  mkdir -p "$WT/FCL/src/main/assets/dsh/rootfs" "$WT/release-key"
  cp "$MAIN/FCL/src/main/assets/dsh/rootfs/rootfs.tar.xz" "$WT/FCL/src/main/assets/dsh/rootfs/" 2>/dev/null || true
  cp -r "$MAIN/FCL/src/main/assets/dsh/rootfs/opt" "$WT/FCL/src/main/assets/dsh/rootfs/" 2>/dev/null || true
  cp "$MAIN/release-key/dsh-release.jks" "$WT/release-key/" 2>/dev/null || true
  # debug 签名密钥。★ 两个位置都要放：fix02~05 的 tag 树里 FCLDebugKey 的 storeFile 是
  # `file("../debug-key.jks")`（相对 FCL 模块 = **worktree 根**），而现行 main 的 build.gradle.kts
  # 已改为 `.config/debug-key.jks` —— 历史 tag 按 tag 树自己的 gradle 解析，两个位置各拷一份
  # 才能同时覆盖「重建 fix02~05」与「worktree 里跑现行 gradle」两种情形。
  # key-store.jks 同理（FCLKey 的 storeFile，fix02~05 的 release 变体引用它）。
  cp "$MAIN/.config/debug-key.jks" "$WT/" 2>/dev/null || true
  cp "$MAIN/.config/key-store.jks" "$WT/" 2>/dev/null || true
  mkdir -p "$WT/.config"
  cp "$MAIN/.config/debug-key.jks" "$WT/.config/" 2>/dev/null || true
  cp "$MAIN/.config/key-store.jks" "$WT/.config/" 2>/dev/null || true

  # 把 label 与 versionCode 钉死成"这个 tag 应该有"的值。
  # ★ 用 awk 而不是 sed：有的历史提交（fix02）的 gradle.properties 里
  #   **根本没有** dshFixLabel 这一行，sed 的 `s/^dshFixLabel=.*/…/` 匹配不到就
  #   什么也不做，那个版本会打出一个没有 fix 后缀的版本名。awk 保证"有就替换、没有就补"。
  awk -v n="$ZERONUM" -v c="$CODE" '
    /^dshVersionCode=/ { print "dshVersionCode=" c; next }
    /^dshFixLabel=/    { print "dshFixLabel=fix" n; next }
    { print }
  ' "$WT/gradle.properties" > "$WT/gradle.properties.tmp"
  mv "$WT/gradle.properties.tmp" "$WT/gradle.properties"
  grep -q '^dshFixLabel=' "$WT/gradle.properties" || \
    printf 'dshFixLabel=fix%s\n' "$ZERONUM" >> "$WT/gradle.properties"

  # ★ fix02~fix05 当年打的是 fordebug 变体（包名带 .debug、用 debug-key.jks），
  #   因为那时 release 变体用的是 key-store.jks，而它的密码早已不在任何配置文件里。
  #   实测原始 fix2~fix5 的 APK 包名正是 com.dsh.fcl.androidlauncher.debug。
  #   重编必须用同一个变体，否则签名与包名都和已发布的包对不上。
  case "$ZERONUM" in
    02|03|04|05) VARIANT=":FCL:assembleFordebug" ;;
    *)           VARIANT=":FCL:assembleRelease" ;;
  esac

  # ★ 构建失败不中止整个循环（set -e 会因这条命令非零退出码把 fix06~22 全部带死）：
  #   失败只打一行提示，让下面的 APK 检测段自然报 FAIL，单 tag 失败不拖死全循环。
  if ( cd "$WT" && ./gradlew --no-daemon -Darch=arm64 $VARIANT ) >"$OUT/b$ZERONUM.log" 2>&1; then :; else
    echo "   FAIL(构建) 见 $OUT/b$ZERONUM.log"
  fi

  APK=$(ls -t "$WT"/FCL/build/outputs/apk/*/*.apk 2>/dev/null | head -1)
  DEST="$OUT/dsh-fcl-android-launcher-0.1.6-SNAPSHOT-fix$ZERONUM-arm64.apk"
  if [ -n "$APK" ]; then
    # ★ 已存在先改名备份，绝不覆盖（output/ 老包永久保留的规矩，见仓库根 CLAUDE.md）
    [ -f "$DEST" ] && mv "$DEST" "$DEST.bak-$(date +%Y%m%d%H%M%S)"
    cp "$APK" "$DEST"
    echo "   OK $(stat -c%s "$DEST") 字节"
  else
    echo "   FAIL 见 $OUT/b$ZERONUM.log"
  fi
  git worktree remove "$WT" --force >/dev/null 2>&1 || true
done

echo "== 完成：$OUT =="
