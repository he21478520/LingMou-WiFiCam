package com.lingmou.wificam.viewer

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.KeyEvent
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity

/** 内嵌的完整控制台（文件库、插件中心都在这里），不需要开浏览器 */
@SuppressLint("SetJavaScriptEnabled")
class WebConsoleActivity : AppCompatActivity() {

    private var web: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra("url") ?: ""
        val view = WebView(this)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            mediaPlaybackRequiresUserGesture = false
        }
        view.webViewClient = WebViewClient()
        setContentView(view)
        web = view
        if (url.isNotEmpty()) view.loadUrl(url)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            val w = web
            if (w != null && w.canGoBack()) {
                w.goBack()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching {
            web?.loadUrl("about:blank")
            web?.destroy()
        }
        web = null
    }
}
