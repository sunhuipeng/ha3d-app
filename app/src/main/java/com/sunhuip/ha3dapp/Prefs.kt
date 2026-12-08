/*
 * Prefs.kt — 连接地址的应用内设置（SharedPreferences 持久化）。
 * Config.kt 里的值只作为默认值：用户在设置页改过后，以设置页为准。
 * 地址原样存取（只去首尾空格），不做任何参数改写。
 *
 * 2026-11-19 起恢复外网地址（只由用户在设置页填写，代码里不写死）：
 * 复用老版本写过的 remote_url 键，老用户无需重填。
 */
package com.sunhuip.ha3dapp

import android.content.Context

object Prefs {
    private const val NAME = "shell"
    private const val K_LOCAL = "local_url"
    private const val K_LOCAL_SELECTED = "local_selected"
    private const val K_KEEP_AWAKE = "keep_awake"
    private const val K_AUTH_TOKEN = "auth_token"
    private const val K_REMOTE_URL = "remote_url"
    private const val K_HOME_SSIDS = "home_ssids"
    private const val K_NETWORK_MODE = "network_mode"
    private const val K_FN_COOKIES = "fn_cookies"
    private const val K_FN_RESIDUE_CLEANED = "fn_residue_cleaned"

    /**
     * 登录 token（服务端 session id）。存在原生层、不依赖 WebView cookie，
     * 因此内外网地址切换——origin 变了、cookie 失效——仍能用它重新登录。
     * 服务端把它当 bearer credential，泄露等价于会话被盗，故只存应用私有目录。
     */
    fun authToken(ctx: Context): String? =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString(K_AUTH_TOKEN, null)
            ?.takeIf { it.isNotBlank() }

    fun setAuthToken(ctx: Context, token: String) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putString(K_AUTH_TOKEN, token.trim()).apply()
    }

    fun clearAuthToken(ctx: Context) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .remove(K_AUTH_TOKEN).apply()
    }

    /**
     * 飞牛门户（<fnid>.fnos.net）登录会话 cookie 的原生副本，按 host 存整串。
     *
     * 2026-12-08 定稿：这里**只读不写、只作诊断**。早期版本用它「冷启动重种」，
     * 实测会把门户刚下发的新票覆盖成旧值（或落成第二条同名 cookie），正是
     * 「登录完又被弹回登录页 / 切一次网就要重登」的根因，重种逻辑已全部删除。
     * 登录态的唯一真相是 WebView 自己的 cookie store（onPause 已 flush 落盘）。
     *
     * 只落应用私有目录：等同于登录凭据，不能外泄。
     */
    fun fnCookie(ctx: Context, host: String): String? {
        val raw = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .getString(K_FN_COOKIES, null) ?: return null
        return try {
            org.json.JSONObject(raw).optString(host).takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    fun setFnCookie(ctx: Context, host: String, cookie: String) {
        val sp = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        val obj = try {
            org.json.JSONObject(sp.getString(K_FN_COOKIES, "{}") ?: "{}")
        } catch (_: Throwable) {
            org.json.JSONObject()
        }
        try {
            obj.put(host, cookie)
        } catch (_: Throwable) {
            return
        }
        sp.edit().putString(K_FN_COOKIES, obj.toString()).apply()
    }

    /**
     * 历史重复 cookie 是否已清理过（一次性迁移标记）。
     * 2026-12-08 之前的老版本会把整串登录态以 Domain=.<fnid>.fnos.net + 30 天有效期的形式
     * 种回门户域，于是 ost/osrt/language/ha3d_session 每个名字都存在两份（服务端 host-only 一份、
     * 我们种的 Domain 一份，且我们那份是旧值）。服务端取到旧的就是「未登录」。
     * 那批副本带 30 天有效期，不会自己消失，必须主动清一次。
     */
    fun fnResidueCleaned(ctx: Context): Boolean =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .getBoolean(K_FN_RESIDUE_CLEANED, false)

    fun setFnResidueCleaned(ctx: Context) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(K_FN_RESIDUE_CLEANED, true).apply()
    }

    /** 清空全部飞牛 Cookie 原生副本（设置页「清除所有 Cookie」用：验证从零登录流程） */
    fun clearAllFnCookies(ctx: Context) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .remove(K_FN_COOKIES).apply()
    }

    /**
     * 内网地址列表（一行一个，按优先级从上到下）。用户没存过时用 Config 出厂默认。
     * 老版本的单地址字符串天然就是「只有一个元素的列表」，升级无需迁移。
     */
    fun localList(ctx: Context): List<String> {
        val raw = localRaw(ctx)
        if (raw.isNullOrBlank()) return Config.DEFAULT_LOCAL_URLS
        return raw.lines().map { it.trim() }.filter { it.isNotBlank() }
            .ifEmpty { Config.DEFAULT_LOCAL_URLS }
    }

    /**
     * 首个内网地址（兼容旧调用点）＝ 设置页下拉选定的地址；
     * 选中的地址不在列表里（被删/改过）时回落列表第一个，列表空回落出厂默认。
     */
    fun local(ctx: Context): String {
        val list = localList(ctx)
        val sel = localSelected(ctx)
        return if (sel != null && list.contains(sel)) sel else list.first()
    }

    /** 设置页下拉选中的内网地址（存 URL 原文；未选过/已失效 = null） */
    fun localSelected(ctx: Context): String? =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString(K_LOCAL_SELECTED, null)
            ?.takeIf { it.isNotBlank() }

    fun setLocalSelected(ctx: Context, url: String) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putString(K_LOCAL_SELECTED, url.trim()).apply()
    }

    /** 用户在设置页存的原始内网地址串（未设置 = null） */
    fun localRaw(ctx: Context): String? =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString(K_LOCAL, null)

    fun setLocalList(ctx: Context, urls: List<String>) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putString(K_LOCAL, urls.joinToString("\n") { it.trim() }.trim())
            .apply()
    }

    /* ---------------- 网络环境判定（见 NetEnv.kt / 2026-11-19 混合策略） ---------------- */

    /**
     * 外网入口（普通外网地址或飞牛 FN Connect 地址，单个）。只由用户在设置页填写，代码不写死。
     * 复用老版本的 remote_url 键，老用户升级后无需重填。未设置 = 空串。
     * 是普通还是飞牛由 Shell 在运行时按域名（含 fnos.net）区分：飞牛的 403 走登录跳转，普通地址按原样加载。
     */
    fun remote(ctx: Context): String =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString(K_REMOTE_URL, "") ?: ""

    fun setRemote(ctx: Context, remote: String) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putString(K_REMOTE_URL, remote.trim())
            .apply()
    }

    /**
     * 家里 WiFi 名称，多个用英文逗号分隔（兼容 2.4G/5G 双频）。
     * 空 = 没配家里 WiFi：自动模式下读到 SSID 也无法比对，按「读不到」处理（默认在家）。
     */
    fun homeSsids(ctx: Context): String =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString(K_HOME_SSIDS, "") ?: ""

    fun setHomeSsids(ctx: Context, ssids: String) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putString(K_HOME_SSIDS, ssids.trim())
            .apply()
    }

    /**
     * 网络模式：auto（自动读 SSID）/ home（强制在家）/ away（强制外出）。
     * 未设置 = auto。取值非法时回落 auto，防止旧数据/手改 SharedPreferences 把壳卡死。
     */
    fun networkMode(ctx: Context): String {
        val v = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString(K_NETWORK_MODE, null)
        return when (v) {
            Config.NETWORK_MODE_HOME, Config.NETWORK_MODE_AWAY -> v
            else -> Config.NETWORK_MODE_AUTO
        }
    }

    fun setNetworkMode(ctx: Context, mode: String) {
        val v = when (mode) {
            Config.NETWORK_MODE_HOME, Config.NETWORK_MODE_AWAY -> mode
            else -> Config.NETWORK_MODE_AUTO
        }
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putString(K_NETWORK_MODE, v)
            .apply()
    }

    /**
     * 屏幕常亮开关。未设置过 = 用 Config 的默认值（默认关）；
     * 用户在设置页拨过开关后就以这里为准（存 false 也不会再回落到默认值）。
     */
    fun keepAwake(ctx: Context): Boolean = try {
        val sp = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        if (sp.contains(K_KEEP_AWAKE)) sp.getBoolean(K_KEEP_AWAKE, false)
        else Config.KEEP_SCREEN_ON
    } catch (_: Throwable) {
        false
    }

    fun setKeepAwake(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(K_KEEP_AWAKE, on)
            .apply()
    }
}
