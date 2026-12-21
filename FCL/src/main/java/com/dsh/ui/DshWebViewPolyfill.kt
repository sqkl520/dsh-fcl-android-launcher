package com.dsh.ui

import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.dsh.core.DshLogBus

/**
 * P1：把 [DshWebViewPolyfill.SCRIPT] 注册到某个 WebView 实例的 document-start 注入器。
 *
 * 单独放在这个文件（与纯逻辑同处）是为了让 `DshWebViewCompat` 的 JVM 纯逻辑不被
 * `androidx.webkit` 类直接拖进来：单测 harness 的 classpath 未必解包该 AAR。
 */
object DshWebViewPolyfillInstaller {

    /**
     * 给 `webView` 注册 document-start polyfill，只允许匹配 `originRule`
     * （形如 `http://127.0.0.1:38501`，由 [DshWebViewPolyfill.originRuleForUrl] 从已通过
     * `webUiUrlAllowed` 的 URL 提取；绝不用 `*`）。
     *
     * 用 `androidx.webkit:webkit` 的 `WebViewCompat.addDocumentStartJavaScript`：它由
     * Chromium 的 `DOCUMENT_START_SCRIPT` 特性实现，脚本在文档开始、任何页面脚本之前执行
     * （androidx 源码：`WebViewCompat.addDocumentStartJavaScript` 要求该 feature；不是
     * `onPageStarted` 的 evaluateJavascript —— 那个对 `<head>` 里的 boot 内联脚本已经太晚）。
     *
     * 规则必须带实际端口：Chromium `OriginMatcher` 对无端口 http 规则只匹配 80 端口，
     * 且不支持端口通配。所以每次加载一个新 origin 时调用一次，每个 origin 一条精确规则。
     *
     * 任何失败（feature 不支持 / API 抛异常）只记日志并返回 false —— 调用方不得据此放行，
     * 必须回退到旧门禁行为。
     */
    fun install(webView: WebView, originRule: String): Boolean {
        val supported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        }.getOrElse { t ->
            DshLogBus.append(
                "[webview-compat] document-start polyfill feature check FAILED ($originRule): $t"
            )
            return false
        }
        if (!supported) {
            DshLogBus.append(
                "[webview-compat] polyfill NOT installed: DOCUMENT_START_SCRIPT unsupported " +
                    "by this WebView ($originRule)"
            )
            return false
        }
        val installed = runCatching {
            WebViewCompat.addDocumentStartJavaScript(
                webView,
                DshWebViewPolyfill.SCRIPT,
                setOf(originRule),
            )
            true
        }.getOrElse { t ->
            DshLogBus.append(
                "[webview-compat] document-start polyfill install FAILED for $originRule: $t"
            )
            false
        }
        if (installed) {
            DshLogBus.append("[webview-compat] document-start polyfill installed for $originRule")
        }
        return installed
    }
}

/**
 * 老 WebView 的 document-start JavaScript 兼容层（纯逻辑 + 脚本文本；不依赖 Android，
 * 方便 JVM 单测直接钉住脚本内容与门禁判定）。
 *
 * 背景：Android 10 真机系统 WebView 是华为自带的 Chromium 114.0.5.302，无法升级。
 * dsh 0.2.2-rc.1 的 boot 内联脚本一开始就调用 `Promise.withResolvers`（Chromium 119+），
 * 插件加载链还用了 `AbortSignal.any`（116+）。两者在 114 上抛 `TypeError: ... is not a function`，
 * 结果是界面能显示但工作区永远"正在加载"、输入框禁用、发不出消息。
 *
 * [SCRIPT] 通过 `WebViewCompat.addDocumentStartJavaScript` 在**页面脚本之前**注入；每个 API
 * 都用 `typeof ... !== 'function'` 守卫，新版 WebView 的原生实现不会被覆盖。脚本只用
 * ES2015 语法（`var` / `function` / `for...of`），不使用 `??`、`?.`、class fields 或
 * `Array.prototype.at` 等新语法/新方法；外层 IIFE 不泄漏任何全局变量。每个 polyfill 函数
 * 带一个不可枚举的 `__dshPolyfill` 标记，`API_PROBE_JS` 用它区分"原生已有"和"由兼容层补上"。
 *
 * 注意 [LOOPBACK_ORIGIN_RULES] 里的规则没有端口 —— 按 Chromium `OriginMatcher` 的语义，
 * 无端口的 `http://127.0.0.1` 只匹配 **80** 端口，而不是任意端口。dsh 实际监听的是随机端口
 * （如 38501），所以调用方还必须用 [originRuleForUrl] 为本次加载的 URL 补一条带端口的
 * 精确 origin 规则（`http://127.0.0.1:38501`）。
 */
object DshWebViewPolyfill {

    /**
     * 可以安全使用本兼容层的最低 WebView 主版本（策略下限，不是"dsh 在这个版本一定能跑"的证明）。
     *
     * `WebViewCompat.addDocumentStartJavaScript` 需要的 `DOCUMENT_START_SCRIPT` 特性由
     * WebView 83+ 提供；本脚本自身只依赖 AbortController/AbortSignal（66+）、Promise（32+）、
     * Symbol.iterator（38+）等。取 100 是刻意保守的兜底线：低于它的设备仍走旧门禁框，
     * 不因"注入成功"就静默放行。114（真机目标）>= 100 且注入成功 → 放行。
     */
    const val MIN_POLYFILL_WEBVIEW_MAJOR = 100

    /**
     * 不含端口的回环规则：按 Chromium OriginMatcher 语义只匹配默认端口（http 为 80）。
     * 文档/单测用：说明"不能用无端口规则覆盖 dsh 的随机端口"；运行时注入的是
     * [originRuleForUrl] 生成的带端口精确规则（见 [DshWebViewPolyfillInstaller.install]）。
     */
    val LOOPBACK_ORIGIN_RULES: Set<String> = setOf("http://127.0.0.1", "http://localhost")

    /** 脚本里实现（或条件补齐）的 API 名，仅用于日志/回报，不是探测结果。 */
    val POLYFILLED_APIS: List<String> = listOf(
        "Promise.withResolvers",
        "Promise.try",
        "AbortSignal.any",
        "AbortSignal.timeout",
        "Object.groupBy",
        "Map.groupBy",
        "URL.parse",
        "URL.canParse"
    )

    /**
     * 门禁判定（纯函数）：返回 true 表示仍须弹旧版门禁框。
     *
     * - `major == null`：版本读不出，保持旧契约——不静默放行；
     * - `major >= DshWebViewCompat.MIN_WEBVIEW_MAJOR`（119）：原生满足，无需门禁；
     * - `MIN_POLYFILL_WEBVIEW_MAJOR <= major < 119` 且 `polyfillInjected`：兼容层已为本次
     *   URL 的 origin 注入成功，放行（`ensureSupported` 仍会把探测结果写日志）；
     * - `major < 100`，或 100..118 但注入失败/未注入：仍走旧门禁。
     */
    fun webViewNeedsGate(major: Int?, polyfillInjected: Boolean): Boolean {
        if (major == null) return true
        if (major >= DshWebViewCompat.MIN_WEBVIEW_MAJOR) return false
        return !(polyfillInjected && major >= MIN_POLYFILL_WEBVIEW_MAJOR)
    }

    /**
     * 兼容层是否**接管**了当前 WebView：版本在 [[MIN_POLYFILL_WEBVIEW_MAJOR], [DshWebViewCompat.MIN_WEBVIEW_MAJOR])
     * 且本次加载的 origin 已成功注册 document-start 脚本。
     *
     * 119+ 由原生 API 满足（原生实现优先，polyfill 不覆盖），不属于"兼容层接管"；版本读不出时
     * 不认（保守）。
     */
    fun polyfillCovers(major: Int?, polyfillInjected: Boolean): Boolean =
        major != null && major >= MIN_POLYFILL_WEBVIEW_MAJOR &&
            major < DshWebViewCompat.MIN_WEBVIEW_MAJOR && polyfillInjected

    /**
     * 从一次**已通过** `webUiUrlAllowed` 校验的 URL 里取 allowedOriginRules 用的 origin：
     * `scheme://host[:port]`。只接受回环 `127.0.0.1` / `localhost` 与 http(s)，其余返回 null。
     *
     * 规则必须带实际端口：Chromium `OriginMatcher` 对无端口 http 规则只匹配 80；
     * 它也不支持 `http://host:*` 这种端口通配（`https://example.com:*` 在 Chromium 单测里是
     * 非法规则）。因此动态端口只能由这条精确规则覆盖。只看 `scheme://authority` 头段，
     * 不解析 path/query（token 里可能有 URI 不接受的字符）；绝不把查询串/token 带进规则。
     */
    fun originRuleForUrl(url: String?): String? {
        val raw = url?.trim() ?: return null
        val m = ORIGIN_HEAD.find(raw) ?: return null
        val scheme = m.groupValues[1].lowercase()
        if (scheme != "http" && scheme != "https") return null
        // 去 userinfo：只留 host[:port]。
        val authority = m.groupValues[2].substringAfterLast('@')
        if (authority.isEmpty() || authority.contains('[')) return null
        val colon = authority.lastIndexOf(':')
        val host = (if (colon >= 0) authority.substring(0, colon) else authority).lowercase()
        if (host != "127.0.0.1" && host != "localhost") return null
        if (colon < 0) return "$scheme://$host"
        val portText = authority.substring(colon + 1)
        if (portText.isEmpty() || !portText.all { it in '0'..'9' }) return null
        val port = portText.toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        return "$scheme://$host:$port"
    }

    /** URL 头段：`scheme://authority`（[originRuleForUrl] 用）。 */
    private val ORIGIN_HEAD = Regex("^([A-Za-z][A-Za-z0-9+.\\-]*)://([^/?#]*)")

    /**
     * document-start 注入的完整脚本。
     *
     * 只用 ES2015 语法；每个 API 都有原生存在性守卫；函数带不可枚举的 `__dshPolyfill` 标记。
     * 不要在这里写 `$`（Kotlin 原始字符串会把它当模板起点）；不要引入 `??`/`?.`/class fields。
     */
    const val SCRIPT: String = """
(function () {
  'use strict';

  function mark(fn) {
    try {
      Object.defineProperty(fn, '__dshPolyfill', { value: true });
    } catch (e) {}
    return fn;
  }

  function define(target, name, value) {
    Object.defineProperty(target, name, {
      value: value,
      writable: true,
      enumerable: false,
      configurable: true
    });
  }

  function defaultAbortReason() {
    try {
      return new DOMException('signal is aborted without reason', 'AbortError');
    } catch (e) {
      var error = new Error('signal is aborted without reason');
      error.name = 'AbortError';
      return error;
    }
  }

  function abortReasonOf(signal) {
    var reason;
    try {
      reason = signal.reason;
    } catch (e) {}
    if (reason === undefined) return defaultAbortReason();
    return reason;
  }

  if (typeof Promise === 'function' && typeof Promise.withResolvers !== 'function') {
    define(Promise, 'withResolvers', mark(function withResolvers() {
      var C = this;
      if (typeof C !== 'function') {
        throw new TypeError('Promise.withResolvers called on a non-constructor');
      }
      var resolve;
      var reject;
      var promise = new C(function (res, rej) {
        if (resolve !== undefined || reject !== undefined) {
          throw new TypeError('Promise.withResolvers: executor already invoked');
        }
        resolve = res;
        reject = rej;
      });
      if (typeof resolve !== 'function' || typeof reject !== 'function') {
        throw new TypeError('Promise.withResolvers: constructor did not provide resolve and reject functions');
      }
      return { promise: promise, resolve: resolve, reject: reject };
    }));
  }

  if (typeof Promise === 'function' && typeof Promise.try !== 'function') {
    define(Promise, 'try', mark(function promiseTry(callbackfn) {
      var C = this;
      var args = Array.prototype.slice.call(arguments, 1);
      return new C(function (resolve) {
        resolve(callbackfn.apply(undefined, args));
      });
    }));
  }

  if (typeof AbortSignal === 'function' && typeof AbortController === 'function' &&
      typeof AbortSignal.any !== 'function') {
    define(AbortSignal, 'any', mark(function any(signals) {
      var list = [];
      for (var signal of signals) {
        if (!(signal instanceof AbortSignal)) {
          throw new TypeError('AbortSignal.any: every item must be an AbortSignal');
        }
        list.push(signal);
      }
      var controller = new AbortController();
      var result = controller.signal;
      var records = [];
      function cleanup() {
        for (var i = 0; i < records.length; i++) {
          try {
            records[i].signal.removeEventListener('abort', records[i].listener);
          } catch (e) {}
        }
        records = [];
      }
      function abortFrom(source) {
        var reason = abortReasonOf(source);
        controller.abort(reason);
        if (result.reason !== reason) {
          try {
            Object.defineProperty(result, 'reason', { value: reason, configurable: true });
          } catch (e) {}
        }
      }
      for (var i = 0; i < list.length; i++) {
        if (list[i].aborted) {
          abortFrom(list[i]);
          return result;
        }
      }
      for (var j = 0; j < list.length; j++) {
        (function (source) {
          var listener = function () {
            abortFrom(source);
            cleanup();
          };
          records.push({ signal: source, listener: listener });
          source.addEventListener('abort', listener);
        })(list[j]);
      }
      return result;
    }));
  }

  if (typeof AbortSignal === 'function' && typeof AbortController === 'function' &&
      typeof AbortSignal.timeout !== 'function') {
    define(AbortSignal, 'timeout', mark(function timeout(milliseconds) {
      var ms = Number(milliseconds);
      if (!isFinite(ms) || ms < 0) {
        throw new TypeError('AbortSignal.timeout: milliseconds must be a finite non-negative number');
      }
      var controller = new AbortController();
      var delay = Math.min(Math.floor(ms), 2147483647);
      setTimeout(function () {
        var reason;
        try {
          reason = new DOMException('signal timed out', 'TimeoutError');
        } catch (e) {
          reason = new Error('signal timed out');
          reason.name = 'TimeoutError';
        }
        controller.abort(reason);
      }, delay);
      return controller.signal;
    }));
  }

  if (typeof Object.groupBy !== 'function') {
    define(Object, 'groupBy', mark(function groupBy(items, callbackfn) {
      if (items == null) throw new TypeError('Object.groupBy: items is not iterable');
      if (typeof callbackfn !== 'function') throw new TypeError('Object.groupBy: callback is not a function');
      var groups = Object.create(null);
      var index = 0;
      for (var value of items) {
        var key = callbackfn(value, index++);
        var propertyKey = typeof key === 'symbol' ? key : String(key);
        if (Object.prototype.hasOwnProperty.call(groups, propertyKey)) {
          groups[propertyKey].push(value);
        } else {
          Object.defineProperty(groups, propertyKey, {
            value: [value], writable: true, enumerable: true, configurable: true
          });
        }
      }
      return groups;
    }));
  }

  if (typeof Map === 'function' && typeof Map.groupBy !== 'function') {
    define(Map, 'groupBy', mark(function groupBy(items, callbackfn) {
      if (items == null) throw new TypeError('Map.groupBy: items is not iterable');
      if (typeof callbackfn !== 'function') throw new TypeError('Map.groupBy: callback is not a function');
      var groups = new Map();
      var index = 0;
      for (var value of items) {
        var key = callbackfn(value, index++);
        if (groups.has(key)) {
          groups.get(key).push(value);
        } else {
          groups.set(key, [value]);
        }
      }
      return groups;
    }));
  }

  if (typeof URL === 'function' && typeof URL.parse !== 'function') {
    define(URL, 'parse', mark(function (url) {
      var base = arguments[1];
      var hasBase = arguments.length > 1 && base !== undefined;
      // ToString happens outside the parse try/catch: a Symbol or a throwing
      // toString() propagates, while an unparseable URL/base returns null.
      if (typeof url === 'symbol' || (hasBase && typeof base === 'symbol')) {
        throw new TypeError('Cannot convert a Symbol value to a string');
      }
      var urlString = String(url);
      var baseString;
      if (hasBase) baseString = String(base);
      try {
        return hasBase ? new URL(urlString, baseString) : new URL(urlString);
      } catch (e) {
        return null;
      }
    }));
  }

  if (typeof URL === 'function' && typeof URL.canParse !== 'function') {
    define(URL, 'canParse', mark(function (url) {
      var base = arguments[1];
      var hasBase = arguments.length > 1 && base !== undefined;
      if (typeof url === 'symbol' || (hasBase && typeof base === 'symbol')) {
        throw new TypeError('Cannot convert a Symbol value to a string');
      }
      var urlString = String(url);
      var baseString;
      if (hasBase) baseString = String(base);
      try {
        if (hasBase) {
          new URL(urlString, baseString);
        } else {
          new URL(urlString);
        }
        return true;
      } catch (e) {
        return false;
      }
    }));
  }
})();
"""
}
