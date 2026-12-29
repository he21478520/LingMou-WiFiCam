package com.lingmou.wificam

import android.content.Context
import android.content.SharedPreferences

/**
 * 全局偏好设置（端口、画质、PIN、插件开关与参数都存这里）
 */
object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(c: Context) {
        if (!::sp.isInitialized) {
            sp = c.applicationContext.getSharedPreferences("wificam", Context.MODE_PRIVATE)
        }
    }

    fun str(key: String, def: String = ""): String = sp.getString(key, def) ?: def
    fun putStr(key: String, v: String) = sp.edit().putString(key, v).apply()

    fun int(key: String, def: Int): Int = sp.getInt(key, def)
    fun putInt(key: String, v: Int) = sp.edit().putInt(key, v).apply()

    fun bool(key: String, def: Boolean): Boolean = sp.getBoolean(key, def)
    fun putBool(key: String, v: Boolean) = sp.edit().putBoolean(key, v).apply()

    // 常用项
    var port: Int
        get() = int("port", 8080).coerceIn(1024, 65535)
        set(v) = putInt("port", v)

    var pin: String
        get() = str("pin", "")
        set(v) = putStr("pin", v.trim())

    var fps: Int
        get() = int("fps", 20).coerceIn(5, 30)
        set(v) = putInt("fps", v)

    var quality: Int
        get() = int("quality", 70).coerceIn(40, 95)
        set(v) = putInt("quality", v)

    var longSide: Int
        get() = int("longSide", 1920)
        set(v) = putInt("longSide", v)

    var recordAudio: Boolean
        get() = bool("recordAudio", true)
        set(v) = putBool("recordAudio", v)

    var autoStart: Boolean
        get() = bool("autoStart", false)
        set(v) = putBool("autoStart", v)

    var rotate: Int
        get() = int("rotate", 0)
        set(v) = putInt("rotate", v % 360)
}
