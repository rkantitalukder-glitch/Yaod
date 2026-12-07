package com.example.engine

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.example.data.ExtensionManager
import com.example.model.InstalledExtension
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("SetJavaScriptEnabled")
class ExtensionBackgroundHost(
    private val context: Context,
    private val extensionManager: ExtensionManager,
    private val httpClient: OkHttpBridgeClient,
    private val onStorageUpdatedByExtension: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val hostContainer: FrameLayout = FrameLayout(context).apply {
        layoutParams = ViewGroup.LayoutParams(1, 1)
        alpha = 0.01f
    }

    private val bgWebViews = ConcurrentHashMap<String, WebView>()
    private val readyExtensions = ConcurrentHashMap<String, Boolean>()
    private val queuedDispatches = ConcurrentHashMap<String, MutableList<String>>()
    private val completedReplies = ConcurrentHashMap<String, String>()
    private val directReplyHandlers = ConcurrentHashMap<String, (String) -> Unit>()

    data class TabCallbacks(
        val tabIndex: Int,
        val currentUrlProvider: () -> String,
        val deliverReply: (reqId: String, respJson: String) -> Unit,
        val deliverTabMessage: (extId: String, msgJson: String) -> Unit,
        val appendLog: (message: String) -> Unit,
    )

    private val tabCallbacks = ConcurrentHashMap<Int, TabCallbacks>()

    fun registerTab(callbacks: TabCallbacks) {
        tabCallbacks[callbacks.tabIndex] = callbacks
    }

    fun syncExtensions(extensions: List<InstalledExtension>) {
        mainHandler.post {
            val desiredIds = extensions
                .filter { it.enabled && (it.backgroundScripts.isNotEmpty() || !it.backgroundPage.isNullOrBlank()) }
                .associateBy { it.id }

            // Remove disabled or deleted background runners
            val existingIds = bgWebViews.keys.toList()
            for (id in existingIds) {
                if (!desiredIds.containsKey(id)) {
                    destroyBgWebView(id)
                }
            }

            // Start missing background runners
            for ((id, ext) in desiredIds) {
                if (!bgWebViews.containsKey(id)) {
                    createBgWebView(ext)
                }
            }
        }
    }

    private fun createBgWebView(ext: InstalledExtension) {
        val wv = WebView(context).apply {
            layoutParams = FrameLayout.LayoutParams(1, 1)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = false
                allowContentAccess = true
                mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            addJavascriptInterface(BgBridge(ext.id), "AndroidExtBgBridge")
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        logToTabs("[EXT:${ext.name}] ${consoleMessage.message()}")
                    }
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    val u = request?.url?.toString() ?: return null
                    if (u.startsWith("https://appassets.androidplatform.net/ext_")) {
                        return extensionManager.interceptExtensionAssetRequest(u)
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (url?.contains("__bg_runner.html") == true) {
                        readyExtensions[ext.id] = true
                        val queued = queuedDispatches.remove(ext.id)
                        queued?.forEach { js ->
                            view?.evaluateJavascript(js, null)
                        }
                        logToTabs("[EXT] Background ready: ${ext.name}")
                    }
                }
            }
        }

        bgWebViews[ext.id] = wv
        readyExtensions[ext.id] = false
        hostContainer.addView(wv)
        wv.loadUrl("https://appassets.androidplatform.net/${ext.id}/__bg_runner.html")
    }

    private fun destroyBgWebView(extId: String) {
        readyExtensions.remove(extId)
        queuedDispatches.remove(extId)
        bgWebViews.remove(extId)?.let { wv ->
            hostContainer.removeView(wv)
            wv.stopLoading()
            wv.destroy()
        }
    }

    fun dispatchRuntimeMessage(
        extId: String,
        tabIndex: Int,
        frameId: Int,
        reqId: String,
        msgJson: String,
        senderUrl: String,
        directCallback: ((String) -> Unit)? = null,
    ) {
        if (directCallback != null) {
            directReplyHandlers[reqId] = directCallback
        } else {
            directReplyHandlers[reqId] = { respJson ->
                completedReplies[reqId] = respJson
                tabCallbacks[tabIndex]?.deliverReply?.invoke(reqId, respJson)
            }
        }

        val wv = bgWebViews[extId]
        if (wv == null) {
            completeRequest(reqId, "{}")
            return
        }

        val js = "if (typeof window.__dispatchBgRuntimeMessage === 'function') { " +
            "window.__dispatchBgRuntimeMessage(${JSONObject.quote(reqId)}, $tabIndex, $frameId, " +
            "${JSONObject.quote(msgJson)}, ${JSONObject.quote(senderUrl)}); }"

        mainHandler.post {
            if (readyExtensions[extId] == true) {
                wv.evaluateJavascript(js, null)
            } else {
                queuedDispatches.getOrPut(extId) { mutableListOf() }.add(js)
            }
        }

        // Timeout guard so broken listeners don't hang content script Promises forever
        mainHandler.postDelayed({
            if (directReplyHandlers.containsKey(reqId)) {
                completeRequest(reqId, "{}")
            }
        }, 45_000L)
    }

    fun pollReply(reqId: String): String? {
        return completedReplies.remove(reqId)
    }

    fun notifyStorageChanged(extId: String, changesJson: String) {
        val wv = bgWebViews[extId] ?: return
        val js = "if (typeof window.__notifyBgStorageChanged === 'function') { " +
            "window.__notifyBgStorageChanged(${JSONObject.quote(changesJson)}); }"
        mainHandler.post {
            if (readyExtensions[extId] == true) {
                wv.evaluateJavascript(js, null)
            }
        }
    }

    private fun completeRequest(reqId: String, respJson: String) {
        val handler = directReplyHandlers.remove(reqId)
        if (handler != null) {
            handler.invoke(respJson)
        } else {
            completedReplies[reqId] = respJson
        }
    }

    private fun logToTabs(msg: String) {
        tabCallbacks.values.forEach { it.appendLog(msg) }
    }

    fun destroy() {
        scope.cancel()
        mainHandler.post {
            bgWebViews.keys.toList().forEach { destroyBgWebView(it) }
        }
    }

    private inner class BgBridge(private val extId: String) {
        @JavascriptInterface
        fun httpFetch(reqId: String, url: String, method: String, headersJson: String, body: String) {
            scope.launch {
                val wv = bgWebViews[extId] ?: return@launch
                try {
                    val res = httpClient.executeFetch(url, method, headersJson, body)
                    val js = "if (typeof window.__resolveBgFetch === 'function') { " +
                        "window.__resolveBgFetch(${JSONObject.quote(reqId)}, ${JSONObject.quote(res.toString())}, false); }"
                    mainHandler.post { wv.evaluateJavascript(js, null) }
                } catch (e: Exception) {
                    val err = JSONObject().put("error", e.message ?: "Fetch failed")
                    val js = "if (typeof window.__resolveBgFetch === 'function') { " +
                        "window.__resolveBgFetch(${JSONObject.quote(reqId)}, ${JSONObject.quote(err.toString())}, true); }"
                    mainHandler.post { wv.evaluateJavascript(js, null) }
                }
            }
        }

        @JavascriptInterface
        fun storageGet(targetExtId: String): String {
            return extensionManager.getExtensionStorage(targetExtId)
        }

        @JavascriptInterface
        fun storageSet(targetExtId: String, itemsJson: String) {
            extensionManager.mergeExtensionStorage(targetExtId, itemsJson)
            onStorageUpdatedByExtension()
        }

        @JavascriptInterface
        fun storageRemove(targetExtId: String, keysJson: String) {
            extensionManager.removeExtensionStorageKeys(targetExtId, keysJson)
            onStorageUpdatedByExtension()
        }

        @JavascriptInterface
        fun tabsQuery(): String {
            val arr = JSONArray()
            tabCallbacks.values.sortedBy { it.tabIndex }.forEach { cb ->
                arr.put(
                    JSONObject().apply {
                        put("id", cb.tabIndex)
                        put("active", true)
                        put("url", cb.currentUrlProvider())
                    }
                )
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun tabsSendMessage(targetExtId: String, tabId: Int, msgJson: String) {
            val cb = tabCallbacks[tabId]
            if (cb != null) {
                cb.deliverTabMessage(targetExtId, msgJson)
            } else {
                tabCallbacks.values.forEach { it.deliverTabMessage(targetExtId, msgJson) }
            }
        }

        @JavascriptInterface
        fun onMessageResponse(reqId: String, respJson: String) {
            completeRequest(reqId, respJson.ifBlank { "{}" })
        }

        @JavascriptInterface
        fun logBgError(targetExtId: String, message: String) {
            val extName = extensionManager.listExtensions().firstOrNull { it.id == targetExtId }?.name ?: targetExtId
            logToTabs("[EXT:$extName] $message")
        }
    }
}
