#!/bin/sh
# check-sync.sh —— 一致性体检（电脑 / 手机都能跑，纯 POSIX sh）
#
# 查三件事：
#   1. 版本号单一来源：gradle.properties 的 dshVersion == 文档里声明的「当前版本」== APK 产物文件名
#   2. 仓库 status 是否干净
#   3. 是否与远端同步
#
# 用法：sh check-sync.sh [--offline]     （--offline 跳过第 3 项，不联网）
# 退出码：0 = 全部通过；1 = 有 FAIL
#
# ★ 2026-11-23：快照仓已删除（作者决定）。本脚本原来是「两仓体检」，现在只体检
#   **源码仓**。内部文档（BUGLEDGER / DEV-PLAN / LESSONS / reports 等）已移到
#   `D:\Projects\_dsh-internal-docs`，不在任何仓库里，本脚本不再涉及它们。
set -u

ROOT=$(cd "$(dirname "$0")/.." && pwd)
if [ -n "${SRC:-}" ]; then SRC="$SRC"; elif [ -f "$ROOT/settings.gradle.kts" ]; then SRC="$ROOT"; else SRC="$ROOT/dsh-fcl-android-launcher"; fi
[ -d "$SRC" ] || { echo "!! 找不到源码仓库：$SRC（用 SRC=<路径> 指定）"; exit 1; }

FAIL=0
ok()   { echo "  [OK]   $1"; }
bad()  { echo "  [FAIL] $1"; FAIL=1; }
warn() { echo "  [WARN] $1"; }

OFFLINE=0
[ "${1:-}" = "--offline" ] && OFFLINE=1

echo "=============================================="
echo " 1. 版本号单一来源"
echo "=============================================="
PROPS="$SRC/gradle.properties"
VER=$(sed -n 's/^dshVersion=//p' "$PROPS" 2>/dev/null | tr -d '\r' | head -1)
CODE=$(sed -n 's/^dshVersionCode=//p' "$PROPS" 2>/dev/null | tr -d '\r' | head -1)
if [ -n "$VER" ]; then ok "gradle.properties: dshVersion=$VER (code=$CODE)"; else bad "gradle.properties 缺少 dshVersion="; VER="?"; fi

# ★ versionCode 必须是数字，且必须**严格大于**所有已发布 tag 里的最大值。
#   原来这里只把 CODE 读出来打印在括号里，全脚本再无第二处引用 —— 也就是说
#   「versionCode 单调递增」这条发版前提从来没被检查过。后果不是脚本报错，
#   而是发出去的包在用户机上 INSTALL_FAILED_VERSION_DOWNGRADE：用户必须先卸载
#   （连同数据）才能装，等于丢数据。这正是 release.sh 第 6 步那道闸门要挡的事，
#   但它只在**发版那一刻**才跑；体检阶段就该先看见。
#
# ★ 判据取「所有本地 tag 的 gradle.properties」而不是线上 API：
#   · 线上 releases API 不返回 versionCode，逐个下附件（每个约 159MB）不现实；
#   · tag 里就有一份出包时的 gradle.properties，`git grep` 一次扫完
#     （复验耗时：time git grep -n '^dshVersionCode=' $(git tag --list 'v*') -- gradle.properties）。
#   · 已知偏差：base tag v0.1.6-SNAPSHOT 的 tag 内 code(107) 与线上真包(106) 差 1
#     （tag 是事后回填的）。方向只会让这条检查更严，不会放过撞号。
case "$CODE" in
  '') bad "gradle.properties 缺少 dshVersionCode=（发版闸门无法判定能否覆盖安装）" ;;
  *[!0-9]*) bad "dshVersionCode 不是纯数字（读到 '$CODE'）" ;;
  *)
    if command -v git >/dev/null 2>&1 && [ -d "$SRC/.git" ]; then
      # ★ 判据必须排除「当前 dshFixLabel 对应的那个 tag」，否则正常状态会被判红。
      #   dshVersionCode 与 dshFixLabel 是一对：fix22 发布时 code=132，此后工作区
      #   一直保持 fix22/132 直到下一轮抬 label。此时 code 等于已发布最大值是**正确**的，
      #   不是撞号。真正的撞号是「code 与别的 fix 重复」或「新 fix 用了不大于旧的 code」。
      #   实测：不排除时本仓当前 HEAD（fix22 / 132）会被误报 FAIL。
      CUR_TAG=""
      # 这里必须**就地**再读一次 dshFixLabel：下面第 3 段（fix 标签 vs 公开发布）里的
      # $FIXLBL 是在 180 行之后才赋值的，本段在它之前 —— 直接用会永远拿到空字符串，
      # 于是「当前 fix 自己的 tag」永远排除不掉，当前 HEAD 会被误判撞号。
      _fixlbl_now=$(sed -n 's/^dshFixLabel=//p' "$PROPS" 2>/dev/null | tr -d '\r' | head -1)
      [ -n "$_fixlbl_now" ] && CUR_TAG="v${VER}-${_fixlbl_now}"
      # ★ 一次 git grep 扫全部 tag，输出形如 `v0.1.6-SNAPSHOT-fix22:gradle.properties:dshVersionCode=132`。
      #   不能写成「逐 tag `git show <t>:gradle.properties`」：那要对每个 tag fork 一个
      #   git 进程，实测本机 22 个 tag 的循环要两分多钟（2m12s），而单次 `git grep`
      #   扫全部 tag 是秒级。这个脚本每次体检都要跑，两分钟不可接受。
      #   复验：time git grep -n '^dshVersionCode=' $(git tag --list 'v*') -- gradle.properties
      #   （不写 set +e / set -e：本脚本没有 set -e，那对会把它永久打开。见第 2 段注释。）
      # ★ 仓库里一个 v* tag 都没有时（刚 init 的仓 / 干净演示仓），`git grep` 不带任何
      #   tag 参数会退化为扫**工作区**：行形如 `gradle.properties:31:dshVersionCode=133`
      #   （无 tag 前缀），下面 `_t=${_line%%:*}` 会解析出假 tag "gradle.properties"，
      #   若 code 恰好等于 CODE 就误报撞号、整个脚本 FAIL。本段原有的注释一直承诺
      #   「没有 tag 时 warn 跳过（首个版本？）」，这里补上真正的空判：先取 tag 列表，
      #   空则 warn 后整段跳过。
      _all_tags=$(git -C "$SRC" tag --list 'v*' | tr -d '\r')
      if [ -z "$_all_tags" ]; then
        warn "没有任何 v* tag，跳过 versionCode 单调性检查（首个版本？）"
      else
        # $_all_tags 不加引号展开是故意的 —— tag 名不含空格（与原 $(git tag --list) 同理）。
        TAG_CODES=$(git -C "$SRC" grep -n '^dshVersionCode=' $_all_tags \
                      -- gradle.properties 2>/dev/null | tr -d '\r')
        MAX_OTHER=0; MAX_OTHER_TAG=""; DUP_TAG=""
        # IFS 用换行：tag 名里不会有空格，但路径里可能有 —— 按行读最稳
        _oldifs=$IFS; IFS='
'
        for _line in $TAG_CODES; do
          _t=${_line%%:*}
          _rest=${_line#*:}
          _c=${_rest##*dshVersionCode=}
          case "$_c" in ''|*[!0-9]*) continue ;; esac
          [ "$_t" = "$CUR_TAG" ] && continue
          [ "$_c" = "$CODE" ] && DUP_TAG="$_t"
          if [ "$_c" -gt "$MAX_OTHER" ]; then MAX_OTHER="$_c"; MAX_OTHER_TAG="$_t"; fi
        done
        IFS=$_oldifs
        if [ -n "$DUP_TAG" ]; then
          bad "dshVersionCode=$CODE 与已发布 tag $DUP_TAG 重复（同 code 不同内容 ⇒ 用户机上 INSTALL_FAILED_UPDATE_INCOMPATIBLE）"
        elif [ "$MAX_OTHER" -eq 0 ]; then
          warn "除当前 fix 外没有其他带 dshVersionCode 的 tag，跳过单调性检查（首个版本？）"
        elif [ "$CODE" -le "$MAX_OTHER" ]; then
          bad "dshVersionCode=$CODE 没有严格大于其他已发布 tag 的最大值 $MAX_OTHER（$MAX_OTHER_TAG）→ 本该是 $((MAX_OTHER + 1)) 或更大"
        else
          ok "dshVersionCode=$CODE 严格大于其他已发布 tag 的最大值 $MAX_OTHER（单调）"
        fi
      fi
    else
      warn "不在 git 仓库里，跳过 versionCode 单调性检查"
    fi
    ;;
esac

# 文档里声明的版本号：只在「声明处」比对，不在历史记录里比对
#   声明处 = README.md / README-EN.md 的 badge、docs/RELEASES.md 的 `## <版本>` 标题
# ★ 2026-11-23 修：去掉了 docs/INDEX.md 与 docs/CHANGELOG.md 两条。
#   这两个文件是**内部文档**，已移到 D:\Projects\_dsh-internal-docs，在本仓库既不存在
#   （`ls` 确认 no such file）也不被 Git 跟踪，同时已列进 ws-tools/exclude.source-repo。
#   保留它们只会每跑一次体检就打两行「缺少 …」的假噪音，掩盖真正的问题。
# ★ 反过来也要守住：以后谁把声明版本号的文档移出/改名，必须同时迁移这里的校验，
#   否则版本号就失去了一处守卫 —— 那正是本脚本存在的唯一理由。
check_decl() {
  f="$1"; pat="$2"; label="$3"
  [ -f "$f" ] || { warn "缺少 $f"; return; }
  got=$(sed -n "$pat" "$f" | head -1 | tr -d '\r')
  # 基础版本比对：`0.1.6` 与 `0.1.6-SNAPSHOT` 视为一致（标题写基础版本 + 构建编号，
  # 而 dshVersion 带 `-SNAPSHOT` 预发布后缀。两者是同一个版本线。）
  got_base=$(echo "$got" | sed -n 's/-SNAPSHOT$//p'); [ -n "$got_base" ] || got_base="$got"
  ver_base=$(echo "$VER" | sed -n 's/-SNAPSHOT$//p'); [ -n "$ver_base" ] || ver_base="$VER"
  if [ -z "$got" ]; then warn "$label：没找到声明行（模式不匹配？）"
  elif [ "$got" = "$VER" ] || [ "$got_base" = "$ver_base" ]; then ok "$label = $got"
  else bad "$label = $got（应为 $VER）"; fi
}
# docs/RELEASES.md 是**面向用户**的发布说明（会推到公开仓），最新那版必须与真源一致。
# 格式是 `## <版本>` 开头的二级标题；取第一个匹配（文件按"最新在最上面"排）。
# ★ fix 后缀豁免：最新段的标题是产物版本串 `## 0.1.6-SNAPSHOT-fix26`，而本脚本校验的
#   `dshVersion` 是 `0.1.6-SNAPSHOT`（fix 包不升 dshVersion，只递增 code，这是故意的）。
#   所以比对时剥掉 `-fixN` 尾巴，只比版本主体。
check_decl "$SRC/docs/RELEASES.md" 's/^## \([0-9][0-9.]*\(-SNAPSHOT\)\?\).*/\1/p'              "docs/RELEASES.md 最新版本"
# shields.io 的 badge 把 `-` 转义成 `--`，比对时要按同样规则转换
BADGE_VER=$(echo "$VER" | sed 's/-/--/g')
# 两版 README 都要查：只查中文版的话，英文版的 badge 会无声漂移
# （README-EN.md 是对外面向英文用户的主入口，同样是"版本声明处"）
for _readme in "$SRC/README.md" "$SRC/README-EN.md"; do
  _name=$(basename "$_readme")
  if [ ! -f "$_readme" ]; then
    bad "$_name 不存在（中英双语入口是成对的，缺一个会让另一种语言的读者断链）"
  elif grep -q "badge/version-$BADGE_VER" "$_readme" 2>/dev/null; then
    ok "$_name badge = $VER"
  else
    bad "$_name badge 与 $VER 不一致（badge 里应写 version-$BADGE_VER）"
  fi
done
# 语言互链必须成对：缺一边就会出现"点进去回不来"的单向链接
if [ -f "$SRC/README.md" ] && [ -f "$SRC/README-EN.md" ]; then
  _fwd=""; _back=""
  grep -q '(README-EN.md)' "$SRC/README.md" 2>/dev/null && _fwd=1
  grep -q '(README.md)' "$SRC/README-EN.md" 2>/dev/null && _back=1
  if [ -n "$_fwd" ] && [ -n "$_back" ]; then
    ok "中英 README 互链成对"
  else
    [ -z "$_fwd" ] && bad "README.md 缺少指向 README-EN.md 的语言入口"
    [ -z "$_back" ] && bad "README-EN.md 缺少指回 README.md 的语言入口"
  fi
fi
# 其余公开文档同样必须中英成对 —— 只加一边会让另一种语言的读者撞 404。
# 名单新增文档时要同步加到这里，否则新文档的中英配对无人看守。
for _base in SECURITY.md \
             CONTRIBUTING.md \
             docs/README.md \
             docs/PLAN.md \
             docs/ROADMAP.md \
             docs/TASKS.md \
             docs/PACKAGING.md \
             docs/ROOTFS.md \
             docs/ENVIRONMENT.md \
             docs/RELEASES.md; do
  _zh="$SRC/$_base"
  _en="$SRC/${_base%.md}-EN.md"
  if [ ! -f "$_zh" ]; then
    bad "缺少中文文档 $_base（配对检查的前提）"
  elif [ ! -f "$_en" ]; then
    bad "${_base%.md}-EN.md 不存在（$_base 有英文阅读者，英文版不能缺）"
  elif ! head -1 "$_en" | grep -q "($(basename "$_base"))"; then
    bad "${_base%.md}-EN.md 首行不是语言入口（应形如 [简体中文]($(basename "$_base")) | English）"
  elif ! head -1 "$_zh" | grep -q "($(basename "${_base%.md}")-EN.md)"; then
    bad "$_base 首行缺少指向英文版的入口"
  else
    ok "中英成对：$_base"
  fi
done

# ★ fix 标签 vs 公开发布：代码里的 dshFixLabel 可能已经跑到 fixN，而 Releases 页只发到更早的
#   fixM。这不是错误（fix 包本来就是先在真机验、后发布），但**必须让人一眼看见差值** ——
#   2026-11 就发生过：文档写"当前验证包 fix26"，而 Releases 最新只有 fix22，用户下不到。
#   这里只 WARN 不 FAIL：是否发布是人的决定，脚本不该替他决定。
FIXLBL=$(sed -n 's/^dshFixLabel=//p' "$PROPS" 2>/dev/null | tr -d '\r' | head -1)
if [ -n "$FIXLBL" ]; then
  # ★ 必须双重门控：外层看 $OFFLINE。原写法只有注释里的"离线跳过"意图，实际这段在
  #   --offline 时照样 `git ls-remote --tags origin` —— 弱网下实测挂 10.7s 才超时，
  #   与文件头「--offline 不联网」的承诺相悖。ls-remote 拿不到远端本来就有"退回本地
  #   tag"的分支，离线时直接走那个分支即可，不必先去网上撞一次。
  if command -v git >/dev/null 2>&1; then
    # ★ R49 修正：必须读**远端** tag，不能用 `git tag --list`（那是本地的）。
    #   实测本机 32 个 tag、远端 46 个 —— 差的正是 fix27~fix40，因为从来没
    #   `git fetch --tags` 过。于是这段会稳定输出一句与事实相反的话：
    #   「代码是 fix40，但最新 tag 只到 fix26 —— fix40 尚未发布」，而它早就发布了。
    #   那句注释本身写着"只 WARN 不 FAIL：是否发布是人的决定"，但**信号内容是错的**，
    #   比不报更有害：下次有人据此去补发，会发现已经发过了。
    #   `ls-remote` 直接问远端，不依赖本地是否 fetch 过。
    #   失败时（离线 / 无权限）退回本地 tag，并把结论标成"未核实"而不是"没发布"。
    if [ "$OFFLINE" = "0" ]; then
      _remote_tags=$(git -C "$SRC" ls-remote --tags origin 2>/dev/null | sed -n 's|.*refs/tags/||p' | grep -v '\^{}' )
    else
      _remote_tags=""
    fi
    if [ -n "$_remote_tags" ]; then
      # ★ 远端 tag 排序必须留退路：busybox sort 不支持 -V 时会报错（被 2>/dev/null 吞）
      #   且输出空 → _latest_tag 空 → 整条检查静默消失。照 run-tests.sh axjar() 的
      #   成熟形态：先收进变量，sort -V 失败（结果为空）换字典序 sort。
      _tagcands=$(printf '%s\n' "$_remote_tags" | grep -E '^v.*-fix[0-9]+$')
      _latest_tag=$(printf '%s\n' "$_tagcands" | sort -V 2>/dev/null | tail -1)
      [ -n "$_latest_tag" ] || _latest_tag=$(printf '%s\n' "$_tagcands" | sort | tail -1)
      _tag_source="远端"
    else
      _latest_tag=$(git -C "$SRC" tag --list 'v*-fix*' --sort=-v:refname 2>/dev/null | head -1 | tr -d '\r')
      if [ "$OFFLINE" = "1" ]; then
        _tag_source="本地（--offline，未询问远端）"
      else
        _tag_source="本地（未取到远端，结论不可靠）"
      fi
    fi
    _latest_tag=$(printf '%s' "$_latest_tag" | tr -d '\r\n')
    if [ -n "$_latest_tag" ]; then
      _latest_fix=$(echo "$_latest_tag" | sed -n 's/.*-\(fix[0-9]*\)$/\1/p')
      if [ "$_latest_fix" = "$FIXLBL" ]; then
        ok "最新 tag ${_latest_fix} 与 dshFixLabel=$FIXLBL 一致（来源：$_tag_source）"
      else
        warn "代码是 $FIXLBL，但最新 tag 只到 ${_latest_fix:-（无）}（来源：$_tag_source）—— 若远端确实没有 $FIXLBL 的 tag，说明尚未发布"

      fi
    fi
  fi
fi

echo
echo "=============================================="
echo " 2. 仓库 status"
echo "=============================================="
# ★ 必须看退出码，不能只看 stdout。
#   `git status --porcelain` 在**不是 git 仓库**的目录上返回 rc=128、stdout 为空；
#   原写法 `SRC_ST=$(git ...)` 只拿到空字符串，于是打印「源码仓干净 ✅」。
#   实测：把仓库内容（不含 .git）拷到 /tmp/nogit-repo-proof，SRC 指过去，
#   本脚本最终输出「结果：全部通过 ✅」rc=0 —— 一个根本不是仓库的目录被判成干净。
#   SRC=<路径> 是可被覆盖的（手机布局、CI 检出目录都可能指错），这条路径会真被走到。
# ★ 退出码必须直接取自 git，不能取自管道末端。
#   写成 `SRC_ST=$(git ... | tr -d '\r'); rc=$?` 时 rc 是 **tr** 的（恒 0）——
#   git 的 128 被管道吞掉，于是这条修复本身会变成一条新的假绿。
#   实测：先按管道写法改了一版，SRC 指到非仓库目录仍然打印「源码仓干净」。
# ★ 本脚本没有 `set -e`（只有 set -u），所以这里**不能**写 set +e / set -e 配对：
#   第一条 `set -e` 会把 errexit 永久打开，后续任何非零返回都会中途退出脚本 ——
#   那是一次静默的全局行为变更。
SRC_ST=$(git -C "$SRC" status --porcelain 2>/dev/null)
SRC_ST_RC=$?
SRC_ST=$(printf '%s' "$SRC_ST" | tr -d '\r')
if [ "$SRC_ST_RC" -ne 0 ]; then
  bad "无法读取源码仓的 git 状态（git status 退出码 $SRC_ST_RC —— 这不是一个 git 仓库？SRC=$SRC）"
elif [ -z "$SRC_ST" ]; then ok "源码仓干净"
else bad "源码仓有未提交改动："; echo "$SRC_ST" | sed 's/^/         /'; fi

if [ "$OFFLINE" = "0" ]; then
  echo
  echo "=============================================="
  echo " 3. 与远端是否同步"
  echo "=============================================="
  # 同上一段：本脚本没有 set -e，不写 set +e / set -e 配对。
  L=$(git -C "$SRC" rev-parse HEAD 2>/dev/null)
  L_RC=$?
  L=$(printf '%s' "$L" | tr -d '\r')
  if [ "$L_RC" -ne 0 ] || [ -z "$L" ]; then
    # 非仓库时 rev-parse 也失败。不单独判会把「没仓库」混成「本地为空」，
    # 后面那句「本地 ≠ 远端」就成了误导性结论。
    bad "拿不到本地 HEAD（不是 git 仓库，或 HEAD 未指向任何提交）"
  else
    R=$(git -C "$SRC" ls-remote origin main 2>/dev/null | awk '{print $1}' | tr -d '\r')
    if [ -z "$R" ]; then warn "拿不到远端（离线？）"
    elif [ "$L" = "$R" ]; then ok "源码仓 与 origin/main 一致（$(echo "$L" | cut -c1-7)）"
    else bad "源码仓 本地 $(echo "$L" | cut -c1-7) ≠ 远端 $(echo "$R" | cut -c1-7)（需要 push 或 pull）"; fi
  fi
fi

echo
echo "=============================================="
if [ "$FAIL" = "0" ]; then echo " 结果：全部通过 ✅"; else echo " 结果：有 FAIL ❌（见上）"; fi
echo "=============================================="
exit $FAIL
