/*
 * Shell.kt — WebView 单例容器（进程内唯一实例，Activity 只做 attach/detach）。
 *
 * 为什么不再由 MainActivity 持有：Activity 一销毁就 destroy() 会把 three.js 场景、
 * 已建立的 HA WebSocket、楼层缓存全部作废——按返回退出再进、系统低内存回收 Activity，
 * 都要重走一遍完整加载。改成 Application 级单例后，第二次进入只是把同一个 WebView
 * 重新 attach 到窗口，零加载。
 *
 * 注意事项（改这块前先读）：
 *   · attach 前必须判 parent 并 removeView，否则 setContentView 会 IllegalStateException
 *   · 不要在这里 destroy()；真要释放走 release()（内存极紧时由 MainActivity 兜底调用）
 *   · WebView 必须用 applicationContext 构造，用 Activity 会泄漏整个窗口
 */
package com.sunhuip.ha3dapp

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.webkit.CookieManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.widget.Toast
import android.webkit.JavascriptInterface
import com.google.zxing.integration.android.IntentIntegrator
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.lang.ref.WeakReference

object Shell {

    private const val TAG = "HA3DShell"

    /** Application context（init 时赋值） */
    lateinit var app: Context
        private set

    /** 进程内唯一 WebView（null = 还没创建 / 已被 release） */
    var web: WebView? = null
        private set

    /**
     * 当前已加载的入口 URL；null = 错误页态。
     * 即设置页按当前网络环境解析出的地址：在家=下拉选定的内网地址，外出=外网地址。
     */
    var currentBase: String? = null
        private set

    /**
     * 本次进程里是否成功渲染过页面（主框架 onPageFinished 且 url 是 http）。
     * 断网策略的分水岭（用户 2026-11-30 定稿）：
     *   false = 启动阶段，主框架加载失败 → 显示「网络断开连接」错误页 + 网络恢复自动重载；
     *   true  = 页面已经渲染好了，加载失败**什么都不做**——home 项目自身有断网兜底
     *           和断网重试，原生不弹错误页、不打扰。
     */
    private var everRendered = false

    /** 上次按 SSID 判定的环境（null=还没判定过），用于 WiFi 切换时检测内外网变化 */
    private var lastInHome: Boolean? = null

    /* ---------------- FN Connect 网关登录（外网三级域名 403 → 飞牛管理页登录 → 跳回） ----------------
     * 飞牛给第三方/Docker 服务分配的三级域名（<service>.<fnid>.fnos.net）自带网关鉴权：
     * 未登录时网关返回 403「FN Connect 暂无权限访问该服务」静态页，且不会自动跳登录页。
     * 因此这里在检测到服务地址主框架 403 时，自动打开管理页 <fnid>.fnos.net 让用户登录
     * （账号/密码/令牌都在同一个 WebView 内完成），登录种下 fnos-token cookie 后自动跳回服务地址。
     *
     * ⚠ 2026-12-08 更正：飞牛这枚 fnos-token 是**会话 cookie**（门户前端 `expires: void 0`，
     * 网关沙盒实测重开进程必 403），CookieManager.flush 救不了它。所以登录态由我们自己
     * 抄进 Prefs 再补种，见下方 persistFnCookies / seedFnCookies。 */
    /** 非 null = 正在等待飞牛管理页登录；值是登录成功后要跳回的服务地址 */
    private var fnLoginFor: String? = null
    /** 上次从登录页跳回服务地址的时间戳（防 403 抖动导致反复跳转） */
    private var fnReturnAt = 0L
    /** 本次进程内自动跳登录的次数（防 token 失效时死循环，上限 2 次） */
    private var fnAutoTries = 0
    /** 等待登录期间轮询 fnos-token 的 Handler / 状态 */
    private val fnPoll = Handler(Looper.getMainLooper())
    private var fnPolling = false
    private var fnPollRuns = 0
    /** 进入登录页时的 fnos-token 基线：只有出现「新的」token 才算登录成功（避免旧 cookie 误判） */
    private var fnTokenBefore = ""
    /** 本次登录对应的飞牛主域（<fnid>.fnos.net），读 cookie 用 */
    private var fnPortalHost: String? = null
    /** 是否已真正加载过 /login 页：403 错误页的 onPageFinished 不能算，避免竞态误判 */
    private var fnLoginSeen = false

    /* 403（onReceivedHttpError）回调里直接 loadUrl 会被当前 403 文档的加载流程覆盖——
     * 表现正是「Toast 出来了但页面纹丝不动」。统一改成：先停掉当前加载，延后一小段
     * 再导航，并对多次 403 回调做防抖（清 Cookie 不会重置这些进程内状态，故每次都走这里）。 */
    private var fnRedirectPending = false
    private val fnRedirectTask = object : Runnable {
        var url: String = ""
        override fun run() {
            fnRedirectPending = false
            if (url.isEmpty()) return
            Log.i(TAG, "fnRedirect -> $url")
            web?.loadUrl(url)
        }
    }

    private fun fnRedirect(url: String, delayMs: Long = 250L) {
        /* 只防「同一目标」的重复跳；补种重载 base 与跳 /login 是不同 URL，
           不能互相吞掉，否则 403 快速回来时真正的登录跳转会被挡没。 */
        if (fnRedirectPending && fnRedirectTask.url == url) return
        fnRedirectPending = true
        try { web?.stopLoading() } catch (_: Throwable) { }
        fnRedirectTask.url = url
        main.removeCallbacks(fnRedirectTask)
        main.postDelayed(fnRedirectTask, delayMs)
    }

    private var hostRef: WeakReference<Activity>? = null
    private var recheckPending = false
    private var warmup: WebView? = null
    private var policyApplied = false
    private val main = Handler(Looper.getMainLooper())

    /* ---------------- 初始化（Application.onCreate 调用） ---------------- */

    fun init(ctx: Context) {
        app = ctx.applicationContext
        /* 登录 session 走 cookie：显式开启（第一方默认开，这里写死避免被系统策略关掉），
           第三方 cookie 也放行。cookie 按 origin 隔离，换地址会失效——为免重登，
           原生另存一份 token（Prefs.authToken），每次加载页面前预置到目标 origin，
           见 seedAuthCookie / Bridge.saveToken。 */
        try {
            CookieManager.getInstance().setAcceptCookie(true)
        } catch (_: Throwable) { }
        warmUp()
        registerNetworkCallback()
    }

    /** 把内存中的 cookie 落盘：进后台 / 登出后调用，保证重启 App 仍保持登录 */
    fun flushCookies() {
        try { CookieManager.getInstance().flush() } catch (_: Throwable) { }
        /* 顺手把飞牛登录态抄一份：它的 fnos-token 是会话 cookie，不抄就随进程一起没了 */
        try { currentBase?.let { persistFnCookies(it) } } catch (_: Throwable) { }
    }

    /* ---------------- 登录态：原生 token <-> WebView cookie ---------------- */

    /**
     * 把原生 token 预置为「目标地址 origin」的 session cookie。
     *
     * 为什么需要它：首屏 document 导航（loadUrl）带不了自定义 header，服务端 guard
     * 会把它 302 到登录页。只有页面内的 fetch 才走 apiAuth.js 注入 X-HA3D-Token。
     * 因此在 loadUrl 之前先按目标 origin 种好 cookie，document 请求就能带 cookie 通过。
     *
     * 内外网切换的本质：origin 变了、旧 cookie 带不过去；但原生 token 还在，
     * 重新种到新 origin 即可，服务端 session 表是同一张，token 依旧有效。
     *
     * Secure 标志跟随目标 scheme：https 加、http 不加（加了的 Secure cookie 在 http 下
     * 不会被发送，会导致内网直连登不进）。
     */
    private fun seedAuthCookie(url: String) {
        val token = Prefs.authToken(app) ?: return
        try {
            val u = java.net.URI(url)
            val scheme = (u.scheme ?: "").lowercase()
            if (scheme != "http" && scheme != "https") return
            val secure = if (scheme == "https") "; Secure" else ""
            /* Path=/ 必须与服务端 Set-Cookie 一致；Max-Age 给足，跟随服务端 session 有效期量级 */
            val cookie = "ha3d_session=$token; Path=/; HttpOnly; SameSite=Lax; Max-Age=31536000$secure"
            CookieManager.getInstance().setCookie(url, cookie)
        } catch (_: Throwable) { }
    }

    /** JS 调：登录成功后把服务端返回的 token 交给原生存放，并即时预置到当前 origin */
    fun saveTokenFromJs(token: String) {
        if (token.isBlank()) return
        Prefs.setAuthToken(app, token)
        currentBase?.let { seedAuthCookie(it) }
        flushCookies()
    }

    /** JS 读：apiAuth.js 的 fetch 守卫注入 X-HA3D-Token 用 */
    fun tokenForJs(): String = Prefs.authToken(app) ?: ""

    /**
     * 退出 home 登录：只清原生 token 与 ha3d_session —— **不能 removeAllCookies**。
     * WebView 的 CookieManager 里还存着飞牛登录会话 fnos-token（外网 FN Connect 网关鉴权用），
     * 一并清掉会导致下次外网访问又被 403 打回登录页。改成只把已知 origin 的 ha3d_session 置过期。
     */
    fun clearAuth() {
        Prefs.clearAuthToken(app)
        try {
            val cm = CookieManager.getInstance()
            val origins = linkedSetOf<String>()
            fun addOrigin(u: String?) {
                if (u.isNullOrBlank()) return
                try {
                    val x = java.net.URI(u)
                    val s = x.scheme ?: return
                    if (s == "http" || s == "https") origins.add("$s://${x.authority}")
                } catch (_: Throwable) { }
            }
            addOrigin(currentBase)
            Prefs.localList(app).forEach { addOrigin(it) }
            addOrigin(Prefs.remote(app))
            origins.forEach { cm.setCookie(it, "ha3d_session=; Path=/; Max-Age=0") }
            cm.flush()
        } catch (_: Throwable) { }
    }

    /* ---------------- FN Connect 网关 403 → 飞牛登录 → 自动跳回 ---------------- */

    /** 外网服务地址是否 FN Connect 三级域名（<service>.<fnid>.fnos.net）
     *  两段式也要认：<fnid>.fnos.net 本身就是门户主域，门户即服务地址。 */
    private fun fnPortalHostOf(url: String): String? = try {
        val h = java.net.URI(url).host?.lowercase()
        if (h == null) null
        else {
            val parts = h.split(".")
            when {
                parts.size >= 4 && parts.last() == "net" && parts[parts.size - 2] == "fnos" ->
                    parts.drop(1).joinToString(".")
                parts.size == 3 && parts.last() == "net" && parts[1] == "fnos" -> h
                else -> null
            }
        }
    } catch (_: Throwable) { null }

    private fun sameHost(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        return try {
            java.net.URI(a).host?.equals(java.net.URI(b).host, ignoreCase = true) == true
        } catch (_: Throwable) { false }
    }

    /** 读飞牛登录会话 cookie（fnos-token），未登录返回空串 */
    private fun readFnToken(portal: String): String {
        val raw = try { CookieManager.getInstance().getCookie("https://$portal") } catch (_: Throwable) { null }
            ?: return ""
        return raw.split(";").map { it.trim() }
            .firstOrNull { it.startsWith("fnos-token=") }
            ?.substringAfter("fnos-token=") ?: ""
    }

    /* ---------------- 飞牛登录态自持久化（会话 cookie 补种） ----------------
     * 2026-12-08 实测结论（网关沙盒 + 门户前端代码双向验证）：
     *   · 飞牛门户写 fnos-token 用 `expires: void 0` → 会话 cookie，进程一退就没；
     *   · 对照组：同一网关换成带 Max-Age 的持久 cookie，重开进程仍 200。
     * 所以「每次退出 App 都要重登飞牛」不是没 flush，而是这枚 cookie 天生不落盘。
     * 对策：登录成功/页面落地时把该 host 的整串 cookie 抄进 Prefs，导航前按 30 天重种。
     */

    /** 本次冷启动是否已用本地副本静默重试过（避免 403 死循环） */
    private var fnSeedRetried = false
    /** 本轮登录页是否已注入「保持登录」 */
    private var fnKeepLoginInjected = false

    /**
     * 把一段 cookie 字符串存进 Prefs 作为冷启动重种副本。
     * 只要含 fnos-token / fnos-long-token 任一即存（长令牌也是有效的登录态，且自带 30 天）。
     */
    private fun persistFnCookieString(raw: String?, portal: String) {
        if (raw.isNullOrBlank()) return
        if (!raw.contains("fnos-token=") && !raw.contains("fnos-long-token=")) return
        Prefs.setFnCookie(app, portal, raw)
    }

    /**
     * 合并「门户主域」与「服务地址」两处 cookie 后存进 Prefs。
     *
     * 关键：网关在访问服务地址 <service>.<fnid>.fnos.net 时会 Set-Cookie 一枚 domain=服务子域的
     * 新 fnos-token，门户主域那枚可能是旧的甚至没有。旧版只读门户主域，导致存进 Prefs 的是
     * 旧 token —— 冷启动只能靠这份旧副本，于是又被 403；而热切换靠 WebView 内存里的新 token
     * 能过，表现就是「切内网再切外网免登、直接冷启动却要重登」。
     * 服务地址优先（它才是网关实际鉴权用的那一份），门户主域兜底，按 name 去重。
     */
    private fun persistFnCookiesForPortal(portal: String, serviceUrl: String? = null) {
        val cm = CookieManager.getInstance()
        val merged = LinkedHashMap<String, String>()
        fun absorb(url: String) {
            val raw = try { cm.getCookie(url) } catch (_: Throwable) { null } ?: return
            raw.split(";").map { it.trim() }.forEach { pair ->
                val i = pair.indexOf('=')
                if (i <= 0) return@forEach
                val name = pair.substring(0, i).trim()
                if (name.isNotEmpty() && !merged.containsKey(name)) merged[name] = pair
            }
        }
        serviceUrl?.let { absorb(it) }               // 服务子域优先
        absorb("https://$portal")                    // 门户主域兜底
        persistFnCookieString(merged.values.joinToString("; "), portal)
    }

    private fun persistFnCookies(url: String) {
        fnPortalHostOf(url)?.let { persistFnCookiesForPortal(it, url) }
    }

    /** 供 Client 回调用（onPageFinished 落地时抄一份） */
    fun persistFnCookiesOf(url: String?) {
        if (url.isNullOrBlank()) return
        persistFnCookies(url)
    }

    /**
     * 把 Prefs 里的飞牛登录 cookie 种回目标 origin。
     * Domain 必须挂父域（.&lt;fnid&gt;.fnos.net）：网关鉴权发生在服务子域
     * （home.&lt;fnid&gt;.fnos.net），host-only cookie 送不到那里。
     * 用 30 天 Max-Age 覆盖原会话语义 —— 这正是「重开也还在」的关键。
     * @return 是否真的种下了（没有副本 / 种失败返回 false）
     */
    private fun seedFnCookies(url: String): Boolean {
        val portal = fnPortalHostOf(url) ?: return false
        val saved = Prefs.fnCookie(app, portal) ?: return false
        val secure = if (url.startsWith("https://", true)) "; Secure" else ""
        val cm = CookieManager.getInstance()
        var planted = false
        saved.split(";").map { it.trim() }.forEach { pair ->
            val i = pair.indexOf('=')
            if (i <= 0) return@forEach
            val name = pair.substring(0, i).trim()
            val value = pair.substring(i + 1).trim()
            /* 门户自己的守卫会把空值/字符串 "undefined" 当未登录，别把脏值种回去 */
            if (name.isEmpty() || value.isEmpty() || value == "undefined") return@forEach
            try {
                cm.setCookie(
                    "https://$portal",
                    "$name=$value; Domain=.$portal; Path=/; Max-Age=2592000$secure",
                )
                planted = true
            } catch (_: Throwable) { }
        }
        if (planted) try { cm.flush() } catch (_: Throwable) { }
        return planted
    }

    /**
     * 飞牛登录页就绪：先把「保持登录」勾上（门户用 localStorage 的 os-keep-login 记这个开关），
     * 这样登录后服务端会额外下发 30 天有效的 fnos-long-token，冷启动能自己续期——
     * 双保险，即便哪天我们的 cookie 副本丢了也能自愈。只注入一次。
     */
    fun onFnLoginPageReady(url: String?) {
        if (fnLoginFor == null || url.isNullOrBlank()) return
        val portal = fnPortalHost ?: return
        val host = try { java.net.URI(url).host } catch (_: Throwable) { null } ?: return
        if (!host.equals(portal, ignoreCase = true)) return
        val onLoginPage = url.contains("login", ignoreCase = true)
        try {
            /* ① 保持登录：门户用 localStorage 的 os-keep-login 记这个开关，
                  勾上后服务端会额外下发 30 天有效的 fnos-long-token */
            web?.evaluateJavascript(
                "(function(){try{localStorage.setItem('os-keep-login','1');return '1'}catch(e){return '0'}})()",
            ) { r ->
                if (r != null && r.contains("1")) fnKeepLoginInjected = true
            }
            /* ② 登录成功守望：飞牛把新 token 写进 cookie 时立刻通知原生回跳，
                  不依赖 URL 变化（SPA 登录成功后往往只改前端状态） */
            if (onLoginPage) {
                web?.evaluateJavascript(FN_LOGIN_WATCH_JS, null)
            }
        } catch (_: Throwable) { }
    }

    /** 登录页守望脚本：只管「fnos-token 出现新值」，不管 URL —— 避免用户按返回时误判 */
    private val FN_LOGIN_WATCH_JS = """
        (function(){
          if (window.__ha3dFnWatch) return;
          window.__ha3dFnWatch = 1;
          function tok(){
            var m = document.cookie.match(/(?:^|;\s*)fnos-token=([^;]*)/);
            return m ? m[1] : '';
          }
          var base = tok(), n = 0;
          var iv = setInterval(function(){
            var t = tok();
            if (t && t !== 'undefined' && t !== base) {
              clearInterval(iv);
              try { AppShell.fnLoggedIn(); } catch(e) {}
              return;
            }
            if (++n > 900) clearInterval(iv);
          }, 400);
        })()
    """.trimIndent()

    /** 登录页守望脚本命中：马上抄 cookie 并回跳（延 300ms 等 CookieManager 同步 document.cookie） */
    fun onFnLoggedInFromJs() {
        main.postDelayed({
            val target = fnLoginFor ?: return@postDelayed
            fnLoginFor = null
            fnPolling = false
            fnReturnAt = System.currentTimeMillis()
            fnPortalHost?.let { persistFnCookiesForPortal(it, target) }
            fnToast("飞牛登录成功，正在返回…")
            navigateTo(target, reseedFn = false)
        }, 300)
    }

    private fun fnToast(msg: String) {
        main.post { try { Toast.makeText(app, msg, Toast.LENGTH_SHORT).show() } catch (_: Throwable) { } }
    }

    /**
     * 服务地址被 FN Connect 网关 403 拒绝（无 fnos-token / 会话失效）：
     * 打开飞牛登录页 <fnid>.fnos.net/login，账号/密码/令牌都在同一 WebView 内完成。
     * 不改 currentBase —— 它是「该回哪个地址」的真相，登录只是临时借道。
     */
    private fun onFnNoPermission(failingUrl: String?) {
        val base = currentBase ?: return
        if (failingUrl.isNullOrBlank() || !sameHost(failingUrl, base)) return
        fnNeedReturnAt = System.currentTimeMillis()
        if (fnLoginFor != null) return                       // 登录流程已在进行，防 403 多次回调重复跳
        if (System.currentTimeMillis() - fnReturnAt < 5000) return  // 刚跳回，给 cookie 生效留时间
        /* 冷启动最常见的情况：会话 cookie 已经随进程丢了，但本地有副本 —— 先静默补种 + 重载一次，
           能救回来就不打扰用户（只有副本也失效才退到登录页）。 */
        if (!fnSeedRetried && seedFnCookies(base)) {
            fnSeedRetried = true
            fnToast("正在恢复飞牛登录状态…")
            fnRedirect(base)
            return
        }
        if (fnAutoTries >= 2) { fnToast("飞牛登录未生效，请在浏览器登录后重试"); return }
        val portal = fnPortalHostOf(base) ?: return          // 非 fnos.net 域不处理
        fnLoginFor = base
        fnPortalHost = portal
        fnLoginSeen = false
        fnKeepLoginInjected = false
        fnAutoTries++
        fnTokenBefore = readFnToken(portal)                  // 基线：只有新 token 才算真正登录
        fnRedirect("https://$portal/login")
        fnToast("正在打开飞牛登录页，请登录后自动返回")
        startFnPoll()
    }

    /**
     * 轮询等待登录完成。判据二选一：
     *  ① URL 离开 /login、进了飞牛桌面（host 变了或 path 不再是登录页）—— 用户最新口径主判据；
     *  ② 出现新的 fnos-token cookie（与进入登录页时的基线不同）—— 兜底。
     * 命中即跳回服务地址（走 navigateTo，重新按 origin 种 ha3d_session）。
     */
    private fun startFnPoll() {
        if (fnPolling) return
        fnPolling = true
        fnPollRuns = 0
        fnPoll.postDelayed(object : Runnable {
            override fun run() {
                if (!fnPolling || fnLoginFor == null) { fnPolling = false; return }
                val portal = fnPortalHost
                val cur = web?.url.orEmpty()
                /* 判据①：URL 已经在门户主域、且不是登录页。
                   门户是 SPA，登录成功后多靠 history 路由跳桌面、不一定再触发页面加载，
                   所以不再要求「先见过 /login」（403 错误页在服务子域，host 比较已把它排除）。 */
                val onDesktop = try {
                    val u = java.net.URI(cur)
                    u.host?.equals(portal, ignoreCase = true) == true && !u.path.orEmpty().contains("login")
                } catch (_: Throwable) { false }
                val token = if (portal != null) readFnToken(portal) else ""
                val freshToken = token.isNotEmpty() && token != fnTokenBefore
                if (onDesktop || freshToken) {
                    val target = fnLoginFor ?: return
                    fnLoginFor = null
                    fnPolling = false
                    fnReturnAt = System.currentTimeMillis()
                    /* 先把刚拿到的登录 cookie 抄一份，再跳回——
                       否则关掉 App 后这枚会话 cookie 又没了 */
                    portal?.let { persistFnCookiesForPortal(it, target) }
                    fnToast("飞牛登录成功，正在返回…")
                    navigateTo(target, reseedFn = false)
                    return
                }
                /* 判据②（兜底）：门户把登录态放在自己那边（前端存储 / 别的 host）时，
                   URL 和 cookie 都拿不到信号 —— 直接拿当前 cookie 敲一次服务地址最实在。
                   间隔 2 秒，后台线程做，200/3xx 立刻跳回，403 继续等。 */
                if ((++fnPollRuns % 2) == 0 && !fnProbing) {
                    val target = fnLoginFor
                    if (target != null) {
                        fnProbing = true
                        Thread {
                            val ok = probeService(target)
                            main.post {
                                fnProbing = false
                                if (ok && fnLoginFor != null) {
                                    val t2 = fnLoginFor ?: return@post
                                    fnLoginFor = null
                                    fnPolling = false
                                    fnReturnAt = System.currentTimeMillis()
                                    fnPortalHost?.let { persistFnCookiesForPortal(it, t2) }
                                    fnToast("飞牛登录成功，正在返回…")
                                    navigateTo(t2, reseedFn = false)
                                }
                            }
                        }.apply { isDaemon = true }.start()
                    }
                }
                if (fnPollRuns >= 300) {                    // 5 分钟没等到：有 cookie 就硬跳一次试试
                    fnPolling = false
                    val target = fnLoginFor
                    fnLoginFor = null
                    if (target != null && (portal == null || readFnToken(portal).isNotEmpty())) {
                        fnReturnAt = System.currentTimeMillis()
                        navigateTo(target, reseedFn = false)
                    } else {
                        fnToast("等待登录超时，请重试")
                    }
                    return
                }
                fnPoll.postDelayed(this, 1000)
            }
        }, 1000)
    }

    /** 最近一次被网关 403 的时间：用于「用户在门户里手动登录完」也能自动回跳 */
    private var fnNeedReturnAt = 0L

    /**
     * 门户页落地时调：如果刚被 403 拦过、现在门户上已经有登录态、且当前目标就是该门户下的服务，
     * 说明登录已完成（不管是走我们的自动跳转，还是用户自己在门户里登的），直接回服务页。
     * 只在「最近 15 分钟被 403 过」时生效，避免用户主动逛门户被拽走。
     */
    fun tryAutoReturnFromPortal(url: String?) {
        if (url.isNullOrBlank()) return
        val target = currentBase ?: return
        val portal = fnPortalHostOf(target) ?: return
        if (url.contains("/login", ignoreCase = true)) return
        if (fnLoginFor != null) return                    // 登录流程已接管
        if (fnNeedReturnAt == 0L) return
        if (System.currentTimeMillis() - fnNeedReturnAt > 15 * 60_000L) return
        val host = try { java.net.URI(url).host } catch (_: Throwable) { null } ?: return
        if (!host.equals(portal, ignoreCase = true)) return
        val token = readFnToken(portal)
        if (token.isEmpty() || token == "undefined") return
        fnNeedReturnAt = 0L
        persistFnCookiesForPortal(portal, target)
        fnToast("已登录飞牛，正在返回…")
        navigateTo(target, reseedFn = false)
    }

    /** 本次是否已有一个探测请求在飞行中（避免每 tick 都开线程） */
    private var fnProbing = false

    /**
     * 用当前 WebView 的 cookie 直接探一次服务地址。
     * 为什么需要：门户登录成功后可能只改前端路由、或把登录态存在自己的存储里，
     * WebView 侧既读不到 URL 变化也读不到新 cookie（旧基线又让「值没变」不算数），
     * 结果就是「登录成功了、人却卡在门户页」。直接问一次网关最实在。
     */
    private fun probeService(url: String): Boolean {
        if (url.isBlank()) return false
        return try {
            val cookie = try { CookieManager.getInstance().getCookie(url) } catch (_: Throwable) { null }
            if (cookie.isNullOrBlank()) return false
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.instanceFollowRedirects = false
            conn.requestMethod = "GET"
            conn.setRequestProperty("Cookie", cookie)
            conn.setRequestProperty("User-Agent", web?.settings?.userAgentString ?: "Mozilla/5.0")
            val code = conn.responseCode
            try { conn.inputStream?.close() } catch (_: Throwable) { }
            try { conn.errorStream?.close() } catch (_: Throwable) { }
            conn.disconnect()
            code in 200..399 && code != 403
        } catch (_: Throwable) { false }
    }

    /** /login 页真正加载完成：放开「进入桌面」判定（403 错误页的 onPageFinished 不算） */
    fun markFnLoginSeen(url: String?) {
        if (fnLoginFor == null || url.isNullOrBlank()) return
        val portal = fnPortalHost ?: return
        try {
            val u = java.net.URI(url)
            if (u.host?.equals(portal, ignoreCase = true) == true) fnLoginSeen = true
        } catch (_: Throwable) { }
    }

    /**
     * 用户在飞牛登录页主动返回到服务页（放弃登录）：清掉登录态，poll 自然停。
     * ⚠ 必须等 fnLoginSeen=true（真的进过 /login 页）才认：
     *   403 错误页加载完成时也会走 onPageFinished，url 正是服务地址（与 currentBase 同 host），
     *   若那时就清流程，会把刚启动的登录守望 / 轮询一并停掉——
     *   表现就是「登录页能开、能登录成功，但进了飞牛桌面没人跳回项目页」。
     */
    fun cancelFnLoginIfBack(url: String?) {
        if (fnLoginFor == null || url.isNullOrBlank()) return
        if (!fnLoginSeen) return          // 403 错误页的 onPageFinished 不算「放弃登录」
        if (sameHost(url, currentBase)) {
            fnLoginFor = null
            fnPolling = false
        }
    }

    private fun stopFnPoll() {
        fnLoginFor = null
        fnPolling = false
        fnPoll.removeCallbacksAndMessages(null)
        main.removeCallbacks(fnRedirectTask)
        fnRedirectPending = false
    }

    /**
     * renderer 优先级（进程级，每个进程只生效一次，所以要在第一个 WebView 建好后立刻设）。
     *
     * 默认策略是 RENDERER_PRIORITY_WAIVED：WebView 一不可见就降到最低 oom_adj，
     * 系统稍有内存压力就优先杀掉 Chromium renderer —— 表现为「切出去看个消息再回来，
     * 白屏重载一遍、3D 从头构建」。设成 BOUND + waivedWhenNotVisible=false 让它与 App
     * 同优先级，正好对应「常亮展示板 + 偶尔切出去」的用法。
     */
    private fun applyRendererPolicy(v: WebView) {
        if (policyApplied) return
        policyApplied = true
        try {
            v.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, false)
        } catch (_: Throwable) {
            /* 已被设过 / 老容器不支持：退回系统默认，不影响页面使用 */
        }
    }

    /**
     * 预热：先造一个离屏 WebView 把 Chromium 动态库加载掉（模板 1x1 空白页）。
     * 真 WebView 创建时不必再等库加载，首屏能提前 30~80ms。
     * 预热实例在真 WebView 建好后立刻销毁——renderer 进程是共享的，库不会因此卸载。
     */
    private fun warmUp() {
        if (warmup != null) return
        try {
            val v = WebView(app)
            applyRendererPolicy(v)          // 进程里第一个 WebView，正好用来设策略
            v.settings.javaScriptEnabled = true
            v.setBackgroundColor(Color.rgb(238, 241, 244))
            v.loadDataWithBaseURL(
                null,
                "<html><body style=\"margin:0;background:#eef1f4\"></body></html>",
                "text/html", "utf-8", null,
            )
            warmup = v
        } catch (_: Throwable) {
            /* 预热失败无所谓，只是没省下那几十毫秒 */
        }
    }

    private fun releaseWarmup() {
        try { warmup?.destroy() } catch (_: Throwable) { }
        warmup = null
    }

    /* ---------------- WebView 创建 / 挂载 ---------------- */

    private fun ensure(): WebView {
        web?.let { return it }
        val v = WebView(app)
        applyRendererPolicy(v)      // 预热失败时的兜底：这是进程里第一个 WebView
        v.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            /* 页面内 3D 舞台自己接管双指手势；WebView 层再放大整页会和取景手势打架，
               表现为「捏一下界面整体放大、还退不回去」 */
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            /* 滚动到屏幕外时先栅格化，减少长页滚动的白块 */
            offscreenPreRaster = true
        }
        v.setBackgroundColor(Color.rgb(238, 241, 244))
        v.setOverScrollMode(android.view.View.OVER_SCROLL_NEVER)
        v.isVerticalScrollBarEnabled = false
        v.addJavascriptInterface(Bridge(), "AppShell")
        try {
            CookieManager.getInstance().setAcceptThirdPartyCookies(v, true)
        } catch (_: Throwable) { }
        v.webChromeClient = WebChromeClient()
        v.webViewClient = Client()
        web = v
        /* 预热实例延后释放：某些老 WebView 在「同进程还有活实例时 destroy 另一个」
           会出错，等新实例稳定下来再收，代价只是多占几十毫秒内存。 */
        main.postDelayed({ releaseWarmup() }, 800)
        return v
    }

    /**
     * 把单例 WebView 挂到 Activity 窗口上。
     * 先判 parent 再 removeView 是必须的：从设置页返回、或系统重建 Activity 时，
     * WebView 可能还挂在已销毁的 content view 上，直接 setContentView 会崩。
     */
    fun attach(activity: Activity): WebView {
        val v = ensure()
        hostRef = WeakReference(activity)
        (v.parent as? ViewGroup)?.removeView(v)
        activity.setContentView(v)
        v.onResume()
        applyPageScaleGuard(v)
        return v
    }

    /** 只脱离窗口，不 destroy（下次 attach 复用同一实例） */
    fun detach() {
        val v = web ?: return
        (v.parent as? ViewGroup)?.removeView(v)
        hostRef = null
    }

    /** 真释放（内存极紧时兜底）：销毁后下次 ensure() 会重建。
     *  渲染过的页面随实例一起没了，断网分水岭回到「启动阶段」。 */
    fun release() {
        stopFnPoll()
        detach()
        try { web?.destroy() } catch (_: Throwable) { }
        web = null
        everRendered = false
    }

    /** 老容器可能忽略 settings 里的缩放开关，这里再压一道（不影响页面内 canvas 手势） */
    private fun applyPageScaleGuard(v: WebView) {
        try {
            v.settings.textZoom = 100
            v.settings.loadWithOverviewMode = false
            v.settings.useWideViewPort = true
        } catch (_: Throwable) { }
    }

    /* ---------------- 入口装载 ---------------- */

    /**
     * 按网络环境解析入口地址（单一地址，无探测）：
     *   在家 → 设置页下拉选定的内网地址
     *   外出 → 外网地址（普通域名或飞牛 fnos.net，是哪种在 403 时按域名区分）；没配退回内网
     */
    private fun resolveTarget(): String {
        if (NetEnv.inHome(app)) return Prefs.local(app)
        val remote = Prefs.remote(app)
        return if (remote.isNotBlank()) remote else Prefs.local(app)
    }

    /**
     * 加载当前环境对应的入口地址。与当前一致时不重载（避免打断正在看的页面）；
     * force = true 时（点「重试」）无条件重载。连不上不探测：启动阶段出错误页，
     * 已渲染过则回到上一页交给页面自身兜底（见 onMainFrameFailed）。
     * 飞牛地址的 403 由 onReceivedHttpError → onFnNoPermission 处理（自动跳登录）。
     */
    fun loadConfigured(force: Boolean = false) {
        recheckPending = false
        lastInHome = NetEnv.inHome(app)   // 更新环境基线，作为下次 WiFi 切换的对比依据
        /* 环境重配 = 一次全新的加载上下文。必须清掉上一轮飞牛登录流程残留的所有进程内标记，
           否则内网→外网热切换时，onFnNoPermission 的守卫（fnLoginFor/fnReturnAt/
           fnAutoTries/fnSeedRetried）会误判「登录流程还在进行 / 刚跳回 / 重试已耗尽」，
           直接 return，停在 403 页再也不跳登录——杀进程能好正是因为这里被清零了。 */
        resetFnLoginState()
        val target = resolveTarget()
        ensure()   // 保证 navigateTo 里 web 非空
        if (force || target != currentBase) {
            navigateTo(target)
        }
    }

    /**
     * 清空一次飞牛登录流程的所有进程内状态。在「环境重配」（冷启动 / WiFi 内外网切换 /
     * 错误页重试）时调用，保证每次切换都是干净的起点，不受上一轮残留影响。
     * 注意：不能在「登录成功跳回」里调用（那是 navigateTo，不走 loadConfigured）。
     */
    private fun resetFnLoginState() {
        stopFnPoll()
        fnAutoTries = 0
        fnSeedRetried = false
        fnReturnAt = 0L
        fnNeedReturnAt = 0L
        fnTokenBefore = ""
        fnPortalHost = null
        fnLoginSeen = false
        fnKeepLoginInjected = false
    }

    /**
     * 权限刚授予 / 设置页改了环境配置后调用：按最新环境重算地址。
     * 地址没变时 loadConfigured 内部会跳过，不打断页面；变了则重载。
     */
    fun refreshEnvironment() {
        lastInHome = null                 // 强制下次网络回调重新比对
        loadConfigured(force = false)
    }

    /**
     * 真正发起一次导航：预置登录 cookie + loadUrl，并同步 currentBase。
     * 所有地址切换（首屏、WiFi 切换、网络恢复）都走这里，保证 cookie 按新 origin 重种。
     */
    /**
     * @param reseedFn 是否用 Prefs 里的飞牛 cookie 副本重种。
     *   冷启动 / 内外网切换 / 重试 → true（会话 cookie 已随进程丢失，靠副本恢复）；
     *   飞牛「登录成功跳回」→ false（此时 WebView 里已经有刚拿到的新 fnos-token，
     *   绝不能再用可能过期的 Prefs 副本覆盖它——否则刚登录成功就被打回未登录；
     *   新 token 会在跳回页 onPageFinished → persistFnCookiesOf 时写回 Prefs）。
     */
    private fun navigateTo(url: String, reseedFn: Boolean = true) {
        currentBase = url
        /* 首屏 document 导航带不了 header，靠预置的 cookie 让服务端 guard 直接放行 */
        seedAuthCookie(url)
        /* 飞牛网关的登录态：会话 cookie 冷启动必丢，用本地副本按 30 天重种 */
        if (reseedFn) seedFnCookies(url)
        web?.loadUrl(url)
    }

    /** 网络恢复后的防抖重试：只在错误页态重载，正常显示 / 加载失败态都不打扰 */
    private fun scheduleRecheck() {
        if (recheckPending) return
        if (currentBase != null) return
        recheckPending = true
        main.postDelayed({
            if (recheckPending && currentBase == null) {
                loadConfigured(force = true)
            }
            recheckPending = false
        }, Config.RECHECK_DEBOUNCE_MS)
    }

    /**
     * 网络事件（WiFi 连上 / 切到另一网络）统一入口。
     * 两件事：
     *   1. 若「在家/外出」判定因 WiFi 切换而变了 → 无条件重载到新环境对应地址（用户要求）。
     *   2. 否则走网络恢复逻辑：只在错误页态才重试，正常显示中不打扰。
     *
     * 判定放在 postDelayed 里做，是为了避开网络刚连上时 SSID 还没就绪的瞬间；
     * 同时延迟也充当防抖——WiFi 切换常伴多次 onAvailable，只处理最后一次。
     */
    private fun onNetworkChanged() {
        main.postDelayed({
            val nowHome = NetEnv.inHome(app)
            val prev = lastInHome
            lastInHome = nowHome
            if (prev != null && prev != nowHome) {
                /* 环境变了：即使页面正常显示也要主动切到新环境地址 */
                loadConfigured(force = true)
                return@postDelayed
            }
            scheduleRecheck()
        }, Config.RECHECK_DEBOUNCE_MS)
    }

    private fun registerNetworkCallback() {
        try {
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { onNetworkChanged() }
                /* 同一个 WiFi 内也可能有 onLinkPropertiesChanged，但 SSID 不变无需切环境 */
                override fun onLost(network: Network) { /* 显示中交给 onReceivedError 兜底 */ }
            })
        } catch (_: Throwable) {
            /* 极旧系统没有 registerDefaultNetworkCallback，忽略 */
        }
    }

    /* ---------------- 失败处理：启动出错误页，已渲染则完全不介入 ---------------- */

    /**
     * 主框架加载失败统一入口。
     * 只认 failingUrl == currentBase，子资源失败不打扰页面；同一失败的两次回调
     * （新旧两个重载）后到的会被这层比较挡掉，不会重复弹页。
     * 不做任何网络探测。断网策略（用户 2026-11-30 定稿）：
     *   · 启动阶段（从没渲染出页面）→ 显示「网络断开连接」错误页，网络恢复自动重载；
     *   · 已渲染过 → **什么都不做**：home 项目自身有断网兜底和断网重试，
     *     原生不弹错误页、不回退页面、不重载。
     */
    private fun onMainFrameFailed(failingUrl: String?, description: String?) {
        val base = currentBase ?: return
        if (failingUrl == null || failingUrl != base) return
        if (everRendered) return          // 页面在，交给 home 自身的断网兜底
        showErrorPage(description)
    }

    /** 原生错误页：点「重试」调回原生按当前配置重载；「服务器设置」进设置页改地址 */
    private fun showErrorPage(reason: String?) {
        currentBase = null
        val html = """
            <html><head><meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
            <style>body{font-family:sans-serif;display:flex;flex-direction:column;align-items:center;justify-content:center;height:100vh;margin:0;background:#eef1f4;color:#1f3f68;}
            p{margin:8px 0;color:#6b7c93}button{margin-top:18px;padding:12px 36px;border:0;border-radius:999px;font-size:16px}
            .retry{background:#2f6fed;color:#fff}.cfg{background:#fff;color:#2f6fed;border:1px solid #c9d7ea}</style></head>
            <body><div style="text-align:center"><div style="font-size:56px">📶</div>
            <h2>网络断开连接</h2><p>无法连接 $reason</p></div>
            <button class="retry" onclick="AppShell.retry()">重试</button>
            <button class="cfg" onclick="AppShell.openSettings()">服务器设置</button></body></html>
        """.trimIndent()
        web?.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    /* ---------------- WebViewClient ---------------- */

    private class Client : WebViewClient() {

        /* 登录页文档一开始就注入「保持登录」：等 onPageFinished 时门户前端可能已经用旧状态挂载完了 */
        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
            super.onPageStarted(view, url, favicon)
            Shell.onFnLoginPageReady(url)
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            if (view == null) return
            injectSafeTop(view)
            /* 主框架成功落地：标记「已渲染过」。错误页（loadDataWithBaseURL，url 非 http）
               不会走到这里，所以启动失败后的重载成功会正确翻转这个标记。 */
            if (url != null && url.startsWith("http")) {
                everRendered = true
                /* 落地即抄一份飞牛登录态：网关可能在 response 里换过 cookie，
                   只在 onPause 抄会漏掉「页面正常但 App 被系统杀掉」的情况 */
                Shell.persistFnCookiesOf(url)
            }
            /* FN 登录流程：/login 落地放开桌面判定；按返回键回服务页则结束流程 */
            Shell.markFnLoginSeen(url)
            Shell.onFnLoginPageReady(url)
            Shell.tryAutoReturnFromPortal(url)
            Shell.cancelFnLoginIfBack(url)
        }

        /**
         * FN Connect 网关「暂无权限访问该服务」返回 HTTP 403（带 HTML 正文，
         * 不走 onReceivedError 的网络错误回调），这里才是正确的拦截点。
         * 只认主框架 + 403 + 当前服务地址，子资源 403 不打扰。
         */
        override fun onReceivedHttpError(
            view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?
        ) {
            if (request?.isForMainFrame == true && errorResponse?.statusCode == 403) {
                Shell.onFnNoPermission(request.url?.toString())
            }
        }

        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?,
        ): WebResourceResponse? {
            val req = request ?: return null
            /* 只对「文件名带内容哈希」的 Vite 产物做磁盘命中，其余（GLB / catalog / API /
               主文档）一律返回 null 交回 WebView：那些文件改了名不变，自己缓存会出脏数据 */
            return WebCache.intercept(req)
        }

        /* 旧重载已废弃，但部分老 WebView / 兼容容器只回调它，保留作为兜底 */
        @Deprecated("Deprecated in Java")
        override fun onReceivedError(
            view: WebView?,
            errorCode: Int,
            description: String?,
            failingUrl: String?,
        ) {
            Shell.onMainFrameFailed(failingUrl, description)
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?,
        ) {
            if (request?.isForMainFrame == true) {
                Shell.onMainFrameFailed(request.url?.toString(), error?.description?.toString())
            }
        }

        /* 内网常用自签 HTTPS 证书：私有壳 App 直接放行（只影响本 WebView） */
        override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: android.net.http.SslError?) {
            handler?.proceed()
        }

        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val url = request?.url ?: return false
            val scheme = url.scheme ?: return false
            /* 电话/邮件等交给系统，其余一律留在壳内 */
            return if (scheme == "tel" || scheme == "mailto" || scheme == "sms") {
                try {
                    val ctx = Shell.hostRef?.get() ?: Shell.app
                    val it = Intent(Intent.ACTION_VIEW, url)
                    if (ctx !is Activity) it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(it)
                } catch (_: Exception) { }
                true
            } else false
        }
    }

    /* ---------------- 扫码登录 ---------------- */

    /**
     * 打开扫码界面（设置页「扫码授权登录」按钮调到这里）。
     * 扫的是另一台「待登录」设备展示的一次性二维码，内容形如 http://host/login.html?code=xxx。
     * 用 IntentIntegrator 起库自带的 CaptureActivity；相机权限由库内部申请。
     *
     * ⚠ from 必须传「当前前台」的 Activity：startActivityForResult 的结果只回调给
     * 发起方。从设置页（MainActivity 之上）发起时若仍用 MainActivity 起，
     * MainActivity 处于 stopped 态，result 会被系统挂起到它回到前台为止——
     * 表现为「不退出设置页，授权永远不发生」（2026-11-19 实测踩坑）。
     */
    fun startScan(from: Activity? = null) {
        val act = from ?: hostRef?.get() ?: return
        main.post {
            try {
                IntentIntegrator(act)
                    .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                    .setPrompt("扫描待登录设备展示的授权二维码")
                    .setBeepEnabled(true)
                    .initiateScan()
            } catch (e: Throwable) {
                Log.e(TAG, "startScan", e)
                Toast.makeText(app, "无法打开扫码", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * 扫码结果入口：MainActivity.onActivityResult 原样转发。
     * 返回 true 表示这是扫码回调（已消费），false 表示与本模块无关。
     */
    fun handleScanResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        val result = IntentIntegrator.parseActivityResult(requestCode, resultCode, data) ?: return false
        val contents = result.contents ?: return true   // 用户取消，静默
        processScanPayload(contents)
        return true
    }

    /**
     * 扫码授权（2026-11-19 改为授权语义）：App 已登录 = 授权方，扫码批准「待登录方」登录。
     *
     * 跨网络关键：payload 里的 origin 是【待登录方】的地址，App 未必连得上（一个内网一个外网
     * 是常态），一律不信任也不打开——只提取其中的 code。授权请求发往 App 自己已登录的
     * 服务地址（currentBase 的 origin），带原生 token；两端只要打到同一个后端进程，
     * code 就命中服务端同一份内存记录，origin 不同无妨。
     *
     * qr-approve 不写 cookie：登录态由待登录方自己调 qr-login 落在它那边。
     * App 授权成功后仅 Toast 提示，不跳首页、不改自身登录态。
     */
    private fun processScanPayload(raw: String) {
        val code: String
        try {
            val u = java.net.URI(raw)
            val scheme = u.scheme ?: ""
            if (scheme != "http" && scheme != "https") {
                Toast.makeText(app, "二维码不是登录地址", Toast.LENGTH_SHORT).show(); return
            }
            val q = u.query ?: ""
            code = q.split("&")
                .firstOrNull { it.startsWith("code=") }
                ?.substring(5)
                ?.let { java.net.URLDecoder.decode(it, "UTF-8") } ?: ""
            if (code.isEmpty()) {
                Toast.makeText(app, "二维码不含登录码", Toast.LENGTH_SHORT).show(); return
            }
        } catch (e: Throwable) {
            Toast.makeText(app, "二维码格式错误", Toast.LENGTH_SHORT).show(); return
        }

        /* 授权方必须已登录（有原生 token），否则无从授权 */
        val token = Prefs.authToken(app)
        if (token.isNullOrBlank()) {
            Toast.makeText(app, "请先在 App 登录后再扫码授权", Toast.LENGTH_LONG).show(); return
        }
        /* 授权请求打 App 自己已登录的服务地址；错误页态（currentBase 为 null）说明服务未连通 */
        val base = currentBase
        if (base.isNullOrBlank()) {
            Toast.makeText(app, "尚未连接服务，无法授权", Toast.LENGTH_LONG).show(); return
        }
        val origin = try {
            val b = java.net.URI(base)
            (b.scheme ?: "http") + "://" + b.authority
        } catch (e: Throwable) {
            Toast.makeText(app, "当前服务地址异常，无法授权", Toast.LENGTH_SHORT).show(); return
        }

        /* code / token 均做 JS 字符串转义，杜绝注入 */
        val safeCode = code.replace("\\", "\\\\").replace("'", "\\'")
        val safeToken = token.replace("\\", "\\\\").replace("'", "\\'")
        val js = """
            (function(){
              var h = {'Content-Type':'application/json', 'X-HA3D-Token':'$safeToken'};
              fetch('$origin/api/auth/qr-approve', {
                method:'POST', headers:h, credentials:'same-origin',
                body: JSON.stringify({code:'$safeCode'})
              }).then(function(r){ return r.json().catch(function(){return {};}).then(function(j){ return {ok:r.ok, j:j}; }); })
                .then(function(x){
                  if (x.ok && x.j.ok) { window.AppShell.scanAuthResult('已授权，对方设备将自动登录'); }
                  else if (x.j && x.j.needLogin) { window.AppShell.scanAuthResult('登录已失效，请先在 App 重新登录'); }
                  else { window.AppShell.scanAuthResult((x.j && x.j.error) || '授权失败'); }
                })
                .catch(function(){ window.AppShell.scanAuthResult('网络错误，无法连接服务'); });
            })();
        """.trimIndent()
        main.post {
            web?.evaluateJavascript(js, null)
        }
    }

    /* ---------------- TV 遥控 / 设置页 ---------------- */

    /** 遥控方向/确认键转发给页面（engine/tvFocus.js 焦点导航）。
     *  name ∈ up/down/left/right/ok；页面未激活 TV 模式时 __tvFocus 不存在，静默忽略。 */
    fun dispatchTvKey(name: String) {
        val w = web ?: return
        main.post {
            try {
                w.evaluateJavascript(
                    "if(window.__tvFocus) window.__tvFocus.key('$name');", null,
                )
            } catch (_: Exception) { }
        }
    }

    /** 打开设置页（服务地址等）：遥控设置实体键与页面内设置入口共用这一条路径 */
    fun openSettings() {
        main.post {
            try {
                val intent = Intent(app, SettingsActivity::class.java)
                val act = hostRef?.get()
                if (act != null) act.startActivity(intent)
                else app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) { }
        }
    }

    /* ---------------- 原生桥（错误页 / 页面内设置入口用） ---------------- */

    /* 必须是可被反射访问到的类型：WebView 通过反射调用 @JavascriptInterface 方法，
       嵌套成 private class 在部分实现上会 IllegalAccessException。 */
    class Bridge {
        @JavascriptInterface
        fun retry() {
            main.post { loadConfigured(force = true) }
        }

        @JavascriptInterface
        fun openSettings() {
            Shell.openSettings()   // 与遥控设置键同一路径（注意限定名，否则递归到自己）
        }

        /** 设置页「扫码授权登录」流程：授权请求完成后由注入的 JS 回调，原生 Toast 提示结果。
         *  ⚠ 必须切回主线程再 Toast：本方法跑在 WebView 的 JavaBridge 线程上（无 Looper），
         *  直接 Toast.makeText 在新系统上会抛 RuntimeException。 */
        @JavascriptInterface
        fun scanAuthResult(msg: String) {
            main.post {
                Toast.makeText(app, msg, if (msg.startsWith("已授权")) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
            }
        }

        /** 登录成功后由页面调用，把服务端返回的 token 存进原生层（跨地址复用） */
        @JavascriptInterface
        fun saveToken(token: String) {
            Shell.saveTokenFromJs(token)
        }

        /** apiAuth.js 的 fetch 守卫读取，注入 X-HA3D-Token 请求头 */
        @JavascriptInterface
        fun getToken(): String = Shell.tokenForJs()

        /** 退出登录：清原生 token 与各 origin cookie */
        @JavascriptInterface
        fun logout() {
            Shell.clearAuth()
        }

        /** 飞牛登录页注入的守望脚本回调：出现了新的 fnos-token → 立刻回跳服务页。
         *  为什么不用轮询等：门户是 SPA，登录成功后可能只写 cookie、不改 URL，
         *  轮询靠 1 秒采样 + 值比对容易错过，页面侧自己报最准。 */
        @JavascriptInterface
        fun fnLoggedIn() {
            Shell.onFnLoggedInFromJs()
        }
    }

    /* ---------------- 安全区注入 ---------------- */

    private fun statusBarHeight(): Int {
        val id = app.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) app.resources.getDimensionPixelSize(id) else 0
    }

    /**
     * 注入 --safe-top（状态栏高度换算成 CSS px）：
     * 页面据此让出安全区；普通浏览器没有这个变量，回退 env(safe-area-inset-top)。
     */
    private fun injectSafeTop(view: WebView) {
        val cssPx = if (Config.SHOW_STATUS_BAR) statusBarHeight() / app.resources.displayMetrics.density else 0f
        val v = if (cssPx == cssPx.toLong().toFloat()) cssPx.toLong().toString() else cssPx.toString()
        view.evaluateJavascript(
            "document.documentElement.style.setProperty('--safe-top','${v}px');", null,
        )
    }

    /* ---------------- 运行诊断（设置页展示） ---------------- */

    /**
     * 体检信息。老版本 WebView 是掉帧和闪退的头号嫌疑，而 manifest 里的
     * hardwareAccelerated 只是「声明」，运行期到底有没有生效只有 isHardwareAccelerated 知道。
     */
    fun diagText(): String {
        val v = web
        val hw = when (v?.isHardwareAccelerated) {
            null -> "未知（WebView 尚未创建）"
            true -> "已开启"
            false -> "未开启（掉帧多半出在这里）"
        }
        val pkg = try {
            WebView.getCurrentWebViewPackage()
        } catch (_: Throwable) { null }
        val ver = if (pkg == null) "未知" else "${pkg.packageName} ${pkg.versionName}"
        val scale = try { v?.settings?.textZoom?.toString() ?: "-" } catch (_: Throwable) { "-" }

        /* renderer 优先级读运行期真实值：设失败（老容器）时这里会退回 WAIVED，
           一眼就能看出「切回来白屏」是不是这个原因 */
        val prio = try {
            if (v == null) "未创建"
            else {
                val waived = v.rendererPriorityWaivedWhenNotVisible
                val name = when (v.rendererRequestedPriority) {
                    WebView.RENDERER_PRIORITY_BOUND -> "BOUND"
                    WebView.RENDERER_PRIORITY_IMPORTANT -> "IMPORTANT"
                    else -> "WAIVED"
                }
                if (waived) "$name（不可见时降级）" else "$name（不可见时不降级）"
            }
        } catch (_: Throwable) { "未知" }

        return buildString {
            appendLine("硬件加速：$hw")
            appendLine("WebView：$ver")
            appendLine("文本缩放：$scale%")
            appendLine("渲染优先级：$prio")
            /* 资源缓存统计：整个缓存目录的 js/css/woff/glb 磁盘副本（扁平、不按服务器分） */
            val (n, bytes) = WebCache.assetStats(app)
            val size = when {
                bytes >= 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1024f / 1024f)
                bytes > 0 -> String.format(java.util.Locale.US, "%.0f KB", bytes / 1024f)
                else -> "0"
            }
            appendLine("资源缓存：$n 个 / $size")
        }.trim()
    }
}
