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

    /** 省电模式：没人观看时自动释放摄像头（不再一直热着） */
    var powerSave: Boolean
        get() = bool("powerSave", true)
        set(v) = putBool("powerSave", v)

    /** 空闲多少秒后释放摄像头 */
    var idleSec: Int
        get() = int("idleSec", 20).coerceIn(5, 600)
        set(v) = putInt("idleSec", v)

    // ---------------- 夜间定时拍照（没人看时自动巡检） ----------------
    /** 夜间定时拍照总开关：夜里没人守着也能留下照片 */
    var nightOn: Boolean
        get() = bool("nightOn", false)
        set(v) = putBool("nightOn", v)

    /** 起拍小时（含），默认 23 点 */
    var nightStartHour: Int
        get() = int("nightStartHour", 23).coerceIn(0, 23)
        set(v) = putInt("nightStartHour", v.coerceIn(0, 23))

    /** 停拍小时（不含），默认次日 12 点 */
    var nightEndHour: Int
        get() = int("nightEndHour", 12).coerceIn(0, 23)
        set(v) = putInt("nightEndHour", v.coerceIn(0, 23))

    /** 夜间拍照间隔（秒），默认 60 */
    var nightIntervalSec: Int
        get() = int("nightIntervalSec", 60).coerceIn(10, 3600)
        set(v) = putInt("nightIntervalSec", v.coerceIn(10, 3600))

    /** 夜视长曝光秒数：10 或 30 */
    var nightShotSec: Int
        get() = int("nightShotSec", 10).let { if (it == 30) 30 else 10 }
        set(v) = putInt("nightShotSec", if (v == 30) 30 else 10)

    /** 夜间巡检时是否用夜视长曝光（更亮，但每次要多等几秒） */
    var nightUseLong: Boolean
        get() = bool("nightUseLong", false)
        set(v) = putBool("nightUseLong", v)

    // ---------------- 云端中继（外网查看） ----------------
    var cloudOn: Boolean
        get() = bool("cloudOn", false)
        set(v) = putBool("cloudOn", v)

    var cloudHost: String
        get() = str("cloudHost", "8.137.212.143")
        set(v) = putStr("cloudHost", v.trim())

    var cloudPort: Int
        get() = int("cloudPort", 8088)
        set(v) = putInt("cloudPort", v)

    var cloudToken: String
        get() = str("cloudToken", "af4330bcec0e0393d0ae05a9fdc5df4f4111222347a5b5b7")
        set(v) = putStr("cloudToken", v.trim())

    /** OTA 升级描述文件地址（云端 /raw/ 目录下） */
    var updateUrl: String
        get() = str("updateUrl", "http://8.137.212.143:8088/raw/wificam.json")
        set(v) = putStr("updateUrl", v.trim())
}
