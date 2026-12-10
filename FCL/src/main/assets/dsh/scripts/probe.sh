#!/bin/sh
# probe.sh — 运行时自检探针（DshBootstrap.verify 调用）
#
# 目的：在"装机后第一次真正执行 proot"的时刻就把问题暴露出来，而不是等到装 dsh 时才炸。
# 逐项检查并打印 `dsh-probe: <项> = ok|FAIL`，全部通过时最后一行输出 `dsh-probe-ok`。
# 退出码 0 = 整条链路可用；非 0 = 不可用（并给出 FAIL 项）。
#
# 检查项（按重要性）：
#   1) rootfs 基本布局        /bin/sh、/usr/bin/env
#   2) 预装 Node              node 版本必须满足 dsh 要求（^22.19 || >=24）
#   3) bash                   dsh 的 shell 工具依赖它
#   4) child_process 子进程    execSync / spawnSync(bash) / spawnSync(sh) —— 最关键的运行时能力
#   5) npm                    插件安装依赖它
#   6) 预装 dsh                bin.js 存在且能报出版本
#   7) 原生模块 dlopen         .node 能被 Node 加载（插件扩展的前提）
#   8) sandbox.bwrap           bwrap 存在且 userns 可用（**非 critical**：失败只进报告，不改退出码）
#   9) sandbox.landlock        landlock-run 存在且 --probe 通过（**非 critical**，同上）
#
# ## 为什么输出是英文，而不是「脚本报 key、Kotlin 侧翻文案」
# 这套输出会经 DshBootstrap.verifySync 进到自检对话框，是用户可见的；但它**不是**一条阶段名，
# 而是一份**人读的报告**：逐项名字（node / bash / child_process.execSync / native.dlopen、以及
# dlopen 命中的那个模块路径）、软件自报的版本号、工具原样吐出的错误消息混在一起。
# 要整份本地化，就得为每一条都设计 key + 参数，还要在 Kotlin 侧重建"哪一项、什么结果、什么附加信息"
# 的结构 —— 而这份结构本来就已经是脚本里最直白的几行 stdout 了。
# 折中取英文：英文在三套界面语言下都是中性的技术报告语，中文界面里看到一行英文自检报告不刺眼，
# 而英文界面里看到中文才是这一轮要修的问题本身。
set -u

PATH="/opt/node22/bin:$PATH"
export PATH
DSH_PREINSTALL_DIR="${DSH_PREINSTALL_DIR:-/opt/dsh-preinstalled}"

# 与 start-dsh.sh 保持一致：关闭原生模块加载器的硬链接缓存
NARB_DISABLE_NATIVE_CACHE="${NARB_DISABLE_NATIVE_CACHE:-1}"
export NARB_DISABLE_NATIVE_CACHE

# 前置：rootfs 布局
# ★ 必须是「任一缺失即失败」（||）。写成 && 时左子句 `[ ! -x /bin/sh ]` 恒假（本脚本正是由
#   rootfs 内的 /bin/sh 解释执行，执行到这里它必然存在可执行），&& 短路 ⇒ exit 2 永不触发，
#   /usr/bin/env 缺失会被静默放过并打印 rootfs-layout = ok（r31-s01-logic-01）。
if [ ! -x /bin/sh ] || [ ! -x /usr/bin/env ]; then
  echo "dsh-probe: rootfs-layout = FAIL (missing /bin/sh or /usr/bin/env)"
  exit 2
fi
echo "dsh-probe: rootfs-layout = ok ($(uname -s 2>/dev/null || echo unknown) $(uname -m 2>/dev/null || echo unknown))"

if ! command -v node >/dev/null 2>&1; then
  echo "dsh-probe: node = FAIL (node not found in PATH)"
  exit 3
fi

# 把检查逻辑交给 node 跑（避免在 sh 里拼复杂判断）
CHK="${TMPDIR:-/tmp}/dsh-probe-$$.js"
if ! : > "$CHK" 2>/dev/null; then
  # 回退到 /var/tmp（不要写到 /opt/dsh/*：那是宿主 filesDir/dsh 的 bind 挂载点）
  CHK="/var/tmp/dsh-probe-$$.js"
  : > "$CHK" 2>/dev/null || { echo "dsh-probe: tmp = FAIL (no writable temp directory)"; exit 4; }
fi

cat > "$CHK" <<'JSEOF'
const fs = require('fs');
const cp = require('child_process');
const preDir = process.env.DSH_PREINSTALL_DIR || '/opt/dsh-preinstalled';

let critical = 0;
function report(name, ok, extra) {
  console.log('dsh-probe: ' + name + ' = ' + (ok ? 'ok' : 'FAIL') + (extra ? ' (' + extra + ')' : ''));
  return ok;
}
function reportCritical(name, ok, extra) {
  if (!report(name, ok, extra)) critical++;
  return ok;
}

// 2) Node 版本
const v = process.versions.node.split('.').map(Number);
const nodeOk = (v[0] === 22 && v[1] >= 19) || v[0] >= 24;
reportCritical('node', nodeOk, 'v' + process.versions.node + (nodeOk ? '' : ', requires ^22.19 || >=24'));

// 3) bash
let bashOk = false, bashVer = '';
try {
  const r = cp.spawnSync('/bin/bash', ['-lc', 'bash --version | head -1']);
  bashOk = r.status === 0 && /bash/i.test(String(r.stdout));
  bashVer = String(r.stdout).split('\n')[0].trim();
} catch (e) { bashOk = false; }
reportCritical('bash', bashOk, bashVer);

// 4) child_process —— 最关键的运行时能力
try {
  const out = cp.execSync('echo exec-ok').toString().trim();
  reportCritical('child_process.execSync', out === 'exec-ok', out);
} catch (e) {
  reportCritical('child_process.execSync', false, String(e.message).slice(0, 80));
}
try {
  const r = cp.spawnSync('/bin/bash', ['-lc', 'echo bash-ok']);
  const out = String(r.stdout).trim();
  reportCritical('child_process.spawnSync.bash', r.status === 0 && out === 'bash-ok', out);
} catch (e) {
  reportCritical('child_process.spawnSync.bash', false, String(e.message).slice(0, 80));
}
try {
  const r = cp.spawnSync('/bin/sh', ['-c', 'echo sh-ok']);
  const out = String(r.stdout).trim();
  reportCritical('child_process.spawnSync.sh', r.status === 0 && out === 'sh-ok', out);
} catch (e) {
  reportCritical('child_process.spawnSync.sh', false, String(e.message).slice(0, 80));
}

// 5) npm
try {
  const nv = cp.execSync('npm --version').toString().trim();
  reportCritical('npm', /^\d+\./.test(nv), 'v' + nv);
} catch (e) {
  reportCritical('npm', false, 'npm unavailable');
}

// 6) 预装 dsh
// ★ 附注必须区分两种成因（r31-s01-logic-06）：bin.js 真缺失 vs bin.js 在但 package.json
//   读不到（解析失败/无 version 都归这里）。拿 dshVer 的真假去代理「文件是否存在」会打印出
//   `ok (bin.js missing)`——状态 ok、附注却说文件不存在，直接误导排查。
const binJs = preDir + '/node_modules/@deepseek-ai/dsh/lib/bin.js';
const binOk = fs.existsSync(binJs);
let dshVer = '';
try {
  dshVer = JSON.parse(fs.readFileSync(preDir + '/node_modules/@deepseek-ai/dsh/package.json', 'utf8')).version;
} catch (e) { /* 读不到就只报 version unreadable */ }
reportCritical('dsh.preinstalled', binOk, binOk ? (dshVer ? 'v' + dshVer : 'version unreadable') : 'bin.js missing');

// 7) 原生模块 dlopen（插件扩展的前提）
const candidates = [
  preDir + '/node_modules/@deepseek-ai/node-addon-system-linux-arm64/bin/glibc/system.node',
  preDir + '/node_modules/@koromix/koffi-linux-arm64/linux_arm64/koffi.node',
  preDir + '/node_modules/node-pty/prebuilds/linux-arm64/pty.node',
];
let dlOk = false, dlWhich = '';
for (const p of candidates) {
  if (!fs.existsSync(p)) continue;
  try {
    process.dlopen({ exports: {} }, p);
    dlOk = true; dlWhich = p.split('/node_modules/')[1] || p;
    break;
  } catch (e) {
    // Record this candidate's failure but keep trying the rest: the first candidate may be
    // absent-but-listed or built for a different ABI, while a later one loads fine. Breaking
    // here reported a false FAIL whenever the first candidate existed yet failed to dlopen (K35).
    dlWhich = (p.split('/node_modules/')[1] || p) + ' failed to load: ' + String(e.message).slice(0, 60);
    continue;
  }
}
reportCritical('native.dlopen', dlOk, dlWhich || 'no testable .node found');

// sandbox 非关键项：判据镜像 start-dsh.sh sandbox-probe 段（bwrap/userns :242-254、
// landlock :256-285），单边改动 = 漂移。两项只反映 proot 内视角。
// 走 report() 不走 reportCritical()：失败不进 critical 计数，不改 rc 与 dsh-probe-ok 语义。
// bwrap 的 ok 必须是 present && userns 的合取（对应 start-dsh.sh 的 bwrap_ok 字段），
// 不得退回 command -v bwrap 单判（那是"把不可用谎报成可用"）。
let bwrapOk = false, bwrapExtra = 'bwrap absent';
let br = cp.spawnSync('/bin/sh', ['-c', 'command -v bwrap']);
if (br.status === 0) {
  br = cp.spawnSync('/bin/sh', ['-c', 'unshare -U -r true']);
  bwrapOk = br.status === 0;
  bwrapExtra = bwrapOk ? 'present + userns ok' : 'present but userns DENIED';
}
report('sandbox.bwrap', bwrapOk, bwrapExtra);

// 准备页时点实例 node_modules 尚不存在、argvEnv 为空，只有 /opt/dsh-preinstalled 候选
// 存在（rootfs tarball 实证）；不要照抄 start-dsh.sh 的三候选 + find。
const LL_BIN = preDir + '/node_modules/@deepseek-ai/node-addon-system-linux-arm64/bin/landlock-run';
if (!fs.existsSync(LL_BIN)) {
  report('sandbox.landlock', false, 'landlock-run not found');
} else {
  const ll = cp.spawnSync(LL_BIN, ['--probe']);
  report('sandbox.landlock', ll.status === 0, 'probe rc=' + ll.status);
}

process.exit(critical === 0 ? 0 : 1);
JSEOF

node "$CHK"
rc=$?
rm -f "$CHK" 2>/dev/null || true

if [ "$rc" -eq 0 ]; then
  echo "dsh-probe-ok"
else
  echo "dsh-probe: self-check failed (see the FAIL items above)"
fi
exit "$rc"
