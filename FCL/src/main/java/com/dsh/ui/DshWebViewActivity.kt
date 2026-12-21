package com.dsh.ui

import android.annotation.SuppressLint
import com.dsh.fcl.androidlauncher.BuildConfig
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.SystemClock
import android.security.NetworkSecurityPolicy
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.dsh.core.subresourceOriginAllowed
import com.dsh.core.DshInstances
import com.dsh.core.DshLogBus
import com.dsh.core.DshRuntime
import com.dsh.core.SandboxLevel
import com.dsh.core.SandboxVerdict
import com.dsh.core.UrlScanner
import com.dsh.core.readSandboxVerdict
import com.dsh.core.sandboxAckNeeded
import com.dsh.core.webUrlOrNull
import com.dsh.fcl.androidlauncher.R
import com.dsh.ui.shell.DshInstanceDetailPage
import com.dsh.ui.shell.DshMainActivity
import com.tungsten.fcllibrary.component.FCLActivity
import com.tungsten.fcllibrary.component.dialog.FCLAlertDialog
import com.tungsten.fcllibrary.component.theme.ThemeEngine
import com.tungsten.fcllibrary.component.view.FCLProgressBar
import com.tungsten.fcllibrary.component.view.FCLTextView
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

/**
 * 承载 dsh Web UI 的 WebView 页面。
 *
 * 鉴权（实测结论）：dsh 的 token 是"token→cookie"模式——首次访问 `/?token=XXXX` 会 302 并
 * `set-cookie`，此后靠 cookie。**关键实测结果**：该 cookie 的签名密钥持久化在 `DSH_HOME` 下，
 * 所以只要 cookie 还在，即使用新 token 重启进程，旧的 cookie 依然能 200 通过。
 *
 * ## 本次加固（对应审查发现的问题）
 * 1. **不会再无限转圈**：状态机覆盖 启动中 / 加载中 / 就绪 / 失败（带原因 + 重试 + 看日志 + 停止）。
 *    原来 URL 抓不到就是一个永远转的进度条。
 * 2. **cookie 持久化**：显式打开 cookie 并 `flush()`，App 重启后免 token 直接进。
 * 3. **401 兜底**：cookie 失效时，如果手里有带 token 的 URL 就自动重载一次；否则给出明确提示。
 * 4. **WebView 安全收紧**：关闭 file/content 访问、限制混合内容、禁用多窗口；
 *    站外链接改由系统浏览器打开（不在 WebView 里把本地 UI 导航走）。
 * 5. **销毁更安全**：先从父容器移除再 destroy（原来直接 destroy 有崩溃风险），并 flush cookie。
 * 6. **返回键**走 OnBackPressedDispatcher（`onKeyDown` 已废弃）。
 * 7. JS 控制台输出进日志总线，出错时能直接从 App 里看到前端报错。
 *
 * ## 首次引导（批次 5）
 * 启动器不再注入 API Key（注进去 dsh 反而写不进去，见 [com.dsh.core.DshRuntime]），"没配 Key"
 * 也就不再有任何启动前的提示。第一次真正把界面加载出来时弹一次"去哪填 Key"的说明，
 * 否则用户会卡在"UI 起得来、一发消息就失败"，而且不知道该去哪儿配。
 *
 * ## fix2（BL-056/057/058/060/063/115/124半/129/130）
 * 1. **compatOk 一次性放行**：版本门禁的选择只做一次，之后本页直连 `loadUrl`，状态回放/重建
 *    不再重弹对话框（与 [DshWebViewCompat] 的单例守卫构成双层闭环）。
 * 2. **渲染进程崩溃接管**：覆写 `onRenderProcessGone` 返回 true（阻止系统连坐杀 App），
 *    销毁旧 WebView 并按原布局位重建后重渲染；重建失败退化为错误面板 + 「重试」再试。
 * 3. **重试按钮按状态分支**：Running=重载页面；Failed/Idle/Exited=重启对应实例（找不到就提示返回）。
 * 4. **外跳收尾**：版本门禁选"外部浏览器"改走 [openExternalFresh] —— 点击时刻 fresh URL、
 *    失败复制链接兜底，跳完"壳前移" + `finish()` 回首页（消外跳后的空白死票）。
 * 5. **返回/关闭 = 壳前移**（REORDER，本页留栈保活）；仅「停止」按钮保留 `finish()`（主动停止=放弃缓存）。
 * 6. **日志覆盖层**：出口优先落覆盖层所显示实例的详情页（REORDER 非破坏变体，消 CLEAR_TOP 单程票）；
 *    裁剪位移补偿 + pin 监听去重。7. **pageFailed 守卫**；`aliveCount` 供外壳返回判活。
 */
class DshWebViewActivity : FCLActivity() {

    /** 与 [com.dsh.ui.setup.DshSetupActivity] 共用一份 "launcher" 偏好文件（同一份 App 级设置） */
    private val prefs by lazy { getSharedPreferences("launcher", MODE_PRIVATE) }

    /** 首次引导标记的前缀：后面拼实例 id（拿不到实例时拼 "global"） */
    private val KEY_FIRST_RUN_HINT = "dsh_key_first_run_hint_"

    /**
     * 沙箱缺失确认标记的前缀：后面拼实例 id，值为**该结论的 rev**（[SandboxVerdict.rev]）。
     * 与 KEY_FIRST_RUN_HINT 同存 "launcher" 偏好、同一条"先写标记再弹"的防叠框纪律；
     * 值存 rev 而非布尔：结论重算过（PROBE_REV 变了）才值得让用户再面对一次。
     * （声明在 [Companion]：本行是新增行，ktlint property-naming 只放行 const ——
     *  上面 KEY_FIRST_RUN_HINT 那种类级 `private val X` 写法是存量、不在门禁范围内。）
     */
    private val sandboxAckKeyPrefix = "dsh_sandbox_ack_"

    private lateinit var webView: WebView
    private var loadedUrl: String? = null
    private var retriedWithToken = false

    /**
     * 版本门禁（[DshWebViewCompat.ensureSupported]）是否已经放行过（BL-111）。
     *
     * 用户在本页做出一次选择（"仍要继续"）后置 true：之后所有加载（状态回放、
     * `webView.url == null` 分支、401 兜底、崩溃重建后的重载）都直连 `loadUrl`，
     * 不再进门禁 —— 否则 repeatOnLifecycle 每次 STARTED 重收集回放时都会重弹对话框。
     */
    private var compatOk = false

    /**
     * P1（fix/webview-polyfill）：当前这个 WebView 实例已经成功注册过 document-start
     * polyfill 的 origin 规则（形如 `http://127.0.0.1:38501`，带实际端口）。
     *
     * 只属于当前 [webView] 实例：[setupWebView] 每次重装（含崩溃重建后的新实例）都会清空，
     * 避免拿旧实例的注入结果替新实例放行。同一 origin 只注册一次，防止状态回放/重试把
     * 同一段脚本反复叠加到同一个 WebView 上。
     */
    private val polyfilledOrigins = HashSet<String>()

    /**
     * P1：为 `url` 的回环 origin 确保 document-start polyfill 已注册到当前 [webView]。
     *
     * @return true 仅当该 origin 此刻确实注册成功（本次新注册成功，或此前已为同一实例注册过）。
     *         URL 不是可注入的回环 http(s) origin、feature 不支持或 API 抛异常时返回 false。
     */
    private fun ensurePolyfillFor(url: String): Boolean {
        val originRule = DshWebViewPolyfill.originRuleForUrl(url) ?: return false
        if (polyfilledOrigins.contains(originRule)) return true
        val installed = DshWebViewPolyfillInstaller.install(webView, originRule)
        if (installed) polyfilledOrigins.add(originRule)
        return installed
    }

    /**
     * BL-221：用户已经从门禁框里**拿走链接**（复制成功）—— 本页不再替他做"要不要加载"的决定。
     *
     * 现场：用户复制带 token 的链接是要**去外部浏览器**打开 dsh，本页对他已经没有用处。
     * 若复制完再把门禁摆回去，等于把"继续 / 复制链接 / 外部浏览器"三选一原样重问一遍
     * ——而他刚刚已经回答过了（9 分钟内同一句话问三次）。所以收尾改为落到"链接已复制"
     * 面板（[GateResume.DeferredPanel]），只留「重试」这一个"改主意，在本页打开"的出口。
     *
     * ## 为什么不复用 [compatOk]
     * [compatOk] 的语义是"用户同意在本页用不达标的 WebView 内核加载 dsh"。复制链接**不是**
     * 这个同意 —— 用户拿走链接恰恰是要**离开**本页。混用会让用户从浏览器切回来时直接
     * `loadUrl`，用旧内核去渲染 dsh 0.2.x ⇒ 撞上 WebView 版本过旧 的必崩（[DshWebViewCompat]
     * 拦的正是这件事）。两件事必须各有一个标记。
     *
     * ## 为什么不落盘
     * 落盘 = 这台设备**永远**不再提示 WebView 过旧；而 `DshWebViewCompat` 的设计前提是
     * "每次进入都让用户面对一次版本决策"。一次"少弹一次框"的体验优化，不能换来
     * "永远失去这条安全提示"。所以它只活在本次 Activity 实例里，随 onDestroy 一起消失。
     *
     * ## 为什么 [gateDeferred] 不够
     * 那是 `onLater`（用户点「稍后」）用的一次性标记，语义是"下一轮不要重摆"，只活到下一次
     * `onDismissWithoutChoice` 消费掉；而这里要挡的是**之后每一次加载**（onStart 状态回放、
     * Home 往返、401 兜底），[gateDeferred] 活不过 `onStart` 的状态回放。
     *
     * 落点两处：加载入口 [loadUrlChecked]（挡住重载并摆回面板）、
     * [onRetryClicked]（任何分支动作之前统一复位 —— 重试 = 用户明确要求"在本页打开"）。
     */
    private var gateCopied = false

    /**
     * BL-200/BL-201：复制确认框的实例引用（`null` = 没有确认框开着）。
     *
     * FCLAlertDialog 的按钮点击会先无条件 dismiss（java:93-106），所以点「复制链接」会让门禁框
     * 带着 onDismissWithoutChoice 一起关闭。这个引用同时承担三件事：
     * 1. **流程进行中**的判据（取代 fix9 的单布尔 `copyLinkFlowActive`）——门禁框与确认框可以
     *    并存（确认框开着时一次状态回放就会把门禁框重新摆出来，BL-201），单布尔表达不了
     *    "两张框各自属于谁、谁还开着"；
     * 2. `onDestroy` 能真的把窗口收掉（fix9 的裸 `show()` 不进任何单例槽，没人收它，BL-200）；
     * 3. 确认框的 dismiss 监听用"引用是否仍指向自己"区分**用户关框**与**外部收框**
     *    （与 DshWebViewCompat 的 wasCurrent 纪律同款），外部收框不会反过来触发一次重摆。
     */
    private var copyDialog: FCLAlertDialog? = null

    /**
     * BL-197/BL-201：「可决策窗口」（门禁框 / 崩溃升级提示）**每次真正 show 之前**自增的序号。
     *
     * 复制流程开始时会记下当时的序号；收尾时若序号已经变了，说明期间已经有新的门禁框摆出来
     *（状态回放 / Home 往返即可触发）—— 此刻屏上已有决策出口，再重摆一次只会把刚摆好的框
     * 换一次，并与确认框的关闭时序打架。这条序号是"收尾要不要干预"的唯一判据。
     */
    private var decidableDialogSeq = 0L

    /** BL-197：延迟重摆的令牌。新一次复位 / onDestroy 会自增，让在途的旧任务作废。 */
    private var resumeGateToken = 0L

    /**
     * BL-199（fix10 集成）：用户刚在本轮点了「稍后」——下一次 [onDismissWithoutChoice] 要跳过重摆。
     *
     * 为什么要一个标记而不是让 `onLater` 直接接管：`FCLAlertDialog` 的任一按钮点击都会无条件
     * `dismiss()`，随后统一走 `onDismissWithoutChoice`；而那个回调**分不清**"用户点了稍后"与
     * "框被程序化关掉"——前者要求停在原地不再弹，后者要求立刻重摆（否则空白页）。
     * 标记在重摆/放弃重摆两条路径上都要复位，见 [resumeGateAfterCopyLink] 与 render()。
     */
    private var gateDeferred = false

    /**
     * 日志覆盖层正在展示的实例 id（`null` = App 级全局流）。
     *
     * BL-025：FCL 原版（`LogWindow`）的运行期日志是**同页全屏覆盖层**，只切显隐、
     * 不出 Activity、不碰返回栈；之前的做法是 `startActivity` 带 `CLEAR_TOP` 去外壳，
     * 把返回栈上的 WebView 销毁成了"单程票"。这里照 FCL 做：覆盖层默认 gone，
     * 日志按钮只打开本页内的覆盖层。
     *
     * 订阅源在 [openLogOverlay] 里打开时**固定一次**（理由同 `DshLogsUI`：两条流的
     * revision 各自独立递增，中途换流会让去重错乱导致不刷新）。
     */
    private var logOverlayInstanceId: String? = null

    /** 覆盖层打开期间的日志订阅。只在覆盖层可见时收集：关闭就取消，不浪费刷新。 */
    private var logOverlayJob: Job? = null

    /** 覆盖层上次渲染的快照 revision（去重：同 revision 不重建文本） */
    private var logOverlayLastRevision = -1L

    /** 覆盖层上次渲染时已被 `takeLast` 从顶部裁掉的行数（BL-115 位移补偿的基线） */
    private var logOverlayLastTrimmed = 0

    /** 覆盖层待执行的一次性滚动调整（pin 与裁剪补偿共用；同一时刻最多挂一个，先摘后挂） */
    private var logOverlayAdjustListener: ViewTreeObserver.OnPreDrawListener? = null

    /**
     * 覆盖层日志刷新节流：每 500ms 最多重建一次文本。
     *
     * 总线本身 200ms 一次 flush；覆盖层是只读扫一眼，不需要跟满速，
     * 慢半拍换主线程开销减半 —— 重建+着色是 O(行数) 的工作。
     */
    private val LOG_OVERLAY_SAMPLE_MS = 500L

    /**
     * 覆盖层单次渲染的最大行数（超出只显示末尾）。
     *
     * 日志页（`DshLogsUI`）用 1500 行 + 级别着色，但那是常驻页面；
     * 覆盖层只是"扫一眼出错原因"，500 行够从尾巴往回翻好几屏，
     * 且纯文本拼接比重建 1500 个 span 便宜得多。
     */
    private val LOG_OVERLAY_MAX_LINES = 500

    /** 主 frame 当前页面是否处于\"加载失败\"状态（用 onPageStarted 与错误回调维护）。
     *  onPageFinished 无条件 showWeb() 会把 onReceivedError 刚显示的错误面板盖掉
     *  （WebView 对失败页面也会回调 onPageFinished），导致用户看到空白页而非错误信息。 */
    private var pageFailed = false

    /**
     * BL-056：渲染进程崩溃（[onRenderProcessGone][WebViewClient.onRenderProcessGone]）后
     * 重建也失败，WebView 已不可用（旧对象已销毁、新对象没建出来）。
     * 此时一切 `webView.xxx` 都不许碰：界面只剩错误面板，由「重试」再走一次重建。
     */
    private var webViewDead = false

    /** 连续崩溃重建次数（稳定存活后清零）——够上限就停自动重建，防"重建→冷载→再崩"风暴 */
    private var crashRebuilds = 0

    /**
     * R14-V2B 附注：崩溃预算的**延迟清零**时刻（uptimeMillis）。onPageFinished 时设为
     * "现在 + [CRASH_BUDGET_RESET_DELAY_MS]"，崩溃发生时若已到期才真正清零 —— 防止
     * "出页即清零、数秒后再崩"在老设备上无限重置预算。
     */
    private var crashRebuildsResetAt: Long = 0L

    /**
     * R16/fix4（BL-140）：**本次页面加载**是否已经为"老 WebView 上 SPA 崩坏"弹过升级提示。
     *
     * 为什么需要去重：`onConsoleMessage` 里一条崩溃往往连打多条同因消息（bebug (2) 里同一
     * 加载出现 boot 脚本 + plugin 装载两条 `is not a function`），不去重就会连弹两框。
     * 语义 = "每次加载最多提示一次"（`onPageStarted` 重置）—— 用户重新加载页面后若仍崩，
     * 再提示一次是合理的（他可能没看到/没行动）。
     */
    private var crashHintShownForThisLoad = false

    /** WebView 在原布局里的容器与布局参数（onCreate 时捕获，崩溃重建按原位插回新实例） */
    private var webViewContainer: ViewGroup? = null
    private var webViewLayoutParams: ViewGroup.LayoutParams? = null

    /**
     * BL-173：日志覆盖层控制台**底板 + 正文**的主题刷新（与 [com.dsh.ui.shell.DshLogsUI] 同款）。
     *
     * 底板是布局里一次性的 `android:background="@drawable/bg_log_console"`（中性色，
     * 亮/暗各一套）。本页的 `configChanges` 含 `uiMode`（见 AndroidManifest）→ 运行期切亮暗
     * **不重建 Activity**，drawable 在 inflate 那一刻解析完就被永久钉住。
     *
     * ★ 覆盖层的**正文**与底板**必须同一处、同一次回调里一起刷**，只刷底板会修出新缺陷：
     * `log_overlay_text` 刻意不挂 `app:auto_text_tint`（见 activity_dsh_webview.xml 的注释 ——
     * 那一族取黑/白，配中性底板会撞色），于是它走的是主题默认色；而默认色**和底板一样**是
     * inflate 时解析完就钉住的（布局注释里"与底板天然对得上"只在**没在运行期切过亮暗**时成立）。
     * 日志页没这个毛病是因为它每行都被 `levelColors` 的 span 整体覆盖、而那份颜色挂在刷新名单里；
     * 覆盖层是纯文本，没有任何东西替它重解析。
     * 所以现状是"一老一老、成对但整体过时"；只刷底板 = 变成"一新（night 暗底）一老
     * （day 深字）" → 对比度比修之前更差。两支色一起取，配对关系由**同一次回调**保证。
     *
     * 取色口径：底板 @color/dsh_log_console_bg、正文 @color/dsh_log_info（= 日志页 INFO 档
     * 同一支，与这块底板是配套设计的亮暗两套），两者都是 DayNight 资源。
     * 这里用 `setTextColor(Int)`（纯颜色覆盖，正文没有别的 textAppearance 要保）；
     * 覆盖层正文零 span，所以这一支就是它的全部颜色出处。
     *
     * 底板用 `backgroundTintList`（默认 SRC_IN：只换不透明像素的色，8dp 圆角仍由 shape 出），
     * **不用**重新 `setBackgroundResource`：AOSP `View` 该方法开头是
     * `if (resid != 0 && resid == mBackgroundResource) return;` —— 布局里的 background 不填
     * 这个字段，于是**只有第一次**重复调用会重解析，第二次起（亮→暗→亮往回切）直接早退，
     * 修复退化成"单向有效"的空操作。**也不用** `app:auto_tint` / `use_theme_color` 那族
     * 声明式方案（fcllibrary 源码已核）：取的是**用户主题色**（`ltColor` / `getColor2()`），
     * 这块底板要的是与主题色无关的中性色，挂上去颜色就是错的；且库里没有可替换 ScrollView
     * 的 FCL 版滚动容器（view 目录下无 FCLScrollView），换控件类型会牵动 BL-115 的 pin/补偿
     * 接线，超出"最小改动"边界。
     *
     * 字段**具名**：回调表按 View 为 key，注册与反注册必须是同一个实例（同
     * [com.dsh.ui.shell.DshLogsUI.logTextFocusListener] 那条"注销得掉"的前提）。
     */
    private var logConsoleScroll: ScrollView? = null
    private var logConsoleText: FCLTextView? = null
    private val logConsoleThemeRefresh = Runnable { refreshLogConsoleTheme() }

    /** [logConsoleThemeRefresh] 的本体；判空即"本页已销毁"（onDestroy 置 null），直接跳过。 */
    private fun refreshLogConsoleTheme() {
        val scroll = logConsoleScroll ?: return
        // 底板与正文各按**当前配置**现取一次 —— 同源同刻，不会分家
        scroll.backgroundTintList = ColorStateList.valueOf(getColor(R.color.dsh_log_console_bg))
        logConsoleText?.setTextColor(getColor(R.color.dsh_log_info))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // aliveCount 与 onDestroy 的 -- 成对：放在最前段，之后任何路径只要系统回调 onDestroy
        // 都能配平（onCreate 都没走到 onDestroy 的失败里进程已不可用，计数无人再读）。
        aliveCount++
        registerLive(this)
        setContentView(R.layout.activity_dsh_webview)
        // BL-173：覆盖层控制台的底板与正文纳入主题刷新（机理与取舍见 [logConsoleThemeRefresh]）。
        // key 用底板控件本身，[onDestroy] 按同一实例反注册。
        val console = findViewById<ScrollView>(R.id.log_overlay_scroll)
        logConsoleScroll = console
        logConsoleText = findViewById(R.id.log_overlay_text)
        ThemeEngine.getInstance().registerEvent(console, logConsoleThemeRefresh)
        webView = findViewById(R.id.web_view)
        // 崩溃重建要把新 WebView 插回原位：容器与布局参数此刻捕获一次（重建时旧对象已被摘除，
        // 再查 getChildAt(0) 会拿到进度条）。
        webViewContainer = webView.parent as? ViewGroup
        webViewLayoutParams = webView.layoutParams

        setupWebView()

        findViewById<View>(R.id.btn_retry).setOnClickListener { onRetryClicked() }
        // R31/BL-229：从「链接已复制」面板一键去浏览器。
        // 复用 openExternalFresh 而不是裸 ACTION_VIEW —— 那里有归属校验（BL-187，
        // 防止把别的实例的 token 发出去）和统一日志；它内部还会再复制一次（幂等）。
        // snapshotUrl 传空：此刻 loadedUrl 已复位（DeferredPanel 分支），
        // 真正该用的是 DshRuntime 里那个 fresh URL，由 openExternalFresh 自己取。
        findViewById<View>(R.id.btn_browser).setOnClickListener {
            openExternalFresh("", DshRuntime.runningInstanceId())
        }
        findViewById<View>(R.id.btn_logs).setOnClickListener {
            // BL-025：默认行为**不离开本页** —— 打开同页全屏日志覆盖层
            // （FCL 的 LogWindow 做法：只切显隐，不出 Activity、不碰返回栈）。
            // 之前是 startActivity(CLEAR_TOP) 去外壳看日志，栈上的 WebView 被销毁，
            // 点"日志"等于一张回不去 dsh 页的单程票。
            openLogOverlay()
        }
        findViewById<View>(R.id.btn_log_overlay_close).setOnClickListener { closeLogOverlay() }
        findViewById<View>(R.id.btn_log_overlay_full).setOnClickListener {
            // "去外壳看完整日志"：保留的外壳跳转出口。
            //
            // ★ 为什么不再用 `intentForTab(TAB_LOGS)`：外壳**已经没有"日志"这个 tab** ——
            //   日志按实例归属收进了实例详情页（App 级那份在「设置」里）。
            //
            // BL-063：优先用覆盖层**实际显示**的实例（`logOverlayInstanceId`，开启时固定），
            // 而不是点按钮时重查 DshRuntime —— 覆盖层显示谁就必须给谁看，实例中途停止/切换
            // 也不会把用户带错庙。实例已被删（byId 未命中）时回落现逻辑。
            // 现逻辑（原样保留）：取当前运行实例 → 它的详情页「日志」段；没有运行实例 → 设置页。
            //
            // BL-124：详情页出口用 intentForInstanceReorder —— 非破坏性 REORDER，本页留栈保活
            //（旧的 intentForInstance 带 CLEAR_TOP，会把本页销毁成"回不去"的单程票）。
            // 兜底的设置页仍用 intentForTab（保留 CLEAR_TOP）：走这条路时已无具体实例可看，
            // "回来 resume 本页"的价值最低，保留旧语义最省事（自定，见任务 5① 注释）。
            val targetId = logOverlayInstanceId?.takeIf { DshInstances.byId(it) != null }
                ?: DshRuntime.runningInstanceId()
            val intent = if (targetId != null) {
                com.dsh.ui.shell.DshMainActivity.intentForInstanceReorder(
                    this, targetId, com.dsh.ui.shell.DshInstanceDetailPage.TAB_LOGS
                )
            } else {
                com.dsh.ui.shell.DshMainActivity.intentForTab(
                    this, com.dsh.ui.shell.DshShellHost.TAB_SETTINGS
                )
            }
            // 先关覆盖层再跳：覆盖层的订阅在 onStop 里本来也会被取消，这里显式关掉只是为了
            // "用户从最近任务切回来时"不残留一个开着的覆盖层（REORDER 复用场景下 Activity 会被复用，
            // 这一关是必需的）。
            closeLogOverlay()
            startActivity(intent)
        }
        findViewById<View>(R.id.btn_stop).setOnClickListener {
            DshRuntime.stop(getString(R.string.dsh_reason_user_stop))
            finish()
        }
        // BL-124：不 finish —— 改"壳前移"（REORDER，不销毁任何页面：本页留栈保活，
        // 外壳被拉到前台；重开=同一 WebView resume，不再冷载 SPA）。仅「停止」按钮除外。
        findViewById<View>(R.id.btn_back).setOnClickListener { bringShellToFront() }

        // 无沙箱横幅（render 的 Running 分支驱动显隐/文案）：点击去**当前运行实例**的配置页。
        // ★ 原先走 intentForTab(TAB_SETTINGS)：那是外壳的全局设置页，与无沙箱开关无关。
        //   现在与 maybeWarnNoSandbox 里的确认框同款（intentForInstanceReorder + TAB_CONFIG，REORDER 非破坏性，
        //   本页 WebView 留栈保活）—— 风险开关与隔离级别行都在该实例的配置页里。
        //   拿不到运行实例 id（已停止/状态复位）才退回原 TAB_SETTINGS 行为。
        // 文案在 render 里按需 setText（dangerFullAccess 开启时换成如实说明的 enabled 文案）。
        findViewById<View>(R.id.sandbox_banner).setOnClickListener {
            val id = DshRuntime.runningInstanceId()
            val intent = if (id != null) {
                DshMainActivity.intentForInstanceReorder(this, id, DshInstanceDetailPage.TAB_CONFIG)
            } else {
                DshMainActivity.intentForTab(this, com.dsh.ui.shell.DshShellHost.TAB_SETTINGS)
            }
            startActivity(
                intent
            )
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // BL-025：覆盖层开着时返回键先关覆盖层，再走原返回逻辑。
                // FCL 的 LogWindow 也是"先收日志层"（见 GameMenu 对 log_window 的显隐切换）。
                if (findViewById<View>(R.id.log_overlay).visibility == View.VISIBLE) {
                    closeLogOverlay()
                } else if (!webViewDead && webView.canGoBack()) {
                    webView.goBack()
                } else {
                    bringShellToFront() // BL-124：原为 finish()，改壳前移保活
                }
            }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DshRuntime.state.collect { st -> render(st) }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        // P1：每次安装 client 都对应一个（可能是崩溃重建后的新）WebView 实例 ——
        // document-start polyfill 是按实例注册的，旧实例的注入记录不能沿用到新实例。
        polyfilledOrigins.clear()
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        // 本地应用不需要文件/内容访问；关掉可减少攻击面
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.setSupportMultipleWindows(false)
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.mediaPlaybackRequiresUserGesture = true
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        CookieManager.getInstance().setAcceptCookie(true)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)
        }
        // R30/BL-223 诊断：只在可调试包里开 WebView 远程调试。
        // 目的：把「WS 握手到底带了什么」从推断变成证据 —— 真机 logcat 只给出
        // ERR_WS_UPGRADE，看不到请求头，也看不到 CookieManager 里到底有没有那条 cookie。
        // 出货包（release）保持关闭，避免暴露调试面。
        if (BuildConfig.DEBUG) {
            runCatching { WebView.setWebContentsDebuggingEnabled(true) }
                .onFailure { logWeb("[wsdiag] enable webview debugging failed: ${it.message}") }
            reportCleartextPolicy()
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                val bar = findViewById<FCLProgressBar>(R.id.progress)
                bar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                bar.progress = newProgress
            }

            override fun onConsoleMessage(msg: android.webkit.ConsoleMessage?): Boolean {
                msg?.let {
                    // ★ R49/S-12（F-6）：交给日志总线**之前**先过 [redactFrontendLog]。
                    // 总线的 sanitize 只认 `token=` 与**已注册**的 secret，而 API Key 从来没被
                    // 注册过（App 刻意不读它）⇒ 插件一句 `console.log(key)` 就会原样落盘。
                    // 这里补的是"键形态"脱敏，范围限于 `[web]` 这一路（不改 DshLogBus：
                    // 那是别的 agent 的文件，且动它要牵连 registerSecret 的既有契约）。
                    // 残差见 [redactFrontendLog] 的 KDoc（非 `sk-`/`Bearer` 形态仍可能落日志）。
                    logWeb(
                        "[web] ${redactFrontendLog(it.message())} " +
                            "@${it.sourceId()}:${it.lineNumber()}"
                    )
                    // R16/fix4（BL-140）：老 WebView 上 SPA 崩坏的信号（is not a function 类）
                    // → 补弹一次带升级指引的对话框（每次加载最多一次，见字段注释）。
                    // 判据喂**原始**消息：`isOldWebViewSpaCrash` 找的是 "is not a function"，
                    // 与凭据形态无关；用脱敏后的串只是多绕一次，没有安全收益。
                    maybeShowCrashUpgradeHint(it.message())
                }
                return true
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                // ★ R49/S-01（F-1）：判据换成与 `loadUrlChecked` **同一份**门。
                //
                // 改前这里是 `if (isLoopback(url)) return false` —— 只看 host、不看端口。
                // 而 cookie **不区分端口**（RFC 6265；dsh 的 `dsh-auth-*` 是 `Path=/`），
                // `setAcceptThirdPartyCookies(false)` 也拦不住（同 host 同 scheme 在 Chromium
                // 里算 same-site）。于是 rootfs 里任何进程在 `127.0.0.1:40404` 起个监听、
                // 让聊天里出现一条链接、用户点一下 ⇒ 本 WebView 内导航过去，请求头里就带着
                // 那条会话 cookie 交到了对方手上（30 天有效）。这条链**不需要读文件**，
                // 只要一次点击 —— 所以端口这一维必须与加载侧同口径。
                //
                // 具体做法：判据与端口基准都走 [`webNavAction`]（与 `loadUrlChecked` 的
                // `webUiUrlAllowed(url, expectedPort)` 同一个函数、同一个基准
                // `State.Running.port`），本方法不再自带任何 host 清单。
                // 注意 `expectedPort <= 0`（端口此刻不可知）时该函数对回环 http(s) 放行 ——
                // 与监听侧 `webUiPortAllowed` 的"弃权"语义一致，不是本方法的口径漂移。
                when (webNavAction(url, expectedWebUiPort())) {
                    WebNavAction.StayInWebView -> return false
                    // F-2/S-02：既不是 http(s) 也不是 mailto（`intent://` / `file://` /
                    // `javascript:` / `data:`）⇒ **不跳**也不留在 WebView，见 [`webNavAction`]
                    // 的 KDoc。留一条日志别静默 —— 这是"页面里有东西想调组件"的信号，
                    // 排障时值得看见（urlSkeleton 只留 scheme://host[:port]，不记 path/query）。
                    WebNavAction.Block -> {
                        logWeb("[web] blocked link with unsupported scheme: " + urlSkeleton(url))
                        return true
                    }
                    WebNavAction.OpenExternal -> Unit // 落到下面的外跳
                }
                // BL-205（R23-E1-01）：BL-183 的"外跳留痕"此前只覆盖了门禁那一支，
                // 页面内容里的站外链接（聊天里贴的 URL）走这条路径时**零日志、失败静默** ——
                // 出事后无法回溯"我们把什么交给了谁"，用户点不开也不知道为什么。
                // 这里 URL 来自页面内容而非 state，没有归属可言（不需要 owner 校验），
                // 只需要"发出去了什么"的留痕；骨架口径与 openExternalFresh 一致
                // （scheme://host:port + 有无凭据，绝不记 token 值）。
                // BL-208：走 logWeb（实例流 + 全局双写），让实例详情页的日志 tab 也看得到。
                //
                // ★ R49 验收补（F-4 口径统一）：原来这里是裸 `ACTION_VIEW`，而 F-4 刚把
                //   "接收方不可校验"认定为要修的问题，并给门禁那一支做了 externalBrowserIntent
                //   （CATEGORY_BROWSABLE 收窄候选面 + resolveActivity 留痕"交给了谁"）。
                //   页面内点击恰恰是**攻击者更容易控制的那条路**（聊天里贴的链接由 dsh 前端
                //   渲染），却还走旧路 —— 这正是 F-1 要消灭的"两处口径分叉"。
                //   externalBrowserIntent 有兜底（BROWSABLE 解析不到会退回裸 ACTION_VIEW），
                //   所以不会把"本来能跳"改坏。
                val dispatch = externalBrowserIntent(url)
                val dispatched = runCatching {
                    startActivity(dispatch.intent)
                }
                // 把"交给了谁"写进日志（unresolved = 解析不到，不许假装知道）
                val target = dispatch.targetPackage ?: "unresolved"
                dispatched.fold(
                    onSuccess = {
                        logWeb("[web] external link dispatched to $target: " + urlSkeleton(url))
                    },
                    onFailure = { e ->
                        logWeb(
                            "[web] external link failed (no browser handler?) to $target: " +
                                urlSkeleton(url) + ", " + e
                        )
                    }
                )
                // 失败也返回 true：不能让页面自己在 WebView 里导航到站外（那会顶掉 dsh 界面），
                // 与既有行为一致（fix9 之前同样无条件 true）；用户侧至少有一条日志可查。
                return true
            }

            /**
             * ★ R49/S-01 补（R2-SECURITY §1.4）：**子资源**的 origin 门。
             *
             * `shouldOverrideUrlLoading` 只管导航，**子资源不走它** —— 所以 S-01 修好的
             * 端口门对 `<img>` / `<script>` / `fetch` 完全无效。
             *
             * 而出货前端真的会渲染远程图片（`<img src={e} loading="lazy">`，
             * `src` 没有 host/port 限制），出货 `index.html` 也没有 CSP。
             * 于是：rootfs 内进程在 `127.0.0.1:9999` 起个监听 + LLM 回复里带
             * `![](http://127.0.0.1:9999/steal.png)` ⇒ WebView 发起子资源请求 ⇒
             * **cookie 照带**（按 host 存、不含端口）⇒ 零点击泄漏。
             *
             * 判据在 [subresourceOriginAllowed]（纯函数、有真值表单测）。
             * 这里只做两件事：取当前页 URL + 把拒绝落成空响应。
             */
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                val pageUrl = runCatching { view?.url }.getOrNull()
                if (subresourceOriginAllowed(url, pageUrl, expectedWebUiPort())) return null
                // ★ 返回非 null = "我来提供这个响应"，WebView 不再发真实请求 ⇒
                //   cookie 不会出去。空 200 + 空体让页面自己走 onError 分支（前端已有
                //   `onError: () => setBroken(true)`，会显示 alt 文本而不是崩掉）。
                logWeb("[web] subresource blocked (origin not allowed): " + urlSkeleton(url))
                return WebResourceResponse("text/plain", "utf-8", 200, "OK",
                    emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (isLoopback(url)) {
                    pageFailed = false
                    // R16/fix4（BL-140）：新一次加载 → 重新给崩溃提示一次机会
                    crashHintShownForThisLoad = false
                    showWeb()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                // 失败页面也会回调 onPageFinished；若刚收到过主 frame 错误，保持错误面板，
                // 不要用 showWeb() 把它盖掉（否则用户只看到一片空白，以为 dsh 没起）。
                if (pageFailed) return
                showWeb()
                // 出页成功：**稳定存活一段时间后**才清掉崩溃重建计数。
                // ★ R14-V2B 附注：原实现"出页即清零"在老华为（低内存常在加载刚完成后被 OOM）
                //   会无限重置预算 —— "崩→重建→出页→再崩"永远进不了风暴上限。
                //   改为延迟清零：60 秒内没再崩才恢复满预算；期间再崩计数据实累加。
                crashRebuildsResetAt = SystemClock.uptimeMillis() + CRASH_BUDGET_RESET_DELAY_MS
                // 让 token→cookie 的结果立刻落盘，App 重启后免 token 直接进
                runCatching { CookieManager.getInstance().flush() }
                // R30/BL-223 诊断：直接问 CookieManager 有没有 dsh 的会话 cookie。
                // 这是把「WS 为什么 401」从推断变成证据的关键一步 —— 真机 logcat 只有
                // ERR_WS_UPGRADE，看不出 cookie 到底存没存。只在可调试包里做。
                if (BuildConfig.DEBUG && url != null) diagnoseDshCookie(url)
                // 走到这里才算"界面真的出来了"（判据见 maybeShowFirstRunKeyHint 的注释）
                if (isLoopback(url)) {
                    // 无沙箱先弹确认框（盖在界面上，比 key hint 紧急一档）；
                    // 弹了框本轮就跳过 key hint —— show() 立即返回，顺序连调会叠框不排队。
                    val warned = maybeWarnNoSandbox()
                    if (!warned) maybeShowFirstRunKeyHint()
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame != true) return
                pageFailed = true
                val desc = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                    error?.description?.toString()
                } else {
                    null
                }
                showError(getString(R.string.dsh_webview_error, desc ?: "unknown"))
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                if (request?.isForMainFrame != true) return
                val code = errorResponse?.statusCode ?: 0
                when {
                    code == 401 -> {
                        // cookie 失效：手里有带 token 的 URL 就自动重载一次
                        val tokenUrl = (DshRuntime.state.value as? DshRuntime.State.Running)?.url
                        if (!retriedWithToken && tokenUrl != null) {
                            retriedWithToken = true
                            loadedUrl = tokenUrl
                            pageFailed = false
                            loadUrlChecked(tokenUrl)
                        } else {
                            pageFailed = true
                            showError(getString(R.string.dsh_webview_auth_failed))
                        }
                    }
                    code >= 400 -> {
                        pageFailed = true
                        showError(getString(R.string.dsh_webview_http_error, code))
                    }
                }
            }

            /**
             * BL-056（R12 唯一 🔴）：渲染进程 gone 的接管。
             * 不覆写时系统会把**整个 App 进程**杀掉来"清理"崩溃的渲染进程（API 26+ 的既定行为）。
             * 这里返回 true 表示"我来处理"：WebView 对象已经失效，标准做法是销毁它并按原布局位
             * 重建一个新的（[rebuildWebViewAfterCrash] —— 重建失败退化为错误面板；两种情况的
             * 界面都要能靠「重试」再走一轮，见 [onRetryClicked]）。
             *
             * 返回 true 的另一个意思是 CPU/内存两类 gone 都不由系统回收 —— 页面重载就是回收。
             */
            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                // detail.didCrash() 需要 API 26（minSdk 26），非崩溃的 OOM 回收也走这里
                val crashed = detail?.didCrash() == true
                if (webViewDead) {
                    // 当前对象已销毁（onDestroy 收尾 / 上一次崩溃放弃重建）：不重建，
                    // 只吞掉事件。缺这条时：onDestroy 里 destroy() 同步触发回调、
                    // isFinishing 尚为假的系统销毁路径，会当场再建一个新 WebView —— 泄漏。
                    logWeb("[web] render process gone after destroy (crashed=$crashed), ignored")
                    return true
                }
                if (view != null && view !== webView) {
                    // 迟到回调：属于已被替换/销毁的旧 WebView 对象。当前 webView 是好的，
                    // 不能因它就销毁重建 —— 只吞掉事件（不返还系统=不连坐杀 App）。
                    logWeb("[web] render process gone for stale webview (crashed=$crashed), ignored")
                    return true
                }
                if (isFinishing || isDestroyed) {
                    // 本页正在收尾（外跳/停止/返回链）：不需要重建，只吞掉事件防系统连坐杀 App
                    logWeb("[web] render process gone while finishing (crashed=$crashed), skip rebuild")
                    return true
                }
                logWeb("[web] render process gone (crashed=$crashed), rebuilding webview")
                rebuildWebViewAfterCrash()
                return true
            }
        }
    }

    /**
     * 首次成功加载界面时提示一次"去哪里填 API Key"。
     *
     * ## 判据：什么算"首次成功加载"
     * 取 `onPageFinished` 且主 frame 没有失败（`pageFailed == false`）+ 地址是回环。
     * - **不能**用 `onPageStarted`：它只表示"开始了"，页面可能立刻 401/连接被拒，
     *   这时弹"去填 Key"是错的 —— 用户看到的是一张错误面板，对话框还盖在上面。
     * - **不能**只用 `onPageFinished`：WebView 对**失败页面**同样回调它（本文件上面就靠
     *   `pageFailed` 专门挡这一点），照它弹会让"加载失败也弹一次"。
     * - **不能**用进度到 100：进度是估算值，`onProgressChanged(100)` 早于 onPageFinished
     *   出现，恰好在失败页上也会到 100。
     * 换句话说，这里的判据与"界面真的显示出来了"是同一个条件：`showWeb()` 刚被调用。
     *
     * ## 只弹一次
     * flag 落在 SharedPreferences 的 "launcher" 里，按**实例**记：每个实例有自己的
     * $DSH_HOME（= <实例目录>/home），Key 也存在那里，所以新实例确实是一张白纸，
     * 该再讲一次；而"同一个实例反复进出 WebView"才是要避免的骚扰。
     * 拿不到实例 id 时退回一个全局 key，宁可不弹第二次也不重复骚扰。
     * 先写标记再弹：同一次加载里 onPageFinished 可能被调用多次（重定向、重试），
     * 不先写会叠出两个对话框。
     */
    private fun maybeShowFirstRunKeyHint() {
        val key = KEY_FIRST_RUN_HINT + (DshRuntime.runningInstanceId() ?: "global")
        if (prefs.getBoolean(key, false)) return
        prefs.edit().putBoolean(key, true).apply()
        FCLAlertDialog.Builder(this)
            .setAlertLevel(FCLAlertDialog.AlertLevel.INFO)
            .setTitle(getString(R.string.dsh_key_first_run_title))
            .setMessage(getString(R.string.dsh_key_first_run_message))
            .setPositiveButton(getString(R.string.dialog_positive), null)
            .create()
            .show()
    }

    /**
     * 实例无沙箱隔离时弹一次确认框（本结论确认过就不再弹）。
     *
     * ## 判据（单一事实源在 [sandboxAckNeeded]，JVM 可测）
     * 运行实例的探测结论是 NONE 且该结论的 rev 未确认过。UNKNOWN（缓存缺失/探测失败）
     * **不弹** —— "暂无数据"不是"确认无隔离"，弹了就是拿猜测吓人；实例页的隔离级别行
     * 与设置页的自检警告才是 UNKNOWN 的出口。
     *
     * ## 先写标记再弹（同 [maybeShowFirstRunKeyHint] 的防叠框纪律）
     * 同一次加载里 `onPageFinished` 可能回调多次（重定向、重试），不先写会叠出两个框。
     *
     * ## 与 key hint 的顺序
     * FCLAlertDialog.show() 立即返回，顺序连调两个 .show() 会**叠框**不排队 ——
     * 弹沙箱框的本轮跳过 key hint。key hint 有实例级标记，下次 onPageFinished 仍会走到，
     * 损失可接受，且免去回调链嵌套。
     *
     * 前置条件：DshPaths.loadPaths 已发生（FCLApp Application.onCreate 的 dshPaths 步骤
     * 先于任何 Activity）—— [readSandboxVerdict] 读的 INSTANCES_DIR 是 lateinit。
     */
    private fun maybeWarnNoSandbox(): Boolean {
        val id = DshRuntime.runningInstanceId() ?: return false
        val v = readSandboxVerdict(id)
        if (!sandboxAckNeeded(v.level, prefs.getString(sandboxAckKeyPrefix + id, null), v.rev)) return false
        prefs
            .edit()
            .putString(sandboxAckKeyPrefix + id, v.rev)
            .apply()
        // P0-1：开关已显式打开时不再说「默认 workspace-write 会拒命令」；换成如实说明当前是无隔离运行。
        // 仍然走同一个 rev 判据（只弹一次），只是正文随实例开关状态取。
        val optedIn = DshInstances.byId(id)?.dangerFullAccess == true
        val messageRes =
            if (optedIn) R.string.dsh_sandbox_none_enabled_message else R.string.dsh_sandbox_none_message
        // 告警语义惯例：WARNING 档不存在（FCLAlertDialog.java:290-292 只有 ALERT/INFO），
        // 崩溃提示（DshWebViewCompat :598）同款 ALERT。链式调用按 ktlint chain-method-continuation
        // 的合规形态写（接收者单独一行、从 .Builder 起链）—— 本文件存量另有 25 处同违规，
        // 但都在"只查新增行"的门禁之外，新增行必须合规。
        val builder =
            FCLAlertDialog
                .Builder(this)
                .setAlertLevel(FCLAlertDialog.AlertLevel.ALERT)
                .setTitle(getString(R.string.dsh_sandbox_none_title))
                .setMessage(getString(messageRes))
                .setPositiveButton(getString(R.string.dialog_positive), null)
        // 「去实例设置」：落到该实例详情的配置段（风险开关所在处）。
        // FCLAlertDialog.onClick 先调 listener 再 dismiss，所以跳转发出后对话框一定关闭；
        // 用 intentForInstanceReorder（REORDER_TO_FRONT）保住 WebView 页面不重建。
        builder.setNeutralButton(getString(R.string.dsh_sandbox_none_go_settings)) {
            startActivity(DshMainActivity.intentForInstanceReorder(this, id, DshInstanceDetailPage.TAB_CONFIG))
        }
        builder.create().show()
        return true
    }

    /**
     * R16/fix4（BL-140）：老 WebView 上 SPA 崩坏时补弹一次"升级 WebView"指引。
     *
     * 背景（V6 结论）：[loadUrlChecked] 的一次性放行（[compatOk]）意味着用户在对话框里选过
     * "仍要继续"后，之后所有加载（状态回放/新 token URL/崩溃重建/401 重载）直连 loadUrl
     * 不再弹框 —— 而 114 这类老 WebView 上 dsh 0.2.x 的 SPA **必崩**（`Promise.withResolvers`
     * 需 119+ 等，bebug (2) 实锤），用户于是只剩白屏/连不上，既不知情也无出口。
     *
     * 本函数在 `onConsoleMessage` 里被调用：仅当 **当前 WebView 版本不可信**
     * （[DshWebViewCompat.parseWebViewMajor] 读不出，或读出的值低于
     * [DshWebViewCompat.MIN_WEBVIEW_MAJOR]）+ 消息命中崩溃判据（[isOldWebViewSpaCrash]）+
     * **本次加载尚未弹过**（[crashHintShownForThisLoad]）时，
     * 弹 [DshWebViewCompat.showCrashUpgradeHint]（带升级指引 + 复制链接 / 外部浏览器出口）。
     *
     * 为什么前提条件是"WebView 过旧"：`is not a function` 在**新** WebView 上也可能因 dsh
     * 前端 bug 出现，那种情况给"升级 WebView"是错误指引（用户已经最新）；过旧前提把误报面
     * 收窄到"本来就在兼容告警名单里"的设备。
     *
     * 弹框是 UI 操作：`onConsoleMessage` 在 WebView 内部线程的 UI 回调（主线程）上执行，
     * 直接调安全（项目内弹框惯例同 [maybeShowFirstRunKeyHint]）。
     */
    private fun maybeShowCrashUpgradeHint(consoleMessage: String) {
        if (crashHintShownForThisLoad) return
        if (!isOldWebViewSpaCrash(consoleMessage)) return
        val versionName = runCatching { WebView.getCurrentWebViewPackage()?.versionName }.getOrNull()
        // BL-185：这里不能用 `webViewMajorBelow`（它对"读不出"返回 false，是给"未知≠低于"的
        // 旧契约留的）。崩溃提示的前提恰恰是"版本不可信"：过旧**或**读不出都要给升级指引 ——
        // 用户当初可能正是在 unknown 档里选了"仍要继续"，页面随后崩了，这时候没有出口最糟。
        val major = DshWebViewCompat.parseWebViewMajor(versionName)
        if (major != null && major >= DshWebViewCompat.MIN_WEBVIEW_MAJOR) return
        crashHintShownForThisLoad = true
        // BL-187：外跳/复制都必须落在"本次加载所属实例"上 —— 记下此刻的运行实例，
        // 点击时刻再由 openExternalFresh/copyableUrlFor 复核（跨实例切换后不复用别人的 URL）。
        val ownerId = DshRuntime.runningInstanceId()
        // 兜底快照按 owner 归属取（BL-187）：state 里是别人的 URL 时宁可没有快照，也不拿它当回落。
        val stateRunning = DshRuntime.state.value as? DshRuntime.State.Running
        val snapshot = stateRunning?.url?.takeIf { ownerId != null && stateRunning.instanceId == ownerId }
            ?: (if (webViewDead) null else runCatching { webView.url }.getOrNull())
        // R17：本提示的典型现场恰是"用户开着日志覆盖层排查崩坏原因"——先收日志层再弹，
        // 与 loadUrlChecked 的 onDialogWillShow 同款（两处出口都要；用户可能从任一路径触发）。
        // BL-182/BL-195/BL-198：外跳回调必填；复制回调同样**恒传**（按钮恒挂，拿不到 URL 时
        // 由 copyAccessLinkConfirmed 自己 toast），与 loadUrlChecked 的门禁框保持同一口径。
        DshWebViewCompat.showCrashUpgradeHint(
            this,
            onExternal = { openExternalFresh(snapshot ?: "", ownerId) },
            onCopyLink = { copyAccessLinkConfirmed(ownerId, resumeGate = false) },
            onDialogWillShow = {
                // BL-201：崩溃提示与门禁框共用同一套"屏上可决策窗口"口径 —— 自增序号
                //（复制收尾据此判断"期间是否已有新出口"），并先收掉复制确认框再 show。
                decidableDialogSeq++
                dismissCopyDialog()
                closeLogOverlay()
            }
        )
    }

    /**
     * 打开同页日志覆盖层（BL-025 修复本体）。
     *
     * 内容为**当前运行实例**的日志（`DshLogBus.snapshotFor(id)` 只读订阅）；
     * 拿不到实例 id 时（实例已停但 WebView 还在）回落到全局流 ——
     * 此时"这个实例的日志"没有指向，但"看出什么事了"的意图还在，
     * App 级时间线是唯一说得通的落点（与 [logWeb] 的回落同理）。
     *
     * 只读：覆盖层不提供清空/复制 —— 要改日志去外壳（"去外壳看完整日志"按钮）。
     * "首开即订阅、关闭即取消"：覆盖层关着时不收流、不重建文本。
     */
    private fun openLogOverlay() {
        val id = DshRuntime.runningInstanceId()
        logOverlayInstanceId = id
        logOverlayLastRevision = -1L
        logOverlayLastTrimmed = 0 // 新一次打开：裁剪基线归零（上一轮的增量不作数）
        findViewById<FCLTextView>(R.id.log_overlay_scope).text = overlayScopeLabel(id)
        findViewById<View>(R.id.log_overlay).visibility = View.VISIBLE

        // 先画一帧当前快照，避免"打开后半秒内是空的"（sample 会吞掉首帧之前的发出）
        renderLogOverlay(
            if (id == null) DshLogBus.snapshot.value else DshLogBus.snapshotFor(id).value,
            forceScroll = true
        )

        logOverlayJob?.cancel()
        val source = if (id == null) DshLogBus.snapshot else DshLogBus.snapshotFor(id)
        logOverlayJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // 节流：总线 200ms flush 一次，覆盖层 500ms 取最新一帧即可
                source.sample(LOG_OVERLAY_SAMPLE_MS).collect { snap ->
                    // 覆盖层已关（例如"去外壳看完整日志"先关层再跳）：
                    // repeatOnLifecycle 在 STOPPED 前不会停，靠显隐再挡一次
                    if (findViewById<View>(R.id.log_overlay).visibility != View.VISIBLE) return@collect
                    if (snap.revision == logOverlayLastRevision) return@collect
                    renderLogOverlay(snap)
                }
            }
        }
    }

    /** 关闭覆盖层并取消订阅（幂等）。 */
    private fun closeLogOverlay() {
        findViewById<View>(R.id.log_overlay).visibility = View.GONE
        // BL-115：摘掉可能挂着的一次性滚动调整监听（关层后 pin/补偿都不该再动手），
        // 与 DshLogsUI.removePinListener 同理：常驻监听会在下一次打开时乱动手。
        removeLogOverlayAdjustListener()
        logOverlayJob?.cancel()
        logOverlayJob = null
    }

    private fun overlayScopeLabel(instanceId: String?): String = if (instanceId == null) {
        getString(R.string.dsh_logs_scope_app)
    } else {
        val name = DshInstances.byId(instanceId)?.name ?: instanceId
        getString(R.string.dsh_logs_scope_instance, name)
    }

    /**
     * 覆盖层渲染：取末尾 [LOG_OVERLAY_MAX_LINES] 行拼成纯文本。
     *
     * 不做日志页那套级别着色（逐行正则 + span）：覆盖层只是"扫一眼出错原因"，
     * 纯文本一次 `setText` 的开销与 2Hz 节流刷新也匹配得上。
     *
     * 滚动策略照抄 `DshLogsUI.render` 的简化版：**只在贴底时跟随**。
     * `atBottom` 必须在 `setText` **之前**取 —— 内容从顶部裁掉后旧内容整体上移，
     * 赋值之后再问会把"翻到旧内容底部"误判成"贴底"，于是每来一行都把用户往下拽。
     * （完整论证见 `DshLogsUI.render` 的注释。）
     *
     * BL-115 裁剪位移补偿：`takeLast(500)` 从顶部裁 k 行、尾部又加若干行时，scrollY
     * 不变会让剩余内容整体上移 k×行高（就是"读历史时内容自己往上跑"）。用户不在底部时，
     * 在布局落定后 `scrollBy(0, -(裁掉增量 × 行高))` 把视口锚回同一批内容。行高取不到
     * （≤0）则跳过 —— 宁可不补也不要乱补。
     */
    private fun renderLogOverlay(
        snap: DshLogBus.Snapshot,
        forceScroll: Boolean = false
    ) {
        logOverlayLastRevision = snap.revision
        val scroll = findViewById<ScrollView>(R.id.log_overlay_scroll)
        val text = findViewById<FCLTextView>(R.id.log_overlay_text)
        val atBottom = !scroll.canScrollVertically(1)

        val lines = snap.lines
        val trimmed = (lines.size - LOG_OVERLAY_MAX_LINES).coerceAtLeast(0)
        val shown = if (trimmed > 0) lines.takeLast(LOG_OVERLAY_MAX_LINES) else lines
        // 与上一帧相比新裁掉的行数：这次渲染让"相同内容"在裁剪后上移了这么多行
        val trimDelta = trimDeltaFor(lines.size, LOG_OVERLAY_MAX_LINES, logOverlayLastTrimmed)
        logOverlayLastTrimmed = trimmed
        text.text = shown.joinToString("\n")
        findViewById<FCLTextView>(R.id.log_overlay_info).text =
            getString(R.string.dsh_logs_info, shown.size, lines.size)

        if (forceScroll || atBottom) {
            pinLogOverlayToBottom(scroll, text)
        } else if (trimDelta > 0) {
            compensateLogOverlayTrim(scroll, text, trimDelta)
        }
    }

    /**
     * BL-115 裁剪位移补偿本体：布局落定后把视口按新裁掉的行数拉回。
     *
     * 补偿量 `delta × 行高` 是近似值（正文是 monospace 单字号 + lineSpacingExtra，每行等高）。
     * **行高不用 TextView.getLineHeight()（API 29+，minSdk 26 上会 NoSuchMethodError）**，
     * 用 Paint 字体度量拼：`(descent - ascent) × lineSpacingMultiplier + lineSpacingExtra`
     * （与 TextView 无 Layout 时的内部算法同构，均为 API 16 起的稳定接口）。
     * 度量异常（负高/零高）就跳过本次补偿 —— 宁可漏补一帧，不冒错位风险。
     */
    private fun compensateLogOverlayTrim(scroll: ScrollView, text: FCLTextView, delta: Int) {
        val fm = text.paint.fontMetrics
        val lineHeight = (fm.descent - fm.ascent) * text.lineSpacingMultiplier + text.lineSpacingExtra
        if (lineHeight <= 0f) return
        val shift = delta * lineHeight
        if (shift <= 0f) return
        // 与 pin 共用"预绘制前一次性执行"的机制；同一时刻最多挂一个（先摘后挂，BL-115 去重）
        removeLogOverlayAdjustListener()
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                runCatching { scroll.viewTreeObserver.removeOnPreDrawListener(this) }
                logOverlayAdjustListener = null
                // 负方向 = 内容往上滚了多少，就把视口往下拉回多少（clamp 交给 ScrollView）
                scroll.scrollBy(0, -shift.toInt())
                return true
            }
        }
        logOverlayAdjustListener = listener
        scroll.viewTreeObserver.addOnPreDrawListener(listener)
    }

    /** 摘掉挂着的覆盖层滚动调整监听（幂等；viewTreeObserver 在 attach 期间会被替换，现取现摘） */
    private fun removeLogOverlayAdjustListener() {
        val listener = logOverlayAdjustListener ?: return
        logOverlayAdjustListener = null
        runCatching {
            findViewById<ScrollView>(R.id.log_overlay_scroll)
                .viewTreeObserver.removeOnPreDrawListener(listener)
        }
    }

    /**
     * 钉底：等这一帧测量/布局落定后再钉（照抄 `DshLogsUI.pinToBottomAfterLayout`）。
     *
     * 不能直接 `post { fullScroll }`：`post` 与"新文本测量完成"之间没有先后关系，
     * 赶在测量之前执行会按旧高度算出 scrollY、随后被布局 clamp —— 先跳一下再落位。
     * 挂在 `OnPreDrawListener` 上（测量→布局→预绘制→绘制），一次到位。
     * 一次性：回调里先注销自己，否则用户拖拽的每一帧都会被拉回底部。
     * BL-115：挂之前先摘旧监听（remove→add 去重），避免同帧挂多个把位置钉多次。
     */
    private fun pinLogOverlayToBottom(scroll: ScrollView, text: FCLTextView) {
        removeLogOverlayAdjustListener()
        val observer = scroll.viewTreeObserver
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                runCatching { scroll.viewTreeObserver.removeOnPreDrawListener(this) }
                logOverlayAdjustListener = null
                // 直接 scrollTo 而非 fullScroll：后者可能启动 250ms 平滑滚动，
                // "贴底跟随"要的是一次到位的静态位置；值给大了 ScrollView 内部会夹紧
                scroll.scrollTo(0, text.bottom)
                return true
            }
        }
        logOverlayAdjustListener = listener
        observer.addOnPreDrawListener(listener)
    }

    /**
     * WebView 已判死（崩溃重建失败/放弃自动重建）时的统一面板（幂等）。
     *
     * 与 [showError] 不同：不调 [logWeb] —— 状态流每次回放都会走到 render 的死面板分支，
     * 记日志会把同一条文案重复刷进总线。
     */
    private fun showDeadPanel() {
        findViewById<View>(R.id.state_panel).visibility = View.VISIBLE
        findViewById<View>(R.id.state_progress).visibility = View.GONE
        findViewById<FCLTextView>(R.id.state_text).text =
            getString(R.string.dsh_webview_render_gone_repeat)
        findViewById<View>(R.id.btn_retry).visibility = View.VISIBLE
        findViewById<View>(R.id.btn_logs).visibility = View.VISIBLE
        findViewById<View>(R.id.btn_stop).visibility = View.VISIBLE
    }

    /** 根据运行时状态决定界面：加载 / 等待 / 失败 */
    private fun render(st: DshRuntime.State) {
        if (webViewDead) {
            // BL-056：WebView 已判死（渲染进程重建失败/放弃自动重建）——任何状态都保持
            // "重建失败"面板 + 「重试」（重试里会先补重建），不碰已销毁对象。
            // 放顶层而不是 Running 分支内：否则 Starting 会让 showLoading 把面板换成转圈、
            // 隐藏重试按钮，用户就再也点不到重建入口了。
            showDeadPanel()
            return
        }
        when (st) {
            is DshRuntime.State.Running -> {
                // 无沙箱横幅：Running 分支入口处驱动（verdict 读盘在状态发射时执行一次，不进每帧）。
                // ★ runningInstanceId()（不含 Stopping）而非 activeInstanceId()：Stopping 期
                //   showLoading 面板铺满盖住一切，横幅随之消失是正确语义（"这个实例"已不在跑）。
                val runningId = DshRuntime.runningInstanceId()
                val noSandbox =
                    runningId != null &&
                        readSandboxVerdict(runningId).level == SandboxLevel.NONE
                // 语义分档（P0-1）：verdict NONE 只说明"设备无隔离"，不等于"用户已显式开启无沙箱运行"。
                // 已开启（dangerFullAccess == true）时不能再写"无沙箱警告"的口气，改为如实说明当前状态。
                // ★ DshInstances.byId 只读内存里的 StateFlow（实例清单在 App 启动时已载入，
                //   外壳/详情页同理直接用），不碰磁盘 —— render 每次状态发射都会走到这里，不做 IO。
                val sandboxOptedIn =
                    runningId != null && DshInstances.byId(runningId)?.dangerFullAccess == true
                val bannerTextRes = sandboxBannerTextRes(noSandbox, sandboxOptedIn)
                findViewById<TextView>(R.id.sandbox_banner).apply {
                    if (bannerTextRes != null) {
                        text = getString(bannerTextRes)
                        visibility = View.VISIBLE
                    } else {
                        visibility = View.GONE
                    }
                }
                val url = st.url
                when {
                    url != null && loadedUrl != url -> {
                        // 新 URL = 旧失败已作废：照旧收面板开新页（onPageStarted 亦会清 pageFailed）
                        // BL-221：但 gateCopied 为真时不收 —— 那次 loadUrlChecked 会被标记挡回
                        // "链接已复制"面板，先 showWeb 再摆回来就是一闪。**复制后从浏览器切回来
                        // 走的正是这一支**（`loadedUrl` 已被复位成 null ⇒ 不等号成立），
                        // 只守下面那两处 `if (!pageFailed)` 根本挡不到主路径。
                        loadedUrl = url
                        if (!gateCopied) showWeb()
                        loadUrlChecked(url)
                    }
                    url != null && webView.url == null -> {
                        // WebView 尚未加载（例如从后台恢复）。经同一 loadUrlChecked：
                        // compatOk 已置时直连 load，不再重弹兼容对话框（BL-111 重入守卫）。
                        // BL-060 同源（V3 修复方向 5）：失败态下先不 showWeb，等本行触发的加载
                        // 真正开始（onPageStarted 清 pageFailed）再收面板，避免闪一下空白。
                        // BL-221：gateCopied 同理 —— 此刻 showWeb 会收起"链接已复制"面板，
                        // 紧接着 loadUrlChecked 又把它摆回来，用户看到面板闪一下。
                        if (!pageFailed && !gateCopied) showWeb()
                        loadUrlChecked(url)
                    }
                    url == null -> loadBestUrl(st)
                    else -> {
                        // BL-060：状态回放（每次 onStart 重收集）/REORDER 复用重进这里时，
                        // 若页面处于加载失败态（pageFailed），保持错误面板，不用 showWeb 盖掉。
                        // BL-221：gateCopied 为真时"链接已复制"面板就是正确现场，同理不盖。
                        if (!pageFailed && !gateCopied) showWeb()
                    }
                }
            }
            is DshRuntime.State.Starting -> showLoading(getString(R.string.dsh_webview_starting))
            is DshRuntime.State.Stopping -> showLoading(getString(R.string.dsh_webview_stopping))
            is DshRuntime.State.Idle -> showError(getString(R.string.dsh_webview_stopped))
            is DshRuntime.State.Failed -> showError(st.reason)
            is DshRuntime.State.Exited -> showError(getString(R.string.dsh_runtime_exited, st.code))
        }
    }

    /** 有 token 用 token，没有则退回根路径（cookie 模式） */
    private fun loadBestUrl(st: DshRuntime.State) {
        val running = st as? DshRuntime.State.Running ?: return
        // ★ 端口还是 0（dsh 尚未打印真实端口）时不要拼出 http://127.0.0.1:0/ 去加载：
        // 那样只会得到一个"页面加载失败"，看起来像 dsh 坏了。显示"启动中"更准确。
        // ★ U3（R49 架构）：这条判据与 core 的认领路径、READY port 兜底是同一件事，
        //   合成口径已收敛到 [com.dsh.core.webUrlOrNull]（含上面这句"端口 0 不拼 URL"的规则）。
        val url = webUrlOrNull(running.url, running.port)
        if (url == null) {
            showLoading(getString(R.string.dsh_webview_starting))
            return
        }
        if (loadedUrl == url) return
        loadedUrl = url
        if (running.url == null) {
            // 没拿到 token：先试 cookie 是否还有效；不行会走 401 兜底提示
            // ★ R49/P2-10（F-8）：这条原来是**原样打 `$url`**，而同一份 URL 在
            // `shouldOverrideUrlLoading` / `openExternalFresh` 里都走 `urlSkeleton()` ——
            // 同一件事两套口径，日志里既有带 token 的整条 URL 又有骨架，事后对比时极易
            // 把"两条不同来源的记录"读成同一件事。统一走 `urlSkeleton()`。
            // 本分支 `running.url == null` 时 URL 本就是裸的，但"裸"不能靠**入口条件**来保证 ——
            // 这个函数的入参来自状态流，任何一天上游多给一个带 token 的 url 就会漏。
            logWeb("[web] 未捕获到 token URL，尝试用已保存的 cookie 访问 ${urlSkeleton(url)}")
        }
        // BL-221：与 render 里那两处同款守卫 —— gateCopied 为真时面板就是正确现场，
        // 先 showWeb 再被 loadUrlChecked 摆回来同样是一闪。
        if (!pageFailed && !gateCopied) showWeb()
        loadUrlChecked(url)
    }

    /**
     * 带 WebView 版本门禁的加载（R1b 接线，编排集成）。
     * 版本过旧时弹对话框：用户选"仍要继续"才真正 load，选"外部浏览器"则由 [openExternalFresh] 外跳。
     * `loadedUrl` 标记照旧由调用方先置，对话框只是延迟实际 load。
     *
     * BL-111 重入守卫：本页已做过一次选择（[compatOk]）后直连 `loadUrl` ——
     * 状态回放（每次 onStart 重收集）与新实例重建不会再弹对话框。
     * [compatOk] 只在用户点"仍要继续"时置真；此时即便 [DshWebViewCompat] 的对话框单例
     * 还没收掉（点 continue 的路径里等待 `ensureSupported` 回调返回即 dismiss），也不会再走它。
     */
    private fun loadUrlChecked(url: String) {
        // BL-056：WebView 已判死（崩溃重建失败）时不再对旧对象 loadUrl。
        if (webViewDead) return
        // ★ R33（N3 的纵深防御第二道）：只允许回环 http(s) URL 进 WebView。
        //
        // 上游 `DshRuntime.onProcessLine` 已经有一道同判据的门（`webUiUrlAllowed`），
        // 这里是**第二道**，理由是这条路径的入口不止一处：`:529`（401 重试）、`:876` /
        // `:886`（render 的两个分支）、`:924`（loadBestUrl）。四处都读 `state.url`，
        // 上游门守住之后它们是安全的 —— 但只要将来有人加第五个入口写脏 `loadedUrl`，
        // 上游那道就覆盖不到。放在这里等于把"能不能进 WebView"收敛成一个单点判据。
        //
        // 位置必须在 `compatOk` 直通**之前**：那条 `webView.loadUrl(url)` 是门禁系统的
        // 放行通道，放在它后面等于没加。
        //
        // 判据与上游共用同一个 `webUiUrlAllowed`（scheme 白名单 + 回环 host + **端口绑定**），
        // 不重抄一份清单 —— 抄第二份就是下一次口径漂移的种子。
        //
        // ★ R34：补上端口维度（round32 只挡了 host，于是"回环但端口不对"的 URL 两道门一起放行）。
        //   基准取 `state` 里**宿主自己算出的**运行期端口 `State.Running.port` ——
        //   **不能**取 `UrlScanner.portOf(url)`：那是被校验的对象，拿它当基准等于恒等放行。
        //   state 此刻不是 Running 时（四个调用点都只在 Running 下触发，这里是防御）退化为 0，
        //   即端口这一维弃权 —— 与上游 `expectedPort <= 0` 的语义一致（见 `webUiUrlAllowed` 的 KDoc）。
        // ★ R49：这条内联表达式与 [expectedWebUiPort] **故意保持两份**：
        //   R34PortGateTest 的接线断言逐字钉着本方法体里的 `DshRuntime.State.Running` + `.port`
        //   （判据：端口基准必须来自宿主算出的运行期端口，不能是 `portOf(url)`）。
        //   抽走它等于让那条测试变红，而它守的正是"端口基准来源"这个安全性质。
        //   两份的值恒等（都是同一个 `State.Running.port` 字段），同源关系由
        //   `R49WebViewFixTest.portBaselineIsTheSameInBothGates` 钉住（它比对两处的取值表达式）。
        val expectedPort = (DshRuntime.state.value as? DshRuntime.State.Running)?.port ?: 0
        if (!com.dsh.core.webUiUrlAllowed(url, expectedPort)) {
            loadedUrl = null
            showError(getString(R.string.dsh_webview_url_blocked))
            return
        }
        // BL-221：用户已拿走链接（[gateCopied]）、正要去/刚从浏览器回来 —— 本页不再替他做
        // 加载决定。挡在 compatOk 直通之前：否则一次 onStart 状态回放就会拿旧内核把 dsh 加载
        // 起来（那正是用户拿走链接要避开的场面）。想在本页打开 = 点「重试」，
        // onRetryClicked 会先清这个标记再走完整门禁。
        if (gateCopied) {
            loadedUrl = null
            showCopiedPanel()
            ensureVisibleExit(gateShown = false)
            return
        }
        // P1（fix/webview-polyfill）：在每次真正 loadUrl 之前，为**本次 URL 的精确回环 origin**
        // （带实际端口）给当前 WebView 实例注册 document-start polyfill。放在 `compatOk` 直通
        // 之前：崩溃重建后的新实例、compatOk 已置的后续加载也必须重新注入，否则新实例会在
        // 没有兼容层的情况下被直接放行。失败（feature 不支持/API 抛异常）只返回 false，
        // 下面 ensureSupported 会因此走旧门禁，不会误放行。
        val polyfillInjected = ensurePolyfillFor(url)
        if (compatOk) {
            webView.loadUrl(url)
            return
        }
        // BL-187：本页是"当前运行实例"的界面，外跳/复制都必须校验 instanceId 归属。
        // 在这里取一次归属（与状态回放同刻），后续点击时刻再取 fresh URL 时复核。
        val ownerId = DshRuntime.runningInstanceId()
        DshWebViewCompat.ensureSupported(
            this, url,
            onContinue = {
                compatOk = true
                if (!webViewDead) webView.loadUrl(url)
            },
            // P1：兼容层自动放行**不是**用户同意 —— 不置 compatOk。否则崩溃重建后的新实例
            // 若注入失败，compatOk 会绕过旧门禁直接 loadUrl，变成"注入失败仍放行"。
            // 不置位时每次加载都重新走 ensureSupported：注入成功 → 静默放行；失败 → 旧门禁框。
            onPolyfillContinue = { if (!webViewDead) webView.loadUrl(url) },
            // BL-195：外跳回调必填（不再有模块内 ACTION_VIEW 兜底）；BL-187：点击时刻 fresh URL
            // + instanceId 归属校验都收在 openExternalFresh 里。
            onExternal = { openExternalFresh(url, ownerId) },
            // BL-182 + BL-198（W3-A 已改签名语义）：**恒传回调**，按钮由 DshWebViewCompat 恒挂 ——
            // 是否真的拿得到带 token 的 URL 在回调内部现取，拿不到只 toast 说明（不复制裸 URL）。
            // 这样三语文案推荐「复制链接」时，按钮一定在框上（BL-198 的判据）。
            onCopyLink = { copyAccessLinkConfirmed(ownerId, resumeGate = true) },
            // BL-186：框被关掉但没做放行选择（返回键已由 setCancelable(false) 挡住；
            // 这里兜"任一支按钮点击后 FCLAlertDialog 无条件 dismiss"这条路径）→ 清 loadedUrl
            // 并立刻重渲染：否则页面会停在"已置位所以只 showWeb"的空白上，且门禁框没了。
            // BL-197：复制流程进行中（copyDialog != null）时**同样**要复位 loadedUrl ——
            //   只把"重摆"推迟到确认框关闭之后（由 resumeGateAfterCopyLink 统一收尾），
            //   复位本身不能跳过；fix9 把这整段推迟掉，才漏出"loadedUrl=null 无人补"的空白页。
            onDismissWithoutChoice = {
                logWeb("[web] compat gate closed without choice, resetting loadedUrl")
                loadedUrl = null
                // BL-199：刚从「稍后」回来 —— 面板已经摆好（showError），不要再把门禁弹回去。
                // 这个标记必须在这里消费掉：之后任何一次真实的状态回放/重试都该重新走门禁。
                if (gateDeferred) {
                    gateDeferred = false
                    logWeb("[web] compat gate: deferred by user, keeping the panel")
                } else if (copyDialog == null) {
                    postRender()
                } else {
                    // 确认框还压在上面：此刻重摆门禁只会两层叠影（BL-201）。
                    // 收尾由 copyDialog 的 dismiss 监听统一做（BL-197：成功/取消同一路径）。
                    logWeb("[web] compat gate re-show deferred to copy-link flow")
                }
            },
            // BL-199（fix10 集成裁定）：用户点「稍后」= 现在不做决定。**这里必须真正收场**，
            // 否则 W3-A 的实现会走上面的 onDismissWithoutChoice → 立刻 postRender 重摆门禁，
            // 用户看到"框闪一下又回来"，按钮等于没作用（W3-B 实测上报）。
            //
            // 收场方式：落到"暂不打开"状态面板 —— 屏上仍有三条出口（重试 / 日志 / 返回），
            // 既不空白（BL-197 的底线），也不逼用户立刻二选一。
            // 用独立标记 gateDeferred 让 onDismissWithoutChoice 跳过这一轮重摆：那个回调
            // 分不清"稍后"与"程序化关闭"，而这两者对用户的语义要求正相反。
            onLater = {
                logWeb("[web] compat gate: user chose to decide later, showing deferred panel")
                gateDeferred = true
                loadedUrl = null
                showError(getString(R.string.dsh_webview_gate_deferred))
            },
            // R17（作者反馈"弹出 webview 过旧提示时应该退出日志界面"）：对话框弹出前先收日志
            // 覆盖层 —— 排查时用户开着日志，对话框压在日志层上两个界面互相抢视线；
            // 先退日志层，让用户直接面对"仍要继续 / 复制链接 / 用外部浏览器打开"的决策。
            // closeLogOverlay() 幂等（没开时是 no-op），版达标的静默放行路径不会走到这里。
            //
            // BL-201：**先收掉复制确认框再 show** —— 确认框开着期间一次状态回放（Home 往返即可）
            // 就会让新门禁框压到确认框上（两张框同屏、各自持有独立的 didCopy 闭包）。
            // 收框是幂等的，且 dismissCopyDialog() 会清引用 ⇒ 确认框的 dismiss 监听据此不再
            // 触发一次"重摆门禁"（避免刚摆好的框被自己收掉）。
            // BL-197：这里同时给"可决策窗口"记一次序号 —— 收尾逻辑据此判断期间是否已有出口。
            onDialogWillShow = {
                decidableDialogSeq++
                dismissCopyDialog()
                closeLogOverlay()
            },
            // R30/BL-223：把 WebView 交给门禁去做 API 探测。仅在版本低于阈值时才用得上
            // （版本达标走早退路径，不会碰它）。探测完会 loadData 一个空文档 —— 这正好
            // 在 onContinue 的 loadUrl 之前，不会覆盖真实页面。
            probeHost = if (webViewDead) null else webView,
            // P1：本实例是否为本次 URL 的 origin 成功注册了 document-start polyfill。
            // true 且版本在 [100,119) 时 ensureSupported 静默放行；false 时走旧门禁。
            polyfillInjected = polyfillInjected,
        )
    }

    /**
     * BL-200：收掉复制确认框（幂等，与 [DshWebViewCompat.dismissCompatDialog] 同款纪律）。
     *
     * 顺序与 compat 单例槽一致：**先清引用再 dismiss** —— 确认框的 dismiss 监听以
     * "copyDialog === 自己"判断是不是用户关框，先清引用就能让外部收框走"静默"分支，
     * 不会反过来再排一次重摆。dismiss 失败只记日志（宿主可能已销毁）。
     */
    private fun dismissCopyDialog() {
        val d = copyDialog ?: return
        copyDialog = null
        runCatching { d.dismiss() }
            .onFailure { logWeb("[web] copy dialog dismiss failed: $it") }
    }

    /**
     * BL-182：**本实例当前可复制的带凭据访问 URL**，拿不到返回 null。
     *
     * 判据与设置页 `DshInstanceSettingPage.tokenUrl()` 同款（BL-187 要求的"同一份 state、
     * 两个出口、同一强度"）：
     * - 必须 `Running` 且 `instanceId == 本次加载所属实例`（[ownerId]；null 表示当时没有运行实例，
     *   那就不存在合法的归属）；
     * - URL 里必须**真的带 token**（`UrlScanner.tokenOf != null`）—— 认领孤儿/回落路径的
     *   state.url 可能是裸 URL，复制它等于给用户一条必 401 的死链。
     *
     * 点击时刻现取（不是框创建时刻的快照）：dsh 的 token 是进程级 launchToken，重启即换。
     */
    private fun copyableUrlFor(ownerId: String?): String? {
        if (ownerId == null) return null
        val st = DshRuntime.state.value
        if (st !is DshRuntime.State.Running || st.instanceId != ownerId) return null
        val url = st.url ?: return null
        return url.takeIf { UrlScanner.tokenOf(it) != null }
    }

    /**
     * BL-182：门禁框「复制链接」的实现 —— **点击时刻**现取 fresh URL + 知情确认后再复制。
     *
     * 为什么要再做一次确认：这条链接带着当前会话的访问凭据（拿到的人都能打开 dsh 界面），
     * 与设置页「复制访问链接」的 `confirmCopyUrl()` 是同一口径；用户可能只是误触第三按钮。
     *
     * 拿不到带 token 的 URL（实例已停/已切到别的实例）时**什么都不复制**，只 toast 说明 ——
     * 绝不把裸 URL 放进剪贴板（那会让用户以为链接是对的、是 dsh 坏了）。
     *
     * ## BL-186 与"复制 ≠ 放行"
     * FCLAlertDialog 的任一支按钮点击后都会**无条件 dismiss**（java:93-106），于是点「复制链接」
     * 也会把门禁框关掉。两个后果都要收拾：
     * 1. 门禁框的 dismiss 会触发宿主的 onDismissWithoutChoice（loadedUrl 复位）——复位照做，
     *    只把"重摆门禁"推迟到确认框关闭之后（[copyDialog] 非空期间），否则门禁框会压在确认框底下；
     * 2. 确认框无论复制成功、复制失败还是取消，收尾都**回到可决策现场**（见
     *    [resumeGateAfterCopyLink]）——BL-197：fix9 曾让"复制成功"跳过这一步，
     *    于是 loadedUrl=null 无人补、面板已收、WebView 未加载 ⇒ 整屏无控件的稳态空白。
     *    BL-221 之后"复制成功"落到的是"链接已复制"面板而不是门禁框：现场仍是一个
     *    带出口的稳态（[GateResume.DeferredPanel]），只是不再重问同一个问题。
     *
     * 本函数**不 dismiss 门禁框**：它由 FCLAlertDialog 自己关；这里只负责确认框这一层。
     */
    private fun copyAccessLinkConfirmed(ownerId: String?, resumeGate: Boolean) {
        // BL-201 / R23-E1-06：确认框已经开着就直接忽略。fix9 用单布尔 copyLinkFlowActive，
        // 两张确认框会共用一套收尾状态（后关的那张把前一张的 didCopy 覆盖掉）；
        // 改用实例引用后"是否在流程中"只由 copyDialog 判空决定，重入在入口处就被挡住。
        if (copyDialog != null) {
            logWeb("[web] copy link ignored: confirmation dialog is already showing")
            return
        }
        val url = copyableUrlFor(ownerId)
        if (url == null) {
            logWeb("[web] copy link unavailable: no token url for the current instance")
            Toast.makeText(this, R.string.dsh_webview_compat_copy_unavailable, Toast.LENGTH_LONG).show()
            // 不在这里 render：门禁框的按钮点击随后会 dismiss，onDismissWithoutChoice 会统一复位
            // loadedUrl（此刻 copyDialog 仍为 null ⇒ 走"立即重摆"分支，不会留空白）。
            return
        }
        // BL-197/BL-201：记下"点复制链接那一刻，屏上最后一个可决策窗口"的序号。
        // 确认框开着期间若发生状态回放（Home 往返即可），门禁框会被重新摆出，
        // 序号随之变化 —— 收尾时据此判断"屏上是否已经另有出口"，避免收掉刚摆好的框。
        val gateSeqAtStart = decidableDialogSeq
        // 本次确认框里"是否真的把新链接放进了剪贴板"。只用于日志与 toast 口径；
        // **不参与**收尾决策（BL-197：成功与取消一视同仁回到可决策现场）。
        var didCopy = false
        val dialog = FCLAlertDialog.Builder(this)
            .setAlertLevel(FCLAlertDialog.AlertLevel.INFO)
            .setTitle(getString(R.string.dsh_settings_row_copy_url))
            .setMessage(getString(R.string.dsh_copy_url_confirm_message))
            .setPositiveButton(getString(R.string.dsh_action_copy)) {
                val copied = runCatching {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    // R49/S-14（F-7）：走 [sensitiveClip] 打 EXTRA_IS_SENSITIVE（API 33+）——
                    // 这条 URL 是活凭据，不加标记时剪贴板预览/历史/云同步都会带出来。
                    cm.setPrimaryClip(sensitiveClip("dsh access url", url))
                }
                if (copied.isFailure) {
                    // BL-207：失败时不能复用 open_link_failed（"已自动复制链接，请手动粘贴"）——
                    // 那次复制根本没发生，剪贴板里可能还是上一条旧凭据，那句话会直接把用户
                    // 引去粘贴一个错误的链接。用独立文案，只说"复制失败，请重试"。
                    // ⚠ 资源键 dsh_copy_url_failed 由主代理并入三语 strings.xml（本波不碰该文件）。
                    logWeb("[web] copy link failed: ${copied.exceptionOrNull()}")
                    Toast.makeText(this, R.string.dsh_copy_url_failed, Toast.LENGTH_LONG).show()
                } else {
                    didCopy = true
                    logWeb("[web] copy link: token url copied to clipboard")
                    Toast.makeText(this, R.string.dsh_webview_compat_copied, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(getString(R.string.dialog_negative), null)
            .create()
            .apply {
                setOnDismissListener {
                    // BL-200/BL-201：只有"用户关掉的是当前这张框"才收尾。dismissCopyDialog()
                    // 是先清引用再 dismiss（与 DshWebViewCompat 的 wasCurrent 纪律同款），
                    // 外部收框时这里看到 copyDialog 已不是自己 ⇒ 静默跳过，
                    // 不会反过来再排一次重摆（那会把刚摆好的门禁框收掉）。
                    if (copyDialog === this) {
                        copyDialog = null
                        if (resumeGate) resumeGateAfterCopyLink(didCopy, gateSeqAtStart)
                    }
                }
            }
        // BL-200：先存引用再 show —— 不存引用的裸 show() 没有任何收框入口（onDestroy 收不到）。
        copyDialog = dialog
        dialog.show()
    }

    /**
     * BL-186 / BL-197：复制流程收尾 —— 让用户回到"可决策现场"。
     *
     * fix9 在这里写过 `if (copied) return`："复制成功就不重摆，免得三段闪烁"。那是错的：
     * 此刻 `loadedUrl=null`（门禁框的 onDismissWithoutChoice 已经复位）、`state_panel` 已被
     * `showWeb()` 收起、WebView 从未 `loadUrl` ⇒ 屏上没有任何控件，而且不会自愈
     * （下一次状态发射/onStart 回放才会重摆）。三位独立锐评同判（BL-197）。
     *
     * 现在的时序（**没拿到链接**时：取消/复制失败，用户还在原地）：
     * 1. 确认框已关闭（本函数由它的 dismiss 监听调用）；
     * 2. 先 `loadedUrl = null`（与取消路径同一条复位），再 [postRender] 延迟 ≈180ms 重摆门禁 —
     *    延迟让旧确认框窗口先销毁干净，避免新旧窗口叠影（E1 的 P7：单靠 `decorView.post`
     *    在 detached 时会被无限期推迟，所以延迟调度改用主线程 Handler，并带空白兜底）；
     * 3. 门禁框重摆时经 `onDialogWillShow` 再收一次确认框（幂等），并自增
     *    [decidableDialogSeq] —— 收尾逻辑据此确认"出口真的出来了"。
     *
     * 复制**成功**的那一半不走上面的 2/3（BL-221）：落到"链接已复制"面板，见下面的例外。
     *
     * 例外（都不允许留在空白页）：
     * - 复制期间门禁框已被状态回放重新摆出（序号变了）→ 屏上已有出口，不再干预；
     * - `compatOk` 已置 / 宿主正在销毁 / 没有可重载的 URL → 由纯函数
     *   [gateResumeAction] 判定；Abort 时同样延迟 render（错误/加载面板带全出口），
     *   最后统一由 [ensureVisibleExit] 兜"连面板都没有"的极端情况。
     * - **BL-221：复制成功且现场还能重载** → 不重摆门禁，直接落"链接已复制"面板
     *   （[GateResume.DeferredPanel]）。上面第 2 条的"延迟重摆"是为**没能拿到链接**的用户
     *   恢复决策现场；拿到了链接的人要去的是外部浏览器，再摆一次门禁等于重问他刚回答过的问题。
     */
    private fun resumeGateAfterCopyLink(copied: Boolean, gateSeqAtStart: Long) {
        // BL-201：确认框开着期间发生过一次状态回放（Home 往返即可），门禁框已被重新摆出。
        // 此刻它就是用户要的可决策窗口，再复位重摆只会"收掉刚出现的框、再弹一个一样的"。
        if (decidableDialogSeq != gateSeqAtStart) {
            logWeb(
                "[web] copy link finished while a fresh gate is already on screen " +
                    "(copied=$copied), no re-show needed"
            )
            return
        }
        val action = gateResumeAction(
            copied = copied,
            compatOk = compatOk,
            finishing = isFinishing || isDestroyed,
            // "还有可加载的现场"：状态仍是 Running 且能拿到 URL（带 token）或至少端口已知。
            // 实例已停/已退出时不该硬摆门禁 —— render 会给出带出口的错误面板。
            canReload = runnableUrlOrNull() != null,
        )
        logWeb("[web] copy link finished (copied=$copied), gate resume action=$action")
        when (action) {
            GateResume.ReloadGate -> {
                loadedUrl = null
                postRender(GATE_RESUME_DELAY_MS)
            }
            GateResume.StayOnPage -> {
                // 防御性分支（compatOk 为真时门禁根本不会弹）：仍兜一次"屏上什么都没有"。
                ensureVisibleExit(gateShown = false)
            }
            // BL-221：链接已复制 —— 不再重摆门禁，落到"链接已复制"面板。
            // 与 [GateResume.Abort] 的区别：实例还活着、现场可恢复（点「重试」即可在本页打开）；
            // 与 [GateResume.ReloadGate] 的区别：不把同一个问题再问第三遍。
            GateResume.DeferredPanel -> {
                // 与取消路径同一条复位：不让旧 URL 冒充"已在加载"（否则 ensureVisibleExit 的
                // loadedUrl 判据会以为屏上有页面，面板都不给）。
                loadedUrl = null
                // 后续所有加载入口都靠这个标记挡回面板（状态回放 / Home 往返 / 401 兜底），
                // 见 [gateCopied] 的字段注释。
                gateCopied = true
                // showError 是**同步**摆面板：本分支不排 post、不留"屏上什么都没有"的中间帧。
                showCopiedPanel()
                logWeb("[web] copy link: deferring to panel (no gate re-show), gateCopied=true")
                // 纯防御（幂等、无副作用）：与其它分支同一纪律 —— 本页任何路径都不许以空白收场。
                ensureVisibleExit(gateShown = false)
            }
            // Abort：宿主已销毁（postRender 会自行早退，什么都不碰），或实例已停/退出 ——
            // 后者走同一条延迟 render：render 的 Idle/Failed/Exited 分支会摆出带出口的面板，
            // 末尾的 ensureVisibleExit 再兜一次"连面板都没有"的极端情况。
            GateResume.Abort -> {
                loadedUrl = null
                postRender()
            }
        }
    }

    /** BL-197：当前状态下"能重新过门禁并加载"的 URL；拿不到返回 null。 */
    private fun runnableUrlOrNull(): String? {
        val st = DshRuntime.state.value as? DshRuntime.State.Running ?: return null
        // ★ U3（R49 架构）：合成口径见 [com.dsh.core.webUrlOrNull] —— 与 [loadBestUrl] 同一处，
        //   不再各写一份 `url ?: if (port > 0) "http://127.0.0.1:$port/" else null`。
        return webUrlOrNull(st.url, st.port)
    }

    /**
     * BL-197 兜底：确认屏上**至少有一个可点出口**。
     *
     * 出口只有三种：门禁框/崩溃提示（对话框窗口，[gateShown]）、状态面板（布局里的按钮行）、
     * 已经在加载的页面（[loadedUrl] 非空 ⇒ loadUrl 已发出，页面即将出现）。
     * 三样都没有就是 BL-197 的空白现场 —— 用现成的错误面板把「重试 / 日志 / 停止 / 关闭」
     * 露出来。这是 BL-186 验收句（"框消失、页面空白、无出口"）的最后一道闸：
     * 本页任何路径都不允许以空白收场。
     *
     * @param gateShown 本次重摆期间是否真的弹出过对话框（由调用方比对 [decidableDialogSeq] 得出）
     */
    private fun ensureVisibleExit(gateShown: Boolean) {
        if (isFinishing || isDestroyed) return
        if (gateShown) return
        if (loadedUrl != null) return
        val panelShown = findViewById<View>(R.id.state_panel).visibility == View.VISIBLE
        if (panelShown) return
        // 页面已经在 WebView 里（有 url）就不是空白 —— 别用错误面板把活页面盖掉。
        if (!webViewDead && runCatching { webView.url }.getOrNull() != null) return
        logWeb("[web] no gate / panel / page after gate resume; falling back to error panel")
        // 不用 dsh_webview_stopped：那句话断言"dsh 未在运行"，而走到这里时实例可能好好跑着，
        // 只是门禁没能摆回来（BL-206 的教训：错误归因比没有文案更糟）。
        // ⚠ 资源键 dsh_webview_no_exit 由主代理并入三语 strings.xml。
        showError(getString(R.string.dsh_webview_no_exit))
    }

    /**
     * BL-186：把一次 render 排到当前事件之后。
     *
     * 为什么必须 post：清 loadedUrl / 重摆门禁的调用点都在 **FCLAlertDialog 的 dismiss 回调**里，
     * 此刻对话框还在 show/dismiss 的收尾中；同步再 `dialog.show()`（render → loadUrlChecked →
     * 门禁框）会把新框压在正在消失的旧框窗口上，部分 ROM 上表现为新框被一起带走（黑屏）。
     * post 一拍让旧窗口先销毁干净。
     *
     * BL-197：可带延迟（复制流程收尾用 ≈180ms —— 确认框窗口的退出动画通常在这一档内结束）。
     * **调度器固定用主线程 Handler 而不是 `decorView.post`**：E1 的 P7 指出 `View.post` 在
     * decorView 已 detach 时会把任务挂到 attach 队列，无限期不执行。Handler 不依赖 attach；
     * 但宿主已 STOPPED（用户刚按 Home）时**干脆不排任务**：那会儿屏幕上没人看，
     * 恢复交给用户回来时 onStart 的那次状态回放（`loadedUrl` 已复位 ⇒ 普通 render 即重过门禁）。
     *
     * 执行末尾无条件 [ensureVisibleExit]：这条链路唯一不可接受的结局是"什么都不在屏上"。
     * [resumeGateToken] 让"更晚发起的一次复位"作废在途的旧任务（连续两次复制收尾不乱序）。
     */
    private fun postRender(delayMs: Long = 0L) {
        if (isFinishing || isDestroyed) return
        // BL-197：宿主不在前台时不排任务。两种调度器在后台都有毛病（View.post 会无限期挂起，
        // Handler 会在后台 show 对话框）；而**根本不需要**在这里恢复 —— 用户回来时
        // repeatOnLifecycle(STARTED) 会重放 state，`loadedUrl` 已被复位成 null，
        // 那条普通的 render 分支自然会重新过门禁。屏幕上此刻也没人看，不存在"空白页"。
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            logWeb("[web] gate resume deferred to the next onStart replay (host not started)")
            return
        }
        val token = ++resumeGateToken
        val task = Runnable {
            if (token != resumeGateToken) return@Runnable
            if (isFinishing || isDestroyed) return@Runnable
            // 门禁框 / 崩溃提示框是对话框窗口，不是布局里的控件 —— 它们"已在屏上"这件事
            // 只能由 onDialogWillShow 自增的序号来确认（[ensureVisibleExit] 看不到它）。
            val seqBefore = decidableDialogSeq
            if (!webViewDead) render(DshRuntime.state.value)
            ensureVisibleExit(gateShown = decidableDialogSeq != seqBefore)
        }
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        if (delayMs <= 0L) handler.post(task) else handler.postDelayed(task, delayMs)
    }

    /**
     * BL-129 / BL-130 / BL-057 / BL-183 / BL-187：版本门禁与崩溃提示里选"外部浏览器"的收尾路径。
     *
     * 1. **fresh URL**：外跳用**点击时刻**的最新 URL（重新查 `DshRuntime.state`），而不是
     *    对话框创建时刻的快照 —— dsh 的 token 是进程级 launchToken，重启即换；旧框旧 token
     *    外跳到浏览器首访又无 cookie，正是"外跳后 authentication required"（BL-129）的主链。
     * 2. **BL-187 归属校验**：fresh 状态还必须是**本次加载所属实例**（[ownerId]）的 —— 跨实例
     *    切换后 `state` 仍是 Running，但那是另一个实例的 URL（仍带 token，token 校验不会报警）。
     *    不匹配时回落 [snapshotUrl] 并记英文日志（与设置页 `tokenUrl()` 的校验对齐）。
     * 3. **ACTION_VIEW 失败**（无浏览器可跳）→ 复制链接 + toast（BL-065 惯例），别静默失败。
     * 4. **BL-183 成功留痕**：成功分支补一条英文日志，只记 URL 骨架（scheme://host:port + 有无
     *    token），**绝不记 token 值**。manifest 无 `<queries>` + targetSdk=34 ⇒ `resolveActivity`
     *    恒 null，"目标包名"记录不了，日志里会注明这一限制。
     * 5. **收尾**：跳完"壳前移" + `finish()` 回首页 —— 本页 WebView 从未加载（版本门禁挡的），
     *    没有缓存价值；留着它回来只会又落"空白 + 重弹对话框"的单程票（BL-057）。
     *
     * 注意本场景（版本门禁负选）**不保活本页**是刻意的：`finish()` 的例外与「停止」按钮同款，
     * 属"放弃缓存"语义；SPA 已就绪后点站外链接的外跳（`shouldOverrideUrlLoading`）不 finish，
     * 那是"返回直接 resume"的另一档。
     *
     * @param snapshotUrl 对话框弹出时刻的 URL（fresh 拿不到/归属不符时的回落）
     * @param ownerId 本次加载所属实例 id（[DshRuntime.runningInstanceId] 的当时取值；可能为 null）
     */
    private fun openExternalFresh(snapshotUrl: String, ownerId: String?) {
        val running = DshRuntime.state.value as? DshRuntime.State.Running
        val fresh = running?.url
        // BL-187：Running 的必须是本次加载所属实例。ownerId 为 null（弹框时就没有运行实例）或
        // 实例已切换，都算归属不符 —— 此时 fresh 可能是**别人**的 URL（仍带 token，token 校验不会报警）。
        val belongs = running != null && ownerId != null && running.instanceId == ownerId
        if (fresh == null) {
            logWeb("[web] external open: runtime not Running, falling back to snapshot url")
        } else if (!belongs) {
            // BL-187：Running 的已经不是本次加载所属实例 —— fresh URL 属于别人（还带别人的 token），
            // 用它外跳会打开另一个实例的界面。回落快照，把归属不符摊在日志里。
            logWeb(
                "[web] external open: fresh url belongs to another instance " +
                    "(owner=${ownerId ?: "none"}, current=${running?.instanceId ?: "none"}), " +
                    "falling back to snapshot url"
            )
        }
        val url = if (fresh != null && belongs) fresh else snapshotUrl
        if (url.isBlank()) {
            // 死路兜底：既没有 fresh URL 也没有可用的快照（门禁框弹出时 state 就已经没有 URL）。
            // 不能拿空串去 ACTION_VIEW（"没浏览器可跳"的假故障会把用户带到复制空串），
            // 也不能让用户停在空白页：把门禁/状态面板重新摆出来。
            logWeb("[web] external open: no url available, aborting")
            Toast.makeText(this, R.string.dsh_webview_compat_copy_unavailable, Toast.LENGTH_LONG).show()
            if (!compatOk) {
                loadedUrl = null
                postRender()
            }
            return
        }
        // ★ R16/fix4（BL-135 第二道防线）：若外跳目标**无 token**（认领孤儿场景在旧 pid 文件
        //   迁移期 / 任何回落裸 URL 的路径），浏览器首访无 cookie 必落 401 原文页
        //   （reports/round16/V1；V0 实验 EXP2 精确复现）。这是"明知会 401 还让用户撞墙"的场景，
        //   给一条明确日志（真机排障能对上号）；不阻断外跳 —— 浏览器里至少能看到 401 的
        //   "reopen the URL"指引，且用户可能已在该端口有 cookie（那样裸 URL 也能进）。
        if (UrlScanner.tokenOf(url) == null) {
            logWeb(
                "[web] external open without token: browser first visit will hit 401 " +
                    "(adopt fallback / bare url); url=$url"
            )
        }
        // ★ R30/BL-225：外跳**同时**把链接放进剪贴板，作为兜底。
        //
        // ## 为什么必须兜底（真机实测）
        //
        // 真机实测 / Android 10 / Edge 155：
        // - App 日志写的是 `auth=yes`（`UrlScanner.tokenOf(url) != null`，URL 确实带 token）
        // - 但 Edge 里用 CDP 量到的是 `http://127.0.0.1:38501/` —— **没有 query**
        // - 结果页显示 `dsh web authentication required`
        //
        // 根因尚未定死（见 BUGLEDGER BL-225）。但"用户进不去"这件事不能等根因：
        // 外跳成功与否都复制一份，用户粘贴一下就能进。这比让用户在两个 App 之间干瞪眼好。
        //
        // 顺序有意为之：**先复制再 startActivity**。App 可能在 startActivity 之后立刻
        // finish()，此时再去碰剪贴板有概率被系统拒（进程正在退）。
        var clipboardOk = false
        runCatching {
            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            // R49/S-14（F-7）：同 [sensitiveClip] —— 这条 URL 带活 token。
            cm.setPrimaryClip(sensitiveClip("dsh", url))
            clipboardOk = true
        }.onFailure {
            logWeb("[web] external open: clipboard fallback failed: ${it.message}")
        }

        // ★ R49/S-13（F-4）：外跳 intent 统一由 [externalBrowserIntent] 构造。
        // 它把 `CATEGORY_BROWSABLE` 加上（收窄到"浏览器"这一类 handler，排除只声明了
        // VIEW 的任意 App）并返回可记录的接收方包名。注意这里**仍不改用显式包名**：
        // dsh 的 token 只活几分钟，首次使用强制用户先选一次浏览器会直接劝退；
        // manifest 的 `<queries>` 才是本轮能做到的那一半（可见性 + 可留痕）。
        val viewIntent = externalBrowserIntent(url)
        val ok = runCatching {
            startActivity(viewIntent.intent)
        }.isSuccess
        if (ok) {
            // BL-183：成功分支此前**零日志**，出事后无法回溯"我们到底把什么交给了谁"。
            // 只记骨架：scheme://host:port + 有无 token，token 值绝不落盘（DshLogBus 虽会脱敏
            // `token=` 前缀，但不把凭据交给日志是最稳的口径）。
            //
            // R30/BL-225：补记**实际交给 Intent 的完整 URL 的长度与 query 有无** ——
            // 只记结构不记值，但足以区分"我们传的本来就是裸 URL"和"传的是带 token 的"。
            //
            // ★ R49/S-13（F-4）：`target` 从"记不了"变成**真的记下接收方包名** ——
            // manifest 补了 `<queries>` 之后 `resolveActivity` 才有结果。仍然可能出现
            // "解析不到"（用户禁用/卸载所有浏览器后系统弹框选），那时记 `(unresolved)`，
            // 不要假装知道了。
            val q = Uri.parse(url).query
            logWeb(
                "[web] external open dispatched: ${urlSkeleton(url)} " +
                    "(urlLen=${url.length} queryLen=${q?.length ?: 0} clipboard=$clipboardOk) " +
                    "target=${viewIntent.targetPackage ?: "(unresolved)"}"
            )
            if (clipboardOk) {
                Toast.makeText(this, R.string.dsh_webview_open_external_copied, Toast.LENGTH_LONG)
                    .show()
            }
            // ★ R14-V2B 新问题-1：成功路径**不再**抢前台。原实现三步（ACTION_VIEW →
            //   intentForShell → finish）同帧连发，最后一个 startActivity（外壳 REORDER）
            //   通常赢得前台 —— 浏览器被我们自己的壳盖住，用户看不到"跳出去了"。
            //   现在：浏览器保持前台；本页 finish 后任务自然露出外壳——用户从浏览器返回、
            //   或经最近任务回来，落点都是首页（满足"外跳后回首页"的语义）。
            finish()
        } else {
            logWeb("[web] external open failed, no browser handler?")
            // ★ fix12（E3-N-12）：兜底复制要**看结果**。改前这段是 `runCatching { setPrimaryClip }`
            //   后无条件弹 `open_link_failed`，而那句的原文是"已自动复制链接，请手动粘贴进入" ——
            //   复制本身失败时（剪贴板被占用/ROM 限制），这句话就是让用户去粘贴一个空剪贴板。
            //   现在按结果分两句：成功仍用原句（责任已交给用户），失败用 `dsh_copy_url_failed`
            //   （三语齐全的既有 key），并留一条日志 —— 否则"外跳过不去 + 链接也没拿到"这件事
            //   在日志里完全看不到，事后只能靠猜。
            val copied = runCatching {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(sensitiveClip("dsh url", url))
            }.onFailure {
                logWeb("[web] fallback copy failed: ${it.message ?: it.javaClass.simpleName}")
            }.isSuccess
            Toast.makeText(
                this,
                if (copied) R.string.open_link_failed else R.string.dsh_copy_url_failed,
                Toast.LENGTH_LONG
            ).show()
            // 无浏览器可跳：不能让用户停在（面板已收的）白页上 —— 显式回壳收尾。
            // REORDER 前移只留在这条兜底路径（此时没有浏览器会被它盖住）。
            startActivity(com.dsh.ui.shell.DshMainActivity.intentForShell(this))
            finish()
        }
    }

    /**
     * BL-058：状态面板「重试」按状态分支。
     *
     * - Running：页面级失败（加载错/401）→ 旧逻辑：重置 `loadedUrl` 强制重载。
     * - Failed / Idle / Exited：dsh 进程侧的失败 → 重载没有意义（没有可加载的 URL），
     *   重试=**重启对应实例**（走与外壳/详情页同一份 [com.dsh.ui.shell.DshLauncher.startInstance]）。
     *   实例不存在（已被删）则 toast 提示返回，不装作能重试。
     * - Starting / Stopping：等状态自己走完，按钮此刻语义不明 → 忽略（防手快连点起双开会话）。
     * 若 WebView 已在崩溃重建中判死（[webViewDead]），任何状态都先补重建。
     */
    private fun onRetryClicked() {
        // BL-221：重试 = 用户明确要求"在本页打开" ⇒ 复制链接留下的"别替我加载"标记必须**此刻**
        // 失效。放在所有状态分支之前统一清一次：多个分支（Running / 已停重启 / 崩溃重建）
        // 各自再写一遍迟早会漏一个，而漏掉的那一支会让"点重试没反应"（loadUrlChecked 又把面板摆回来）。
        gateCopied = false
        if (webViewDead) {
            // 崩溃重建失败/放弃后的人工重试：先补重建再照常渲染。
            // 手动重试给满新一轮自动重建预算（用户在场，风暴仍被 MAX_CRASH_REBUILDS 兜住）。
            crashRebuilds = 0
            recreateWebViewOrFail()
            if (!webViewDead) {
                // ★ R14-V2B 证伪-1 同款：新对象必须真正加载（cookie 模式下否则被
                //   loadBestUrl 的 loadedUrl 早退挡掉，"点重试重新加载"永远点不动）。
                loadedUrl = null
                render(DshRuntime.state.value)
            }
            return
        }
        when (val st = DshRuntime.state.value) {
            is DshRuntime.State.Running -> {
                retriedWithToken = false
                loadedUrl = null // 强制重载
                pageFailed = false
                render(st)
            }
            is DshRuntime.State.Failed,
            is DshRuntime.State.Idle,
            is DshRuntime.State.Exited -> {
                val instanceId = when (st) {
                    is DshRuntime.State.Failed -> st.instanceId
                    is DshRuntime.State.Exited -> st.instanceId
                    else -> null // Idle 无归属
                }
                val inst = instanceId?.let { DshInstances.byId(it) }
                if (inst == null) {
                    // Idle（无归属）与"实例已被删"走同一出口：没有可重启的目标，给指路话术。
                    // 文案复用现有的错误面板句（"dsh 未在运行。返回后启动实例。"），不新增 string。
                    Toast.makeText(
                        this,
                        getString(R.string.dsh_webview_stopped),
                        Toast.LENGTH_LONG
                    ).show()
                    return
                }
                // 重启前清干净页面侧状态：新实例可能拿到**相同**端口/URL
                //（loadedUrl 若不重置，"Running(同 URL)"会命中 render 的 showWeb-only 分支，
                // 旧 WebView 里的死 SPA 会被原样端出来）。pageFailed 一并复位。
                retriedWithToken = false
                loadedUrl = null
                pageFailed = false
                DshLogBus.appendFor(inst.id, "[web] retry: restarting instance ${inst.name}")
                com.dsh.ui.shell.DshLauncher.startInstance(
                    activity = this,
                    inst = inst,
                    scope = lifecycleScope,
                    onOpenLogs = { openLogOverlay() },
                    onPrepareRuntime = { com.dsh.ui.shell.DshLauncher.openSetup(this) },
                    onStarted = {
                        // 留空是有意的：本页就是 WebView，startInstance 成功启动后
                        // DshRuntime 的状态流会自然推到本页，render 自己会刷新。
                    }
                )
            }
            is DshRuntime.State.Starting, is DshRuntime.State.Stopping -> {
                // 状态过渡期，重试语义未定（启动/停止都在进行中），忽略点击
                logWeb("[web] retry ignored while ${st.javaClass.simpleName}")
            }
        }
    }

    /**
     * BL-124：把外壳（[com.dsh.ui.shell.DshMainActivity]）前移到本页之下 ——
     * REORDER 不销毁任何页面：本页留栈保活（重开 resume 而不是冷载 SPA），
     * 外壳带着它原有的临时页栈出到前台。用户在壳里想再回来，入口会自动 REORDER 回来。
     */
    private fun bringShellToFront() {
        startActivity(com.dsh.ui.shell.DshMainActivity.intentForShell(this))
    }

    /**
     * BL-056：渲染进程崩溃后的重建（自 [WebViewClient.onRenderProcessGone] 调用）。
     *
     * 标准处置：旧 WebView 已随渲染进程失效，不能复用（调它任何方法都无意义/可能崩）。
     * 销毁旧对象 → 在原布局位 new 一个新的（库内部会重新拉起渲染进程）→ 重跑
     * [setupWebView] 重新安装各 client → 重新 render 当前状态。
     * 重建失败（[recreateWebViewOrFail] 里 try 段抛出）→ 错误面板 + 「重试」——
     * [webViewDead] 置真后不会再触碰旧对象。
     */
    private fun rebuildWebViewAfterCrash() {
        // 旧对象必须销毁（官方处理样例：removeView → destroy 后重建），先摘再谈重建/放弃。
        destroyWebView()
        // 防风暴：重建 → 重载 → 渲染进程再崩 的循环要有上限（正常崩溃零次或个位数），
        // 到上限后不再自动重建，让用户自己决定要不要点「重试」（重试路径同样先重建）。
        // R14-V2B 附注：预算只在"上次出页后稳定存活满 CRASH_BUDGET_RESET_DELAY_MS"时才清零
        //（延迟清零由 onPageFinished 打的时间戳判定），避免出页即清零的无限重置。
        if (SystemClock.uptimeMillis() >= crashRebuildsResetAt) crashRebuilds = 0
        if (crashRebuilds >= MAX_CRASH_REBUILDS) {
            logWeb("[web] render process gone repeatedly ($crashRebuilds rebuilds), giving up auto-rebuild")
            webViewDead = true // 保持"已死"：重试按钮与 render 据此走重建/死面板路径
            // 专用文案 key 见报告 String 需求表（由集成者写入 strings.xml 三份）
            showDeadPanel()
            return
        }
        crashRebuilds++
        recreateWebViewOrFail()
        if (!webViewDead) {
            // ★ R14-V2B 证伪-1：新 WebView 是**空对象**，必须让 render 真正加载。
            //   token 模式下走 webView.url==null 分支能重载；但 cookie 模式（无 token，dsh
            //   抓不到 token 的常态）走 loadBestUrl，而 loadedUrl 仍是崩溃前那个
            //   http://127.0.0.1:PORT/（渲染进程崩溃不影响 dsh 进程/端口，字符串相等）
            //   → 早退不加载 → 新对象全白、无按钮（状态面板 GONE），死白页。
            //   与重试路径（:758）同款：重建即作废缓存标记。
            loadedUrl = null
            render(DshRuntime.state.value)
        }
    }

    /** 销毁并重建 WebView；重建失败置 [webViewDead] 并显示错误面板（覆盖层仍可看日志）。 */
    private fun recreateWebViewOrFail() {
        val root = webViewContainer
        if (root == null) {
            // 防御性死路（容器在 onCreate 捕获，正常不可达）：按"重建失败"处理
            webViewDead = true
            showError(getString(R.string.dsh_webview_error, "no container"))
            return
        }
        var freshRef: WebView? = null
        try {
            // 新 WebView 插在旧位置（原布局参数）；其余兄弟（进度条/面板/覆盖层）z 序不变
            val fresh = WebView(this)
            freshRef = fresh
            fresh.id = R.id.web_view
            val lp = webViewLayoutParams
            if (lp != null) fresh.layoutParams = lp
            root.addView(fresh, 0)
            webView = fresh
            webViewDead = false
            setupWebView()
        } catch (t: Throwable) {
            // 连 new WebView 都抛（极少：系统 WebView 被卸载/损坏）→ 错误面板兜底。
            // 清理半成品：失败可能发生在 addView 之后，保证"webViewDead=true ⇒ 当前对象
            // 已销毁/已摘除"这个不变式，人工重试不会往树里叠第二个 WebView。
            webViewDead = true
            runCatching {
                freshRef?.let { wv ->
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    wv.stopLoading()
                    wv.destroy()
                }
            }
            showError(getString(R.string.dsh_webview_error, t.message ?: "rebuild failed"))
        }
    }

    /**
     * 销毁当前 [webView] 实例并从布局摘除（幂等；[webViewDead] 时直接返回）。
     * removeView → stopLoading → destroy 的顺序不能换（见原 onDestroy 的原文：直接 destroy 有崩溃风险）。
     * 访问整个包在 runCatching 里：onCreate 极早失败时 lateinit 字段可能未初始化，
     * 而 onDestroy 仍会被系统回调 —— 原实现同样用 runCatching 兜这一点，不能丢。
     */
    private fun destroyWebView() {
        if (webViewDead) return
        webViewDead = true
        runCatching {
            val wv = webView
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.stopLoading()
            wv.destroy()
        }
    }

    /**
     * 回环 **host** 判据（只有 host，没有 scheme、没有端口）。
     *
     * 只用于"这个页面是不是 dsh 自己的界面"这类**非安全**判据
     * （[onPageStarted] / [onPageFinished] 的 UI 分支、首次引导提示）。
     *
     * **绝不能用它做导航/加载的决定**：
     * - 没有端口维度 ⇒ 挡不住"回环但端口不对"（S-01/F-1 的整条攻击链）；
     * - 没有 scheme 维度 ⇒ `javascript:` / `data:` 里只要 host 片段长得像回环就放行。
     * 导航判据一律走 [`webNavAction`]（它委托 core 的 `webUiUrlAllowed(url, port)`）。
     *
     * ★ R49/S-03（F-3）：清单**去掉了 `::1`**（而不是往 NSC 里补）。理由：
     * 1. dsh **只绑** `127.0.0.1`（`DshRuntime` 的 `"HOST" to "127.0.0.1"`，`:1140`），
     *    `::1` 从来不是合法的 dsh 地址 —— 认它没有功能价值，只有口径漂移的风险。
     * 2. "往 NSC 里补"这条路**能不能走通是不能假设的**：`<domain>` 的匹配口径
     *    （是否解析 IPv6 字面量、要不要方括号）在 AOSP 里没有公开文档，而本仓的沙箱
     *    **没有设备**、也没有 framework 的 `NetworkSecurityConfig` 实现可以本地跑。
     *    若写进去而系统不认，等于把"口径不一致"**藏起来**而不是修掉 —— 那种静默失效
     *    比现在的显式收窄更糟。
     * 3. 于是取"两边都不认"：`isLoopback` 去掉 `::1`，NSC **不动**（它只放行
     *    `127.0.0.1` / `localhost`，与 dsh 实际绑定的地址完全一致）。
     * 4. 这条决定**留了可推翻的证据口**：[reportCleartextPolicy]（DEBUG 包）会把
     *    `isCleartextTrafficPermitted("::1")` 的真实结果打进日志。若真机报 `true`，
     *    说明 NSC 的 `<domain>` 确实吃 IPv6 字面量 —— 那时把 `::1` 加回 NSC 与这里
     *    （**两边一起改**）是安全且正确的；报 `false`（预期）则证明补 NSC 本来就不通。
     * 5. 与 core 的 [`com.dsh.core.webUiUrlAllowed`] 仍有一处差异：那边认 `::1` / `[::1]`
     *    （`adoptionHostIsLoopback`）。那不构成安全问题 —— 它管的是"能不能**认领**成 dsh
     *    的 URL"，多认一个回环 host 只是多一次探活；而真正的导航/加载判据会再叠"端口必须
     *    对"，`::1` 上根本没有 dsh 监听 ⇒ 端到端仍是否决。差异记在这里，别当成漏改。
     */
    private fun isLoopback(url: String?): Boolean {
        if (url == null) return false
        val host = runCatching { Uri.parse(url).host }.getOrNull() ?: return false
        return host == "127.0.0.1" || host == "localhost"
    }

    /** 导航判据的端口基准：与 [loadUrlChecked] 同源（`State.Running.port`，非 Running 时 0）。 */
    private fun expectedWebUiPort(): Int =
        (DshRuntime.state.value as? DshRuntime.State.Running)?.port ?: 0

    /**
     * ★ R49/S-13（F-4）：构造"用外部浏览器打开"的 intent，并解析出**实际接收方**。
     *
     * ## 为什么加 `CATEGORY_BROWSABLE`
     * 隐式 `ACTION_VIEW` 的接收方由系统挑。只写 `ACTION_VIEW + data:http` 时，任何声明了
     * 该 intent-filter 的 App 都在候选里（不必是浏览器）。加 `CATEGORY_BROWSABLE` 之后只剩
     * "声明自己能处理可浏览内容"的那批 —— 仍然**不是**安全边界（恶意 App 也可以声明
     * BROWSABLE），但它把候选面从"任意 App"收窄到"自称浏览器的 App"，且不动用户既有习惯
     * （不强制选包，BL-225 的现场是用户要"点一下就能进"）。
     *
     * ## 为什么还要返回包名
     * F-4 的判定是"接收方**不可校验**"。真正能校验需要显式 `setPackage`（要用户先选一次），
     * 代价见上。本轮做到的是**可校验 + 可留痕**：manifest 补了 `<queries>` 之后
     * `resolveActivity` 不再恒 null，于是日志里能写下"到底交给了谁"。
     * 出事后至少能回答"是不是被别的 App 截走了"。
     *
     * ## 解析不到时
     * `targetPackage = null`（正常情况下系统会弹"用哪个应用打开"）。调用方记成
     * `(unresolved)` —— 不许假装知道。
     *
     * @return [ExternalBrowserIntent.intent] 可直接 `startActivity`；
     *   [ExternalBrowserIntent.targetPackage] 仅供日志，`null` = 解析不到
     */
    private fun externalBrowserIntent(url: String): ExternalBrowserIntent {
        // 先按"浏览器"这一档找：`CATEGORY_BROWSABLE` 把候选从"任意声明了 VIEW 的 App"
        // 收窄到"自称浏览器"的那批。仍不是安全边界（恶意 App 也能声明），但排除了
        // 大量只想接 VIEW 的普通 App。
        val browseable = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        // resolveActivity 在 API 33+ 需要 flags；低版本忽略该参数。
        // 用 MATCH_DEFAULT_ONLY：与 startActivity 的解析口径一致（只要默认 handler）。
        val resolved: ResolveInfo? = runCatching {
            packageManager.resolveActivity(browseable, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull()
        val pkg = resolved?.activityInfo?.packageName?.takeIf { it.isNotBlank() }
        if (pkg != null) return ExternalBrowserIntent(browseable, pkg)

        // ★ 兜底：带 BROWSABLE 解析不到时退回不带 category 的裸 ACTION_VIEW ——
        // 少数 ROM 上浏览器的 VIEW filter 只写 scheme、不写 category。硬套 BROWSABLE
        // 会把"本来能跳"变成 ActivityNotFoundException，进而落进 BL-225 的
        // "复制链接 + 回壳"兜底（能用但多一步）。宁可多一档解析，也不改坏既有路径。
        val plain = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        val plainResolved: ResolveInfo? = runCatching {
            packageManager.resolveActivity(plain, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull()
        return ExternalBrowserIntent(
            plain,
            plainResolved?.activityInfo?.packageName?.takeIf { it.isNotBlank() }
        )
    }

    /**
     * ★ R49/S-03（F-3）：把 NSC 的**实际**明文放行结果打进日志（仅 DEBUG 包）。
     *
     * ## 为什么需要这一行
     * S-03 的事实是"`isLoopback` 认 `::1`、NSC 没放行 `::1`"。修法选的是**两边都不认**
     * （理由见 [isLoopback] 的 KDoc），但这属于"删除一个可能性"—— 删得对不对，不该靠读
     * XML 的人心算：`<domain>` 的匹配口径（是否解析 IPv6 字面量、要不要方括号）在 AOSP 里
     * 没有公开文档，而本机沙箱**没有设备**、也没有 framework 的 `NetworkSecurityConfig` 实现
     * 可以跑。所以这里把系统的**结论**打出来，让下一次真机验证能一眼对上：
     *
     * - `127.0.0.1` / `localhost` 必须为 true（否则 dsh 的明文 UI 根本加载不出来）；
     * - `::1` / `[::1]` 的结果**如实记录**，不假设。若真机上 `::1` 是 true，说明 NSC 的
     *   `<domain>` **能**吃 IPv6 字面量 —— 那时"两边都不认"就是过度收紧，可以按这条证据
     *   把 `::1` 加回 NSC 与 [isLoopback]（同一份改动，两边一起改）。若为 false（预期），
     *   就证明"补 NSC"那条路本来就不通，本轮的选择是对的。
     *
     * 只看不改：`NetworkSecurityPolicy` 是查询接口，没有任何副作用。仅在 `BuildConfig.DEBUG`
     * 下调用（出货包不打这条），与既有 `[wsdiag]` 诊断同一档。
     */
    private fun reportCleartextPolicy() {
        runCatching {
            val p = NetworkSecurityPolicy.getInstance()
            fun q(h: String) = runCatching { p.isCleartextTrafficPermitted(h) }.getOrNull()
            logWeb(
                "[wsdiag] cleartext policy: " +
                    "127.0.0.1=${q("127.0.0.1")} localhost=${q("localhost")} " +
                    "::1=${q("::1")} [::1]=${q("[::1]")} " +
                    "(if ::1 is true here, the NSC <domain> does accept IPv6 literals)"
            )
        }.onFailure { logWeb("[wsdiag] cleartext policy query failed: ${it.message}") }
    }

    /**
     * R30/BL-223 诊断：把 dsh 会话 cookie 的真实状态打出来。
     *
     * 背景：真机上 dsh 界面能渲染（说明 HTTP 主文档的 token→cookie 走通了），
     * 但 WS 握手报 `net::ERR_WS_UPGRADE`。上游 `admit()` 只认 cookie，
     * 所以"cookie 到底在不在"是决定修法的关键，不能靠猜。
     *
     * 打印三件事：
     * 1. CookieManager 里该 origin 下的全部 cookie 名（脱敏：只留**前 12 字符**）；
     * 2. 是否存在 dsh 的会话 cookie（名以 `dsh-auth-` 开头）；
     * 3. 期望的 cookie 名（与上游 `cookieName()` 同算法：`dsh-auth-` + base64url(sha256(authority))）。
     *
     * 注意：**只打名字，不打值** —— 值是可用于冒充的凭据，进了日志就等于泄露。
     */
    private fun diagnoseDshCookie(pageUrl: String) {
        runCatching {
            val uri = Uri.parse(pageUrl)
            val authority = uri.authority ?: return@runCatching
            val all = CookieManager.getInstance().getCookie(pageUrl).orEmpty()
            val names = all.split(";")
                .mapNotNull { it.substringBefore("=").trim().ifEmpty { null } }
            val dshNames = com.dsh.core.DshAuthCookie.sessionCookieNames(all)
            val expected = com.dsh.core.DshAuthCookie.nameFor(authority)
            // ★ R49/S-11（F-5）：这里原来打的是**原始 URL**（`url=$pageUrl`）。
            // 正常流是 token→303 之后的**无 token** 地址，但"dsh 没走 303 而直接渲染带
            // token 页"时它就是带 token 的。虽然 `DshLogBus.sanitize` 的 `token=` 正则兜住了
            // （实测不会真泄漏），口径却与本文件其它出口不一致 —— `urlSkeleton` 的 KDoc
            // 明确写着"绝不把凭据交给日志是最稳的口径"。统一走它。
            // `authority` 同样剥掉 userinfo（`http://u:p@host` 的 authority 含凭据），
            // 与 `urlSkeleton` 内部 substringAfterLast('@') 同一处理。
            val authoritySafe = authority.substringAfterLast('@')
            logWeb(
                "[wsdiag] url=${urlSkeleton(pageUrl)} authority=$authoritySafe " +
                    "cookies=${names.size} dshCookies=${dshNames.size} " +
                    "expected=$expected present=${names.contains(expected)}"
            )
            if (dshNames.isEmpty()) {
                logWeb("[wsdiag] !! no dsh-auth-* cookie — WS 握手会 401（这就是 ERR_WS_UPGRADE 的来源）")
            } else if (!names.contains(expected)) {
                logWeb("[wsdiag] !! dsh-auth cookie 存在但名字不匹配 —— authority 变了？（端口变过？）" +
                    " 实际=${dshNames.joinToString(",")}")
            }
        }.onFailure { logWeb("[wsdiag] diagnose failed: ${it.message}") }
    }

    /** 页面加载中/等待运行时：显示状态面板（带转圈），隐藏 WebView */
    private fun showLoading(text: String) {
        if (!webViewDead) webView.visibility = View.GONE
        findViewById<View>(R.id.state_panel).visibility = View.VISIBLE
        findViewById<View>(R.id.state_progress).visibility = View.VISIBLE
        findViewById<FCLTextView>(R.id.state_text).text = text
        findViewById<View>(R.id.btn_retry).visibility = View.GONE
        findViewById<View>(R.id.btn_logs).visibility = View.VISIBLE
        findViewById<View>(R.id.btn_stop).visibility = View.VISIBLE
    }

    /** 已经能加载页面了：收起状态面板 */
    private fun showWeb() {
        findViewById<View>(R.id.state_panel).visibility = View.GONE
        if (!webViewDead) webView.visibility = View.VISIBLE
    }

    private fun showError(message: String) {
        if (!webViewDead) webView.visibility = View.GONE
        findViewById<View>(R.id.state_panel).visibility = View.VISIBLE
        findViewById<View>(R.id.state_progress).visibility = View.GONE
        findViewById<FCLTextView>(R.id.state_text).text = message
        findViewById<View>(R.id.btn_retry).visibility = View.VISIBLE
        findViewById<View>(R.id.btn_logs).visibility = View.VISIBLE
        findViewById<View>(R.id.btn_stop).visibility = View.VISIBLE
        // R31/BL-229：「去浏览器」只在"链接已复制"面板出现，其它错误态一律藏起来 ——
        // 一条与当前状态无关的按钮比没有按钮更让人困惑。
        findViewById<View>(R.id.btn_browser).visibility = View.GONE
        logWeb("[web] $message")
    }

    /**
     * R31/BL-229：**「链接已复制」专用面板** —— 比 [showError] 多一支「去浏览器」。
     *
     * ## 为什么需要单独一个函数
     *
     * 门禁文案首推「复制链接」，用户照做之后原本只落到 `showError` 的三按钮面板
     * （重试 / 日志 / 停止）——**没有任何指向浏览器的出口**。用户复制成功了，
     * 但下一步"去哪"完全靠猜：得自己退到桌面、找到浏览器、长按地址栏粘贴。
     *
     * 而本机（WebView 版本过旧）**每次**打开界面都要走这一遍，这是最高频的一次交互。
     *
     * 这一支把"复制成功 → 打开浏览器"补成一条完整路径：
     * 点它 → `openExternalFresh` → 先复制（幂等，反正刚复制过）→ `ACTION_VIEW`。
     *
     * 之所以复用 [openExternalFresh] 而不是直接 `ACTION_VIEW`：
     * 它会做归属校验（BL-187，防止把别人的 token 发出去）并统一打日志。
     */
    private fun showCopiedPanel() {
        // ★ 这里必须调 showError（父面板），不能调自己 —— 否则无限递归。
        //   sed 全局替换时把本行也一起换掉了，编译能过但一调用就 StackOverflow。
        showError(getString(R.string.dsh_webview_gate_copied))
        findViewById<View>(R.id.btn_browser).visibility = View.VISIBLE
    }

    /**
     * WebView 是"当前运行中的实例"的界面，所以 `[web]` 行要归到那个实例自己的日志里 ——
     * 用户在实例详情页看到的 WebView 报错，应该和它的运行日志在同一条流上。
     *
     * 拿不到实例 id 时（[DshRuntime.runningInstanceId] 为 null：还没启动、已停止、或状态已复位）
     * **回落全局流**：这时"这条属于谁"没有答案，猜一个实例等于往别人的日志里塞行。
     * 注意本 Activity 可能是在实例已经停掉之后才收到 401/加载失败回调的，所以 null 是常态而非异常。
     */
    private fun logWeb(line: String) {
        val id = DshRuntime.runningInstanceId()
        if (id == null) DshLogBus.append(line) else DshLogBus.appendFor(id, line)
    }

    override fun onPause() {
        super.onPause()
        runCatching { CookieManager.getInstance().flush() }
    }

    override fun onDestroy() {
        // ── 血泪教训两条（改动本方法前先读完）─────────────────────────────
        // 1. 关闭 WebView 页面【不】停止 dsh 进程，进程由 DshRuntime/前台服务独立管理；
        // 2. removeView → stopLoading → destroy 的顺序不能换（直接 destroy 有崩溃风险），
        //    且崩溃重建失败后字段指向不可用对象 —— 统一走 destroyWebView()（内部判 webViewDead）。
        // ────────────────────────────────────────────────────────────────
        // BL-124：在外壳返回判活（moveTaskToBack）用。放最前：其后任何一步异常都不影响
        // 计数配平（onDestroy 至多一次；-- 后不再有代码能把计数加回）。
        aliveCount--
        unregisterLive(this)
        // BL-173：反注册底板主题回调。ThemeEngine 的表是弱键 View（页面没了会随 GC 消失），
        // 但本页强引用着 logConsoleScroll 直到本方法结束 —— 不注销就等于自己拽着一条指向
        // 自己的回调（闭包捕获 this）。写法参照 DshLogsUI.onDestroy。
        logConsoleScroll?.let { ThemeEngine.getInstance().unregisterEvent(it) }
        logConsoleScroll = null
        logConsoleText = null
        // BL-111：本页销毁时收掉还挂着的兼容对话框，别让它跟着已死窗口泄漏
        //（重建路径先重建后销毁，对话框会由新 WebView 的加载路径重新接管）。
        // BL-200：复制确认框与门禁框分属两个窗口，onDestroy 必须各收一次；
        // fix9 只收 compatDialog 单例槽，确认框（裸 show 无引用）在 btn_stop / destroyKeptPages
        // 两条路径上都会带着活窗口销毁 Activity。两处都幂等、都 runCatching 兜宿已失效。
        resumeGateToken++ // BL-197：作废在途的延迟重摆（宿主正在销毁，任务不必再跑）
        runCatching { dismissCopyDialog() }
        runCatching { DshWebViewCompat.dismissCompatDialog() }
        destroyWebView()
        super.onDestroy()
    }

    companion object {
        /**
         * 任务栈里还活着的本 Activity 实例数（onCreate ++ / onDestroy --）。
         *
         * 供外壳与通知判活（配合 [com.dsh.ui.shell.DshMainActivity.intentForShell] 的
         * REORDER 前移：任务里还有活着的本页时，外壳首页返回应 moveTaskToBack 而不是 finish
         * 露出页面）。只在本类主线程读改，@Volatile 是给别的线程判活用。
         */
        @Volatile
        var aliveCount: Int = 0

        val isAnyAlive: Boolean get() = aliveCount > 0

        /**
         * R14-V2B 新问题-2：保活实例清单（弱引用，onCreate 登记 / onDestroy 移除）。
         * 「再按一次返回退出」需要能主动收掉还活着的页面（否则 WebView 页永远在任务栈里，
         * 外壳 finish 后它会露出，等于没退干净）。
         */
        private val liveInstances: MutableSet<DshWebViewActivity> =
            java.util.Collections.newSetFromMap(java.util.WeakHashMap())

        /** 主线程调用（onCreate/onDestroy 均在主线程序列） */
        @JvmStatic
        internal fun registerLive(activity: DshWebViewActivity) {
            liveInstances.add(activity)
        }

        @JvmStatic
        internal fun unregisterLive(activity: DshWebViewActivity) {
            liveInstances.remove(activity)
        }

        /**
         * 收掉所有还活着的 WebView 页（R14-V2B 新问题-2：外壳「再按一次返回退出」用）。
         * 在主线程 post 上逐个 finish（本函数由外壳主线程调用，post 只是防御性对齐线程约束；
         * finish → onDestroy → destroyWebView/aliveCount-- 本就在主线程）。
         */
        fun destroyKeptPages() {
            val snapshot = synchronized(liveInstances) { liveInstances.toList() }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                snapshot.forEach { runCatching { if (!it.isFinishing) it.finish() } }
            }
        }

        /** 同一实例自动重建渲染进程的次数上限（超出改人工点「重试」，防重建-冷载-再崩风暴） */
        private const val MAX_CRASH_REBUILDS = 3

        /** R14-V2B 附注：出页后崩溃预算的**延迟清零**时长（稳定存活满这么久才恢复满预算） */
        private const val CRASH_BUDGET_RESET_DELAY_MS = 60_000L

        /**
         * BL-197：复制流程收尾到重摆门禁之间的延迟。
         *
         * 确认框的窗口退出动画通常在这一档内结束；同步 `show()` 会让新旧两个窗口叠影
         * （旧框还在消失、新框已经出现）。只是"视觉让路"，不是正确性依赖 ——
         * 延迟任务的兜底见 [ensureVisibleExit]。
         */
        private const val GATE_RESUME_DELAY_MS = 180L
    }
}

/**
 * 无沙箱横幅的文案选择（纯函数，无 Android 依赖，JVM 可直接测行为）。
 *
 * 返回：
 * - `null`：不是「设备无隔离」（verdict FULL/PARTIAL/UNKNOWN 或拿不到运行实例）→ 横幅 GONE；
 * - [R.string.dsh_sandbox_banner_enabled]：verdict NONE 且该实例已显式打开无沙箱运行
 *   （`DshInstance.dangerFullAccess == true`）→ 如实说明当前状态，不用警告口气；
 * - [R.string.dsh_sandbox_banner]：verdict NONE 但开关未开（默认 workspace-write 会拒命令）→
 *   提醒并指向该实例的配置页（"去开启"的出口就在那里）。
 *
 * ★ 为什么独立成函数：render 是 Activity 私有成员，JVM 单测碰不到 Android 运行时；
 *   这一层把「NONE vs 已开启」「拿不到 id」的分支从 UI 代码里拆出来，可被行为单测钉住。
 *   非 NONE 时无论开关是不是 true 都返回 null（与 `sandboxPermissionModeEnv` 的生效条件同口径：
 *   FULL/PARTIAL 或 UNKNOWN 都不算无沙箱）。
 */
fun sandboxBannerTextRes(noSandbox: Boolean, dangerFullAccess: Boolean): Int? =
    when {
        !noSandbox -> null
        dangerFullAccess -> R.string.dsh_sandbox_banner_enabled
        else -> R.string.dsh_sandbox_banner
    }

/**
 * BL-115 纯函数（可单测，见 `com.dsh.W2A2Test`）：
 * 本次渲染相对上次**新增**的顶部裁剪行数（覆盖层滚动位移补偿的增量口径）。
 *
 * 覆盖层窗口 = 快照末尾 [maxShown] 行。当快照总行数 [totalLines] 超过窗口后，每来一行
 * 就从顶部裁一行，窗口内"同一批内容"整体上移；本函数算的是"这一帧比上一帧多裁了几行"，
 * 也就是该回补多少行高的滚动位移。口径约定：
 * - 首次渲染（或覆盖层重开）时 [lastTrimmed] 传 0；
 * - 快照变短（清空/换流）时裁剪量回落，增量按 0 处理（不做反向补偿）；
 * - 调用方随后把新的裁剪量（`max(0, totalLines - maxShown)`）存作下次的 [lastTrimmed]。
 *
 * 写成**顶层函数**（而不是 companion）：本文件的主类继承 AppCompatActivity，
 * 而单测 harness 的 classpath 没有 androidx —— 经 companion 访问会触发整条
 * 父类链加载直接崩；顶层函数落在 `DshWebViewActivityKt` 的静态方法上，无此负担
 * （同 `isRowBusy` 写在 `DshInstanceAdapter.kt` 顶层的理由）。
 */
fun trimDeltaFor(totalLines: Int, maxShown: Int, lastTrimmed: Int): Int =
    ((totalLines - maxShown).coerceAtLeast(0) - lastTrimmed.coerceAtLeast(0))
        .coerceAtLeast(0)

/**
 * BL-197 纯函数（可单测，见 `com.dsh.R23FixTest`）：复制流程收尾时该怎么处置页面。
 *
 * 背景：点门禁框的「复制链接」会先关掉门禁框（FCLAlertDialog 的按钮点击无条件 dismiss），
 * 那一刻 `loadedUrl` 已被 onDismissWithoutChoice 复位为 null、状态面板早被 `showWeb()` 收起。
 * 确认框关闭后必须**显式**决定"接下来屏上放什么"——fix9 的 `if (copied) return` 就是漏了
 * 这一决定，留下整屏无控件的空白（BL-197）。
 *
 * 判据顺序即优先级（任一分支都不允许返回"什么都不做且屏上无控件"）：
 * 1. [finishing]：宿主正在销毁 —— 碰 View 会崩，交给系统的既有关闭流程（[GateResume.Abort]，
 *    调用方另走"不碰 View"的兜底）；
 * 2. [compatOk]：本页早已放行过（理论上不可达，防御性保留）—— 页面已在或即将在，
 *    重摆门禁只会白弹一次（[GateResume.StayOnPage]）；
 * 3. 无可重载的现场（实例已停/退出、没有 URL）—— 重摆门禁没有意义，转 [GateResume.Abort]，
 *    由调用方摆出带出口的错误面板。**排在 [copied] 之前**：实例已停时要报的是真实原因
 *    （"dsh 未在运行"），不能被"链接已复制"这种话盖掉（BL-206 的教训：错误归因比没有文案更糟）；
 * 4. [copied]：用户已经在确认框里把链接拿走了 —— 他要去的是**外部浏览器**，此刻再把
 *    "继续 / 复制链接 / 外部浏览器"原样问一遍，等于重问他刚回答过的问题（用户日志里 9 分钟
 *    内同一句问三次，其中一次就在复制成功两秒后）。落 [GateResume.DeferredPanel]；
 * 5. 其余（复制被取消/失败）：复位 `loadedUrl` 并延迟重摆门禁，让用户回到可决策现场
 *    （[GateResume.ReloadGate]）。
 *
 * ## 为什么前三支都排在 [copied] 之前（顺序是本函数唯一要守的契约）
 * - `finishing` / `compatOk` 在前 ⇒ [copied] 在"宿主正在销毁"和"页面已放行"两种现场下
 *   **毫无话语权**：那两种现场的判定与动作一个字都没变，既有断言一条都不用改。
 * - 无可重载在前 ⇒ 实例已停时仍报真实原因（见上）。
 * - 于是 [copied] 的全部影响力被压缩成一句可断言的话：**当且仅当现场还能重载、且本页
 *   尚未放行时，把 [GateResume.ReloadGate] 换成 [GateResume.DeferredPanel]**。
 *
 * ## BL-197 的病根（fix9 的 `if (copied) return`）
 * 病根不是"copied 影响了判定"而是"copied 导致**什么都不做**"：`loadedUrl=null`、面板已收、
 * WebView 从未 loadUrl ⇒ 整屏无控件的空白，且不会自愈。新结构里 [copied] 可以影响判定，
 * 但只能产出一个**必须摆面板**的动作（[GateResume.DeferredPanel]），结构上不可能再落回空白。
 *
 * 写成顶层函数而不是成员：单测 harness 的 classpath 没有 androidx，经 Activity 访问会连带
 * 加载父类链直接崩（同 [trimDeltaFor] 的理由）。
 */
enum class GateResume {
    /** 复位 loadedUrl 并延迟重摆门禁（可决策现场恢复）。 */
    ReloadGate,

    /** 屏上已有可接受的现场（页面已放行/正在加载），不干预。 */
    StayOnPage,

    /** 无法恢复门禁：调用方必须摆出带出口的面板，不允许停在空白页。 */
    Abort,

    /** 链接已复制：不重摆门禁，落到"链接已复制"面板（与 Abort 的区别：实例还活着、现场可恢复）。 */
    DeferredPanel,
}

/**
 * BL-197：复制流程收尾的决策函数（签名与语义见 [GateResume]）。
 *
 * @param copied 确认框里是否真的把链接放进了剪贴板（只在 [GateResume] 的队列末尾生效：
 *   当且仅当现场还能重载、且本页尚未放行时，把重摆门禁换成"链接已复制"面板）
 * @param compatOk 本页是否已经放行过版本门禁
 * @param finishing 宿主是否正在 finish/销毁
 * @param canReload 当前状态是否还能拿到可加载的 URL
 */
fun gateResumeAction(
    copied: Boolean,
    compatOk: Boolean,
    finishing: Boolean,
    canReload: Boolean,
): GateResume = when {
    // 顺序即优先级（理由与"为什么这么排"见 [GateResume] 的 KDoc）：
    // 销毁态先挡（碰 View 会崩）→ 已放行不干预 → 实例已停先报真实原因 → 复制成功落面板 →
    // 其余回到决策现场。
    finishing -> GateResume.Abort
    compatOk -> GateResume.StayOnPage
    !canReload -> GateResume.Abort
    copied -> GateResume.DeferredPanel
    else -> GateResume.ReloadGate
}

/**
 * ★ R49/S-01 + S-02（F-1 / F-2）：`shouldOverrideUrlLoading` 的**导航判据**（纯函数，可单测）。
 *
 * ## 为什么必须是纯函数、而且只有这一份
 * F-1 的病根是**同一件事存在两份口径**：`loadUrlChecked` 走
 * `webUiUrlAllowed(url, expectedPort)`（scheme + 回环 host + **端口绑定**），
 * 而页面内导航侧只判 host。cookie **不区分端口**（RFC 6265），于是"回环但端口不对"的
 * 页面一旦被放进 WebView，会话 cookie 就跟着请求头交给了那个端口上的监听者。
 * 修法不能是"再抄一份带端口的清单"—— 那是第三次口径漂移的种子
 * （`com.dsh.core.webUiUrlAllowed` 的 KDoc 亲口警告过）。所以这里**直接委托**同一个函数，
 * 并把它抽成顶层纯函数，让单测能真正跑它的**行为**（而不是只对源码文本做断言）。
 *
 * ## 三个出口，各自的语义
 * - [WebNavAction.StayInWebView]：`webUiUrlAllowed(url, expectedPort)` 通过 ⇒ 是本实例的 dsh
 *   界面，留在这里加载（对应 `shouldOverrideUrlLoading` 返回 `false`）。
 * - [WebNavAction.Block]：scheme 既不是 http(s) 也不是 `mailto:`（`intent://` / `file://` /
 *   `javascript:` / `data:` …）⇒ **不留在 WebView，也不外跳**（返回 `true`）。
 *   为什么不外跳：`intent://` 会被系统解析成"启动某个组件"，`file://` 会把手交给有 handler
 *   的 App —— 拿到页面执行能力的一方（XSS / 插件注入）能借本 App 的身份发起任意组件跳转
 *   （S-02）。档位选"白名单"而不是"黑名单 intent/file"：`ACTION_VIEW` 接受的
 *   scheme 随系统版本变化，黑名单必然漏（`UrlScanner.hasHttpScheme` 的 KDoc 同条理由）。
 *   为什么不留在 WebView：`javascript:` 在**当前页面的同源上下文**里执行，`data:` 能渲染
 *   任意内容 —— 留在这里比跳出去更糟。
 * - [WebNavAction.OpenExternal]：`mailto:`，或 http(s) 但不是本实例的 dsh 界面
 *   （站外，**或回环但端口不对**）⇒ 交给系统。第二类是 F-1 的行为变化：以前"回环但端口
 *   不对"会留在 WebView 里。
 *
 * ## 为什么 `mailto:` 单独放行（F-2 的"别改坏功能"那一半）
 * dsh 前端自己的链接渲染器就把它列在白名单里（实测读数来自出货产物
 * `dsh-web-frontend/dist/assets/index-8VXBH-f-.js`：
 * `switch(new URL(e).protocol){case"http:":case"https:":case"mailto:":return e}`）。
 * 这里若一并 Block，用户点聊天里的邮箱地址会**从能发信变成没反应** —— 那是 S-02 的修法
 * 越界。它也不带会话凭据（落到邮件 App 的撰写界面，收件人可见）。
 * 判据与 [com.dsh.core.UrlScanner.hasHttpScheme] 分开写是有意的：那是"能不能进 WebView"
 * 的 scheme 门（只能 http(s)），这里是"能不能交给外部"的 scheme 门（多一个 mailto）——
 * 混成一个函数会让 `loadUrlChecked` 侧也跟着放 mailto 进 WebView。
 *
 * ## 与 S-04 的关系（必须如实说）
 * [expectedPort] `<= 0`（自动端口实例、端口此刻不可知）时 `webUiPortAllowed` **弃权**，
 * 判据退化成"scheme + 回环 host" —— 与加载侧**完全一致**的残余风险，不是本函数引入的。
 * 那是 core 已登记的前提（`webUiUrlAllowed` 的 KDoc：没有网络隔离时"端口号本身不是身份"）。
 * 本函数不擅自"更严格"：两侧口径必须**同一份**，否则又变成两套判据。
 *
 * 写成**顶层函数**（而不是成员）：单测 harness 的 classpath 里没有 androidx，
 * 经 Activity 访问会连带加载整条父类链直接崩（同 [trimDeltaFor] / [gateResumeAction] 的理由）。
 *
 * @param url 待判定的绝对 URL（页面点击的目标）
 * @param expectedPort 本次运行真正绑定的端口（`State.Running.port`）；`<=0` = 不可知
 */
fun webNavAction(url: String?, expectedPort: Int): WebNavAction {
    if (url.isNullOrBlank()) return WebNavAction.Block
    // ① scheme 白名单：只有"能被浏览器/邮件 App 处理的公开方案"才放行。
    //    `intent://` / `file://` / `javascript:` / `data:` 一律 Block（既不留也不跳）。
    val httpish = com.dsh.core.UrlScanner.hasHttpScheme(url)
    if (!httpish && !MAILTO_SCHEME_RE.containsMatchIn(url)) return WebNavAction.Block
    // ② mailto: 走外跳。它不该进 WebView（WebView 打不开，且 `loadUrl` 侧也不认它）；
    //    但**必须**放行 —— dsh 前端自己的 markdown 渲染器就把它列在白名单里
    //    （实测出货产物 `dsh-web-frontend/dist/assets/index-8VXBH-f-.js` 的
    //    `switch(new URL(e).protocol){case"http:":case"https:":case"mailto:":return e}`），
    //    这里 Block 掉等于把"聊天里点邮箱地址"从能用改成没反应。
    //    安全上它不带会话凭据：落到邮件 App 的撰写界面，用户看得见收件人。
    if (!httpish) return WebNavAction.OpenExternal
    // ③ 能进 WebView ⇔ scheme + 回环 host + **端口绑定**（与 loadUrlChecked 逐字同一份判据）
    if (com.dsh.core.webUiUrlAllowed(url, expectedPort)) return WebNavAction.StayInWebView
    // ④ 其余 http(s)：站外链接，**以及回环但端口不对的**（F-1 的行为变化）→ 交给系统浏览器。
    return WebNavAction.OpenExternal
}

/** `mailto:` scheme（唯一的非 http(s) 放行项；理由见 [webNavAction] 的 ②）。 */
private val MAILTO_SCHEME_RE = Regex("""(?i)^\s*mailto:""")

/** [webNavAction] 的三个出口（语义见其 KDoc）。 */
enum class WebNavAction {
    /** 是本实例的 dsh 界面：留在 WebView 内加载（`shouldOverrideUrlLoading` 返回 false）。 */
    StayInWebView,

    /** 非 http(s)：不留在 WebView，也不外跳（返回 true）。 */
    Block,

    /** http(s) 但非本实例界面（含"回环但端口不对"）：交给系统浏览器。 */
    OpenExternal,
}

/**
 * ★ R49/S-13（F-4）：外跳 intent 与它的**接收方**（`null` = 解析不到）。
 *
 * 写成顶层 data class 而不是内联的 `Pair`：`targetPackage` 是"给谁了"的**唯一证据**，
 * 它必须是具名字段，否则调用点很容易在重构里把它丢掉（日志退化成"反正记不了"）。
 */
class ExternalBrowserIntent(val intent: Intent, val targetPackage: String?)

/**
 * ★ R49/S-14（F-7）：把一段文本放进剪贴板，并**标记为敏感**。
 *
 * 带 token 的 dsh 访问链接是活凭据（拿到就能进 UI，且会换到 30 天 cookie）。
 * 不加 `ClipDescription.EXTRA_IS_SENSITIVE` 时：Android 10+ 的剪贴板预览会**显示内容**、
 * 部分 ROM 的剪贴板历史会留存、云同步可能带走。
 *
 * ## API 33 保护
 * `EXTRA_IS_SENSITIVE` 是 API 33 才有的常量，而 minSdk = 26 —— 低版本上该字段**不存在**
 * （不是"值无效"，是常量字段本身 33 起才有），所以必须版本门。
 * `setExtras` / `PersistableBundle` 是 API 24 起，门内两行都安全。
 *
 * ## 低版本怎么办（如实说明）
 * API 26~32 上**没有**等价机制：`ClipDescription` 的敏感标记就是 33 引入的，
 * 那之前的系统本来也不做剪贴板预览。所以这里不是"降级处理"，而是"低版本无此概念"。
 * 不为了补齐它去截断/改写 URL —— 那会让粘贴出来的链接失效。
 *
 * 复制动作本身的结果（成功/失败）由调用方判断：本函数抛异常即失败，
 * 与 BL-207「失败不能假装成功」的口径一致。
 *
 * @param label 剪贴板的 user-visible label（系统在预览里会显示，故不含凭据）
 * @param text 要复制的文本（可能含 token —— 正因如此才要打敏感标记）
 */
fun sensitiveClip(label: String, text: String): ClipData {
    val clip = ClipData.newPlainText(label, text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    return clip
}

/**
 * ★ R49/S-12（F-6）：前端 `console` 内容进日志总线**之前**的一道脱敏。
 *
 * ## 为什么不能只靠 `DshLogBus.sanitize`
 * `sanitize`（`DshLogBus.kt`）覆盖两件事：`token=` 结构化打码 + **已注册** secret 的全文替换。
 * 而注册面只有 dsh 的**启动 token** —— **没有任何地方注册 API Key**（App 刻意不读它，
 * 见 `DshRuntime` 的"不注入 API Key"设计）。于是"某个插件 `console.log(key)`"会原样落进
 * `logs/runtime.log` 与 `logs/instance-<id>.log`。
 *
 * ## 为什么改在这里，而不是改 `DshLogBus`
 * 脱敏集合在 `DshLogBus.kt` 里，那是**另一个 agent 的文件**（本轮并行修改中），
 * 而且往 `registerSecret` 里塞启发式会牵连它自己那套"长度+形状+保护词表"的既有契约
 * （`MIN_SECRET_LENGTH` / `TOKEN_SHAPE_RE` / `protectedLogVocabulary`）。
 * 所以本函数只在 **[web] 这一路**（`onConsoleMessage`）入口处动手，影响面收得住。
 *
 * ## 打什么、为什么只打这些（误伤风险要写清）
 * - **`sk-…` 形态**：DeepSeek / OpenAI 系 API Key 的公认前缀。要求前缀后至少 16 个
 *   `[A-Za-z0-9_-]`，把"`sk-` 后面跟个短词"这种正常文本排除掉。
 * - **`Bearer <token>`**：HTTP 头形态，值是 20+ 个 base64url 字符。前端偶尔会打印请求头。
 * - **不做**"40+ 连续 base64url 一律打码"：`registerSecret` 的 `MIN_SECRET_LENGTH`
 *   事故（`DshLogBus.kt` 里记着"单字符 secret 把整个日志打成马赛克"）已经证明
 *   启发式打码的误伤代价。一条 console 里像哈希/ID 的长串极多（构建产物名、
 *   traceId），全打掉会让 `[web]` 这一路**失去排障价值**，而它恰恰是前端报错的唯一出口。
 *   ⇒ 残差**如实登记**：非 `sk-` / 非 `Bearer` 形态的凭据仍可能落日志。
 *   （SECURITY S-12 的结论也是"登记为残余风险，不加宽启发式"。）
 *
 * 纯函数、无 Android 依赖 ⇒ 单测能直接跑行为。
 */
fun redactFrontendLog(text: String): String {
    var out = text
    // `sk-` / `sk-proj-` 形态：前缀 + 至少 16 个 token 字符才打码
    out = SK_KEY_RE.replace(out) { m -> m.groupValues[1] + "***" }
    // `Bearer <value>` 形态（HTTP 头）
    out = BEARER_RE.replace(out) { m -> m.groupValues[1] + "***" }
    // Google / Gemini 系
    out = GOOGLE_KEY_RE.replace(out) { m -> m.groupValues[1] + "***" }
    // JSON 字段 / 头 / 查询参数里的字段名+值（**放最后**：前面几条更精确，先跑）
    out = FIELD_KEY_RE.replace(out) { m -> m.groupValues[1] + "***" }
    return out
}

/**
 * `sk-` / `sk-proj-` 前缀的 API Key（保留前缀便于排障时辨认形态）。
 *
 * ★ R49 验收修正（R2 安全验收实测抓出来的漏）：原来的字符类 `[A-Za-z0-9_\-]`
 * **不含 `.`**。而 OpenAI 现行 key 是 `sk-proj-abc.defghijklmnopqrstuvwxyz` 这种
 * **带点**的形态 —— `sk-` 之后只有 `proj-abc` 8 个合法字符就撞上 `.`，
 * 凑不满 `{16,}` ⇒ **整条不匹配 ⇒ key 原样落日志**。
 * 实测对照：`sk-proj-abc.defg…` 漏、`sk-proj-abcdefg…`（无点）命中。
 * 把 `.` 加进字符类即可覆盖；尾部多余的 `.` 最多多打一点码 ——
 * **脱敏宁可多打，不可少打**。
 */
private val SK_KEY_RE = Regex("""(?i)\b(sk-)[A-Za-z0-9_\-.]{16,}""")

/** `Bearer <token>`（保留 `Bearer` 一词，只抹值）。 */
private val BEARER_RE = Regex("""(?i)\b(Bearer\s+)[A-Za-z0-9_\-.=]{20,}""")

/**
 * Google / Gemini 系 key：`AIza` 固定前缀 + 30 位以上。
 *
 * 前缀是 Google 的公开固定格式，加上长度下界后不会误伤普通单词。
 * 为什么加这条：dsh 支持接任意网关，用户可能配 Gemini；原文里 `AIza…` 不带 `sk-`，
 * 前面两条一个都抓不到。
 */
private val GOOGLE_KEY_RE = Regex("""\b(AIza)[A-Za-z0-9_\-]{30,}""")

/**
 * JSON / HTTP 头 / 查询参数里的"字段名 + 值"，**保留字段名、只抹值**。
 *
 * 为什么要它：`{"apiKey":"abcdefghijklmnopqrstuvwx"}` 里那段值**不含 `sk-` 前缀**，
 * 前三条正则一个都抓不到 —— 而"插件把整个配置对象 `console.log` 出来"正是最常见的泄漏形态。
 * 覆盖 `apiKey` / `api_key` / `api-key` / `apikey` / `access_token` / `secret`，
 * 分隔符接受冒号或等号、引号可有可无。
 *
 * 值至少 8 位才抹：太短的多半是 `"apiKey":"none"` / `"apiKey":null` 这类占位，
 * 打掉反而让人看不懂日志。
 */
private val FIELD_KEY_RE = Regex(
    """(?i)("?[\w\-]*(?:api[_-]?key|apikey|access[_-]?token|secret)[\w\-]*"?\s*[:=]\s*"?)([A-Za-z0-9_\-.]{8,})"""
)
