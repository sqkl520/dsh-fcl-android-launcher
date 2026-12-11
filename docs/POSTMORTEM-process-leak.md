# 复盘：测试把整台机器跑瘫了

> 日期：2026-12-07
> 触发：用户贴出一份实测报告——「18 小时内从 36 个 shell 涨到 1111 个，
> 期间没有任何人手动乱起进程，**只是又多跑了几轮测试**」
> 适用范围：所有会起后台进程的测试脚本，不限于本项目

## 一句话

**每跑一次测试就漏一批进程，18 小时累积到 1678 个，把 `ps` 拖到 120 秒超时。
根因不是"忘了 kill"，而是三层各自独立的缺陷叠在一起：杀错了 pid、停不下来、
退出时没人兜底。**

---

## 一、实际发生了什么

### 用户的实测数字（2026-12-07 19:08）

| 类别 | 数量 |
|------|-----:|
| 全机进程总数 | 1678 |
| `sh` / `bash` / `dash` / `sleep` | 1111 |
| `start-dsh.sh` 实例 | 466（其中 236 个是孤儿） |
| 假 node 桩进程 | 415 |
| `dsh-start-*.log` 遗留 | 180 |
| `tmp.*` 脚手架目录 | 45 |

**关键的对照**：当天 00:47 手动清理后只剩 36 个 shell。18 小时后回到 1111。
期间没有人为干预，只有测试在跑。

**这台机器被拖垮到什么程度**：`ps -ef` **超时 120 秒**仍然跑不完；
同样的 `stop_instance` 逻辑在三类进程上实测耗时 5.4s / 12.7s / 37s，
而它本该是 0.1s / 4s / 2s——**负载把每一个 fork 都放大了几十倍**。

### 清理之后（同一台机器）

| 指标 | 清理前 | 清理后 |
|------|------:|------:|
| 全机进程总数 | 1678 | 404 |
| `sh`/`bash`/`dash`/`sleep` | 1111 | 9 |
| `start-dsh.sh` 残留 | 466 | **0** |
| 假 node 桩 | 415 | **0** |
| `dsh-start-*.log` | 180 | **0** |

---

## 二、根因：三层缺陷，每一层单独看都像是"已经处理了"

### 根因一：`$!` 不是你以为了的那个进程

测试脚本用这种形式起后台实例：

```sh
( cd "$INSTANCE_DIR" && env VAR=v "$SH_BIN" start-dsh.sh ) > "$LOG" 2>&1 &
BG=$!
```

`BG` 拿到的是**子 shell 的 pid**，不是 `start-dsh.sh` 的 pid。`kill $BG` 杀的是那层壳，
真正干活的脚本活得好好的——它的 `trap TERM` 永远收不到信号，于是那个
`while kill -0 "$NODE_PID"; do sleep 1; done` 跟随循环永远转下去。

**实测**（同一条命令的两种写法）：

```
无 exec：  $! = 966202      内层脚本 = 966580     ← 不相等，杀错了
有 exec：  $! = 967610      内层脚本 = 967610     ← 相等
```

**修法**：

```sh
( cd "$INSTANCE_DIR" && exec env VAR=v "$SH_BIN" start-dsh.sh ) > "$LOG" 2>&1 &
```

`exec` 让子 shell 被目标程序顶替，`$!` 从此就是脚本自己的 pid。

**为什么容易漏**：这个写法看起来完全正常，`kill $BG` 也不报错，
`wait $BG` 也正常返回。**没有任何错误信号**——只有进程数在悄悄涨。

### 根因二：只发一次 TERM 就 wait，等于赌对方立刻响应

原写法：

```sh
kill -TERM "$BG" 2>/dev/null; wait "$BG" 2>/dev/null
```

`start-dsh.sh` 的 TERM trap 要先把当前 `sleep 1` 走完，再进 `terminate_node`
（node TERM → 最多 5 秒 → KILL）。只发一次 TERM 就 `wait`，会一直阻塞到对方
自己走完整个收尾流程。

**实测**：构造一个 trap 里要等 4 秒的脚本，然后：

```
[1.2s 时观察] 调用方还在 wait？     是，被拖住
[1.2s 时观察] 被停脚本存活？        started TRAP-ENTER   ← 还没退
wait 返回，日志: started TRAP-ENTER TRAP-DONE
```

如果是被 `kill -KILL` 打断的（测试超时、Ctrl-C、agent 被终止），
trap 根本不会执行，`terminate_node` 也不会跑，它名下的 node 直接变孤儿。

**修法**：TERM → 轮询探活 → KILL → 按 pid 文件补刀 → `wait`：

```sh
stop_instance() {
  _sp_pid=$1; _sp_secs=${2:-5}; _sp_pf=${3:-}
  kill -TERM "$_sp_pid" 2>/dev/null || true
  _i=0
  while [ "$_i" -lt $((_sp_secs * 10)) ]; do
    kill -0 "$_sp_pid" 2>/dev/null || break
    sleep 0.1; _i=$((_i + 1))
  done
  kill -KILL "$_sp_pid" 2>/dev/null || true
  # 脚本被 KILL 时它的 trap 不会跑，node 还活着——按它自己写的 pid 文件补一刀
  if [ -n "$_sp_pf" ] && [ -f "$_sp_pf" ]; then
    _np=$(cut -d' ' -f1 "$_sp_pf" 2>/dev/null)
    case "$_np" in ''|*[!0-9]*) : ;; *) kill -KILL "$_np" 2>/dev/null || true ;; esac
  fi
  wait "$_sp_pid" 2>/dev/null || true
  kill -0 "$_sp_pid" 2>/dev/null && return 1
  return 0
}
```

### 根因三：测试中途失败时，根本走不到 kill 那一行

前两条修的是"走到了 kill 但没杀干净"。真正让数字失控的是这一条：
**只要中间任何一个 `bad` 让脚本提前退出，或者进程被强杀，后面所有实例就永久留着了。**

这也是为什么"只是多跑了几轮"就能涨回 1111——不是每轮漏几个，是**每轮中途出一次岔子就漏一批**。

**修法**：登记 + EXIT trap：

```sh
BG_LIST=""
track_bg() {
  BG_LIST="$BG_LIST $1"
  [ -n "$BG_PIDFILE" ] && printf 'pid %s\n' "$1" >> "$BG_PIDFILE"
}

cleanup_all() {
  cleanup_bg            # TERM 全部 → 0.3s → KILL 全部 → wait 全部
  rm -rf "$SANDBOX"
}
trap 'cleanup_all' EXIT
trap 'cleanup_all; exit 130' INT HUP TERM
```

**但 `KILL -9` 时 trap 不执行**，所以还需要外部兜底——见下一节。

---

## 三、最容易写错的地方：按命令行特征杀进程，在 Git-Bash 里根本不工作

我第一版看门狗是这么写的：

```sh
for _p in $(ps -eo pid=,args= | awk '/start-dsh\.sh/ && /dsh-fcl-android-launcher/ { print $1 }'); do
  kill -KILL "$_p"
done
```

看起来没问题，实测 `REAPED=0`——但当时确实有泄漏进程在跑。

**根因**：MSYS 的 `ps` **看不到 Windows 侧进程的完整命令行**。同一条命令：

```
ps -eo pid=,args=   →  /usr/bin/sleep                      ← 只剩可执行名
PowerShell CIM      →  "C:\...\sh.exe" /tmp/tmp.XXX/bin/node --expose-internals ... ← 完整
```

用 `exec -a "start-dsh.sh ..." sleep 600` 起的进程，`ps` 里只有 `/usr/bin/sleep`，
grep `start-dsh.sh` **永远为空**。

> 这不只是"Git Bash 的 PID 不是 Windows PID"那条已知坑。那条说的是**杀**的时候
> 要用 Windows pid；这条说的是**找**的时候就找不到——`ps` 给的信息本身就不全。
> 两者是不同层面的坑。

**正确做法**：不要事后按特征反查，让起进程的一方**自己登记 pid**。

```sh
# 自检脚本侧：登记
printf 'sandbox %s\n' "$SANDBOX" > "$BG_PIDFILE"
track_bg "$BG"          # 追加 'pid 12345'

# 调用方侧：读登记，杀之前二次核对
while read -r _kind _val; do
  case "$_kind" in sandbox) SANDBOX_LEFT="$_val"; continue ;; pid) : ;; *) continue ;; esac
  kill -0 "$_val" 2>/dev/null || continue          # 已经退出的跳过
  if [ -r "/proc/$_val/cmdline" ]; then            # 能查到就核对，防 pid 复用误杀
    case "$(tr '\0' ' ' < "/proc/$_val/cmdline")" in
      *start-dsh.sh*|*/tmp/tmp.*/bin*node*) : ;;
      *) continue ;;
    esac
  fi
  kill -TERM "$_val" 2>/dev/null
done < "$SELFPIDS"
```

**沙箱路径也要登记**：自检被 `KILL -9` 时 trap 不执行，`mktemp -d` 出来的目录
再也没人删。实测强杀后发现 21 KB 的 `/tmp/tmp.XXX` 留在盘上，里面还带着一个
**写了明文 token 的启动日志**。

---

## 四、附带发现：启动日志是每个实例一份，被 KILL 就删不掉

`start-dsh.sh` 里：

```sh
LOGFILE="${TMPDIR:-/tmp}/dsh-start-$$.log"
```

退出路径上 `terminate_node` 会 `rm -f "$LOGFILE"`。但被 KILL 时走不到，
于是每漏一个实例就多一个日志文件——实测攒了 180 个，
内容全是 `dsh web: http://...?token=FAKE_TOKEN_xxx`。

**修法不是在测试里删日志**，而是让日志写进沙箱：

```sh
( cd "$INSTANCE_DIR" && exec env TMPDIR="$SANDBOX" INSTANCE_DIR="$INSTANCE_DIR" ... ) &
```

`TMPDIR` 是脚本本来就支持的钩子，改测试侧的调用参数即可，
**不用碰生产脚本的任何一行逻辑**。实测改前/改后：

```
改前：跑一遍 → 新增 180 个 dsh-start-*.log
改后：跑一遍 → 新增 0 个
```

---

## 五、怎么证明修好了：A/B 实测，不是"看着没问题"

**这步不能省。** "改完之后跑了一次没报错"证明不了任何事——
泄漏的信号就是**没有信号**。

### A/B 对照

把修复逐项还原成原始写法（去掉 `exec`、把 `stop_instance` 换回单发 TERM + wait、
去掉 `track_bg` 和无残留断言），两个版本各跑一遍：

| 版本 | 跑完后 `start-dsh.sh` 残留 | 假 node 桩残留 |
|------|------:|------:|
| 原始写法 | **5** | **5** |
| 修复后（连跑 3 次） | 0 / 0 / 0 | 0 / 0 / 0 |

### 每轮跑完立即测，并连续采样

```powershell
# 一次枚举拿到全部信息，比 ps 快两个数量级
$p = Get-CimInstance Win32_Process -Property ProcessId, ParentProcessId, Name, CommandLine
```

实测耗时：**CIM 1.8 秒** vs **`ps -ef` 超时 120 秒**（同一时刻，同一台机器）。

跑完连采 10 秒，确认没有"新生"：

```
t=0s   start-dsh=0  sleep=2  stub=0
t=2s   start-dsh=0  sleep=2  stub=0
...
t=10s  start-dsh=0  sleep=2  stub=0
```

**只看一个时间点会骗人**：刚跑完时进程可能正在退出，数字是瞬时值。
我一度看到"残留 3 个"就以为没修好，多测两次才发现是瞬态。

---

## 六、清理时差点误杀数据库：受保护集必须算出来，不能凭印象

清理 1128 个进程时，我写的第一版规则里有这么一条：

```sh
elseif ($c -match '/[\/]bin[\/]node/') { $cat = 'stub-node' }
```

它把 MCP 服务器的命令行
`node_modules\.bin\..\moondigest-mcp\server.js` 也判成了假 node 桩。

第二版更危险：我从 mysql 进程算"子孙闭包"时，**先算祖先再加子孙**，
结果 explorer 的整棵子树全进了保护集（148 个）——保护集太大反而说明逻辑错了。
正确的顺序是：**祖先只保护它自己，子孙只从 mysql 本身展开**（14 个）。

### 最终采用的判据

| 步骤 | 做法 |
|------|------|
| 1. 算受保护集 | mysql 全部进程 + 其祖先链 + 其真正子孙（14 个） |
| 2. 精确识别目标 | 只认**本仓库绝对路径**的 `start-dsh.sh` + `mktemp` 沙箱里的桩 node |
| 3. 杀前重新枚举 | 不复用几分钟前的快照 |
| 4. 逐个验证孤儿状态 | 沿父链往上走，必须走到"父已死"才杀 |
| 5. 先 dry-run | 打印清单，确认后才 `-Apply` |

**第 4 步的结果值得记**：466 个 `start-dsh.sh`，236 个是树根（父已死），
230 个的父是**池内另一个泄漏实例**，**父在池外仍存活的：0 个**。
整池对外完全断链，才可以安全全杀。

**验证没有误杀**：清理前后各记一次 mysqld 的 pid 和监听端口，清理后
`13306` / `53306` 仍 `LISTENING`，两个 mysqld 进程 pid 不变。

---

## 七、可复用的判据

### 起后台进程前

| 检查 | 判据 |
|------|------|
| `$!` 是不是目标进程 | 用 `exec` 顶替子 shell，否则 `$!` 是壳的 pid |
| 停下来时对方多久响应 | 有 trap 就要有超时轮询，不能只发一次 TERM |
| 中途失败谁收尾 | 必须有 EXIT trap + pid 登记，不能只在正常路径 kill |
| 临时文件写哪 | 用 `TMPDIR` 之类的钩子指进沙箱，别写进全局 `/tmp` |

### 证明修好了

| 检查 | 判据 |
|------|------|
| 有没有对照 | 修前修后各跑一遍，数字要能说出差值 |
| 测了几个点 | 跑完连采 ≥5 次（间隔 2 秒），只看一次会撞上瞬态 |
| 用哪个工具数 | Windows 上用 `Get-CimInstance Win32_Process`；`ps` 慢且信息不全 |

### 清理时

| 检查 | 判据 |
|------|------|
| 谁是禁区 | 先把关键进程的祖先链、子孙链都列出来，写成集合再动手 |
| 目标怎么认 | 用**绝对路径**，不要用文件名或片段匹配 |
| 能不能杀 | 沿父链走到"父已死"才算孤儿；有活父的一律跳过 |
| 杀完对不对 | 关键服务（数据库等）的 pid 和端口要复核 |

---

## 八、这次做对了什么

1. **先证明再动手**。写修复之前，先用三个小脚本证明了：无 `exec` 时 pid 不等、
   有 `exec` 时相等、单发 TERM 会阻塞 4 秒。没有一条是靠读代码推断的。
2. **停下来查 `myboot.sh`**。用户警告过有个 `sh.exe` 是 mysqld 的父进程，
   杀了会带走数据库。清理前专门搜了全表，发现它已不存在，但 **mysqld 还在跑**，
   于是把 mysql 全链算进保护集。**用户给的警告过期了，不代表风险不存在。**
3. **A/B 对照而不是自证**。改完先跑一次看到 0 残留不算数，
   把修复还原成原始写法再跑一遍，确认它确实会漏 5 个。
4. **误判后立刻换判据**。发现 `/[\/]bin[\/]node/` 命中 MCP 服务器之后，
   没有放宽或收紧正则凑合，而是换成"只认 `mktemp` 沙箱路径 + 杀前逐个验证父链"。
5. **数字全部实测**。清理前后的进程数、mysqld 端口、日志数量，全部来自命令输出。

## 九、这次做得不好的

1. **第一版看门狗是无效代码**。`ps | grep 命令行` 在 MSYS 下恒为空，
   我写完就以为做完了，直到测试 `REAPED=0` 才发现。**应该先验证工具能力，再写逻辑。**
2. **正则写得过宽，差点误杀**。`/[\/]bin[\/]node/` 一口气命中了 MCP 服务器。
   如果那一次直接 `-Apply`，会杀掉正在用的服务。
3. **一开始按镜像名思路走**。数 `dash.exe` / `sh.exe` 的数量，而不是先算清楚
   "这批进程属于谁"。用户已经明确警告过不要按镜像名无差别杀。
4. **PowerShell 单行命令反复踩引号坑**。反斜杠被 shell 吞、`>>` 让 PowerShell
   一直等输入、函数里 `return` 被当成输出值。前后浪费了十几轮。
   **应该一开始就写 .ps1 文件**，而不是在命令行里拼。

---

## 十、一句话留给下一个会话

**`kill $!` 之前先确认 `$!` 是谁；证明"不漏了"要拿出修前修后的两个数字，
不是"跑了一次没报错"。**

---

## 附：本次改动清单

| 文件 | 改动 |
|------|------|
| `dsh-launcher-poc/scripts/test-scripts-posix.sh` | 5 处启动加 `exec` + `TMPDIR="$SANDBOX"`；新增 `stop_instance`；`track_bg` 登记 pid 与沙箱；EXIT/INT/TERM 兜底；每用例加"无残留"断言 |
| `tools/run-tests.sh` | 读 `$SELFCHECK_PIDFILE` 清理残留进程与沙箱（`--ci` 参数是 2026-12-11 的存量锐评修复线补的，不属于本 PR） |

**验证**：全量 `TOTAL=1258 FAILED=0 SKIPPED=1 RAN=1257`；脚本自检 `PASS=55 FAIL=0`（沙箱接线 P0 补 4 个 verdict 判据用例 + §13 端到端断言后）；
连跑 3 次 `start-dsh.sh` 残留恒为 0；10 秒采样无新生。

> ⚠️ `dsh-launcher-poc/` 被 `.git/info/exclude:28` 排除，**从未进过 git**。
> 这份 32KB 的测试脚本全仓只有一份副本，换机或误删即永久丢失。
