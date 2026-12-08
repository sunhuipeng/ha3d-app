/*
 * WebCache.kt — 壳层资源缓存（叠在服务端三级缓存之上的一层「App 私有目录副本」）。
 *
 * 定位：只做**资源**缓存，让带版本的 js/css/字体/GLB 二次加载秒出、少走网络；
 * 不做离线展示 —— 主文档是 no-store 且必须走网络，彻底断网时主框架加载失败，
 * 由 Shell 直接显示「网络断开连接」错误页。
 *
 * ── 缓存依据（无版本代、无 origin 层，纯文件名定位，2026-12-08 定稿）
 *   1. 缓存路径 = webcache/<name>，name 是完整 URL 的 path+query 编码（见 nameOf）。
 *      不按服务端 package.json 版本分「代」（后端升版本但资源没变会白重下一遍），
 *      也不按 origin（域名/端口）分层 —— 内外网是同一套部署、同一份资源，
 *      内网下过的文件切外网直接命中，不必存两遍。
 *   2. 防脏完全交给文件名编码：
 *        · Vite 构建产物：文件名带内容 hash → hash 变 URL 就变 → 天然不命中旧文件
 *        · 插件 js / GLB：URL 带 ?v=（手填版本号）→ 版本号进文件名 → 版本变文件名就变
 *        · 资源哪天从无版本变成带 ?v= → 文件名变 → 重新抓，不会命中旧缓存
 *   3. 边界：去掉 origin 的前提是「不同地址访问同一套内容」。构建产物的内容 hash 天然
 *      保证这点；只有手填 ?v= 的插件资源，若某服务器改了内容却没升版本号，
 *      才可能与另一台串缓存。真遇到那种服务器，把 origin 目录层加回来即可。
 *
 * ── 缓存边界（这条踩过坑，改前务必看完）
 *   主文档 HTML / API 一律不缓存：intercept 首行挡掉主框架，HTML 更新后前端即时生效。
 *   静态资源（js/css/字体/GLB，见 CODE_EXT）一律缓存，不看带不带版本；下面这些放过：
 *     · Vite dev 的裸模块：/src/、/@vite/、/@fs/、/node_modules/ 下的所有文件
 *       dev 下一次加载有几百个模块，逐个再额外抓一遍落盘会把请求量翻倍并排队，
 *       表现就是「手机浏览器等一会能出来、App 里骨架一直不动」。
 *       而且 dev 模块随时变，缓存下来还会加载到旧模块。
 *     · catalog.json 等非代码扩展名不在 CODE_EXT，交给 WebView 自己的 ETag 协商。
 *
 * ── 填充时机
 *   正常加载：拦截返回 null 交给 WebView 抓，同时排一次后台落盘（首次加载不多等）。
 *   不做版本核对、不换代、不做 TTL 定时清理 —— 文件名编码完整 URL 已足够防脏。
 *   旧格式（webcache/<版本>/ 或 webcache/<origin>/）残留由设置页「清除资源缓存」兜底。
 */
package com.sunhuip.ha3dapp

import android.content.Context
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors

object WebCache {

    private const val TAG = "HA3DWebCache"

    /** 缓存这些扩展名的静态资源（代码类 + 字体 + 模型），一律缓存、不看带不带版本 */
    private val CODE_EXT = setOf("js", "css", "woff2", "woff", "glb")

    /** dev 服务器（Vite）的裸模块路径前缀：这些绝不能按文件缓存，见文件头说明 */
    private val DEV_PREFIX = listOf("/src/", "/@", "/node_modules/", "/__vite", "/favicon")

    /** 单线程顺序落盘：并发抓同一批资源容易互相覆盖，也不差这点并发度 */
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ha3d-webcache").apply { isDaemon = true }
    }

    /* ---------------- 目录（单层，无版本代 / 无 origin） ---------------- */

    /** 缓存根目录；扁平存文件，不再按版本代或 origin 分子目录 */
    private fun root(ctx: Context): File = File(ctx.filesDir, "webcache").apply { mkdirs() }

    /**
     * URL → 扁平文件名，path + query 一起编码 —— 这是唯一的防脏依据：
     *   /static/index-a1b2.js                      → static_index-a1b2.js            （hash 在文件名里）
     *   /assets/plugins/light/plugin.js            → assets_plugins_light_plugin.js   （无版本，原样存）
     *   /assets/plugins/light/plugin.js?v=1.2      → assets_plugins_light_plugin.js__v_1.2
     * 有版本号的 URL 文件名就带版本号，没有就不带；资源哪天更新带上了 ?v=，
     * 文件名随之改变 → 不命中旧缓存 → 重新抓。版本差异天然隔离，无需额外判定。
     */
    private fun nameOf(url: String): String {
        val u = try { URI(url) } catch (_: Exception) { null }
        val path = u?.path ?: url.substringBefore('?')
        val query = u?.query ?: url.substringAfter('?', "")
        val base = path.trimStart('/')
        val raw = if (query.isEmpty()) base else "${base}__$query"
        return raw.replace(Regex("[^A-Za-z0-9._-]"), "_").take(180)
    }

    private fun mimeOf(name: String): String = when {
        name.endsWith(".js") -> "application/javascript"
        name.endsWith(".css") -> "text/css"
        name.endsWith(".woff2") -> "font/woff2"
        name.endsWith(".woff") -> "font/woff"
        name.endsWith(".glb") -> "model/gltf-binary"
        else -> "application/octet-stream"
    }

    private fun extOf(path: String): String {
        val i = path.lastIndexOf('.')
        return if (i >= 0) path.substring(i + 1).lowercase() else ""
    }

    /**
     * 静态资源是否可缓存：只看扩展名 + 排除 dev 裸模块，不判断带不带版本。
     * 版本差异由 nameOf 编码进文件名（见文件头），无需在这里卡门槛。
     */
    private fun cacheable(path: String): Boolean {
        if (extOf(path) !in CODE_EXT) return false
        if (DEV_PREFIX.any { path.startsWith(it) }) return false
        return true
    }

    /* ---------------- 拦截：静态资源走本地副本 ---------------- */

    /**
     * 在 WebView 的后台线程调用。命中磁盘直接回本地文件（秒开、断网可用）；
     * 未命中返回 null 交给 WebView 自己抓，同时排一次后台落盘——
     * 首次加载不会因为我们要多抓一遍而变慢（前提是只对极少量生产产物这么做）。
     */
    fun intercept(req: WebResourceRequest): WebResourceResponse? {
        if (req.isForMainFrame) return null        // 主文档不拦：保证前端改动即时生效
        if (req.method != "GET") return null
        val url = req.url?.toString() ?: return null
        if (!url.startsWith("http")) return null

        val path = try { req.url.path ?: return null } catch (_: Throwable) { return null }
        if (!cacheable(path)) return null

        val ctx = Shell.app
        val name = nameOf(url)
        val f = File(root(ctx), name)
        if (f.isFile && f.length() > 0) {
            return try {
                // 二进制字体不能声明字符集，传 null 让 WebView 按 MIME 处理
                WebResourceResponse(mimeOf(name), null, FileInputStream(f))
            } catch (_: Throwable) {
                null
            }
        }
        scheduleStore(url, f)
        return null
    }

    private fun scheduleStore(url: String, f: File) {
        io.execute {
            try {
                if (f.isFile && f.length() > 0) return@execute
                fetchToFile(url, f)
            } catch (_: Throwable) { }
        }
    }

    /* ---------------- 抓取落盘 ---------------- */

    /**
     * 抓 url 写到 f；先写 .tmp 再改名，避免读到半截文件。
     */
    private fun fetchToFile(url: String, f: File): Boolean {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 6000
                instanceFollowRedirects = true
                setRequestProperty("Accept-Encoding", "identity")   // 落盘存原文，别存 gzip 体
            }
            if (conn.responseCode != 200) return false
            f.parentFile?.mkdirs()
            val tmp = File(f.path + ".tmp")
            conn.inputStream.use { input -> FileOutputStream(tmp).use { input.copyTo(it) } }
            if (tmp.length() > 0) {
                f.delete()
                return tmp.renameTo(f)
            }
            tmp.delete()
            return false
        } catch (_: Throwable) {
            return false
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) { }
        }
    }

    /**
     * 资源缓存统计：（文件个数, 总字节）。扁平单层目录，不再按服务器区分。
     * 旧格式（webcache/<版本>/<origin>/ 或 webcache/<origin>/）的子目录不计入，
     * 由设置页「清除资源缓存」清掉。
     */
    fun assetStats(ctx: Context): Pair<Int, Long> {
        return try {
            val files = root(ctx).listFiles()?.filter { it.isFile } ?: emptyList()
            Pair(files.size, files.sumOf { it.length() })
        } catch (_: Throwable) {
            Pair(0, 0L)
        }
    }

    /** 清空所有缓存（设置页「清除资源缓存」用；正常路径不需要调）。
     *  删整个 root，旧格式 webcache/<版本>/ 的残留目录也会一并清掉。 */
    fun clear(ctx: Context) {
        try { root(ctx).listFiles()?.forEach { it.deleteRecursively() } } catch (_: Throwable) { }
        Log.i(TAG, "cache cleared")
    }
}
