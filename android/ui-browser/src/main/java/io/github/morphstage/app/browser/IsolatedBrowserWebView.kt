package io.github.morphstage.app.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream

/**
 * Stage 0 skeleton of the isolated browser WebView. It never registers any JavaScript
 * interface and has no reference to PRoot or phone-control bridges.
 *
 * Hardening:
 * - addJavascriptInterface() throws at the platform level, so no future caller can
 *   accidentally expose a host bridge in this WebView.
 * - Every loopback/local-kernel URL and file/content scheme is blocked before loading.
 * - Renderer crashes are swallowed (onRenderProcessGone returns true) so the host app
 *   and main stage are not torn down with the isolated browser.
 * - Session isolation: the main-stage cookie is scoped to the kernel origin and the
 *   isolated browser cannot navigate to any loopback/local origin (where that cookie lives).
 *   Full process/Profile separation remains a planned L2 hardening step.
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
        webViewClient = IsolatedWebViewClient()
        webChromeClient = DenySensitiveWebChromeClient()
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
    }

    /** Physically refuses any JavaScript bridge registration on the isolated browser. */
    override fun addJavascriptInterface(obj: Any, name: String) {
        throw SecurityException("JavaScript bridges are physically forbidden in the isolated browser")
    }

    fun boundary(): IsolatedBrowserBridgeBoundary = boundary

    /** Always false: this WebView has no host bridge surface. */
    fun registerHostBridge(name: String, bridge: Any): Boolean = boundary.registerBridge(name, bridge)

    fun registeredBridgeNames(): Set<String> = boundary.registeredBridgeNames()

    /**
     * Clears per-view session state when the isolated browser is closed. We deliberately
     * do not call CookieManager.removeAllCookies() / WebStorage.deleteAllData() because
     * those APIs are process-global and would wipe the main stage's own session.
     */
    fun clearIsolatedSessionData() {
        runCatching { stopLoading() }
        runCatching { loadUrl("about:blank") }
        runCatching { clearCache(true) }
        runCatching { clearHistory() }
        runCatching { clearFormData() }
    }

    private class IsolatedWebViewClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val url = request?.url?.toString() ?: return true
            return WebViewBridgePolicy.isForbiddenIsolatedUrl(url)
        }

        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            val url = request?.url?.toString() ?: return blockedResponse()
            if (WebViewBridgePolicy.isForbiddenIsolatedUrl(url)) {
                return blockedResponse()
            }
            return super.shouldInterceptRequest(view, request)
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            // Returning true keeps the host process alive when the isolated renderer dies.
            return true
        }

        private fun blockedResponse(): WebResourceResponse =
            WebResourceResponse(
                "text/plain",
                "utf-8",
                403,
                "Forbidden",
                emptyMap(),
                ByteArrayInputStream(ByteArray(0)),
            )
    }

    /** Denies camera, microphone, geolocation and other sensitive capabilities by default. */
    private class DenySensitiveWebChromeClient : WebChromeClient() {
        override fun onPermissionRequest(request: PermissionRequest?) {
            request?.deny()
        }

        override fun onGeolocationPermissionsShowPrompt(
            origin: String?,
            callback: GeolocationPermissions.Callback?,
        ) {
            callback?.invoke(origin, false, false)
        }
    }
}
