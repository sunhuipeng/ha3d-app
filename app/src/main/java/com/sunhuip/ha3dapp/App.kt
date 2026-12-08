/*
 * App.kt — 进程级初始化（Application）。
 *
 * Shell.init() 只做进程级初始化；唯一 WebView 在 Shell.ensure() 里按需创建，
 * renderer 优先级策略在创建后立刻设置（实例方法，不能提前到 Application 阶段）。
 */
package com.sunhuip.ha3dapp

import android.app.Application

class App : Application() {

    override fun onCreate() {
        super.onCreate()

        /* 注意：renderer 优先级不是启动时能直接设的——WebView.setRendererPriorityPolicy
           是实例方法、且每个进程只生效一次，必须在 WebView 实例创建之后调用。
           具体位置在 Shell.ensure()（见 Shell.applyRendererPolicy）。 */
        Shell.init(this)
    }
}
