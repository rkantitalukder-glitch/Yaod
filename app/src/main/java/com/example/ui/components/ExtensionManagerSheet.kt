package com.example.ui.components

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.data.ExtensionManager
import com.example.engine.ExtensionBackgroundHost
import com.example.engine.OkHttpBridgeClient
import com.example.model.InstalledExtension
import com.example.ui.theme.CardElevated
import com.example.ui.theme.DangerRed
import com.example.ui.theme.DeepBg
import com.example.ui.theme.GlassBorder
import com.example.ui.theme.GlassCardBg
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.NeonBlue
import com.example.ui.theme.NeonGreen
import com.example.ui.theme.SurfaceDark
import com.example.ui.theme.TerminalBg
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File

@Composable
fun ExtensionManagerDialog(
    extensions: List<InstalledExtension>,
    extensionManager: ExtensionManager,
    extensionBackgroundHost: ExtensionBackgroundHost,
    httpClient: OkHttpBridgeClient,
    onDismiss: () -> Unit,
    onPickExtensionFile: () -> Unit,
    onToggleExtension: (String, Boolean) -> Unit,
    onDeleteExtension: (String) -> Unit,
    onSaveStorageJson: (String, String) -> Unit,
    onReinjectAll: () -> Unit,
) {
    var editingExt by remember { mutableStateOf<InstalledExtension?>(null) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .heightIn(max = 640.dp),
            shape = RoundedCornerShape(20.dp),
            color = SurfaceDark,
            border = BorderStroke(1.dp, NeonBlue.copy(alpha = 0.5f)),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Extension,
                            contentDescription = null,
                            tint = NeonGreen,
                        )
                        Column {
                            Text(
                                text = "Manual Extensions (T1 + T2)",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary,
                            )
                            Text(
                                text = "Add Captcha Solver .zip / .crx / .js & configure manually",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary,
                            )
                        }
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("close_extensions_dialog"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Close",
                            tint = TextSecondary,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onPickExtensionFile,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("add_extension_button"),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = NeonGreen,
                            contentColor = Color(0xFF03140B),
                        ),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.import_extension),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    OutlinedButton(
                        onClick = onReinjectAll,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("reinject_extensions_button"),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, NeonBlue.copy(alpha = 0.6f)),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Re-inject into both tabs",
                            tint = NeonBlue,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                if (extensions.isEmpty()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = DeepBg,
                        border = BorderStroke(1.dp, GlassBorder),
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "No extensions installed yet",
                                style = MaterialTheme.typography.titleSmall,
                                color = TextPrimary,
                            )
                            Text(
                                text = "Tap 'Add Extension' to select your Captcha Solver (.zip, .crx, or .js). Once added, tap Settings on the extension to configure API keys/options — it automatically applies to both T1 and T2.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = TextSecondary,
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(extensions, key = { it.id }) { ext ->
                            ExtensionRowCard(
                                ext = ext,
                                onToggle = { onToggleExtension(ext.id, it) },
                                onOpenSettings = { editingExt = ext },
                                onDelete = { onDeleteExtension(ext.id) },
                            )
                        }
                    }
                }
            }
        }
    }

    editingExt?.let { targetExt ->
        val latestExt = extensions.firstOrNull { it.id == targetExt.id } ?: targetExt
        ExtensionSettingsDialog(
            extension = latestExt,
            extensionManager = extensionManager,
            extensionBackgroundHost = extensionBackgroundHost,
            httpClient = httpClient,
            onDismiss = { editingExt = null },
            onSaveJson = { updatedJson ->
                onSaveStorageJson(latestExt.id, updatedJson)
            },
        )
    }
}

@Composable
private fun ExtensionRowCard(
    ext: InstalledExtension,
    onToggle: (Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = GlassCardBg,
        border = BorderStroke(1.dp, if (ext.enabled) NeonGreen.copy(alpha = 0.45f) else GlassBorder),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = ext.name,
                            style = MaterialTheme.typography.titleSmall,
                            color = TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "v${ext.version}",
                            style = MaterialTheme.typography.labelSmall,
                            color = NeonBlue,
                        )
                    }
                    Text(
                        text = ext.description.ifBlank { "${ext.contentScripts.size} content script rule(s)" },
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Switch(
                    checked = ext.enabled,
                    onCheckedChange = onToggle,
                    modifier = Modifier.testTag("ext_toggle_${ext.id}"),
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color(0xFF03140B),
                        checkedTrackColor = NeonGreen,
                        uncheckedTrackColor = CardElevated,
                    ),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val bgBadge = if (ext.backgroundScripts.isNotEmpty() || !ext.backgroundPage.isNullOrBlank()) {
                    " • BG Worker"
                } else {
                    ""
                }
                Text(
                    text = "Muse AI (T1 & T2 + Iframes) • ${ext.contentScripts.sumOf { it.jsFiles.size }} script(s)$bgBadge",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (ext.enabled) NeonGreen else TextMuted,
                )

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = onOpenSettings,
                        modifier = Modifier
                            .height(40.dp)
                            .testTag("ext_settings_${ext.id}"),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, NeonBlue.copy(alpha = 0.5f)),
                        contentPadding = PaddingValues(horizontal = 10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "Extension settings",
                            tint = NeonBlue,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Settings",
                            style = MaterialTheme.typography.labelSmall,
                            color = NeonBlue,
                        )
                    }

                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier
                            .size(40.dp)
                            .testTag("ext_delete_${ext.id}"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = "Delete extension",
                            tint = DangerRed,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun ExtensionSettingsDialog(
    extension: InstalledExtension,
    extensionManager: ExtensionManager,
    extensionBackgroundHost: ExtensionBackgroundHost,
    httpClient: OkHttpBridgeClient,
    onDismiss: () -> Unit,
    onSaveJson: (String) -> Unit,
) {
    val context = LocalContext.current
    val htmlRelPath = remember(extension) {
        val opt = extension.optionsPath
        val pop = extension.popupPath
        when {
            !opt.isNullOrBlank() && File(extension.folderPath, opt).exists() -> opt
            !pop.isNullOrBlank() && File(extension.folderPath, pop).exists() -> pop
            else -> null
        }
    }

    var selectedTab by remember { mutableIntStateOf(if (htmlRelPath != null) 0 else 1) }
    var storageText by remember(extension.storageJson) {
        val pretty = runCatching { JSONObject(extension.storageJson).toString(2) }
            .getOrDefault(extension.storageJson)
        mutableStateOf(pretty)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .heightIn(min = 420.dp, max = 660.dp),
            shape = RoundedCornerShape(20.dp),
            color = SurfaceDark,
            border = BorderStroke(1.dp, NeonGreen.copy(alpha = 0.5f)),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${extension.name} Settings",
                            style = MaterialTheme.typography.titleMedium,
                            color = TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "Manual configuration syncs directly to T1 & T2",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Close settings",
                            tint = TextSecondary,
                        )
                    }
                }

                if (htmlRelPath != null) {
                    TabRow(
                        selectedTabIndex = selectedTab,
                        containerColor = DeepBg,
                        contentColor = NeonBlue,
                    ) {
                        Tab(
                            selected = selectedTab == 0,
                            onClick = { selectedTab = 0 },
                            text = { Text("Extension UI", style = MaterialTheme.typography.labelMedium) },
                        )
                        Tab(
                            selected = selectedTab == 1,
                            onClick = { selectedTab = 1 },
                            text = { Text("Storage JSON", style = MaterialTheme.typography.labelMedium) },
                        )
                    }
                }

                if (selectedTab == 0 && htmlRelPath != null) {
                    val settingsWebView = remember(extension.id, htmlRelPath) {
                        val mainHandler = Handler(Looper.getMainLooper())
                        val ioScope = CoroutineScope(Dispatchers.IO)
                        val baseUrl = "https://appassets.androidplatform.net/${extension.id}/"
                        val cleanPath = htmlRelPath.removePrefix("./").trimStart('/')
                        val targetHtmlUrl = "$baseUrl$cleanPath"

                        lateinit var wvRef: WebView

                        fun buildSettingsShimJs(): String {
                            val initialData = extensionManager.getExtensionStorage(extension.id)
                            val safeData = runCatching { JSONObject(initialData).toString() }.getOrDefault("{}")
                            val extIdQuoted = JSONObject.quote(extension.id)
                            val manifestJson = extensionManager.getManifestJsonString(extension)
                            val localesJson = extensionManager.getLocaleMessagesJson(extension)

                            return """
                                (function() {
                                  if (window.__metaSettingsBooted) return;
                                  window.__metaSettingsBooted = true;
                                  var __cache = $safeData;
                                  var __manifest = $manifestJson;
                                  var __locales = $localesJson;
                                  window.__settingsMsgPending = {};
                                  window.__settingsFetchPending = {};

                                  window.__resolveSettingsMsg = function(reqId, respJson) {
                                    var p = window.__settingsMsgPending[reqId];
                                    if (!p) return;
                                    delete window.__settingsMsgPending[reqId];
                                    var parsed = {};
                                    try { parsed = respJson ? JSON.parse(respJson) : {}; } catch (e) {}
                                    if (typeof p.cb === 'function') { try { p.cb(parsed); } catch (e) {} }
                                    p.resolve(parsed);
                                  };

                                  window.__resolveSettingsFetch = function(reqId, respJson, isErr) {
                                    var p = window.__settingsFetchPending[reqId];
                                    if (!p) return;
                                    delete window.__settingsFetchPending[reqId];
                                    if (isErr) { p.reject(new Error('Fetch error')); return; }
                                    try {
                                      var data = JSON.parse(respJson);
                                      var binStr = atob(data.bodyBase64 || '');
                                      var bytes = new Uint8Array(binStr.length);
                                      for (var i = 0; i < binStr.length; i++) bytes[i] = binStr.charCodeAt(i);
                                      p.resolve(new Response(bytes, {
                                        status: data.status || 200,
                                        statusText: data.statusText || 'OK',
                                        headers: new Headers(data.headers || {})
                                      }));
                                    } catch (e) { p.reject(e); }
                                  };

                                  var _natFetch = window.fetch.bind(window);
                                  window.fetch = function(input, init) {
                                    var url = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                                    if (!url.startsWith('http://') && !url.startsWith('https://')) return _natFetch(input, init);
                                    if (url.startsWith('https://appassets.androidplatform.net/')) return _natFetch(input, init);
                                    init = init || {};
                                    var method = (init.method || 'GET').toUpperCase();
                                    var hdrs = init.headers ? Object.assign({}, init.headers) : {};
                                    var bodyStr = init.body ? String(init.body) : '';
                                    return new Promise(function(resolve, reject) {
                                      var reqId = 'sf_' + Date.now() + '_' + Math.random().toString(36).slice(2, 7);
                                      window.__settingsFetchPending[reqId] = { resolve: resolve, reject: reject };
                                      window.__ExtSettingsBridge.httpFetch(reqId, url, method, JSON.stringify(hdrs), bodyStr);
                                    });
                                  };

                                  var __mkArea = function() {
                                    return {
                                      get: function(keys, cb) {
                                        try { __cache = JSON.parse(window.__ExtSettingsBridge.storageGet($extIdQuoted) || '{}'); } catch (e) {}
                                        var out = {};
                                        if (!keys) out = Object.assign({}, __cache);
                                        else if (Array.isArray(keys)) keys.forEach(function(k) { if (k in __cache) out[k] = __cache[k]; });
                                        else if (typeof keys === 'string') { if (keys in __cache) out[keys] = __cache[keys]; }
                                        else if (typeof keys === 'object') {
                                          Object.keys(keys).forEach(function(k) { out[k] = (k in __cache) ? __cache[k] : keys[k]; });
                                        }
                                        if (typeof cb === 'function') { try { cb(out); } catch (e) {} }
                                        return Promise.resolve(out);
                                      },
                                      set: function(items, cb) {
                                        try { __cache = JSON.parse(window.__ExtSettingsBridge.storageSet($extIdQuoted, JSON.stringify(items || {})) || '{}'); } catch (e) {}
                                        if (typeof cb === 'function') { try { cb(); } catch (e) {} }
                                        return Promise.resolve();
                                      },
                                      remove: function(keys, cb) {
                                        try { __cache = JSON.parse(window.__ExtSettingsBridge.storageRemove($extIdQuoted, JSON.stringify(keys)) || '{}'); } catch (e) {}
                                        if (typeof cb === 'function') { try { cb(); } catch (e) {} }
                                        return Promise.resolve();
                                      }
                                    };
                                  };
                                  var __area = __mkArea();
                                  window.chrome = {
                                    storage: { local: __area, sync: __area, session: __area, onChanged: { addListener: function() {} } },
                                    runtime: {
                                      id: $extIdQuoted,
                                      lastError: null,
                                      getManifest: function() { return __manifest; },
                                      getURL: function(p) { return ${JSONObject.quote(baseUrl)} + String(p || '').replace(/^\.\//, '').replace(/^\/+/, ''); },
                                      sendMessage: function(extOrMsg, msgOrCb, maybeCb) {
                                        var msg = extOrMsg;
                                        var cb = typeof msgOrCb === 'function' ? msgOrCb : maybeCb;
                                        if (typeof extOrMsg === 'string' && msgOrCb !== undefined && typeof msgOrCb !== 'function') msg = msgOrCb;
                                        return new Promise(function(resolve) {
                                          var reqId = 'smsg_' + Date.now() + '_' + Math.random().toString(36).slice(2, 7);
                                          window.__settingsMsgPending[reqId] = { cb: cb, resolve: resolve };
                                          window.__ExtSettingsBridge.sendRuntimeMessage($extIdQuoted, reqId, JSON.stringify(msg || {}));
                                        });
                                      },
                                      onMessage: { addListener: function() {} }
                                    },
                                    i18n: {
                                      getMessage: function(k) { return (__locales[k] && __locales[k].message) || ''; },
                                      getUILanguage: function() { return navigator.language || 'en'; }
                                    },
                                    tabs: {
                                      query: function(q, cb) { var t = [{ id: 1, active: true }]; if (cb) cb(t); return Promise.resolve(t); },
                                      sendMessage: function(id, m, cb) { if (cb) cb({}); return Promise.resolve({}); }
                                    },
                                    extension: { getURL: function(p) { return window.chrome.runtime.getURL(p); } }
                                  };
                                })();
                            """.trimIndent()
                        }

                        wvRef = WebView(context).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.setSupportZoom(false)
                            settings.builtInZoomControls = false

                            val bridge = object {
                                @JavascriptInterface
                                fun storageGet(extId: String): String {
                                    return extensionManager.getExtensionStorage(extId)
                                }

                                @JavascriptInterface
                                fun storageSet(extId: String, itemsJson: String): String {
                                    val merged = extensionManager.mergeExtensionStorage(extId, itemsJson)
                                    extensionBackgroundHost.notifyStorageChanged(extId, itemsJson)
                                    storageText = runCatching { JSONObject(merged).toString(2) }.getOrDefault(merged)
                                    return merged
                                }

                                @JavascriptInterface
                                fun storageRemove(extId: String, keysJson: String): String {
                                    val updated = extensionManager.removeExtensionStorageKeys(extId, keysJson)
                                    storageText = runCatching { JSONObject(updated).toString(2) }.getOrDefault(updated)
                                    return updated
                                }

                                @JavascriptInterface
                                fun sendRuntimeMessage(extId: String, reqId: String, msgJson: String) {
                                    extensionBackgroundHost.dispatchRuntimeMessage(
                                        extId = extId,
                                        tabIndex = 1,
                                        frameId = 0,
                                        reqId = reqId,
                                        msgJson = msgJson,
                                        senderUrl = targetHtmlUrl,
                                        directCallback = { respJson ->
                                            val js = "if (typeof window.__resolveSettingsMsg === 'function') { " +
                                                "window.__resolveSettingsMsg(${JSONObject.quote(reqId)}, ${JSONObject.quote(respJson)}); }"
                                            mainHandler.post { wvRef.evaluateJavascript(js, null) }
                                        }
                                    )
                                }

                                @JavascriptInterface
                                fun httpFetch(reqId: String, url: String, method: String, headersJson: String, body: String) {
                                    ioScope.launch {
                                        try {
                                            val res = httpClient.executeFetch(url, method, headersJson, body)
                                            val js = "if (typeof window.__resolveSettingsFetch === 'function') { " +
                                                "window.__resolveSettingsFetch(${JSONObject.quote(reqId)}, ${JSONObject.quote(res.toString())}, false); }"
                                            mainHandler.post { wvRef.evaluateJavascript(js, null) }
                                        } catch (e: Exception) {
                                            val js = "if (typeof window.__resolveSettingsFetch === 'function') { " +
                                                "window.__resolveSettingsFetch(${JSONObject.quote(reqId)}, '{}', true); }"
                                            mainHandler.post { wvRef.evaluateJavascript(js, null) }
                                        }
                                    }
                                }
                            }
                            addJavascriptInterface(bridge, "__ExtSettingsBridge")

                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): WebResourceResponse? {
                                    val reqUrl = request?.url?.toString() ?: return null
                                    if (reqUrl.startsWith("https://appassets.androidplatform.net/ext_")) {
                                        val resp = extensionManager.interceptExtensionAssetRequest(reqUrl) ?: return null
                                        if (resp.mimeType.contains("html", ignoreCase = true)) {
                                            val htmlText = resp.data.bufferedReader().use { it.readText() }
                                            val safeShim = buildSettingsShimJs()
                                                .replace(Regex("</script", RegexOption.IGNORE_CASE), "<\\/script")
                                            val scriptTag = "<script>\n$safeShim\n</script>"
                                            val headRegex = Regex("<head(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)
                                            val headMatch = headRegex.find(htmlText)
                                            val modified = if (headMatch != null) {
                                                val p = headMatch.range.last + 1
                                                htmlText.substring(0, p) + scriptTag + htmlText.substring(p)
                                            } else {
                                                scriptTag + htmlText
                                            }
                                            return WebResourceResponse(
                                                "text/html",
                                                "utf-8",
                                                resp.statusCode,
                                                resp.reasonPhrase,
                                                resp.responseHeaders,
                                                ByteArrayInputStream(modified.toByteArray(Charsets.UTF_8)),
                                            )
                                        }
                                        return resp
                                    }
                                    return null
                                }
                            }

                            loadUrl(targetHtmlUrl)
                        }
                        wvRef
                    }

                    DisposableEffect(settingsWebView) {
                        onDispose {
                            settingsWebView.stopLoading()
                            settingsWebView.destroy()
                        }
                    }

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(360.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = DeepBg,
                        border = BorderStroke(1.dp, GlassBorder),
                    ) {
                        AndroidView(
                            factory = { settingsWebView },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    Button(
                        onClick = {
                            onSaveJson(storageText)
                            onDismiss()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = NeonGreen,
                            contentColor = Color(0xFF03140B),
                        ),
                    ) {
                        Icon(imageVector = Icons.Rounded.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Apply Settings to T1 & T2", style = MaterialTheme.typography.labelLarge)
                    }
                } else {
                    Text(
                        text = "Edit extension chrome.storage JSON manually (e.g. {\"apiKey\": \"...\", \"enabled\": true}):",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                    )

                    OutlinedTextField(
                        value = storageText,
                        onValueChange = { storageText = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp)
                            .testTag("extension_storage_json_input"),
                        textStyle = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = JetBrainsMonoFontFamily,
                            color = NeonGreen,
                        ),
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = NeonGreen,
                            unfocusedBorderColor = GlassBorder,
                            focusedContainerColor = TerminalBg,
                            unfocusedContainerColor = TerminalBg,
                        ),
                    )

                    Button(
                        onClick = {
                            onSaveJson(storageText)
                            onDismiss()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("save_extension_settings_button"),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = NeonGreen,
                            contentColor = Color(0xFF03140B),
                        ),
                    ) {
                        Icon(imageVector = Icons.Rounded.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Save & Inject to T1 + T2", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}
