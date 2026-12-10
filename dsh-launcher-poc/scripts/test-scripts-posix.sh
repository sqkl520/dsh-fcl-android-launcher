#!/bin/sh
# test-scripts-posix.sh — 验证 assets/dsh/scripts 下的脚本在 **POSIX sh（dash/busybox）** 下可用
#
# 为什么需要它：
#   启动器通过 `ProotCommand` 用 `/bin/sh <script>` 调用这些脚本，而 Debian/Ubuntu rootfs 的
#   `/bin/sh` 是 dash。旧版脚本声明 `#!/usr/bin/env bash` 并使用 `set -o pipefail` 与 bash 专有的
#   `/dev/tcp`，在 dash 下会**在第 1 行直接报错退出（exit 2）**，导致真机上安装/启动必然失败，
#   而 PoC 阶段直接 `./script.sh` 走 bash shebang 所以没暴露。本测试用真的 dash 跑脚本
#   （配桩 node/npm），确保这类"shebang 与实际调用方式不一致"的问题不再回归。
#
# 用法： sh test-scripts-posix.sh [脚本目录]
#   默认自动识别源码目录（与根脚本同一套规则，见 REPOS.md）：
#     · 电脑：源码与脚本同目录（有 settings.gradle.kts）
#     · 手机：源码在 ./dsh-fcl-android-launcher 子目录
#   SRC=<路径> 可覆盖，或直接把脚本目录作为第 1 个参数传进来。
set -u

SELF_DIR=$(cd "$(dirname "$0")" && pwd)
# 向上找到项目根：本脚本在 <root>/dsh-launcher-poc/scripts/ 下
ROOT=$(cd "$SELF_DIR/../.." && pwd)
if [ -n "${SRC:-}" ]; then :
elif [ -f "$ROOT/settings.gradle.kts" ]; then SRC="$ROOT"
else SRC="$ROOT/dsh-fcl-android-launcher"; fi
SCRIPT_DIR="${1:-$SRC/FCL/src/main/assets/dsh/scripts}"
SCRIPT_DIR=$(cd "$SCRIPT_DIR" 2>/dev/null && pwd) || {
  echo "找不到脚本目录（试过 $SCRIPT_DIR）"
  echo "  电脑布局：SRC 应为含 settings.gradle.kts 的项目根；手机布局：SRC 下应有 dsh-fcl-android-launcher/"
  echo "  也可直接指定目录：sh test-scripts-posix.sh <assets/dsh/scripts 的路径>"
  exit 1
}

if command -v dash >/dev/null 2>&1; then SH_BIN=$(command -v dash)
elif [ -x /bin/dash ]; then SH_BIN=/bin/dash
else SH_BIN=/bin/sh; fi
echo "== 测试 shell: $SH_BIN =="
"$SH_BIN" -c 'set -o pipefail' 2>/dev/null \
  && echo "注意: 该 shell 支持 pipefail（无法复现 dash 行为，测试强度下降）"

SANDBOX=$(mktemp -d)
PASS=0; FAIL=0
ok()  { PASS=$((PASS+1)); echo "  [PASS] $1"; }
bad() { FAIL=$((FAIL+1)); echo "  [FAIL] $1"; }

# ------------------------------------------------- 进程生命周期（防泄漏）
# 为什么需要它：用例里用 `( cd X && exec env ... start-dsh.sh ) &` 起实例，结束时
# 只发一次 TERM 就 wait。一旦被测脚本要退出时会阻塞到某个 `sleep 1` 结束（start-dsh.sh
# 的 trap 里就是这个形态），单发 TERM 会一直等下去；更糟的是**测试自身中途失败退出**时
# 根本走不到 kill 那行，后台实例就永久留在系统里。
# 实测代价：每跑一次测试漏一批，18 小时内在这台机器上堆到 466 个 start-dsh.sh + 415 个
# 桩 node + 247 个 sleep，直接把 `ps` 拖到 120 秒超时。
#
# stop_instance <pid> [等待秒数] [pid文件]
#   · TERM → 最多等 $2 秒（每 0.1s 探一次活）→ 仍活则 KILL
#   · 再按 $3 里记的 node pid 补一刀（脚本临终会 rm 掉它，所以要在 kill 之后才读）
#   · 最后 wait 回收僵尸；只要任何一步还有活口就返回 1
stop_instance() {
  _sp_pid=$1
  _sp_secs=${2:-5}
  _sp_pf=${3:-}
  case "$_sp_secs" in ''|*[!0-9]*) _sp_secs=5 ;; esac
  kill -TERM "$_sp_pid" 2>/dev/null || true
  _sp_i=0
  while [ "$_sp_i" -lt $((_sp_secs * 10)) ]; do
    kill -0 "$_sp_pid" 2>/dev/null || break
    sleep 0.1
    _sp_i=$((_sp_i + 1))
  done
  kill -KILL "$_sp_pid" 2>/dev/null || true
  if [ -n "$_sp_pf" ] && [ -f "$_sp_pf" ]; then
    _sp_np=$(cut -d' ' -f1 "$_sp_pf" 2>/dev/null)
    case "$_sp_np" in
      ''|*[!0-9]*) : ;;
      *) kill -TERM "$_sp_np" 2>/dev/null || true; sleep 0.2; kill -KILL "$_sp_np" 2>/dev/null || true ;;
    esac
  fi
  wait "$_sp_pid" 2>/dev/null || true
  kill -0 "$_sp_pid" 2>/dev/null && return 1
  return 0
}

# 登记所有起过的后台 pid，EXIT 时统一兜底 —— 中途 bad/exit 也不会留孤儿。
# ★ 同时也写进 $BG_PIDFILE（若调用方给了）：run-tests.sh 在 MSYS 下没法靠
#   `ps | grep 命令行` 找到泄漏进程（实测 ps 只显示 /usr/bin/sleep，看不到 -a 的参数），
#   只能靠这份登记。"跑完还剩谁"由调用方判断，本脚本负责如实登记。
BG_LIST=""
BG_PIDFILE="${SELFCHECK_PIDFILE:-}"
track_bg() {
  BG_LIST="$BG_LIST $1"
  [ -n "$BG_PIDFILE" ] && printf 'pid %s\n' "$1" >> "$BG_PIDFILE" 2>/dev/null
  return 0
}

# ★ 沙箱路径也要登记：本脚本被 KILL -9 时 trap 不执行，$SANDBOX 就再也没人删。
#   调用方拿到这份登记才能把目录一起收掉。首行固定是 `sandbox <路径>`。
if [ -n "$BG_PIDFILE" ]; then
  printf 'sandbox %s\n' "$SANDBOX" > "$BG_PIDFILE" 2>/dev/null
fi

cleanup_bg() {
  for _cb in $BG_LIST; do
    kill -0 "$_cb" 2>/dev/null || continue
    kill -TERM "$_cb" 2>/dev/null || true
  done
  sleep 0.3
  for _cb in $BG_LIST; do
    kill -0 "$_cb" 2>/dev/null && kill -KILL "$_cb" 2>/dev/null || true
    wait "$_cb" 2>/dev/null || true
  done
}

# 退出时删登记文件：**只有本次自检确实收干净了才删**。
# 留着它 = 告诉调用方"这些 pid 我起过，现在它们还活不活你自己看"。
cleanup_all() {
  cleanup_bg
  _leftover=0
  for _cb in $BG_LIST; do
    kill -0 "$_cb" 2>/dev/null && _leftover=$((_leftover + 1))
  done
  if [ "$_leftover" -eq 0 ] && [ -n "$BG_PIDFILE" ]; then
    rm -f "$BG_PIDFILE" 2>/dev/null || true
  fi
  rm -rf "$SANDBOX"
}

trap 'cleanup_all' EXIT
trap 'cleanup_all; exit 130' INT HUP TERM

# ------------------------------------------------------------------ 1. 语法
echo
echo "== 1. 语法检查（$SH_BIN -n）=="
for f in "$SCRIPT_DIR"/*.sh; do
  if "$SH_BIN" -n "$f" 2>"$SANDBOX/synerr"; then
    ok "$(basename "$f") 语法通过"
  else
    bad "$(basename "$f") 语法错误: $(cat "$SANDBOX/synerr")"
  fi
done

# ------------------------------------------------- 2. 桩 node / npm（很关键）
# 注意：桩脚本本身也必须是合法 POSIX sh，否则会像"unbalanced quote"那样整文件解析失败，
# 表现为所有 node 调用静默失灵，从而把脚本层的问题误判成被测脚本的问题。
mkdir -p "$SANDBOX/bin" "$SANDBOX/bin-badnpm"

cat > "$SANDBOX/bin/node" <<'STUB'
#!/bin/sh
# 桩 node：只实现被测脚本用到的调用形态
D="${INSTANCE_DIR:-$PWD}"
V=$(cat "$D/.fake-version" 2>/dev/null || echo 0.1.5-rc.2)

case "$1" in
  -v)
    echo "v22.23.2"; exit 0 ;;
  -e)
    CODE="$2"
    case "$CODE" in
      *versions*)
        # setup 脚本的 Node 版本判断：桩里恒满足要求
        exit 0 ;;
      *require.resolve*)
        if [ -f "$D/node_modules/@deepseek-ai/dsh/lib/bin.js" ]; then
          echo "$D/node_modules/@deepseek-ai/dsh/lib/bin.js"; exit 0
        fi
        exit 1 ;;
      *package.json*)
        if [ -f "$D/node_modules/@deepseek-ai/dsh/package.json" ]; then
          echo "$V"; exit 0
        fi
        exit 1 ;;
      *net.connect*)
        # 端口探测：假装端口已开
        exit 0 ;;
      *)
        exit 0 ;;
    esac ;;
  --expose-internals)
    # node --expose-internals <bin.js> web --no-open --host H --port P
    PORT=""
    while [ $# -gt 0 ]; do
      case "$1" in
        --port) PORT="$2"; shift 2 ;;
        *) shift ;;
      esac
    done
    [ -z "$PORT" ] && PORT=3080
    [ "$PORT" = "0" ] && PORT=$((40000 + ($$ % 20000)))
    # 模拟真实 dsh：server 先 bind，之后才打印带 token 的 URL
    echo "dsh web: http://127.0.0.1:$PORT/?token=FAKE_TOKEN_$$"
    trap 'exit 0' TERM INT
    while :; do sleep 1; done ;;
esac
exit 0
STUB

cat > "$SANDBOX/bin/npm" <<'STUB'
#!/bin/sh
D="${INSTANCE_DIR:-$PWD}"
case "$1" in
  init)
    [ -f "$D/package.json" ] || echo '{"name":"x","version":"1.0.0"}' > "$D/package.json"
    exit 0 ;;
  install)
    V=$(cat "$D/.fake-version" 2>/dev/null || echo 0.1.5-rc.2)
    mkdir -p "$D/node_modules/@deepseek-ai/dsh/lib"
    printf '{"name":"@deepseek-ai/dsh","version":"%s"}\n' "$V" \
      > "$D/node_modules/@deepseek-ai/dsh/package.json"
    echo "// stub" > "$D/node_modules/@deepseek-ai/dsh/lib/bin.js"
    echo "added 1 package"; exit 0 ;;
esac
exit 0
STUB

# 坏 npm：假装成功但什么都不装（用于验证"装完必须硬校验"）
cat > "$SANDBOX/bin-badnpm/npm" <<'STUB'
#!/bin/sh
exit 0
STUB

chmod +x "$SANDBOX/bin/node" "$SANDBOX/bin/npm" "$SANDBOX/bin-badnpm/npm"
PATH="$SANDBOX/bin:$PATH"
export PATH
INSTANCE_DIR="$SANDBOX/inst"
export INSTANCE_DIR
mkdir -p "$INSTANCE_DIR"

# 自检：桩必须真的能用，否则后面全是假失败
if [ "$(node -v 2>/dev/null)" != "v22.23.2" ]; then
  echo "!! 测试桩 node 不可用，测试无效（请检查桩脚本语法）"; exit 2
fi

# ---------------------------------------- 3. start-dsh.sh：未安装 → 明确失败
echo
echo "== 2. start-dsh.sh：未安装 dsh 应报 package-missing（而非被 pipefail 打断）=="
OUT=$(cd "$INSTANCE_DIR" && INSTANCE_DIR="$INSTANCE_DIR" READY_TIMEOUT=5 \
        "$SH_BIN" "$SCRIPT_DIR/start-dsh.sh" 2>&1)
echo "$OUT" | sed 's/^/    | /'
case "$OUT" in
  *"reason=package-missing"*) ok "给出机器可读的失败原因 package-missing" ;;
  *) bad "未给出 package-missing" ;;
esac
case "$OUT" in
  *"Illegal option"*) bad "仍出现 pipefail 报错（脚本未 POSIX 化）" ;;
  *) ok "没有 pipefail/bash 相关报错" ;;
esac

# ---------------------------------------- 4. start-dsh.sh：就绪 → READY url=
echo
echo "== 3. start-dsh.sh：装好后应打印 READY url=（PORT=0 自动端口）=="
mkdir -p "$INSTANCE_DIR/node_modules/@deepseek-ai/dsh/lib"
echo '{"name":"@deepseek-ai/dsh","version":"0.1.5-rc.2"}' \
  > "$INSTANCE_DIR/node_modules/@deepseek-ai/dsh/package.json"
echo "// stub" > "$INSTANCE_DIR/node_modules/@deepseek-ai/dsh/lib/bin.js"
LOG="$SANDBOX/start.log"
( cd "$INSTANCE_DIR" && exec env TMPDIR="$SANDBOX" INSTANCE_DIR="$INSTANCE_DIR" PORT=0 READY_TIMEOUT=15 \
    "$SH_BIN" "$SCRIPT_DIR/start-dsh.sh" > "$LOG" 2>&1 ) &
BG=$!
track_bg "$BG"
i=0
while [ $i -lt 60 ]; do
  grep -q 'READY url=' "$LOG" 2>/dev/null && break
  sleep 0.25; i=$((i+1))
done
stop_instance "$BG" 5 "$INSTANCE_DIR/dsh-node.pid"
sed 's/^/    | /' "$LOG"
grep -q 'READY url=' "$LOG" && ok "打印了 READY url=（就绪判据可用）" || bad "未打印 READY url="
grep -q 'token=' "$LOG" && ok "URL 中包含 token" || bad "URL 中缺少 token"
grep -qE 'READY port=[1-9][0-9]*' "$LOG" && ok "自动端口场景回填了真实端口（非 0）" || bad "READY port 未回填真实端口（仍是 0 或缺失）"
if kill -0 "$BG" 2>/dev/null; then bad "用例结束后实例仍存活（进程泄漏）"; else ok "TERM 后脚本已退出，无残留"; fi

# ---------------------------------------- 5. start-dsh.sh：固定端口探测路径
echo
echo "== 4. start-dsh.sh：固定端口走 node 端口探测（POSIX，非 /dev/tcp）=="
LOG2="$SANDBOX/start2.log"
( cd "$INSTANCE_DIR" && exec env TMPDIR="$SANDBOX" INSTANCE_DIR="$INSTANCE_DIR" PORT=39999 READY_TIMEOUT=15 \
    "$SH_BIN" "$SCRIPT_DIR/start-dsh.sh" > "$LOG2" 2>&1 ) &
BG2=$!
track_bg "$BG2"
i=0
while [ $i -lt 60 ]; do
  grep -q 'READY' "$LOG2" 2>/dev/null && break
  sleep 0.25; i=$((i+1))
done
stop_instance "$BG2" 5 "$INSTANCE_DIR/dsh-node.pid"
grep -q 'READY' "$LOG2" && ok "固定端口也能就绪" || { bad "固定端口未就绪"; sed 's/^/    | /' "$LOG2"; }
grep -q 'Directory nonexistent' "$LOG2" && bad "仍在使用 bash 专有 /dev/tcp" || ok "未使用 /dev/tcp"
if kill -0 "$BG2" 2>/dev/null; then bad "固定端口用例结束后实例仍存活（进程泄漏）"; else ok "固定端口用例无残留"; fi

# ---------------------------------------- 6. setup-node-dsh.sh：成功路径
echo
echo "== 5. setup-node-dsh.sh：POSIX 下应打印 STAGE= 并回读真实版本 =="
I2="$SANDBOX/inst2"; mkdir -p "$I2"
OUT2=$(cd "$I2" && INSTANCE_DIR="$I2" DSH_VERSION=0.1.5-rc.2 \
        "$SH_BIN" "$SCRIPT_DIR/setup-node-dsh.sh" 2>&1)
echo "$OUT2" | sed 's/^/    | /'
case "$OUT2" in *"STAGE="*) ok "输出机器可读进度 STAGE=" ;; *) bad "缺少 STAGE= 进度" ;; esac
case "$OUT2" in
  *"DONE version=0.1.5-rc.2"*) ok "安装完成并回读真实版本号" ;;
  *) bad "未回读真实版本号" ;;
esac
case "$OUT2" in *"Illegal option"*) bad "仍出现 pipefail 报错" ;; *) ok "没有 pipefail 报错" ;; esac
[ -f "$I2/node_modules/@deepseek-ai/dsh/lib/bin.js" ] && ok "bin.js 确实落盘" || bad "bin.js 缺失"

# ---------------------------------------- 7. setup-node-dsh.sh：假成功必须硬失败
echo
echo "== 6. setup-node-dsh.sh：npm 假成功（没真装）必须非 0 退出 =="
I3="$SANDBOX/inst3"; mkdir -p "$I3"
OUT3=$(cd "$I3" && INSTANCE_DIR="$I3" PATH="$SANDBOX/bin-badnpm:$PATH" DSH_VERSION=0.1.5 \
        "$SH_BIN" "$SCRIPT_DIR/setup-node-dsh.sh" 2>&1)
CODE3=$?
echo "$OUT3" | sed 's/^/    | /'
[ "$CODE3" -ne 0 ] && ok "退出码非 0（$CODE3），不会误报成功" || bad "假成功却返回 0"
case "$OUT3" in
  *"FAILED reason=verify-version"*) ok "给出 verify-version 失败原因" ;;
  *) bad "缺少 verify-version 失败原因" ;;
esac

# ---------------------------------------- 8. probe.sh
echo
echo "== 7. probe.sh：自检探针可运行并输出 dsh-probe-ok =="
OUT4=$(cd "$INSTANCE_DIR" && INSTANCE_DIR="$INSTANCE_DIR" \
        "$SH_BIN" "$SCRIPT_DIR/probe.sh" 2>&1)
echo "$OUT4" | sed 's/^/    | /'
case "$OUT4" in *"dsh-probe-ok"*) ok "输出 dsh-probe-ok" ;; *) bad "缺少 dsh-probe-ok" ;; esac

# ------------------------- 8. setup-node-dsh.sh：缺 timeout 必须报 smoke-env 且不清树
# fix12 门①（C-14）：冒烟测试依赖 rootfs 里的 coreutils `timeout`。它缺失时冒烟必然失败，
# 但失败原因不是"树坏了"——若照常 `rm -rf node_modules`，会删掉一棵好树、逼用户重下 ~500 MB，
# 第二趟冒烟仍然失败（缺的还是 timeout）。这两组测试就是钉住"缺 timeout → 不删、快速失败"。
#
# 构造方式：造一个**只含必要命令**的临时 PATH（不含 timeout），用 PATH=<dir> 跑脚本。
# ★ 这个 PATH 里**必须放 rm**：若门① 被判据删除，脚本会真的执行 `rm -rf node_modules` 把
#   哨兵文件删掉，断言才失败得出来；若不放 rm，脚本会在删除时以 127 中止、哨兵同样幸存，
#   测试就退化成恒真。第 9 组是同一构造的对照组（放 timeout），用来证明这组断言有区分力。
echo
echo "== 8. setup-node-dsh.sh：缺 timeout 应报 smoke-env 且**不清树**（fix12 门①）=="
# 脚本自己会 `PATH="/opt/node22/bin:$PATH"` 前置 rootfs 的 Node 目录。若本机真有那个目录，
# 真 node/timeout 会盖住我们的桩，这两组测试就测不到想测的分叉 —— 直接跳过并说明原因，
# 不留下一个"看起来绿了其实测的是别的"的假测试。
if [ -e /opt/node22/bin/node ] || [ -e /opt/node22/bin/timeout ]; then
  echo "  [SKIP] 本机存在 /opt/node22/bin（rootfs 布局），桩会被真 node/timeout 覆盖；"
  echo "         这两组测试应到无该目录的机器上跑（如 Windows 开发机）。"
  PASS=$((PASS+1)); echo "  [PASS] 第 8/9 组：按环境前提跳过（不算失败）"
else
NOSTUB="$SANDBOX/no-timeout"
mkdir -p "$NOSTUB"
for c in mkdir uname rm; do
  REAL_BIN=$(command -v "$c" 2>/dev/null) || { echo "!! 缺少系统命令 $c，测试无法构造"; exit 2; }
  printf '#!/bin/sh\nexec "%s" "$@"\n' "$REAL_BIN" > "$NOSTUB/$c"
  chmod +x "$NOSTUB/$c"
done

# 桩 node：只实现脚本走到门① 之前用到的调用形态。
# 注意不能用 cat/grep 等外部命令——这个桩自己就活在"裸 PATH"里。
cat > "$NOSTUB/node" <<'STUB'
#!/bin/sh
D="${INSTANCE_DIR:-$PWD}"
case "$1" in
  -v)
    echo "v22.23.2"; exit 0 ;;
  -e)
    case "$2" in
      *versions*) exit 0 ;;
      *package.json*)
        [ -f "$D/node_modules/@deepseek-ai/dsh/package.json" ] && { echo 0.1.5; exit 0; }
        exit 1 ;;
      *) exit 0 ;;
    esac ;;
esac
# 其余形态（bin.js --version）一律装作冒烟失败，逼脚本进入"冒烟失败"分支
echo "Error [ERR_MODULE_NOT_FOUND]: simulated" >&2
exit 1
STUB

cat > "$NOSTUB/npm" <<'STUB'
#!/bin/sh
D="${INSTANCE_DIR:-$PWD}"
case "$1" in
  init)
    [ -f "$D/package.json" ] || printf '{"name":"x","version":"1.0.0"}\n' > "$D/package.json"
    exit 0 ;;
  install)
    exit 0 ;;
esac
exit 0
STUB
chmod +x "$NOSTUB/node" "$NOSTUB/npm"

I8="$SANDBOX/inst-no-timeout"
mkdir -p "$I8/node_modules/@deepseek-ai/dsh/lib"
printf '{"name":"@deepseek-ai/dsh","version":"0.1.5"}\n' > "$I8/node_modules/@deepseek-ai/dsh/package.json"
echo "// stub" > "$I8/node_modules/@deepseek-ai/dsh/lib/bin.js"
echo "sentinel" > "$I8/node_modules/.keep-me"   # 哨兵：只要没被 rm -rf 带走，就说明"没清树"

OUT8=$(cd "$I8" && INSTANCE_DIR="$I8" PATH="$NOSTUB" DSH_VERSION=0.1.5 \
        "$SH_BIN" "$SCRIPT_DIR/setup-node-dsh.sh" 2>&1)
CODE8=$?
echo "$OUT8" | sed 's/^/    | /'
case "$OUT8" in
  *"FAILED reason=smoke-env detail=timeout-missing"*)
    ok "缺 timeout 时给出可归因的 smoke-env / timeout-missing" ;;
  *) bad "未给出 FAILED reason=smoke-env detail=timeout-missing" ;;
esac
if [ -f "$I8/node_modules/.keep-me" ]; then
  ok "缺 timeout 时未删除 node_modules（哨兵文件仍在）"
else
  bad "缺 timeout 却清掉了 node_modules（好树被误删）"
fi
case "$OUT8" in
  *"wiping node_modules"*) bad "缺 timeout 却仍进入清树重装分支" ;;
  *) ok "未进入清树重装分支（不白耗 ~500 MB 流量）" ;;
esac
[ "$CODE8" -ne 0 ] && ok "退出码非 0（$CODE8），不会误报成功" || bad "失败却返回 0"

# ------------------------- 9. 对照组：timeout 存在时，冒烟失败**必须**清树重装
# 同一套桩，只多放一个 timeout；桩 node 仅在哨兵存在时让 bin.js --version 失败。
# 期望：日志出现"wiping node_modules"、哨兵消失、重装后冒烟通过并 DONE。
echo
echo "== 9. setup-node-dsh.sh：有 timeout 时冒烟失败**应**清树重装（第 8 组的对照）=="
WITHSTUB="$SANDBOX/with-timeout"
mkdir -p "$WITHSTUB"
cp "$NOSTUB/mkdir" "$NOSTUB/uname" "$NOSTUB/rm" "$WITHSTUB/"
for c in cat head cut du; do
  REAL_BIN=$(command -v "$c" 2>/dev/null) || { echo "!! 缺少系统命令 $c"; exit 2; }
  printf '#!/bin/sh\nexec "%s" "$@"\n' "$REAL_BIN" > "$WITHSTUB/$c"
  chmod +x "$WITHSTUB/$c"
done
cat > "$WITHSTUB/timeout" <<'STUB'
#!/bin/sh
# 不真的计时：本测试只关心"timeout 存在/不存在"这一分叉，不关心超时行为。
shift
exec "$@"
STUB
cat > "$WITHSTUB/node" <<'STUB'
#!/bin/sh
D="${INSTANCE_DIR:-$PWD}"
case "$1" in
  -v)
    echo "v22.23.2"; exit 0 ;;
  -e)
    case "$2" in
      *versions*) exit 0 ;;
      *package.json*)
        [ -f "$D/node_modules/@deepseek-ai/dsh/package.json" ] && { echo 0.1.5; exit 0; }
        exit 1 ;;
      *) exit 0 ;;
    esac ;;
  *bin.js*)
    # 首轮：哨兵在 → 冒烟失败；重装后哨兵消失 → 冒烟通过
    if [ -f "$D/node_modules/.keep-me" ]; then
      echo "Error [ERR_MODULE_NOT_FOUND]: simulated broken tree" >&2
      exit 1
    fi
    echo "22.23.2-dsh"; exit 0 ;;
esac
exit 0
STUB
cat > "$WITHSTUB/npm" <<'STUB'
#!/bin/sh
D="${INSTANCE_DIR:-$PWD}"
case "$1" in
  init)
    [ -f "$D/package.json" ] || printf '{"name":"x","version":"1.0.0"}\n' > "$D/package.json"
    exit 0 ;;
  install)
    mkdir -p "$D/node_modules/@deepseek-ai/dsh/lib"
    printf '{"name":"@deepseek-ai/dsh","version":"0.1.5"}\n' > "$D/node_modules/@deepseek-ai/dsh/package.json"
    echo "// stub" > "$D/node_modules/@deepseek-ai/dsh/lib/bin.js"
    exit 0 ;;
esac
exit 0
STUB
chmod +x "$WITHSTUB/timeout" "$WITHSTUB/node" "$WITHSTUB/npm"

I9="$SANDBOX/inst-with-timeout"
mkdir -p "$I9/node_modules/@deepseek-ai/dsh/lib"
printf '{"name":"@deepseek-ai/dsh","version":"0.1.5"}\n' > "$I9/node_modules/@deepseek-ai/dsh/package.json"
echo "// stub" > "$I9/node_modules/@deepseek-ai/dsh/lib/bin.js"
echo "sentinel" > "$I9/node_modules/.keep-me"

OUT9=$(cd "$I9" && INSTANCE_DIR="$I9" PATH="$WITHSTUB" DSH_VERSION=0.1.5 \
        "$SH_BIN" "$SCRIPT_DIR/setup-node-dsh.sh" 2>&1)
echo "$OUT9" | sed 's/^/    | /'
case "$OUT9" in
  *"wiping node_modules and reinstalling once"*)
    ok "有 timeout 且冒烟失败时进入清树重装（自愈路径未被门① 误伤）" ;;
  *) bad "有 timeout 却没进入清树重装（自愈路径被破坏）" ;;
esac
if [ -f "$I9/node_modules/.keep-me" ]; then
  bad "对照组里 node_modules 未被清掉（第 8 组的哨兵断言无区分力）"
else
  ok "对照组里 node_modules 确实被清掉（证明第 8 组断言有区分力）"
fi
case "$OUT9" in
  *"DONE version="*) ok "重装后冒烟通过并 DONE（清树重装确实能自愈）" ;;
  *) bad "重装后仍未成功" ;;
esac
fi  # /opt/node22/bin 环境前提判据结束

# ---------------------------------------- 10. start-dsh.sh：--patch overlay
# BL-222：启动器在实例目录写 launcher.patch.yml，脚本用 --patch 传给 dsh。
# 这里验证三件事（桩 node 会打印收到的全部参数，见上面的 stub）：
#   ① 文件在 ⇒ 参数里有 --patch 且后面紧跟那个路径；
#   ② 文件不在 ⇒ 参数里**没有** --patch（dsh 读不到 overlay 会直接退出，不是降级）；
#   ③ --patch 在 web 之后、--no-open 之前（实测放后面会 unknown option）。
echo
echo "== 10. start-dsh.sh：--patch overlay 的传与不传 =="
# 桩 node 需要把参数打出来才能断言。用一个"只会打印参数然后像正常 dsh 一样常驻"的桩，
# 覆盖掉前面那个静默桩（只在本组生效，放在更高优先级的目录里）。
mkdir -p "$SANDBOX/bin-args"
cat > "$SANDBOX/bin-args/node" <<'STUB'
#!/bin/sh
echo "ARGV: $*"
case "$1" in
  -v) echo "v22.23.2"; exit 0 ;;
  --expose-internals)
    PORT=""
    while [ $# -gt 0 ]; do
      case "$1" in
        --port) PORT="$2"; shift 2 ;;
        *) shift ;;
      esac
    done
    [ -z "$PORT" ] && PORT=3080
    [ "$PORT" = "0" ] && PORT=$((40000 + ($$ % 20000)))
    echo "dsh web: http://127.0.0.1:$PORT/?token=ARGV_TOKEN_$$"
    trap 'exit 0' TERM INT
    while :; do sleep 1; done ;;
esac
exit 0
STUB
chmod +x "$SANDBOX/bin-args/node"

I10="$SANDBOX/inst-patch"; mkdir -p "$I10/node_modules/@deepseek-ai/dsh/lib"
echo '{"name":"@deepseek-ai/dsh","version":"0.1.5-rc.2"}' \
  > "$I10/node_modules/@deepseek-ai/dsh/package.json"
echo "// stub" > "$I10/node_modules/@deepseek-ai/dsh/lib/bin.js"

# 桩 node 的输出进的是脚本自己的 $LOGFILE，只有 flush_new() 时才透传到 stdout。
# 所以不能等 ARGV: 出现（那行可能一直不 flush），要等 READY / FAILED 这种确定会 flush 的判据。
wait_flushed() {
  _f=$1; _i=0
  while [ $_i -lt 80 ]; do
    grep -qE 'READY url=|FAILED reason=' "$_f" 2>/dev/null && return 0
    sleep 0.25; _i=$((_i+1))
  done
  return 1
}

# ① 没有 overlay 文件
LOG10A="$SANDBOX/patch-absent.log"
( cd "$I10" && exec env TMPDIR="$SANDBOX" INSTANCE_DIR="$I10" PORT=0 READY_TIMEOUT=10 PATH="$SANDBOX/bin-args:$PATH" \
    "$SH_BIN" "$SCRIPT_DIR/start-dsh.sh" > "$LOG10A" 2>&1 ) &
BG10A=$!
track_bg "$BG10A"
wait_flushed "$LOG10A"
stop_instance "$BG10A" 5 "$I10/dsh-node.pid"
sed 's/^/    | /' "$LOG10A"
if kill -0 "$BG10A" 2>/dev/null; then bad "overlay-absent 用例结束后实例仍存活（进程泄漏）"; fi
if grep -q -- '--patch' "$LOG10A"; then
  bad "overlay 文件不存在时仍传了 --patch（dsh 会直接退出，不是降级）"
else
  ok "overlay 不存在时不传 --patch"
fi

# ② 有 overlay 文件
echo '[{"id":"client-hmr","config":{"pollIntervalMs":5000}}]' > "$I10/launcher.patch.yml"
LOG10B="$SANDBOX/patch-present.log"
( cd "$I10" && exec env TMPDIR="$SANDBOX" INSTANCE_DIR="$I10" PORT=0 READY_TIMEOUT=10 PATH="$SANDBOX/bin-args:$PATH" \
    "$SH_BIN" "$SCRIPT_DIR/start-dsh.sh" > "$LOG10B" 2>&1 ) &
BG10B=$!
track_bg "$BG10B"
wait_flushed "$LOG10B"
stop_instance "$BG10B" 5 "$I10/dsh-node.pid"
sed 's/^/    | /' "$LOG10B"
if kill -0 "$BG10B" 2>/dev/null; then bad "overlay-present 用例结束后实例仍存活（进程泄漏）"; fi

# 取**真正启动 dsh 的那一行**：桩 node 对 -v / -e 也会打印 ARGV，
# 只抓第一行会抓到 `ARGV: -v`（本组第一版就踩了这个，测试自己报了个假红）。
ARGV10=$(grep 'ARGV:' "$LOG10B" 2>/dev/null | grep -- '--expose-internals' | head -1)
echo "    | (被测命令行) $ARGV10"
case "$ARGV10" in
  *"--patch $I10/launcher.patch.yml"*) ok "overlay 存在时 --patch 带上了正确路径" ;;
  *"--patch"*) bad "--patch 后面没跟对路径：$ARGV10" ;;
  *) bad "overlay 存在却没传 --patch：$ARGV10" ;;
esac

# ③ 旗标顺序：web 之后、--no-open 之前（用 awk 取位置，避免依赖 grep -b 的可移植性）
ORDER=$(printf '%s\n' "$ARGV10" | awk '{
  w=index($0," web "); p=index($0,"--patch"); n=index($0,"--no-open");
  if (w>0 && p>w && n>p) print "ok"; else print "bad(w="w" p="p" n="n")";
}')
if [ "$ORDER" = "ok" ]; then
  ok "--patch 位于 web 之后、--no-open 之前（实测顺序错会 unknown option）"
else
  bad "--patch 位置不对：$ORDER"
fi

# ------------------------------- 11. start-dsh.sh：--patch 失败重试后的 node pid 文件
# r31-s01-logic-02：重试分支换了新的 node 子进程，却把 pid 文件**截断成 0 字节**，此后
# 脚本再没有写 pid 文件的位置（首次写入在 READY 循环之前、只执行一次）。于是宿主的
# "按 pid 精确终止 node"（stop 语义第一条修复）在这条路径上失效，node 变孤儿、端口被占。
#
# 构造：桩 node 看到 --patch 就**立刻退出**（模拟 usage error），不带 --patch 才常驻；
# 桩把**自己的 $$ 写进实例目录的 .stub-node-pid**，这是与脚本日志无关的独立真值来源。
#
# ★ 本组**不依赖 READY**：就绪检测受机器负载影响（本测试第 4 组偶发 ready-timeout），
#   而缺陷的判据是"重试后 pid 文件里是不是新 node 的 pid"，只要重试的 node 起来了就能判。
# ★ 只断言"非空"不够：截断成 "0 0\n" 之类也能骗过非空检查，必须比对真实 pid。
echo
echo "== 11. start-dsh.sh：--patch 提前退出并重试后，pid 文件必须是新 node 的真实 pid =="
mkdir -p "$SANDBOX/bin-retry"
cat > "$SANDBOX/bin-retry/node" <<'STUB'
#!/bin/sh
D="${INSTANCE_DIR:-$PWD}"
case "$1" in
  -v) echo "v22.23.2"; exit 0 ;;
  -e)
    case "$2" in
      *net.connect*) exit 0 ;;
      *package.json*) echo "0.1.5-rc.2"; exit 0 ;;
      *) exit 0 ;;
    esac ;;
  --expose-internals)
    HAS_PATCH=0; PORT=""
    while [ $# -gt 0 ]; do
      case "$1" in
        --patch) HAS_PATCH=1; shift 2 ;;
        --port)  PORT="$2"; shift 2 ;;
        *) shift ;;
      esac
    done
    if [ "$HAS_PATCH" = "1" ]; then
      echo "error: unknown option '--patch'" >&2
      exit 1
    fi
    # 独立真值来源：桩把自己真实的 pid 留一份，不由脚本日志转述
    echo "$$" > "$D/.stub-node-pid"
    [ -z "$PORT" ] && PORT=3080
    [ "$PORT" = "0" ] && PORT=$((41000 + ($$ % 20000)))
    echo "dsh web: http://127.0.0.1:$PORT/?token=RETRY_TOKEN_$$"
    trap 'exit 0' TERM INT
    while :; do sleep 1; done ;;
esac
exit 0
STUB
chmod +x "$SANDBOX/bin-retry/node"

I11="$SANDBOX/inst-retry"; mkdir -p "$I11/node_modules/@deepseek-ai/dsh/lib"
echo '{"name":"@deepseek-ai/dsh","version":"0.1.5-rc.2"}' \
  > "$I11/node_modules/@deepseek-ai/dsh/package.json"
echo "// stub" > "$I11/node_modules/@deepseek-ai/dsh/lib/bin.js"
# overlay 必须在：没有它首次启动就不带 --patch，走不到重试分支（本测试会退化成恒真）
echo '[{"id":"client-hmr","config":{"pollIntervalMs":5000}}]' > "$I11/launcher.patch.yml"
rm -f "$I11/.stub-node-pid"

LOG11="$SANDBOX/patch-retry.log"
# READY_TIMEOUT 放大：本组**不等就绪**，只要重试的 node 起来就够；脚本若先超时退出，
# 它会在退出路径上 rm 掉 pid 文件（terminate_node），把"空文件"这一判据变成"文件不存在"。
( cd "$I11" && exec env TMPDIR="$SANDBOX" INSTANCE_DIR="$I11" PORT=0 READY_TIMEOUT=60 PATH="$SANDBOX/bin-retry:$PATH" \
    "$SH_BIN" "$SCRIPT_DIR/start-dsh.sh" > "$LOG11" 2>&1 ) &
BG11=$!
track_bg "$BG11"
# 等重试那次启动真正发生：桩在每次起手都写自己的 pid（.stub-node-pid），这是与脚本日志无关的真值。
# ★ 不能等第二行 'node pid: '：缺陷版本截断后**不会**打第二行，会让本组靠超时误判而不是断言判负。
# ★ 轮询只做 [ -s ] 这种内建判断，别再套 grep/awk（每轮都 fork，在这台机器上会被拖成分钟级）；
#   首轮桩也写这个文件，所以"文件出现"只说明**某一次**启动过，后面用固定 sleep 等重试落定。
i=0
while [ $i -lt 40 ]; do
  [ -s "$I11/.stub-node-pid" ] && break
  sleep 0.5; i=$((i+1))
done
FIRST_PID=$(grep -o 'node pid: [0-9]*' "$LOG11" 2>/dev/null | head -1 | awk '{print $3}')
# 固定等 5s：桩 node 毫秒级退出 → 脚本立刻重试 → 重试路径要么写新 pid、要么把文件清空。
# 5s 对两者都足够，且不会因为"读到 printf 截断瞬间的空文件"而误判（下次读已是最终值）。
sleep 5
# ★ 必须在 kill 之前读 pid 文件：脚本退出时会 rm 掉它（TERM 路径先 terminate_node 再删）
PIDFILE11="$I11/dsh-node.pid"
PIDFILE11_CONTENT=$(cat "$PIDFILE11" 2>/dev/null)
PIDFILE11_SIZE=$(printf '%s' "$PIDFILE11_CONTENT" | wc -c | tr -d ' ')
STUB_PID=$(cat "$I11/.stub-node-pid" 2>/dev/null)
# ★ 这里**不**断言"桩此刻还活着"：那是对宿主 pid 语义的检查，不是本缺陷（pid 文件内容）的判据，
#   而且跨 shell 会话的 `kill -0 <pid>` 在这台机器上本身就不稳定（实测同一条断言一会儿过一会儿
#   不过）。真正的真值是桩自己写下的 pid（.stub-node-pid），它与"脚本把哪个 pid 写进文件"直接比对。
stop_instance "$BG11" 5 "$PIDFILE11"
sed 's/^/    | /' "$LOG11"
if kill -0 "$BG11" 2>/dev/null; then bad "retry 用例结束后实例仍存活（进程泄漏）"; fi

case "$(cat "$LOG11" 2>/dev/null)" in
  *"retrying without it"*) ok "确实走了「--patch 失败 → 去 patch 重试」这条路径（否则本组无意义）" ;;
  *) bad "没有走到重试分支（本组断言无区分力，需先修测试构造）" ;;
esac
if [ "${PIDFILE11_SIZE:-0}" -gt 0 ]; then
  ok "重试后 pid 文件非空（$PIDFILE11_SIZE 字节：'$PIDFILE11_CONTENT'）"
else
  bad "重试后 pid 文件被截断为空（0 字节）—— 宿主拿不到 node pid，停止时会留孤儿"
fi
FILE_PID11=$(printf '%s' "$PIDFILE11_CONTENT" | awk '{print $1}')
if [ -n "$FILE_PID11" ] && [ -n "$STUB_PID" ] && [ "$FILE_PID11" = "$STUB_PID" ]; then
  ok "pid 文件里的 pid 就是重试后 node 的真实 pid（$FILE_PID11）"
else
  bad "pid 文件里的 pid（'$FILE_PID11'）不是重试后 node 的真实 pid（'$STUB_PID'）"
fi
if [ -n "$FILE_PID11" ] && [ -n "$FIRST_PID" ] && [ "$FILE_PID11" != "$FIRST_PID" ]; then
  # H-201-a（verify-r31-201）：这一条本身**不是**强断言 —— 它只检查「≠ 首轮 pid」，
  # 桩里写个常量（如 424242）就能骗过。真正钉住语义的是上面那条「== 重试后 node 的真实
  # pid」。这里保留它只作为**变化已发生**的旁证，措辞也点明它是旁证，避免读日志的人
  # 把它当成"pid 正确"的证据。
  ok "旁证：pid 文件已不再指向首轮那个已退出的 $FIRST_PID（真正判据见上一条 == 真实 pid）"
else
  bad "pid 文件仍停在首轮 pid（'$FILE_PID11' vs 首轮 '$FIRST_PID'），宿主会去杀一个死进程"
fi
case "$(cat "$LOG11" 2>/dev/null)" in
  *"node pid: $STUB_PID"*) ok "重试路径也打印了机器可读的 'node pid:' 行" ;;
  *) bad "重试路径没有打印 'node pid: $STUB_PID'（宿主解析兜底失效）" ;;
esac

# ---------------------------------------------- 12. 沙箱 verdict 判据（P0 计划 §1）
echo
echo "== 12. 沙箱 verdict 判据 =="
# 这段判据会被搬进 assets/dsh/scripts/start-dsh.sh 的 sandbox-probe 段。
# 在这里先钉住**判据本身**：判错的后果有两种，都不许发生：
#   ① 把"无隔离"说成"有隔离" —— 安全剧场；
#   ② 把"没探成"说成"确认无隔离" —— 反向剧场（用户以为知道了真相，其实探测坏了）。
#
# ★ 不要用 `case "$_bwrap_ok$_ll_rc"` 这种字符串拼接写法：`00)` 会排在 `0*` 前面，
#   于是 bwrap_ok=0/ll_rc=0（应为 partial）被判成 none。实测第一版就踩了这个坑。
sandbox_verdict() {
  _probe_ok=$1; _bwrap_ok=$2; _ll_rc=$3
  if [ "$_probe_ok" != "1" ]; then echo unknown; return; fi
  if [ "$_bwrap_ok" = "1" ]; then echo full
  elif [ "$_ll_rc" = "0" ]; then echo partial
  else echo none; fi
}
vc() {  # vc <probe_ok> <bwrap_ok> <ll_rc> <期望>
  _got=$(sandbox_verdict "$1" "$2" "$3")
  if [ "$_got" = "$4" ]; then ok "verdict(probe=$1 bwrap=$2 ll=$3) = $_got"
  else bad "verdict(probe=$1 bwrap=$2 ll=$3) = $_got，期望 $4"; fi
}
vc 0 0 125 unknown   # 探测没跑成 ⇒ 不知道，不许谎报 none
vc 0 1 0   unknown   # 同上：中间值再好看也不能报 full
vc 1 1 na  full      # bwrap 真能用
vc 1 1 125 full      # bwrap 能用就不用管 landlock
vc 1 0 0   partial   # 只有 landlock
vc 1 0 125 none      # 两个都不行（本项目目标设备就是这种）
vc 1 0 na  none      # landlock launcher 都没找到
vc 1 1 0   full      # 两个都可用，bwrap_ok 优先
vc 1 0 1   none      # 普通非零失败码（非 125）同归 none
vc 1 0 ''  none      # 空串脏值防御
vc 0 0 na  unknown   # probe_ok=0 组合里 ll_rc=na 的格子

# --------------------------- 13. start-dsh.sh：sandbox-probe 端到端（缓存文件落盘）
# P0 计划 §1：verdict 与 4 个新键（userns/bwrap_ok/probe_ok/verdict）是本轮的新产出，
# §12 只钉了**判据函数**（sandbox_verdict 收三个参数），没钉**脚本真把它写进缓存**。
# 端到端构造：复用第 3/4 组的基建（桩 node + 装好的实例树），真跑到 READY，然后读缓存文件。
#
# ★ 断言值域而非具体值：桩环境下 bwrap 大概率 absent → bwrap_ok=0，landlock-run 找不到
#   → verdict=none；但桩 PATH 里若真有 bwrap（理论上可能），absent 分支就不是必然 ——
#   钉"值域合法 + probe_ok=1 + 键齐全"这三件脚本**无论环境如何都必须做对**的事更稳。
# ★ .sandbox-probe 写在 $DSH_HOME（= $INSTANCE_DIR/home，:76 默认值）下。
echo
echo "== 13. start-dsh.sh：sandbox-probe 端到端（READY 后缓存文件 10 键齐）=="
I13="$SANDBOX/inst-sandbox"
mkdir -p "$I13/node_modules/@deepseek-ai/dsh/lib"
echo '{"name":"@deepseek-ai/dsh","version":"0.1.5-rc.2"}' \
  > "$I13/node_modules/@deepseek-ai/dsh/package.json"
echo "// stub" > "$I13/node_modules/@deepseek-ai/dsh/lib/bin.js"
LOG13="$SANDBOX/start-sandbox.log"
( cd "$I13" && exec env TMPDIR="$SANDBOX" INSTANCE_DIR="$I13" PORT=0 READY_TIMEOUT=15 \
    "$SH_BIN" "$SCRIPT_DIR/start-dsh.sh" > "$LOG13" 2>&1 ) &
BG13=$!
track_bg "$BG13"
i=0
while [ $i -lt 60 ]; do
  grep -q 'READY url=' "$LOG13" 2>/dev/null && break
  sleep 0.25; i=$((i+1))
done
stop_instance "$BG13" 5 "$I13/dsh-node.pid"
if kill -0 "$BG13" 2>/dev/null; then bad "sandbox-probe 用例结束后实例仍存活（进程泄漏）"; fi
grep -q 'READY url=' "$LOG13" && ok "实例就绪（端到端前置成立）" || { bad "实例未就绪，缓存断言全部无效"; sed 's/^/    | /' "$LOG13"; }
grep -q 'sandbox-probe: done' "$LOG13" && ok "探测段跑完（sandbox-probe: done）" || bad "探测段没有跑完（缓存可能不存在）"

CACHE13="$I13/home/.sandbox-probe"
if [ -f "$CACHE13" ]; then
  ok "缓存文件已落盘（$CACHE13）"
  grep -qx 'probe_rev=4' "$CACHE13" && ok "缓存 probe_rev=4" || bad "缓存缺 probe_rev=4（PROBE_REV 未升或没写进缓存）"
  _v13=$(grep '^verdict=' "$CACHE13" 2>/dev/null | cut -d= -f2)
  case "$_v13" in
    full|partial|none|unknown) ok "verdict 值域合法（$_v13）" ;;
    *) bad "verdict 缺失或非法（'$_v13'）—— 半截缓存或判据没写" ;;
  esac
  grep -qx 'probe_ok=1' "$CACHE13" && ok "probe_ok=1（探测段真跑完了，不是静默失效）" || bad "probe_ok != 1（裁决 #1 的静默失效形态：UI 会全体卡「暂无隔离级别数据」）"
  if grep -q '^bwrap_ok=' "$CACHE13" && grep -q '^userns=' "$CACHE13"; then
    ok "userns / bwrap_ok 新键齐（10 键缓存）"
  else
    bad "缓存缺 userns 或 bwrap_ok（6 键旧格式，UI 判据拿不到合取输入）"
  fi
  # 探测段自身的关键 echo 行必须原样保留（R49LogBusFixTest 逐字钉了它们进 ERROR 分档）
  grep -q 'bwrap=absent\|bwrap=present' "$LOG13" && ok "bwrap 探测 echo 行仍在日志" || bad "bwrap 探测 echo 行消失（R49 分档依据被破坏）"
else
  bad "缓存文件不存在（探测段没跑或写文件失败）"
fi

# probe.sh 的 sandbox 项是桩 node 执行不到的 JS（裁决 #5：`node "$CHK"` 落 *) exit 0），
# 自检侧只能静态断言脚本内容：bwrap 一处调用，landlock 两处（not found / probe rc），
# 全部走 report 不走 reportCritical。
# ★ 计划文档写的「grep -c = 2」与代码现实不符（实测 3：landlock 分两个分支各 report 一次），
#   按代码现实钉：bwrap 恰 1 + landlock 恰 2 = 总 3，少一个都是项被删。
SB_COUNT=$(grep -c "report('sandbox\." "$SCRIPT_DIR/probe.sh" 2>/dev/null)
SB_BWRAP=$(grep -c "report('sandbox.bwrap'" "$SCRIPT_DIR/probe.sh" 2>/dev/null)
SB_LL=$(grep -c "report('sandbox.landlock'" "$SCRIPT_DIR/probe.sh" 2>/dev/null)
if [ "$SB_COUNT" = "3" ] && [ "$SB_BWRAP" = "1" ] && [ "$SB_LL" = "2" ]; then
  ok "probe.sh 静态断言：sandbox 项齐（bwrap 1 + landlock 2 处调用）"
else
  bad "probe.sh 的 sandbox 调用点 = 总 $SB_COUNT / bwrap $SB_BWRAP / landlock $SB_LL（期望 3/1/2）"
fi
if grep -q "reportCritical('sandbox\." "$SCRIPT_DIR/probe.sh" 2>/dev/null; then
  bad "probe.sh 出现 reportCritical('sandbox.*（失败会进 critical 计数、挡准备流程，判据漂移）"
else
  ok "probe.sh sandbox 项全部走 report()（非 critical 语义保持）"
fi

echo
echo "==== 结果: PASS=$PASS FAIL=$FAIL ===="
[ "$FAIL" -eq 0 ] || exit 1

