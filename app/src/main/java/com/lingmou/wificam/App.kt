package com.lingmou.wificam

import android.app.Application
import com.lingmou.wificam.plugins.PluginManager

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        PluginManager.bootstrap(this)
    }
}
