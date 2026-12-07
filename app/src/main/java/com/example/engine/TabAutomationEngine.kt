package com.example.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.data.AutomationStorage
import com.example.data.ExtensionManager
import com.example.data.VaultExporter
import com.example.model.LogEntry
import com.example.model.TabUiState
import com.example.model.TabViewOverride
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@SuppressLint("SetJavaScriptEnabled")
class TabAutomationEngine(
    private val context: Context,
    val tabIndex: Int,
    private val storage: AutomationStorage,
    private val extensionManager: ExtensionManager,
    private val extensionBackgroundHost: ExtensionBackgroundHost,
    private val httpClient: OkHttpBridgeClient,
    private val onVaultChanged: () -> Unit,
    private val onDownloadNotification: (String) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _uiState = MutableStateFlow(TabUiState(tabIndex = tabIndex))
    val uiState: StateFlow<TabUiState> = _uiState.asStateFlow()

    private val virtualTabIdCounter = AtomicInteger(tabIndex * 100)
    private var activeVirtualTabId: Int = tabIndex
    @Volatile
    private var currentUrl: String = "about:blank"
    private var currentStatus: String = "complete"
    private var mediaBlockEnabled: Boolean = false

    private var profile: Profile? = null
    private var controllerReady: Boolean = false
    private val pendingControllerCommands = mutableListOf<String>()
    private val pendingExecTimeouts = ConcurrentHashMap<String, Runnable>()
    private var localLogSeq = 0L

    val targetWebView: WebView = createTargetWebView()
    val controllerWebView: WebView = createControllerWebView()

    init {
        extensionBackgroundHost.registerTab(
            ExtensionBackgroundHost.TabCallbacks(
                tabIndex = tabIndex,
                currentUrlProvider = { currentUrl },
                deliverReply = { reqId, respJson ->
                    val js = """
                        (function() {
                          var reqId = ${JSONObject.quote(reqId)};
                          var respJson = ${JSONObject.quote(respJson)};
                          if (typeof window.__metaExtDeliverReply === 'function') {
                            window.__metaExtDeliverReply(reqId, respJson);
                          }
                          try {
                            var frms = document.querySelectorAll('iframe');
                            for (var i = 0; i < frms.length; i++) {
                              try {
                                frms[i].contentWindow.postMessage({
                                  __metaExtReply: true,
                                  reqId: reqId,
                                  respJson: respJson
                                }, '*');
                              } catch (e) {}
                            }
                          } catch (e) {}
                        })();
                    """.trimIndent()
                    mainHandler.post { targetWebView.evaluateJavascript(js, null) }
                },
                deliverTabMessage = { extId, msgJson ->
                    val senderJson = JSONObject().apply {
                        put("id", extId)
                        put("tab", buildTabJson(tabIndex))
                    }.toString()
                    val js = "if (typeof window.__metaExtDispatchRuntimeMessage === 'function') { " +
                        "window.__metaExtDispatchRuntimeMessage(${JSONObject.quote(extId)}, " +
                        "${JSONObject.quote(msgJson)}, ${JSONObject.quote(senderJson)}); }"
                    mainHandler.post { targetWebView.evaluateJavascript(js, null) }
                },
                appendLog = { msg -> appendLocalLog(msg) },
            )
        )
        loadController()
    }

    private fun getCookieManager(): CookieManager {
        return profile?.cookieManager ?: CookieManager.getInstance()
    }

    private fun getWebStorage(): WebStorage {
        return profile?.webStorage ?: WebStorage.getInstance()
    }

    private fun createTargetWebView(): WebView {
        val wv = WebView(context)
        wv.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        wv.isHorizontalScrollBarEnabled = false
        wv.isVerticalScrollBarEnabled = true
        wv.setInitialScale(0)

        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            runCatching {
                val p = ProfileStore.getInstance().getOrCreateProfile("meta_tab_$tabIndex")
                WebViewCompat.setProfile(wv, p.name)
                profile = p
            }
        }

        val cm = getCookieManager()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(wv, true)

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            layoutAlgorithm = WebSettings.LayoutAlgorithm.TEXT_AUTOSIZING
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = true
            userAgentString = userAgentString.replace("; wv", "")
        }

        wv.addJavascriptInterface(TargetExecBridge(), "__AndroidExecBridge")
        wv.addJavascriptInterface(ExtBridge(), "__AndroidExtBridge")

        wv.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                val href = view?.hitTestResult?.extra
                if (!href.isNullOrBlank() && (href.startsWith("http://") || href.startsWith("https://"))) {
                    view.loadUrl(href)
                }
                return false
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val u = request?.url?.toString() ?: return false
                return !(u.startsWith("http://") || u.startsWith("https://") || u == "about:blank")
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                if (request == null) return super.shouldInterceptRequest(view, null as WebResourceRequest?)
                val reqUrl = request.url.toString()

                if (reqUrl.startsWith("https://appassets.androidplatform.net/ext_")) {
                    extensionManager.interceptExtensionAssetRequest(reqUrl)?.let { return it }
                }

                if (mediaBlockEnabled) {
                    val urlLower = reqUrl.lowercase()
                    if (urlLower.endsWith(".mp4") || urlLower.endsWith(".webm") || urlLower.endsWith(".mp3")) {
                        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    }
                }

                if (
                    !request.isForMainFrame &&
                    extensionManager.hasEnabledExtensions() &&
                    isExtensionAllowedForCurrentTab(reqUrl) &&
                    isHtmlIframeRequest(request, reqUrl) &&
                    extensionManager.hasIframeMatchingExtension(reqUrl)
                ) {
                    val bundle = extensionManager.buildIframeScriptBundleForUrl(reqUrl, tabIndex)
                    if (!bundle.isNullOrBlank()) {
                        val cm = getCookieManager()
                        val cookieHeader = runCatching { cm.getCookie(reqUrl) }.getOrNull()
                        val resp = httpClient.fetchForWebView(reqUrl, request.requestHeaders, cookieHeader)
                        if (resp != null) {
                            resp.setCookies.forEach { cookieLine ->
                                runCatching { cm.setCookie(reqUrl, cookieLine) }
                            }
                            if (resp.mimeType.contains("html", ignoreCase = true)) {
                                val charset = runCatching { java.nio.charset.Charset.forName(resp.encoding) }
                                    .getOrDefault(Charsets.UTF_8)
                                val htmlText = String(resp.bodyBytes, charset)
                                val injectedHtml = injectScriptIntoHtml(htmlText, bundle)
                                return WebResourceResponse(
                                    "text/html",
                                    "utf-8",
                                    resp.code,
                                    resp.reasonPhrase,
                                    resp.headers,
                                    ByteArrayInputStream(injectedHtml.toByteArray(Charsets.UTF_8)),
                                )
                            } else {
                                return WebResourceResponse(
                                    resp.mimeType,
                                    resp.encoding,
                                    resp.code,
                                    resp.reasonPhrase,
                                    resp.headers,
                                    ByteArrayInputStream(resp.bodyBytes),
                                )
                            }
                        }
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                val safeUrl = url ?: ""
                currentUrl = safeUrl
                currentStatus = "loading"
                _uiState.update { it.copy(currentUrl = safeUrl, isPageLoading = true) }
                dispatchTabUpdatedToController("loading", safeUrl)
                injectExtensions(safeUrl, "document_start")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val safeUrl = url ?: ""
                currentUrl = safeUrl
                currentStatus = "complete"
                _uiState.update { it.copy(currentUrl = safeUrl, isPageLoading = false) }

                // Enforce non-zoomable fit-to-width viewport inside the half-width pane
                view?.evaluateJavascript(
                    """
                    (function() {
                      try {
                        var meta = document.querySelector('meta[name="viewport"]');
                        if (!meta) {
                          meta = document.createElement('meta');
                          meta.name = 'viewport';
                          if (document.head) document.head.appendChild(meta);
                        }
                        if (meta) {
                          meta.content = 'width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no';
                        }
                        if (document.documentElement) {
                          document.documentElement.style.touchAction = 'pan-x pan-y';
                          document.documentElement.style.overflowX = 'hidden';
                        }
                      } catch (e) {}
                    })();
                    """.trimIndent(),
                    null
                )

                injectExtensions(safeUrl, "document_start")
                injectExtensions(safeUrl, "document_end")
                injectExtensions(safeUrl, "document_idle")
                dispatchTabUpdatedToController("complete", safeUrl)
            }
        }

        return wv
    }

    private fun createControllerWebView(): WebView {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
            .build()

        val wv = WebView(context)
        wv.layoutParams = ViewGroup.LayoutParams(1, 1)
        wv.alpha = 0.01f
        wv.visibility = View.VISIBLE

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
        }

        wv.addJavascriptInterface(ControllerBridge(), "AndroidBridge")

        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val uri = request?.url ?: return null
                return assetLoader.shouldInterceptRequest(uri)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url?.contains("controller.html") == true) {
                    controllerReady = true
                    val queued = synchronized(pendingControllerCommands) {
                        val copy = pendingControllerCommands.toList()
                        pendingControllerCommands.clear()
                        copy
                    }
                    queued.forEach { js ->
                        wv.evaluateJavascript(js, null)
                    }
                }
            }
        }

        return wv
    }

    private fun loadController() {
        mainHandler.post {
            controllerWebView.loadUrl("https://appassets.androidplatform.net/assets/ext/controller.html")
        }
    }

    fun start(password: String, countryCode: String) {
        storage.savePassword(password)
        storage.saveSelectedCountry(countryCode)
        appendLocalLog("Initializing T$tabIndex automation (${countryCode})...")
        val msg = JSONObject().apply {
            put("action", "start")
            put("password", password)
            put("country", countryCode)
        }
        sendControllerCommand(msg)
    }

    fun stop() {
        val msg = JSONObject().put("action", "stop")
        sendControllerCommand(msg)
    }

    fun setCountry(countryCode: String) {
        storage.saveSelectedCountry(countryCode)
        val msg = JSONObject().apply {
            put("action", "setCountry")
            put("country", countryCode)
        }
        sendControllerCommand(msg)
    }

    fun setViewOverride(override: TabViewOverride) {
        _uiState.update { it.copy(viewOverride = override) }
    }

    fun triggerManualExtensionReinject() {
        mainHandler.post {
            val url = currentUrl
            if (url.startsWith("http://") || url.startsWith("https://")) {
                if (isExtensionAllowedForCurrentTab(url)) {
                    injectExtensions(url, "document_start", force = true)
                    injectExtensions(url, "document_end", force = true)
                    injectExtensions(url, "document_idle", force = true)
                    appendLocalLog("Re-injected active extension(s) into T$tabIndex (Muse AI).")
                } else {
                    appendLocalLog("[EXT] Waiting for Muse AI — extension activates after entering Muse AI.")
                }
            }
        }
    }

    private fun isExtensionAllowedForCurrentTab(frameOrPageUrl: String): Boolean {
        val topUrl = currentUrl.lowercase()
        val targetUrl = frameOrPageUrl.lowercase()
        val step = _uiState.value.currentStep.lowercase()

        val inMuseStep = step == "open_muse" ||
            step == "fill_muse_email" ||
            step == "click_continue_muse" ||
            step == "fill_muse_code" ||
            step == "handle_verification_and_selfie" ||
            step == "waitlist_check"

        val onMuseDomain = topUrl.contains("muse.ai") || targetUrl.contains("muse.ai")
        return inMuseStep || onMuseDomain
    }

    private fun injectExtensions(url: String, stage: String, force: Boolean = false) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        if (!isExtensionAllowedForCurrentTab(url)) return
        val payloads = extensionManager.buildInjectionPayloadsForUrl(url, stage, tabIndex)
        if (payloads.isEmpty()) return
        mainHandler.post {
            for ((_, jsCode) in payloads) {
                val finalCode = if (force) {
                    jsCode.replace("if (window[__extFlag]) return;", "/* force */")
                } else {
                    jsCode
                }
                targetWebView.evaluateJavascript(finalCode, null)
            }
        }
    }

    private fun maybeInjectOnMuseStepTransition(prevStep: String, newStep: String) {
        if (prevStep == newStep) return
        val s = newStep.lowercase()
        val isMuse = s == "open_muse" ||
            s == "fill_muse_email" ||
            s == "click_continue_muse" ||
            s == "fill_muse_code" ||
            s == "handle_verification_and_selfie" ||
            s == "waitlist_check"
        if (!isMuse) return
        val url = currentUrl
        if (url.startsWith("http://") || url.startsWith("https://")) {
            injectExtensions(url, "document_start")
            injectExtensions(url, "document_end")
            injectExtensions(url, "document_idle")
        }
    }

    private fun isHtmlIframeRequest(request: WebResourceRequest, url: String): Boolean {
        val headers = request.requestHeaders ?: emptyMap()
        val secDest = headers.entries.firstOrNull { it.key.equals("Sec-Fetch-Dest", ignoreCase = true) }?.value ?: ""
        if (secDest.equals("iframe", ignoreCase = true) ||
            secDest.equals("frame", ignoreCase = true) ||
            secDest.equals("document", ignoreCase = true)
        ) {
            return true
        }
        val accept = headers.entries.firstOrNull { it.key.equals("Accept", ignoreCase = true) }?.value ?: ""
        if (accept.contains("text/html", ignoreCase = true)) {
            return true
        }
        val lower = url.substringBefore('?').lowercase()
        val isStatic = lower.endsWith(".js") || lower.endsWith(".css") || lower.endsWith(".png") ||
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".gif") ||
            lower.endsWith(".svg") || lower.endsWith(".webp") || lower.endsWith(".woff2") ||
            lower.endsWith(".woff") || lower.endsWith(".json") || lower.endsWith(".wasm")
        return !isStatic && (
            lower.contains("recaptcha") ||
                lower.contains("hcaptcha") ||
                lower.contains("turnstile") ||
                lower.contains("challenges.cloudflare") ||
                lower.contains("arkose")
            )
    }

    private fun injectScriptIntoHtml(html: String, scriptJs: String): String {
        val tag = "<script data-meta-ext=\"1\">\n$scriptJs\n</script>"
        val headMatch = Regex("<head(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE).find(html)
        if (headMatch != null) {
            val pos = headMatch.range.last + 1
            return html.substring(0, pos) + tag + html.substring(pos)
        }
        val htmlMatch = Regex("<html(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE).find(html)
        if (htmlMatch != null) {
            val pos = htmlMatch.range.last + 1
            return html.substring(0, pos) + tag + html.substring(pos)
        }
        return tag + html
    }

    private fun sendControllerCommand(msg: JSONObject) {
        val js = "window.__dispatchChromeRuntimeMessage(${JSONObject.quote(msg.toString())}, '');"
        mainHandler.post {
            if (controllerReady) {
                controllerWebView.evaluateJavascript(js, null)
            } else {
                synchronized(pendingControllerCommands) {
                    pendingControllerCommands.add(js)
                }
            }
        }
    }

    private fun dispatchTabUpdatedToController(status: String, url: String) {
        val changeInfo = JSONObject().apply {
            put("status", status)
            put("url", url)
        }
        val tabObj = buildTabJson(activeVirtualTabId)
        val js = "if (typeof window.__dispatchTabUpdated === 'function') { " +
            "window.__dispatchTabUpdated($activeVirtualTabId, ${JSONObject.quote(changeInfo.toString())}, ${JSONObject.quote(tabObj.toString())}); }"
        mainHandler.post {
            if (controllerReady) {
                controllerWebView.evaluateJavascript(js, null)
            }
        }
    }

    private fun resolveBridgeCall(reqId: String, resultJson: String, isError: Boolean = false) {
        pendingExecTimeouts.remove(reqId)?.let { mainHandler.removeCallbacks(it) }
        val js = "if (typeof window.__resolveBridgeCall === 'function') { " +
            "window.__resolveBridgeCall(${JSONObject.quote(reqId)}, ${JSONObject.quote(resultJson)}, $isError); }"
        mainHandler.post {
            controllerWebView.evaluateJavascript(js, null)
        }
    }

    private fun buildTabJson(tabId: Int): JSONObject {
        return JSONObject().apply {
            put("id", tabId)
            put("url", currentUrl)
            put("status", currentStatus)
            put("active", true)
        }
    }

    private fun appendLocalLog(message: String, stepOverride: String? = null) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = LogEntry(
            id = --localLogSeq,
            timestamp = ts,
            message = message,
            step = stepOverride ?: _uiState.value.currentStep,
        )
        _uiState.update { st ->
            st.copy(logs = (st.logs + entry).takeLast(120))
        }
    }

    fun destroy() {
        scope.cancel()
        mainHandler.post {
            targetWebView.stopLoading()
            targetWebView.destroy()
            controllerWebView.stopLoading()
            controllerWebView.destroy()
        }
    }

    private inner class TargetExecBridge {
        @JavascriptInterface
        fun onExecResult(callId: String, resultJson: String, isError: Boolean) {
            resolveBridgeCall(callId, resultJson, isError)
        }
    }

    private inner class ExtBridge {
        @JavascriptInterface
        fun sendRuntimeMessage(
            extId: String,
            fromTabIndex: Int,
            frameId: Int,
            reqId: String,
            msgJson: String,
            senderUrl: String,
        ) {
            if (!isExtensionAllowedForCurrentTab(senderUrl)) {
                extensionBackgroundHost.pollReply(reqId)
                return
            }
            extensionBackgroundHost.dispatchRuntimeMessage(
                extId = extId,
                tabIndex = fromTabIndex,
                frameId = frameId,
                reqId = reqId,
                msgJson = msgJson,
                senderUrl = senderUrl,
            )
        }

        @JavascriptInterface
        fun pollReply(reqId: String): String {
            return extensionBackgroundHost.pollReply(reqId) ?: ""
        }

        @JavascriptInterface
        fun storageGet(extId: String): String {
            return extensionManager.getExtensionStorage(extId)
        }

        @JavascriptInterface
        fun storageSet(extId: String, itemsJson: String) {
            extensionManager.mergeExtensionStorage(extId, itemsJson)
            extensionBackgroundHost.notifyStorageChanged(extId, itemsJson)
        }

        @JavascriptInterface
        fun storageRemove(extId: String, keysJson: String) {
            extensionManager.removeExtensionStorageKeys(extId, keysJson)
        }

        @JavascriptInterface
        fun logExt(extName: String, message: String) {
            appendLocalLog("[EXT:$extName] $message")
        }
    }

    private inner class ControllerBridge {
        @JavascriptInterface
        fun httpFetch(reqId: String, url: String, method: String, headersJson: String, body: String) {
            scope.launch {
                try {
                    val result = httpClient.executeFetch(url, method, headersJson, body)
                    resolveBridgeCall(reqId, result.toString(), false)
                } catch (e: Exception) {
                    val errObj = JSONObject().put("error", e.message ?: "Network error")
                    resolveBridgeCall(reqId, errObj.toString(), true)
                }
            }
        }

        @JavascriptInterface
        fun storageGet(keysJson: String?): String {
            return storage.getForBridge(tabIndex, keysJson)
        }

        @JavascriptInterface
        fun storageSet(itemsJson: String) {
            storage.setFromBridge(tabIndex, itemsJson)
            if (itemsJson.contains("savedAccounts") || itemsJson.contains("savedCredentials")) {
                onVaultChanged()
            }
        }

        @JavascriptInterface
        fun storageRemove(keysJson: String) {
            storage.removeFromBridge(tabIndex, keysJson)
            if (keysJson.contains("savedAccounts")) {
                onVaultChanged()
            }
        }

        @JavascriptInterface
        fun tabsGet(tabId: Int): String {
            return buildTabJson(tabId).toString()
        }

        @JavascriptInterface
        fun tabsQuery(queryJson: String): String {
            return JSONArray().put(buildTabJson(activeVirtualTabId)).toString()
        }

        @JavascriptInterface
        fun tabsUpdate(reqId: String, tabId: Int, url: String) {
            mainHandler.post {
                if (url.isNotBlank()) {
                    currentStatus = "loading"
                    currentUrl = url
                    _uiState.update { it.copy(currentUrl = url, isPageLoading = true) }
                    targetWebView.loadUrl(url)
                }
                resolveBridgeCall(reqId, buildTabJson(activeVirtualTabId).toString(), false)
            }
        }

        @JavascriptInterface
        fun tabsCreate(reqId: String, url: String) {
            mainHandler.post {
                val newId = virtualTabIdCounter.incrementAndGet()
                activeVirtualTabId = newId
                val dest = url.ifBlank { "about:blank" }
                currentStatus = if (dest == "about:blank") "complete" else "loading"
                currentUrl = dest
                _uiState.update { it.copy(currentUrl = dest, isPageLoading = dest != "about:blank") }
                targetWebView.loadUrl(dest)
                resolveBridgeCall(reqId, buildTabJson(newId).toString(), false)
            }
        }

        @JavascriptInterface
        fun tabsReload(reqId: String, tabId: Int) {
            mainHandler.post {
                currentStatus = "loading"
                _uiState.update { it.copy(isPageLoading = true) }
                targetWebView.reload()
                resolveBridgeCall(reqId, buildTabJson(activeVirtualTabId).toString(), false)
            }
        }

        @JavascriptInterface
        fun tabsRemove(tabId: Int) {
            // Virtual tab cleanup handled safely; keep single WebView container intact
        }

        @JavascriptInterface
        fun scriptingExecute(
            reqId: String,
            tabId: Int,
            allFrames: Boolean,
            funcSource: String,
            argsJson: String,
        ) {
            val timeoutRunnable = Runnable {
                pendingExecTimeouts.remove(reqId)
                val fallback = JSONArray().put(
                    JSONObject().apply {
                        put("frameId", 0)
                        put("result", JSONObject.NULL)
                    }
                )
                resolveBridgeCall(reqId, fallback.toString(), false)
            }
            pendingExecTimeouts[reqId] = timeoutRunnable
            mainHandler.postDelayed(timeoutRunnable, 3200L)

            val wrappedScript = """
                (function() {
                  var __callId = ${JSONObject.quote(reqId)};
                  try {
                    var __fn = ($funcSource);
                    var __args = $argsJson;
                    var __res = __fn.apply(window, __args);
                    if (__res && typeof __res.then === 'function') {
                      __res.then(
                        function(val) {
                          var out = [{ frameId: 0, result: val === undefined ? null : val }];
                          if (window.__AndroidExecBridge) {
                            window.__AndroidExecBridge.onExecResult(__callId, JSON.stringify(out), false);
                          }
                        },
                        function(err) {
                          if (window.__AndroidExecBridge) {
                            window.__AndroidExecBridge.onExecResult(__callId, JSON.stringify({ error: String(err && err.message ? err.message : err) }), true);
                          }
                        }
                      );
                      return "__ASYNC__";
                    }
                    var syncOut = [{ frameId: 0, result: __res === undefined ? null : __res }];
                    if ($allFrames) {
                      try {
                        var frms = document.querySelectorAll('iframe');
                        for (var i = 0; i < frms.length; i++) {
                          try {
                            var cw = frms[i].contentWindow;
                            if (cw && cw.document) {
                              var subFn = cw.eval('(' + ${JSONObject.quote(funcSource)} + ')');
                              var subRes = subFn.apply(cw, __args);
                              if (subRes !== undefined && !(subRes && typeof subRes.then === 'function')) {
                                syncOut.push({ frameId: i + 1, result: subRes });
                              }
                            }
                          } catch (subErr) {}
                        }
                      } catch (frmErr) {}
                    }
                    return JSON.stringify(syncOut);
                  } catch (e) {
                    return JSON.stringify({ __bridgeErr: String(e && e.message ? e.message : e) });
                  }
                })();
            """.trimIndent()

            mainHandler.post {
                targetWebView.evaluateJavascript(wrappedScript) { rawReturn ->
                    val decoded = decodeEvaluateJsReturn(rawReturn)
                    if (decoded == "__ASYNC__") {
                        // Resolved asynchronously via TargetExecBridge.onExecResult
                        return@evaluateJavascript
                    }
                    if (decoded == null) {
                        val fallback = JSONArray().put(
                            JSONObject().apply {
                                put("frameId", 0)
                                put("result", JSONObject.NULL)
                            }
                        )
                        resolveBridgeCall(reqId, fallback.toString(), false)
                        return@evaluateJavascript
                    }
                    val maybeErr = runCatching { JSONObject(decoded) }.getOrNull()
                    if (maybeErr != null && maybeErr.has("__bridgeErr")) {
                        resolveBridgeCall(
                            reqId,
                            JSONObject().put("error", maybeErr.optString("__bridgeErr")).toString(),
                            true
                        )
                    } else {
                        resolveBridgeCall(reqId, decoded, false)
                    }
                }
            }
        }

        @JavascriptInterface
        fun cookiesGetAll(detailsJson: String): String {
            val details = runCatching { JSONObject(detailsJson) }.getOrDefault(JSONObject())
            val domainFilter = details.optString("domain").trim().lowercase()
            val cm = getCookieManager()
            val domainsToCheck = if (domainFilter.isNotBlank()) {
                listOf(domainFilter)
            } else {
                listOf("meta.ai", "meta.com", "auth.meta.com", "accountscenter.meta.com", "muse.ai", "facebook.com")
            }

            val arr = JSONArray()
            val seen = HashSet<String>()
            for (dom in domainsToCheck) {
                val cleanDom = dom.trimStart('.')
                val cookieStr = runCatching { cm.getCookie("https://$cleanDom/") }.getOrNull() ?: continue
                cookieStr.split(";").forEach { part ->
                    val eqIdx = part.indexOf('=')
                    if (eqIdx > 0) {
                        val name = part.substring(0, eqIdx).trim()
                        val value = part.substring(eqIdx + 1).trim()
                        val key = "$name|$cleanDom"
                        if (name.isNotEmpty() && seen.add(key)) {
                            arr.put(
                                JSONObject().apply {
                                    put("name", name)
                                    put("value", value)
                                    put("domain", cleanDom)
                                    put("path", "/")
                                    put("secure", true)
                                }
                            )
                        }
                    }
                }
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun cookiesRemove(reqId: String, detailsJson: String) {
            val details = runCatching { JSONObject(detailsJson) }.getOrDefault(JSONObject())
            val url = details.optString("url")
            val name = details.optString("name")
            mainHandler.post {
                val cm = getCookieManager()
                if (url.isNotBlank() && name.isNotBlank()) {
                    cm.setCookie(url, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/")
                    cm.flush()
                }
                val out = JSONObject().put("url", url).put("name", name)
                resolveBridgeCall(reqId, out.toString(), false)
            }
        }

        @JavascriptInterface
        fun clearBrowsingData(reqId: String, optionsJson: String) {
            mainHandler.post {
                val cm = getCookieManager()
                cm.removeAllCookies {
                    cm.flush()
                }
                runCatching { getWebStorage().deleteAllData() }
                targetWebView.clearCache(true)
                targetWebView.clearFormData()
                targetWebView.clearHistory()
                resolveBridgeCall(reqId, "{}", false)
            }
        }

        @JavascriptInterface
        fun downloadsSave(dataUrl: String, filename: String): Int {
            val res = VaultExporter.saveBase64DataUrl(context, dataUrl, filename)
            if (res.success) {
                onDownloadNotification("Saved $filename -> ${res.filePathLabel}")
                return 1
            } else {
                onDownloadNotification("XLSX export warning: ${res.error}")
                return 0
            }
        }

        @JavascriptInterface
        fun setMediaBlock(enabled: Boolean) {
            mediaBlockEnabled = enabled
        }

        @JavascriptInterface
        fun onRuntimeMessage(payloadJson: String) {
            val obj = runCatching { JSONObject(payloadJson) }.getOrNull() ?: return
            when (obj.optString("action").ifBlank { obj.optString("type") }) {
                "log" -> {
                    val msg = obj.optString("msg").ifBlank { obj.optString("message") }
                    val ts = obj.optString("timestamp")
                    val id = obj.optLong("id", System.currentTimeMillis())
                    val stateObj = obj.optJSONObject("state")
                    val prevStep = _uiState.value.currentStep
                    val stepNow = stateObj?.optString("currentStep") ?: prevStep
                    _uiState.update { st ->
                        val countNow = stateObj?.optInt("taskCount", st.taskCount) ?: st.taskCount
                        val runningNow = stateObj?.optBoolean("isRunning", st.isRunning) ?: st.isRunning
                        val newEntry = LogEntry(
                            id = id,
                            timestamp = ts.ifBlank { SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) },
                            message = msg,
                            step = stepNow,
                        )
                        val deduped = if (st.logs.any { it.id == id && id > 0 }) st.logs else (st.logs + newEntry).takeLast(120)
                        st.copy(
                            isRunning = runningNow,
                            taskCount = countNow,
                            currentStep = stepNow,
                            logs = deduped,
                        )
                    }
                    maybeInjectOnMuseStepTransition(prevStep, stepNow)
                }
                "stateUpdate" -> {
                    val stateObj = obj.optJSONObject("state") ?: return
                    val prevStep = _uiState.value.currentStep
                    val nextStep = stateObj.optString("currentStep", prevStep)
                    _uiState.update { st ->
                        st.copy(
                            isRunning = stateObj.optBoolean("isRunning", st.isRunning),
                            taskCount = stateObj.optInt("taskCount", st.taskCount),
                            currentStep = nextStep,
                        )
                    }
                    maybeInjectOnMuseStepTransition(prevStep, nextStep)
                }
                "step" -> {
                    val name = obj.optString("name")
                    if (name.isNotBlank()) {
                        val prevStep = _uiState.value.currentStep
                        _uiState.update { it.copy(currentStep = name) }
                        maybeInjectOnMuseStepTransition(prevStep, name)
                    }
                }
                "count" -> {
                    val v = obj.optInt("val", -1)
                    if (v >= 0) {
                        _uiState.update { it.copy(taskCount = v) }
                    }
                }
                "credentialsUpdated" -> {
                    onVaultChanged()
                }
            }
        }

        @JavascriptInterface
        fun onCommandResult(commandId: String, responseJson: String) {
            val obj = runCatching { JSONObject(responseJson) }.getOrNull() ?: return
            if (obj.has("ok") && !obj.optBoolean("ok", true)) {
                val err = obj.optString("error")
                if (err.isNotBlank()) {
                    appendLocalLog("Error: $err")
                }
            }
            val stateObj = obj.optJSONObject("state")
            if (stateObj != null) {
                _uiState.update { st ->
                    st.copy(
                        isRunning = stateObj.optBoolean("isRunning", st.isRunning),
                        taskCount = stateObj.optInt("taskCount", st.taskCount),
                        currentStep = stateObj.optString("currentStep", st.currentStep),
                    )
                }
            }
        }
    }

    private fun decodeEvaluateJsReturn(raw: String?): String? {
        if (raw == null || raw == "null" || raw == "undefined") return null
        return runCatching {
            val tok = JSONTokener(raw).nextValue()
            if (tok == null || tok == JSONObject.NULL) null else tok.toString()
        }.getOrDefault(raw)
    }
}
