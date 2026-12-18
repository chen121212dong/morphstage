package io.github.morphstage.app.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * Stage 0 skeleton of the isolated browser WebView. It never registers any JavaScript
 * interface and has no reference to PRoot or phone-control bridges.
 */
@SuppressLint("SetJavaScriptEnabled")
class IsolatedBrowserWebView(context: Context) : WebView(context) {
    private val boundary = IsolatedBrowserBridgeBoundary()

    init {
        setBackgroundColor(Color.WHITE)
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        webViewClient = WebViewClient()
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
    }

    fun boundary(): IsolatedBrowserBridgeBoundary = boundary

    /** Always false: this WebView has no host bridge surface. */
    fun registerHostBridge(name: String, bridge: Any): Boolean = boundary.registerBridge(name, bridge)

    fun registeredBridgeNames(): Set<String> = boundary.registeredBridgeNames()
}
