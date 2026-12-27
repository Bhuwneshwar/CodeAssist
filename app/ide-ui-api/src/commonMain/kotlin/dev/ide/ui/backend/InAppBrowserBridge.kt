package dev.ide.ui.backend

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier

/** Control handle exposed by a platform WebView host to [InAppBrowserBridge] callers. */
interface InAppBrowserController {
    fun loadUrl(url: String)
    fun goBack()
    fun goForward()
    fun reload()
    fun stop()
    fun clearSiteData()
}

/**
 * Multiplatform host bridge for Androm Studio's separate inbuilt Developer Browser (`Screen.Browser`).
 * Android renders a guarded `android.webkit.WebView` with JS console forwarding, Desktop UA toggle,
 * safe external-scheme handling, and crash recovery; desktop/iOS fall back cleanly to external URL open.
 */
interface InAppBrowserBridge {
    val supported: Boolean get() = false

    @Composable
    fun BrowserHost(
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
    ) {}

    object Unsupported : InAppBrowserBridge
}

val LocalInAppBrowserBridge = staticCompositionLocalOf<InAppBrowserBridge> { InAppBrowserBridge.Unsupported }
