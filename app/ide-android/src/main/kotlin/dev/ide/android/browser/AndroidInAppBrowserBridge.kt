package dev.ide.android.browser

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import dev.ide.ui.backend.InAppBrowserBridge
import dev.ide.ui.backend.InAppBrowserController

/**
 * Android `android.webkit.WebView` implementation of [InAppBrowserBridge] with:
 * - missing-WebView provider guard (`WebView.getCurrentWebViewPackage()`)
 * - `onRenderProcessGone` crash recovery
 * - strict file/content access hardening (`allowFileAccess = false`)
 * - JS console message forwarding, Desktop/Mobile UA switch, download hand-off, and site-data clear
 */
class AndroidInAppBrowserBridge(
    private val context: Context,
) : InAppBrowserBridge {

    override val supported: Boolean by lazy {
        runCatching { WebView.getCurrentWebViewPackage() != null }.getOrDefault(false)
    }

    private class ViewHolder(
        var lastRequestedUrl: String = "",
        var lastKnownUrl: String = "",
        var lastDesktopMode: Boolean = false,
        var defaultUa: String = "",
    )

    @SuppressLint("SetJavaScriptEnabled")
    @Composable
    override fun BrowserHost(
        tabId: String,
        url: String,
        desktopMode: Boolean,
        onControllerReady: (InAppBrowserController) -> Unit,
        onUrlChanged: (String) -> Unit,
        onTitleChanged: (String) -> Unit,
        onProgressChanged: (Int) -> Unit,
        onNavState: (canGoBack: Boolean, canGoForward: Boolean) -> Unit,
        onConsoleMessage: (level: String, message: String, source: String, line: Int) -> Unit,
        onExternalScheme: (String) -> Unit,
        onError: (String) -> Unit,
        modifier: Modifier,
    ) {
        val currentOnController by rememberUpdatedState(onControllerReady)
        val currentOnUrl by rememberUpdatedState(onUrlChanged)
        val currentOnTitle by rememberUpdatedState(onTitleChanged)
        val currentOnProgress by rememberUpdatedState(onProgressChanged)
        val currentOnNav by rememberUpdatedState(onNavState)
        val currentOnConsole by rememberUpdatedState(onConsoleMessage)
        val currentOnExternal by rememberUpdatedState(onExternalScheme)
        val currentOnError by rememberUpdatedState(onError)

        val holder = remember(tabId) { ViewHolder() }

        AndroidView(
            modifier = modifier,
            factory = { ctx ->
                WebView(ctx).apply {
                    holder.defaultUa = settings.userAgentString.orEmpty()
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    @Suppress("DEPRECATION")
                    settings.databaseEnabled = true
                    settings.useWideViewPort = true
                    settings.loadWithOverviewMode = true
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    if (desktopMode) {
                        settings.userAgentString = DESKTOP_USER_AGENT
                        holder.lastDesktopMode = true
                    }

                    setDownloadListener { dlUrl, _, _, _, _ ->
                        if (!dlUrl.isNullOrBlank()) {
                            openExternal(dlUrl, currentOnExternal)
                        }
                    }

                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            val target = request.url?.toString().orEmpty()
                            val scheme = request.url?.scheme?.lowercase().orEmpty()
                            if (scheme == "http" || scheme == "https" || scheme == "about" || scheme == "blob" || scheme == "data") {
                                return false
                            }
                            if (target.isNotBlank()) {
                                currentOnExternal(target)
                                openExternal(target) {}
                            }
                            return true
                        }

                        override fun onPageStarted(view: WebView, pageUrl: String?, favicon: Bitmap?) {
                            if (!pageUrl.isNullOrBlank()) {
                                holder.lastKnownUrl = pageUrl
                                currentOnUrl(pageUrl)
                            }
                            currentOnNav(view.canGoBack(), view.canGoForward())
                        }

                        override fun onPageFinished(view: WebView, pageUrl: String?) {
                            if (!pageUrl.isNullOrBlank()) {
                                holder.lastKnownUrl = pageUrl
                                currentOnUrl(pageUrl)
                            }
                            currentOnNav(view.canGoBack(), view.canGoForward())
                        }

                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            currentOnError(
                                if (detail.didCrash()) "Browser tab crashed — tap Reload to recover."
                                else "Browser tab was reclaimed for memory — tap Reload.",
                            )
                            return true
                        }
                    }

                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView, newProgress: Int) {
                            currentOnProgress(newProgress)
                        }

                        override fun onReceivedTitle(view: WebView, title: String?) {
                            if (!title.isNullOrBlank()) currentOnTitle(title)
                        }

                        override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
                            currentOnConsole(
                                cm.messageLevel()?.name ?: "LOG",
                                cm.message().orEmpty(),
                                cm.sourceId().orEmpty().substringAfterLast('/'),
                                cm.lineNumber(),
                            )
                            return true
                        }
                    }

                    currentOnController(
                        object : InAppBrowserController {
                            override fun loadUrl(url: String) {
                                holder.lastRequestedUrl = url
                                this@apply.loadUrl(url)
                            }

                            override fun goBack() {
                                if (this@apply.canGoBack()) this@apply.goBack()
                            }

                            override fun goForward() {
                                if (this@apply.canGoForward()) this@apply.goForward()
                            }

                            override fun reload() = this@apply.reload()

                            override fun stop() = this@apply.stopLoading()

                            override fun clearSiteData() {
                                this@apply.clearCache(true)
                                this@apply.clearHistory()
                                runCatching { CookieManager.getInstance().removeAllCookies(null) }
                                runCatching { WebStorage.getInstance().deleteAllData() }
                            }
                        },
                    )

                    if (url.isNotBlank() && url != "about:androm-start") {
                        holder.lastRequestedUrl = url
                        loadUrl(url)
                    }
                }
            },
            update = { webView ->
                if (holder.lastDesktopMode != desktopMode) {
                    holder.lastDesktopMode = desktopMode
                    webView.settings.userAgentString = if (desktopMode) DESKTOP_USER_AGENT else holder.defaultUa
                    webView.reload()
                }
                if (url.isNotBlank() && url != "about:androm-start" &&
                    url != holder.lastRequestedUrl && url != holder.lastKnownUrl
                ) {
                    holder.lastRequestedUrl = url
                    webView.loadUrl(url)
                }
            },
            onRelease = { webView ->
                runCatching {
                    webView.stopLoading()
                    webView.destroy()
                }
            },
        )
    }

    private fun openExternal(rawUrl: String, notify: (String) -> Unit) {
        notify(rawUrl)
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(rawUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    private companion object {
        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
