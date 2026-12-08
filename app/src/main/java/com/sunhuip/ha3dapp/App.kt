/*
 * App.kt — 进程级初始化（Application）。
 *
 * 这里做的事有个共同前提：必须早于第一个 WebView 创建 ——
 *   renderer 优先级策略在 Shell.warmUp()/ensure() 里（实例方法，须在 WebView 建好后设）；
 *   WebView 预热与资源缓存都在 Shell.init() 里完成。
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
    }
}
