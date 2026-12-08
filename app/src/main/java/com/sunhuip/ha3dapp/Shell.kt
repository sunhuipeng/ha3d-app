/*
 * Shell.kt — WebView 容器：进程内只有一个 WebView 实例（单例）
 * （挂在 FrameLayout 里，Activity 只做 attach/detach）。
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
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import android.view.Gravity
import android.view.View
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

    /** 显示层 WebView（进程内单例；null = 还没创建 / 已被 release） */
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
     * （账号/密码/令牌都在同一个 WebView 内完成），登录成功后自动跳回服务地址。
     *
     * ⚠ 2026-12-08 真机抓包更正：网关票据实际叫 entry-token（门户主域与外网服务页同值），
     * 另有 osrt/osst 只在门户主域。早期代码臆想的 fnos-token/fnos-long-token 根本不存在，
     * 相关判断已全部改读 entry-token。App 侧只抄不写（persistFnCookies 备查），
     * 票据由门户独家维护 —— 理由见「为什么 App 不再自己写飞牛票据」。 */
    /** 上一次真正加载服务页的时刻：刚落地的 2.5s 内遇到 403 先补一次重载，而不是立刻判失效 */
    private var fnReturnAt = 0L

    /* 飞牛 FN Connect 网关鉴权（2026-12-08 用无头 Chrome 实测确认，别再凭猜）
     * ------------------------------------------------------------------
     * · 票据是 entry-token，门户前端用 js-cookie 写入，**domain=.<fnid>.fnos.net**。
     *   也就是说它本来就是 Domain cookie，门户主域与服务子域（home.<fnid>.fnos.net）
     *   天然共享同一份 —— 任何「把票抄到服务子域」的动作都是多余，抄了反而产生同名两份
     *   （host-only + Domain），网关取到旧的那份就 403 —— 所以 App 一行都不写。
     * · 未登录时服务子域返回 403 静态页（不会自动跳登录页），只有门户主域才落到 /login。
     * · 所以策略只有一条线：先过门户 → 停在桌面就等 800ms 进服务页；
     *   门户自己落登录页 → 交给门户，程序不干预，用户登录完门户自己跳回桌面再接上。
     *   实现见 startPortalThenEnter / onPortalLanded。
     */

    /* ---------------- 进外网：先过一遍飞牛桌面，再跳项目页（单 WebView） ----------------
     * 2026-12-08 用户 PC 实测确认：长时间不访问门户后，直接访问服务子域会 403；
     * 先访问门户主域 <fnid>.fnos.net，entry-token 会更新，随后服务子域恢复可用。
     *
     * 不再用「底层隐藏 WebView」换票：两个实例虽共享 CookieManager，但门户会话与服务子域的
     * entry-token 是两套东西，中间再叠一层时序，出问题看不出卡在哪。现在就在显示层自己走
     * 一遍 PC 的路径，逻辑只有一条线（实现见 startPortalThenEnter / onPortalLanded）。 */

    /** 承载显示层 WebView 的根容器（遮罩要叠在它上面） */
    private var rootContainer: FrameLayout? = null

    private var hostRef: WeakReference<Activity>? = null
    private var recheckPending = false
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
        registerNetworkCallback()
    }

    /** 把内存中的 cookie 落盘（进后台时调用），保证重启 App 仍保持登录 */
    fun flushCookies() {
        try { CookieManager.getInstance().flush() } catch (_: Throwable) { }
        /* 顺手把飞牛登录态整串抄一份到 Prefs，仅供设置页诊断查看（不回种、不参与登录流程） */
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
     * WebView 的 CookieManager 里还存着飞牛网关票据 entry-token（外网 FN Connect 鉴权用），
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

    /**
     * URL 是否落在飞牛登录页。只查 path + hash，**不查 query**：
     * 门户桌面常带 ?redirect=%2Flogin 这类参数，整串 contains 会把桌面误判成登录页，
     * 于是「桌面 → 立刻跳登录页 → 又判成桌面」来回打转。hash 路由 /#/login 靠 fragment 命中。
     */
    private fun isFnLoginUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val u = java.net.URI(url)
            val probe = u.path.orEmpty() + "#" + u.fragment.orEmpty()
            probe.contains("login", ignoreCase = true)
        } catch (_: Throwable) {
            url.contains("/login", ignoreCase = true)
        }
    }

    /**
     * 读飞牛网关鉴权票据 entry-token，未登录返回空串。
     * 2026-12-08 更正：早期臆想的 fnos-token / fnos-long-token 实际不存在。
     * 真机抓包证实——门户主域 <fnid>.fnos.net 与外网服务页 home.<fnid>.fnos.net
     * 都只有 entry-token（同值），osrt/osst 只在门户主域。网关鉴权用的是 entry-token。
     * 保留 readFnToken 函数名避免动所有调用点，读的实际是 entry-token。
     */
    private fun readFnToken(portal: String): String {
        val raw = try { CookieManager.getInstance().getCookie("https://$portal") } catch (_: Throwable) { null }
            ?: return ""
        return raw.split(";").map { it.trim() }
            .firstOrNull { it.startsWith("entry-token=") }
            ?.substringAfter("entry-token=") ?: ""
    }

    /* ---------------- 飞牛登录态快照（只抄不写） ----------------
     * 2026-12-08 二修定稿：这里的 Prefs 副本**只用于设置页诊断与排障**，不再参与登录流程。
     * 早期版本导航前会拿它「重种」回 cookie（30 天 Max-Age + Domain），实测这条路是害人的：
     * 门户正要下发新票时，App 抢先种一份旧的同名同域 cookie，后面的写入顺序只要有一点偏差，
     * 留在浏览器里的就是旧值 —— 表现就是「刚登录完、进 home 又被弹回登录页」。
     * 登录态的唯一真相是 WebView 自己的 cookie store（onPause 已 flush 落盘）。
     */


    /**
     * 把一段 cookie 字符串存进 Prefs 作为冷启动重种副本。
     * 2026-12-08 更正：不再只认臆想的 fnos-token/fnos-long-token（真机抓包证实不存在）。
     * 真实登录态以 entry-token 为准——只要整串里含 entry-token 就整串存下
     * （entry-token/osrt/osst/语言项一起收），供诊断面板显示长度与一致性。
     * 用 entry-token 作为「确实是登录态」的判据，避免把只有 language 的无关串存进去。
     */
    private fun persistFnCookieString(raw: String?, portal: String) {
        if (raw.isNullOrBlank()) return
        if (!raw.contains("entry-token=")) return
        Prefs.setFnCookie(app, portal, raw)
    }

    /**
     * 合并「门户主域」与「服务地址」两处 cookie 后存进 Prefs。
     *
     * 关键：服务地址 <service>.<fnid>.fnos.net 与门户主域的 cookie 集合并不相同
     * （真机抓包：服务页只有 entry-token，门户主域另有 osrt/osst/语言项）。
     * 两处都读、合并去重，才能把完整登录态存下来。服务地址优先（它才是网关实际鉴权的那一份），
     * 门户主域兜底（补 osrt/osst 等门户侧 cookie），按 name 去重。
     */
    private fun persistFnCookiesForPortal(
        portal: String,
        serviceUrl: String? = null,
        portalFirst: Boolean = false,
    ) {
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
        if (portalFirst) {
            absorb("https://$portal")                // 门户刚刷新出的 entry-token 优先
            serviceUrl?.let { absorb(it) }
        } else {
            serviceUrl?.let { absorb(it) }           // 服务子域优先
            absorb("https://$portal")                // 门户主域兜底
        }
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

    /* seedFnCookies / hasLiveFnToken 已删除（2026-12-08 二修）。
       理由见下方「为什么 App 不再自己写飞牛票据」——用 Prefs 快照补种，只会在门户正要下发
       新票时把同名 cookie 顶成旧值，属于净损失。冷启动靠 CookieManager 自己的磁盘持久化
       （onPause 已 flush），真丢了就回门户登录，这才是唯一真相。 */

    /* ---------------- 流程日志：写文件，无 adb 也能排障 ----------------
     * 飞牛这几步（过门户 / 落登录页 / 进服务页 / 403 回门户）只在真机上才复现，
     * 而这类定制壳经常连不上 adb。把关键决策同时写进 App 私有目录 fnlog.txt
     * （保留最近 300 行，每次整文件重写，几十 KB 以内，开销可忽略）。
     * 复现一次后把这个文件发出来，就能看清到底卡在哪一步、票是空的还是被顶掉的。
     * 位置：Android/data/com.sunhuip.ha3dapp/files/fnlog.txt
     */
    private val fnLogLines = java.util.ArrayDeque<String>()
    private fun fnLog(msg: String) {
        Log.i(TAG, msg)
        try {
            val ts = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                .format(java.util.Date())
            if (fnLogLines.size >= 300) fnLogLines.pollFirst()
            fnLogLines.addLast("$ts  $msg")
            val dir = app.getExternalFilesDir(null) ?: java.io.File(app.filesDir, "ext")
            dir.mkdirs()
            java.io.File(dir, "fnlog.txt").writeText(fnLogLines.joinToString("\n"))
        } catch (_: Throwable) { }
    }

    /**
     * cookie 摘要（只写 cookie 名 + 值长度 + 同名条数，不写值本体）。
     * 排查「票到底是空的、还是同名两条互相打架」唯一可靠的手段：
     *   entry-token(128)        = 只有一条，正常
     *   entry-token×2(128/96)   = 同名两条，网关取哪条都可能 → 就是 403 的根源
     *   <无 cookie>             = 这条链路上压根没票
     */
    /** 值的短指纹（同长度不同值时能一眼看出不是同一张票；不泄露值本体） */
    private fun fnValueTag(v: String): String =
        java.lang.Integer.toHexString(v.hashCode()).padStart(8, '0').take(6)

    private fun fnCookieDigest(url: String): String {
        val host = try { java.net.URI(url).host ?: url } catch (_: Throwable) { url }
        val raw = try { CookieManager.getInstance().getCookie(url) } catch (_: Throwable) { null }
        if (raw.isNullOrBlank()) return "$host: <无 cookie>"
        val groups = LinkedHashMap<String, MutableList<String>>()
        raw.split(";").map { it.trim() }.forEach { pair ->
            val i = pair.indexOf('=')
            if (i <= 0) return@forEach
            val n = pair.substring(0, i).trim()
            val v = pair.substring(i + 1).trim()
            if (n.isEmpty()) return@forEach
            groups.getOrPut(n) { mutableListOf() }.add("${v.length}#${fnValueTag(v)}")
        }
        val brief = groups.entries.joinToString(", ") { (n, lens) ->
            if (lens.size == 1) "$n(${lens[0]})" else "$n×${lens.size}(${lens.joinToString("/")})"
        }
        return "$host: $brief"
    }

    /**
     * 一次性清理老版本留下的重复 cookie（2026-12-08 四修）。
     *
     * 老版本 seedFnCookies 会把 Prefs 里整串登录态（language / ha3d_session / ost / osrt /
     * entry-token）以 `Domain=.<fnid>.fnos.net` + 30 天 Max-Age 种回门户域。门户/服务端自己
     * 写的是 host-only 版，于是每个名字都有两份，而且我们那份是旧值、还永不过期：
     *      Cookie: ost=<新>; ost=<旧>
     * 服务端取到旧的那条 → 判定未登录 → 登录完再进门户还让你登录。
     * 日志实证：language×2 / ha3d_session×2 / ost×2 / osrt×2。
     *
     * 只删「存在两份」的名字里的 Domain 那份（保留服务端 host-only 那份）；
     * 万一某个名字删完就没了（说明只有 Domain 一份），立刻用原值原样写回，净效果为零。
     * 只跑一次（Prefs 标记），之后 App 不再写票，不会再产生。
     */
    private val FN_DUP_NAMES = listOf("ost", "osrt", "language", "ha3d_session")

    private fun cleanResidueFnCookies(portal: String) {
        if (Prefs.fnResidueCleaned(app)) return
        val url = "https://$portal"
        val cm = CookieManager.getInstance()
        fun valuesOf(name: String, raw: String?): List<String> =
            (raw ?: "").split(";").map { it.trim() }.mapNotNull { pair ->
                val i = pair.indexOf('=')
                if (i <= 0) null
                else if (pair.substring(0, i).trim() == name) pair.substring(i + 1).trim() else null
            }
        fun snapshot(): String? = try { cm.getCookie(url) } catch (_: Throwable) { null }

        val before = snapshot()
        if (before.isNullOrBlank()) {
            Prefs.setFnResidueCleaned(app)
            return
        }
        val acted = ArrayList<String>()
        FN_DUP_NAMES.forEach { name ->
            val vals = valuesOf(name, before)
            if (vals.size < 2) return@forEach
            val keep = vals.first()
            try {
                /* 只命中 Domain 版；host-only 版不受影响 */
                cm.setCookie(url, "$name=; Domain=.$portal; Path=/; Max-Age=0; Secure")
            } catch (_: Throwable) { return@forEach }
            val left = valuesOf(name, snapshot())      // 删完必须重读，before 是快照不会变
            when {
                left.isEmpty() -> {
                    /* 原来只有 Domain 一份（判定为两份是误读）：原样写回，净效果为零 */
                    try {
                        cm.setCookie(url, "$name=$keep; Domain=.$portal; Path=/; Max-Age=2592000; Secure")
                    } catch (_: Throwable) { }
                    acted.add("$name 已还原")
                }
                left.size < vals.size -> acted.add("$name×${vals.size}→${left.size}")
                else -> acted.add("$name 未变")
            }
        }
        try { cm.flush() } catch (_: Throwable) { }
        Prefs.setFnResidueCleaned(app)
        fnLog("修复: 清理老版本重复 cookie [${acted.joinToString(", ")}]")
        fnLog("  cookie 现状 → 门户 ${fnCookieDigest(url)}")
    }

    private fun fnToast(msg: String) {
        main.post { try { Toast.makeText(app, msg, Toast.LENGTH_SHORT).show() } catch (_: Throwable) { } }
    }

    /* ---------------- 进外网：先过一遍飞牛桌面，再跳项目页（单 WebView） ----------------
     *
     * 为什么不用双 WebView：两个实例虽然共享 CookieManager，但门户那份会话（osrt/osst）与服务
     * 子域的 entry-token 是两套东西，中间再叠一层「谁先谁后、谁抄谁」的时序，出问题根本看不出
     * 卡在哪。现在就在显示层本身走一遍 PC 的路径，只有一条线：
     *   访问 <fnid>.fnos.net → 桌面起来了（没被踢去登录页）＝票据有效 → 立刻跳服务地址。
     * 期间用一层遮罩盖住桌面，用户只看到「正在连接飞牛…」，也顺带能看出卡在哪一步。
     */

    /** 待进入的服务地址；非空 = 正在「先桌面后项目页」流程里 */
    private var fnEnterTarget: String? = null
    /** 桌面已落地、已排过跳转（防 onPageFinished 多次触发重复跳） */
    private var fnEnterJumped = false
    /** 门户自己落到了登录页：此刻起完全交给门户，程序不干预；回到桌面即视为登录完成 */
    private var fnLoginPageHold = false
    /** 本次环境重配里「借桌面换票」试过几次（防 进→403→进 打转） */
    private var fnEnterTried = 0
    private val fnEnterTimer = Handler(Looper.getMainLooper())

    /**
     * 门户桌面落地后等多久再跳服务页（用户 2026-12-08 定稿：不比对新旧票，固定 800ms）。
     * 门户前端要靠自己的 JS 把 entry-token 落进 cookie，落地那一刻可能还没写完。
     */
    private val PORTAL_SETTLE_MS = 800L

    /**
     * 一轮环境里最多自动「回门户」几次。
     * 正常情况第一次就能换到票；连续两次都换不回来，说明不是票的问题（服务端拒绝），
     * 再绕只会让用户看着页面来回跳，所以停在门户交给人。
     */
    private val MAX_PORTAL_ROUNDS = 2

    /** 距离上一次真正进入服务页多长时间内，回前台不重复走门户（避免切出去几秒回来就重载） */
    private val RESUME_REENTER_COOLDOWN_MS = 60_000L

    /** 上一次成功进入服务页的时刻（配合 RESUME_REENTER_COOLDOWN_MS） */
    private var fnEnteredAt = 0L

    /**
     * 进入外网服务页：先在**显示层**访问门户桌面，桌面起来了再跳服务地址。
     * @param target 最终要进的服务地址（外网 fnos 子域）
     */
    private fun startPortalThenEnter(target: String, portal: String) {
        fnEnterTarget = target
        fnEnterJumped = false
        showMask("正在连接飞牛…")
        /* ⚠ currentBase 始终指向「该进的服务地址」，门户只是借道，绝不能用 navigateTo(portal)：
           那样 currentBase 会变成门户主域，后果是 ——
             ① 登录完回跳时把用户送到门户桌面而不是项目页；
             ② 服务页 403 时 sameHost(failingUrl, base) 不匹配，自动救场被忽略。
           两条叠起来就是「登录完回桌面、然后又让我登录」。 */
        currentBase = target
        /* 不预置任何飞牛票据（2026-12-08 二修）：门户页自己会读自己那份 Domain 票，
           票有效就直接进桌面。App 拿 Prefs 里的旧快照去"补"一遍，只会在门户正要下发
           新票时把同名 cookie 顶成旧值 —— 表现就是「登录完进桌面、门户又说没登录」。 */
        fnLog("enter: 过门户 https://$portal（目标 $target）")
        fnLog("  cookie 现状 → 门户 ${fnCookieDigest("https://$portal")}")
        cleanResidueFnCookies(portal)   // 一次性：清掉老版本种下的同名重复票
        web?.loadUrl("https://$portal")
        fnEnterTimer.removeCallbacksAndMessages(null)
        fnEnterTimer.postDelayed({
            if (fnEnterTarget == target) {
                fnLog("enter: 门户 12s 没加载完（超时），先直连服务页试一次")
                enterService(target, "门户超时")
            }
        }, 12_000)
    }

    /** 结束「先桌面后项目页」，真正加载服务页 */
    private fun enterService(target: String, why: String) {
        if (fnEnterTarget == null) return
        fnEnterTarget = null
        fnEnterJumped = true
        fnEnterTimer.removeCallbacksAndMessages(null)
        /* ⚠ 这里**只读不写** cookie（2026-12-08 二修，务必别再"帮忙"写票）。
           门户前端才是 entry-token 的唯一作者：它写 Domain=.<fnid>.fnos.net，服务子域天然共享。
           App 侧任何回写都只有两种结局：
             ① 与门户刚下发的那条同名同域 → 覆盖成旧值，门户自己先判失效，回头弹登录页；
             ② Domain/Path 对不上 → 落成第二条同名 cookie，两条一起发出去，网关取到旧的 → 403。
           「登录完跳 home 又跳登录页」就是 ①。
           所以只把内存里现成的活 cookie 抄进 Prefs 备查，绝不回写、绝不删除。 */
        val portal = fnPortalHostOf(target)
        if (portal != null) persistFnCookiesForPortal(portal, target, portalFirst = true)
        fnLog("enter: 门户 OK（$why）-> 服务页 $target")
        if (portal != null) fnLog("  cookie 现状 → 门户 ${fnCookieDigest("https://$portal")}｜服务 ${fnCookieDigest(target)}")
        /* 记「刚回到服务页」：万一这一下 403（票还没在网络栈生效），
           onFnNoPermission 会先等窗口结束补一次重载，而不是直接判「要登录」。 */
        fnReturnAt = System.currentTimeMillis()
        fnEnteredAt = fnReturnAt
        updateMask("正在进入项目页…")
        navigateTo(target)
    }

    /**
     * 门户页落地时推进流程（Client.onPageFinished 里调）。整条路只有两个分支：
     *
     *   ① 还在登录页 → **什么都不做**，把控制权交给门户自己。
     *      用户口径（流程图）：登录失效时门户会自己跳登录页，程序不要干扰；
     *      登录完成后门户也会自己跳回桌面，我们等那一刻就行。
     *      这里只撤掉遮罩（让用户看得见、点得到）和 12s 超时（用户可能要输密码/验证码，
     *      不能被程序半路踢到服务页）。
     *      ⚠ fnEnterTarget 必须保留 —— 用户登录完回到桌面时本函数会再次进来，
     *        走下面的分支接上，否则「登录完成后自动进 home」就断了。
     *
     *   ② 停在桌面 → 等 PORTAL_SETTLE_MS 让门户前端把 entry-token 写进 cookie，再跳 home。
     *      这里也覆盖「刚登录完门户自己跳回桌面」的那一次，两条来路共用同一个出口。
     */
    fun onPortalLanded(url: String?, fromHistory: Boolean = false) {
        val target = fnEnterTarget ?: return
        if (url.isNullOrBlank()) return
        val portal = fnPortalHostOf(target) ?: return
        val host = try { java.net.URI(url).host } catch (_: Throwable) { null } ?: return
        if (!host.equals(portal, ignoreCase = true)) return

        if (isFnLoginUrl(url)) {
            if (fnLoginPageHold) return
            fnLoginPageHold = true
            fnEnterJumped = false
            fnLog("enter: 门户落到登录页 -> 交给门户自己，程序不干预（等它自己跳回桌面）｜$url")
            fnLog("  cookie 现状 → 门户 ${fnCookieDigest("https://$portal")}")
            /* 撤掉 12s 兜底：用户还在输账号密码，这时候把他踢去服务页只会得到 403 */
            fnEnterTimer.removeCallbacksAndMessages(null)
            hideMask()
            fnToast("请在门户完成飞牛登录，登录后自动进入")
            return
        }

        /** 这一次是不是「门户自己从登录页切回桌面」——只有这种 pushState 才允许从历史回调里计时 */
        val backFromLogin = fnLoginPageHold
        if (backFromLogin) {
            fnLoginPageHold = false
            fnLog("enter: 已从登录页回到桌面（登录完成），${PORTAL_SETTLE_MS}ms 后进服务页")
            /* 登录页期间遮罩是收起的，这里重新盖上，免得用户看着门户桌面被替换 */
            showMask("登录成功，正在进入项目页…")
        }
        if (fnEnterJumped) return
        /* ⚠ 关键时序（2026-12-08 三修）：从内网站点跳到门户时，WebView 在「门户文档刚提交、
           前端 JS 才刚开始跑」的瞬间就会回调一次 doUpdateVisitedHistory —— 那时门户还没把
           entry-token 写进 cookie。以前把这次回调当成「桌面已就绪」，800ms 后就把人拽去
           home，票还没写 → 403 → 回门户 → 门户会话也被这一折腾判失效 → 弹登录页。
           冷启动不暴露，是因为首个文档的这套回调时序不一样，恰好等到了真正加载完成。
           现在的规矩：**只有 onPageFinished（真加载完）才起算 800ms**；
           历史回调仅放行「登录页 → 桌面」那一次（SPA 登录只 pushState，不会再有 onPageFinished）。 */
        if (fromHistory && !backFromLogin) {
            fnLog("enter: 门户历史变更（尚未加载完），等 onPageFinished 再计时｜$url")
            return
        }
        fnEnterJumped = true
        fnLog("enter: 桌面已落地，等 ${PORTAL_SETTLE_MS}ms 让 token 落库后进服务页｜$url")
        fnEnterTimer.postDelayed({
            if (fnEnterTarget == target) enterService(target, "桌面已就绪")
        }, PORTAL_SETTLE_MS)
    }

    /** 服务页落地：收掉遮罩（还在门户阶段就别收） */
    fun onServicePageShown(url: String?) {
        if (url.isNullOrBlank() || !url.startsWith("http")) return
        if (fnEnterTarget != null) return
        if (sameHost(url, currentBase)) {
            fnLog("enter: 服务页已落地 -> 撤遮罩｜$url")
            hideMask()
        }
    }

    /** 取消「先桌面后项目页」（环境重配 / 退到后台 / 释放 / 转登录） */
    private fun cancelPortalEnter() {
        if (fnEnterTarget != null) fnLog("enter: 取消（目标 ${fnEnterTarget}）")
        fnEnterTarget = null
        fnEnterJumped = false
        fnLoginPageHold = false
        fnEnterTimer.removeCallbacksAndMessages(null)
        hideMask()
    }

    /* ---------------- 遮罩：盖住门户桌面，顺便显示当前阶段 ----------------
     * 单 WebView 方案下门户桌面是「真在眼前加载」的，必须挡住；
     * 遮罩上的文字同时承担进度提示，卡在哪一步一眼能看出来。 */

    private var maskView: TextView? = null

    private fun showMask(msg: String) {
        main.post {
            try {
                val c = rootContainer ?: return@post
                val tv = maskView ?: TextView(app).apply {
                    setTextColor(Color.rgb(96, 104, 114))
                    textSize = 15f
                    gravity = Gravity.CENTER
                    setBackgroundColor(Color.rgb(238, 241, 244))   // 与页面底色一致，切换跳变最小
                    isClickable = true                            // 挡住期间的一切点击
                    isFocusable = false
                }.also { maskView = it }
                tv.text = msg
                if (tv.parent !== c) {
                    (tv.parent as? ViewGroup)?.removeView(tv)
                    c.addView(tv, FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                }
                tv.visibility = View.VISIBLE
            } catch (_: Throwable) { }
        }
    }

    private fun updateMask(msg: String) {
        main.post { try { maskView?.text = msg } catch (_: Throwable) { } }
    }

    private fun hideMask() {
        main.post { try { maskView?.visibility = View.GONE } catch (_: Throwable) { } }
    }

    /* ---------------- 为什么 App 不再自己写飞牛票据（2026-12-08 二修，别再改回去） ----------------
     * 门户前端写票是 co.set('entry-token', e, { domain: '.' + location.host })，即
     * Domain=.<fnid>.fnos.net，服务子域天然共享，**根本不需要 App 插手**。
     * App 侧历史上做过两件事，两件都害过人：
     *   · 往服务子域另写一份 host-only → 同名两条一起发出去，网关取到旧的那条 → 403；
     *   · 用 Prefs 快照把门户那份 Domain 票覆盖成旧值（30 天 Max-Age）→ 门户自己也失效 → 弹登录页。
     * 现在的分工：**门户是票的唯一作者**，App 只在页面落地时把现成的 cookie 抄进 Prefs 备查
     * （persistFnCookies），任何写/删都不做。票失效的唯一处理路径是「回门户」。
     */

    /**
     * 服务地址被 FN Connect 网关 403 拒绝（票失效 / 没票）。
     * 处理顺序就是流程图那条：先补种 → 再回门户。**绝不主动跳登录页**：
     * 门户要不要登录由门户自己决定，它落登录页时程序不干预（见 onPortalLanded）。
     * 不改 currentBase —— 它是「该回哪个地址」的真相，门户只是临时借道。
     */
    private fun onFnNoPermission(failingUrl: String?) {
        val base = currentBase ?: return
        if (failingUrl.isNullOrBlank() || !sameHost(failingUrl, base)) return
        fnLog("403 on $failingUrl（base=$base, enterTried=$fnEnterTried）")
        if (fnEnterTarget != null) return     // 「先过门户」流程正在跑，别叠
        /* 刚跳回就 403：多半是 cookie 还没在 WebView 网络栈生效（登录成功后等 800ms 就过来了）。
           不在这里立刻折腾，而是在这个 2.5 秒窗口结束时补一次重载 —— 那一轮若还 403，
           fnReturnAt 已过期，会正常走下面的换票/登录流程，有终点不会打转。 */
        val sinceReturn = System.currentTimeMillis() - fnReturnAt
        if (sinceReturn < 2500) {
            fnLog("403 落在刚跳回窗口内（${sinceReturn}ms），2.7s 后补一次重载")
            fnToast("正在确认登录状态…")
            main.postDelayed({
                if (currentBase == base && System.currentTimeMillis() - fnReturnAt >= 2500) {
                    fnLog("补一次重载（确认 cookie 是否已生效）")
                    navigateTo(base)
                }
            }, 2700 - sinceReturn)
            return
        }
        val portal = fnPortalHostOf(base)
        fnLog("  cookie 现状 → 服务 ${fnCookieDigest(base)}${if (portal != null) "｜门户 ${fnCookieDigest("https://$portal")}" else ""}")
        /* 流程图口径：外网 token 失效 → 先回门户确认，绝不越过门户直接弹登录页。
              门户桌面能起来 → 换票后 onPortalLanded 自动跳回 home；
              门户自己落到登录页 → 程序不干预，用户自己登录，登录完门户回桌面 → 自动进 home。 */
        if (portal != null && !sameHost(base, "https://$portal")) {
            if (fnEnterTried >= MAX_PORTAL_ROUNDS) {
                /* 门户桌面能起来、服务页却始终 403：这不是票的问题，再绕一万次也一样。
                   把用户停在门户桌面（不是 403 空白页），并允许下一轮重新计数，
                   免得留下「点什么都没反应」的死状态。 */
                fnLog("403 反复出现（已回门户 ${fnEnterTried} 次），停在门户交给人")
                fnToast("飞牛网关拒绝访问，已停留在门户")
                fnEnterTried = 0
                fnEnterJumped = false
                fnLoginPageHold = false
                /* 必须撤遮罩：此刻遮罩还盖着「正在进入项目页…」，不撤的话门户桌面被挡住、
                   又因为 isClickable=true 点不到任何东西，表现就是「点什么都没反应」。 */
                hideMask()
                web?.loadUrl("https://$portal")
                return
            }
            fnEnterTried++
            fnLog("403 -> 回门户确认（round ${fnEnterTried}/${MAX_PORTAL_ROUNDS}）")
            startPortalThenEnter(base, portal)
            return
        }
        fnLog("403 但地址不在飞牛子域，无从处理：$failingUrl")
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

    /* ---------------- WebView 创建 / 挂载 ---------------- */

    private fun ensure(): WebView {
        web?.let { return it }
        val v = WebView(app)
        applyRendererPolicy(v)      // 进程里唯一的 WebView，创建后立刻设渲染优先级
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
        /* 根容器只装显示层 WebView；遮罩/提示按需 add 在上面，不占索引 */
        val container = FrameLayout(activity)
        (v.parent as? ViewGroup)?.removeView(v)
        container.addView(v, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        rootContainer = container
        activity.setContentView(container)
        v.onResume()
        applyPageScaleGuard(v)
        return v
    }

    /** 只脱离窗口，不 destroy（下次 attach 复用同一实例） */
    fun detach() {
        cancelPortalEnter()     // 页面不在窗口上了：断开「先桌面后项目页」流程，遮罩也收掉
        rootContainer?.let { (it.parent as? ViewGroup)?.removeView(it) }
        rootContainer = null
        hostRef = null
    }

    /** 真释放（内存极紧时兜底）：销毁后下次 ensure() 会重建。
     *  渲染过的页面随实例一起没了，断网分水岭回到「启动阶段」。 */
    fun release() {
        cancelPortalEnter()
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
           否则内网→外网热切换时，onFnNoPermission 的守卫（fnReturnAt/
           fnEnterTried）会误判「刚跳回 / 重试已耗尽」而直接 return，停在 403 页不再救场。 */
        resetFnLoginState()
        val target = resolveTarget()
        fnLog("load: force=$force inHome=$lastInHome target=$target（当前 ${currentBase}）")
        ensure()   // 保证 navigateTo 里 web 非空
        val portal = fnPortalHostOf(target)
        val targetIsPortal = portal != null && sameHost(target, "https://$portal")
        when {
            /* 外网飞牛服务子域：一律先过一遍门户桌面（流程图：内网切外网 / 从后台唤醒都走这里）。
               门户没被踢去登录页 → 800ms → home；被踢去登录页 → 交给门户，用户登录完自动接上。
               短时间内的连续回前台不重复走，否则切出去看一眼回来就重载一次 3D 场景。 */
            portal != null && !targetIsPortal -> {
                val sameAsNow = sameHost(target, currentBase)
                val sinceEnter = System.currentTimeMillis() - fnEnteredAt
                if (sameAsNow && fnEnterTarget == null && sinceEnter in 0 until RESUME_REENTER_COOLDOWN_MS) {
                    fnLog("resume: ${sinceEnter}ms 前刚进过服务页，本次不重走门户")
                } else {
                    startPortalThenEnter(target, portal)
                }
            }
            force || target != currentBase -> navigateTo(target)
        }
    }

    /**
     * 清空一次飞牛登录流程的所有进程内状态。在「环境重配」（冷启动 / WiFi 内外网切换 /
     * 错误页重试）时调用，保证每次切换都是干净的起点，不受上一轮残留影响。
     * 注意：不能在「登录成功跳回」里调用（那是 navigateTo，不走 loadConfigured）。
     */
    private fun resetFnLoginState() {
        cancelPortalEnter()       // 环境重配时打断上一轮「先桌面后项目页」，旧回调不能再拽页面
        fnEnterTried = 0
        fnLoginPageHold = false
        fnReturnAt = 0L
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
     * 所有地址切换（首屏、WiFi 切换、网络恢复、登录跳回）都走这里。
     * 飞牛票据在这里**不预置**（2026-12-08 定稿）：票由门户独家写，App 一行都不写，
     * 理由见「为什么 App 不再自己写飞牛票据」。
     */
    private fun navigateTo(url: String) {
        currentBase = url
        /* 首屏 document 导航带不了 header，靠预置的 cookie 让服务端 guard 直接放行 */
        seedAuthCookie(url)
        /* 飞牛网关票据不预置（2026-12-08 二修）：门户/网关自己轮转，App 补种只会顶掉新票 */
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
            /* 门户落地推进：停在桌面 → 800ms 后进服务页；落到登录页 → 完全交给门户自己，
               用户登录完门户跳回桌面时这里会再进来一次，自动接上。 */
            Shell.onPortalLanded(url)           // 真加载完：唯一允许起算 800ms 的入口
            Shell.onServicePageShown(url)       // 服务页落地：收掉遮罩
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

        /**
         * 门户是 SPA：登录成功后通常只 history.pushState 换路由、不发新文档请求，
         * 那样 onPageFinished 不会触发，「登录完成」就没人接上，用户会停在桌面。
         * doUpdateVisitedHistory 在 pushState/replaceState 时也会回调，正好补这个缺口。
         * 传进去的 url 不是门户主域时 onPortalLanded 自己会忽略，不会误碰服务页。
         */
        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            super.doUpdateVisitedHistory(view, url, isReload)
            if (url.isNullOrBlank()) return
            Shell.onPortalLanded(url, fromHistory = true)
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
            /* 飞牛登录凭据诊断（只列名、不列值）：真机抓包证实网关票据叫 entry-token，
               osrt/osst 疑似 refresh/session token（仅门户主域有）。看本地副本存了哪些名即可判断。 */
            val portal = currentBase?.let { fnPortalHostOf(it) }
                ?: Prefs.remote(app).let { if (it.isNotBlank()) fnPortalHostOf(it) else null }
            val cookieNames = if (portal != null) {
                (Prefs.fnCookie(app, portal) ?: "").split(";")
                    .map { it.substringBefore("=").trim() }.filter { it.isNotEmpty() }
            } else emptyList()
            appendLine("飞牛凭据：${if (portal == null) "非飞牛域名" else if (cookieNames.isEmpty()) "无本地副本" else cookieNames.joinToString(", ")}")
            /* 实时候（内存 CookieManager）：门户主域与服务子域各有多少位的 entry-token。
               两个数一样且都非零 = 两域一致；服务子域为 0 = 跳过去必 403（就是「又要登录」）。 */
            if (portal != null) {
                val pt = readFnToken(portal)
                val st = currentBase?.let { readFnToken(it) }.orEmpty()
                appendLine("门户票：${if (pt.isEmpty()) "无" else "${pt.length} 位"}")
                appendLine("服务票：${if (st.isEmpty()) "无" else "${st.length} 位"}${if (st.isNotEmpty() && st == pt) "（与门户一致）" else ""}")
            }
        }.trim()
    }
}
