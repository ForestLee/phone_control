package com.websocketpcm.control.ui

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebView
import android.widget.LinearLayout

/**
 * Map tab: a WebView loading the locally-served map page (NanoHTTPD), which
 * polls the location REST API and renders the live marker + track polyline.
 */
class MapTabView(context: Context, restPort: Int) : LinearLayout(context) {

    val webView: WebView

    init {
        orientation = VERTICAL
        webView = createWebView(context)
        addView(webView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        webView.loadUrl("http://127.0.0.1:$restPort/map.html")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context): WebView {
        val wv = WebView(context)
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.allowFileAccess = true
        return wv
    }
}
