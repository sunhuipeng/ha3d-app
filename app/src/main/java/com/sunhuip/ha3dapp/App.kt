/*
 * App.kt — 进程级初始化（Application）。
 *
 * 这里做的三件事有个共同前提：都是「一次性、且必须早于第一个 WebView 创建」——
 *   1. renderer 优先级策略（进程级 static，WebView 建好之后再设不生效）
 *   2. WebView 预热（先把 Chromium 库加载掉，把 30~80ms 从首屏挪到启动早期）
 *   3. 入口 HTML 预取落盘（断网 / 服务器不可达时页面能起来，而不是甩原生错误页）
 */
package com.sunhuip.ha3dapp

import android.app.Application

class App : Application() {

    override fun onCreate() {
        super.onCreate()

        /* 注意：renderer 优先级不是启动时能直接设的——WebView.setRendererPriorityPolicy
           是实例方法、且每个进程只生效一次，必须在第一个 WebView 实例创建之后调用。
           具体位置在 Shell.warmUp()/ensure() 里（见 Shell.applyRendererPolicy）。 */
        Shell.init(this)

        /* 启动即核对缓存代：服务端热升级后旧代资源缓存整体作废（只做版本核对，
           不做离线副本预取 —— 断网时直接显示「网络断开连接」错误页）。 */
        WebCache.refreshVersionAsync(this)
    }
}
