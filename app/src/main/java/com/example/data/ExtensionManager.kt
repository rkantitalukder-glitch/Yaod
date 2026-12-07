package com.example.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.WebResourceResponse
import com.example.model.ExtensionContentScript
import com.example.model.InstalledExtension
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Manages manually added browser extensions (.zip / .crx / .js userscripts) such as
 * Captcha Solvers, persisting their files, manifest content_scripts, background scripts,
 * locales, and per-extension chrome.storage settings so they run on both T1 and T2 WebViews
 * (including cross-origin captcha iframes and background service workers).
 */
class ExtensionManager(private val context: Context) {
    private val prefs =
        context.applicationContext.getSharedPreferences("meta_auto_extensions", Context.MODE_PRIVATE)
    private val extensionsRoot = File(context.filesDir, "extensions").apply { mkdirs() }
    private val lock = Any()

    fun listExtensions(): List<InstalledExtension> {
        synchronized(lock) {
            val raw = prefs.getString("installed_extensions", null) ?: return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val csArr = o.optJSONArray("contentScripts") ?: JSONArray()
                        val scripts = buildList {
                            for (j in 0 until csArr.length()) {
                                val cs = csArr.optJSONObject(j) ?: continue
                                add(
                                    ExtensionContentScript(
                                        matches = cs.optJSONArray("matches").toStringList(),
                                        jsFiles = cs.optJSONArray("jsFiles").toStringList(),
                                        cssFiles = cs.optJSONArray("cssFiles").toStringList(),
                                        runAt = cs.optString("runAt", "document_idle"),
                                        allFrames = cs.optBoolean("allFrames", false),
                                    )
                                )
                            }
                        }
                        add(
                            InstalledExtension(
                                id = o.optString("id"),
                                name = o.optString("name"),
                                version = o.optString("version", "1.0"),
                                description = o.optString("description", ""),
                                enabled = o.optBoolean("enabled", true),
                                folderPath = o.optString("folderPath"),
                                popupPath = o.optString("popupPath").takeIf { it.isNotBlank() },
                                optionsPath = o.optString("optionsPath").takeIf { it.isNotBlank() },
                                contentScripts = scripts,
                                backgroundScripts = o.optJSONArray("backgroundScripts").toStringList(),
                                backgroundPage = o.optString("backgroundPage").takeIf { it.isNotBlank() },
                                backgroundIsModule = o.optBoolean("backgroundIsModule", false),
                                webAccessibleResources = o.optJSONArray("webAccessibleResources").toStringList(),
                                defaultLocale = o.optString("defaultLocale").takeIf { it.isNotBlank() },
                                storageJson = o.optString("storageJson", "{}"),
                            )
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }
    }

    private fun saveExtensions(list: List<InstalledExtension>) {
        val arr = JSONArray()
        for (ext in list) {
            val csArr = JSONArray()
            for (cs in ext.contentScripts) {
                csArr.put(
                    JSONObject().apply {
                        put("matches", JSONArray(cs.matches))
                        put("jsFiles", JSONArray(cs.jsFiles))
                        put("cssFiles", JSONArray(cs.cssFiles))
                        put("runAt", cs.runAt)
                        put("allFrames", cs.allFrames)
                    }
                )
            }
            arr.put(
                JSONObject().apply {
                    put("id", ext.id)
                    put("name", ext.name)
                    put("version", ext.version)
                    put("description", ext.description)
                    put("enabled", ext.enabled)
                    put("folderPath", ext.folderPath)
                    put("popupPath", ext.popupPath ?: "")
                    put("optionsPath", ext.optionsPath ?: "")
                    put("contentScripts", csArr)
                    put("backgroundScripts", JSONArray(ext.backgroundScripts))
                    put("backgroundPage", ext.backgroundPage ?: "")
                    put("backgroundIsModule", ext.backgroundIsModule)
                    put("webAccessibleResources", JSONArray(ext.webAccessibleResources))
                    put("defaultLocale", ext.defaultLocale ?: "")
                    put("storageJson", ext.storageJson)
                }
            )
        }
        prefs.edit().putString("installed_extensions", arr.toString()).apply()
    }

    fun importFromUri(uri: Uri): Result<InstalledExtension> = runCatching {
        val displayName = resolveFileName(uri) ?: "captcha_extension"
        val extId = "ext_${UUID.randomUUID().toString().take(8)}"
        val targetDir = File(extensionsRoot, extId).apply { mkdirs() }

        val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: error("Cannot read selected file")

        val lowerName = displayName.lowercase()
        val extension = if (
            lowerName.endsWith(".js") ||
            (!isZipOrCrx(rawBytes) && !lowerName.endsWith(".zip") && !lowerName.endsWith(".crx"))
        ) {
            val scriptName = if (lowerName.endsWith(".js")) displayName else "$displayName.js"
            File(targetDir, scriptName).writeBytes(rawBytes)
            InstalledExtension(
                id = extId,
                name = displayName.removeSuffix(".js").ifBlank { "Custom Captcha Script" },
                version = "1.0",
                description = "Manual JS Captcha Solver / Userscript",
                enabled = true,
                folderPath = targetDir.absolutePath,
                contentScripts = listOf(
                    ExtensionContentScript(
                        matches = listOf("<all_urls>"),
                        jsFiles = listOf(scriptName),
                        cssFiles = emptyList(),
                        runAt = "document_idle",
                        allFrames = true,
                    )
                ),
            )
        } else {
            val zipStream = openZipStream(rawBytes)
            extractZipSafely(zipStream, targetDir)
            val manifestFile = findManifestFile(targetDir)
            val baseRoot = manifestFile?.parentFile ?: targetDir
            if (manifestFile != null && manifestFile.exists()) {
                parseManifestExtension(extId, displayName, baseRoot, manifestFile.readText())
            } else {
                val jsFiles = baseRoot.walkTopDown()
                    .filter { it.isFile && it.extension.equals("js", ignoreCase = true) }
                    .map { it.relativeTo(baseRoot).path.replace('\\', '/') }
                    .toList()
                val htmlFiles = baseRoot.walkTopDown()
                    .filter { it.isFile && it.extension.equals("html", ignoreCase = true) }
                    .map { it.relativeTo(baseRoot).path.replace('\\', '/') }
                    .toList()
                InstalledExtension(
                    id = extId,
                    name = displayName.removeSuffix(".zip").removeSuffix(".crx"),
                    version = "1.0",
                    description = "Imported Extension Package (${jsFiles.size} script(s))",
                    enabled = true,
                    folderPath = baseRoot.absolutePath,
                    popupPath = htmlFiles.firstOrNull { it.contains("popup", true) } ?: htmlFiles.firstOrNull(),
                    optionsPath = htmlFiles.firstOrNull { it.contains("option", true) },
                    contentScripts = if (jsFiles.isNotEmpty()) {
                        listOf(
                            ExtensionContentScript(
                                matches = listOf("<all_urls>"),
                                jsFiles = jsFiles,
                                cssFiles = emptyList(),
                                runAt = "document_idle",
                                allFrames = true,
                            )
                        )
                    } else {
                        emptyList()
                    },
                )
            }
        }

        synchronized(lock) {
            val current = listExtensions().toMutableList()
            current.add(extension)
            saveExtensions(current)
        }
        extension
    }

    fun setExtensionEnabled(id: String, enabled: Boolean): List<InstalledExtension> {
        synchronized(lock) {
            val updated = listExtensions().map {
                if (it.id == id) it.copy(enabled = enabled) else it
            }
            saveExtensions(updated)
            return updated
        }
    }

    fun deleteExtension(id: String): List<InstalledExtension> {
        synchronized(lock) {
            val current = listExtensions()
            val target = current.firstOrNull { it.id == id }
            if (target != null) {
                runCatching {
                    val folder = File(target.folderPath)
                    val parentExtDir = generateSequence(folder) { it.parentFile }
                        .firstOrNull { it.parentFile?.absolutePath == extensionsRoot.absolutePath }
                    (parentExtDir ?: folder).deleteRecursively()
                }
            }
            val updated = current.filterNot { it.id == id }
            saveExtensions(updated)
            return updated
        }
    }

    fun getExtensionStorage(id: String): String {
        synchronized(lock) {
            return listExtensions().firstOrNull { it.id == id }?.storageJson ?: "{}"
        }
    }

    fun updateExtensionStorage(id: String, newStorageJson: String): List<InstalledExtension> {
        synchronized(lock) {
            val validJson = runCatching { JSONObject(newStorageJson).toString() }.getOrDefault("{}")
            val updated = listExtensions().map {
                if (it.id == id) it.copy(storageJson = validJson) else it
            }
            saveExtensions(updated)
            return updated
        }
    }

    fun mergeExtensionStorage(id: String, itemsJson: String): String {
        synchronized(lock) {
            val currentObj = runCatching { JSONObject(getExtensionStorage(id)) }.getOrDefault(JSONObject())
            val incoming = runCatching { JSONObject(itemsJson) }.getOrDefault(JSONObject())
            val keys = incoming.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                currentObj.put(k, incoming.get(k))
            }
            val merged = currentObj.toString()
            updateExtensionStorage(id, merged)
            return merged
        }
    }

    fun removeExtensionStorageKeys(id: String, keysJson: String): String {
        synchronized(lock) {
            val currentObj = runCatching { JSONObject(getExtensionStorage(id)) }.getOrDefault(JSONObject())
            val trimmed = keysJson.trim()
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                for (i in 0 until arr.length()) {
                    currentObj.remove(arr.optString(i))
                }
            } else {
                currentObj.remove(trimmed.removeSurrounding("\""))
            }
            val updatedJson = currentObj.toString()
            updateExtensionStorage(id, updatedJson)
            return updatedJson
        }
    }

    fun getManifestJsonString(ext: InstalledExtension): String {
        val manifestFile = File(ext.folderPath, "manifest.json")
        if (manifestFile.exists() && manifestFile.isFile) {
            return runCatching { JSONObject(manifestFile.readText()).toString() }
                .getOrElse { fallbackManifestJson(ext) }
        }
        return fallbackManifestJson(ext)
    }

    private fun fallbackManifestJson(ext: InstalledExtension): String {
        return JSONObject().apply {
            put("manifest_version", 3)
            put("name", ext.name)
            put("version", ext.version)
            put("description", ext.description)
        }.toString()
    }

    fun getLocaleMessagesJson(ext: InstalledExtension): String {
        val baseDir = File(ext.folderPath)
        val candidates = listOfNotNull(ext.defaultLocale, "en", "en_US", "en_GB")
        for (loc in candidates) {
            val msgFile = File(baseDir, "_locales/$loc/messages.json")
            if (msgFile.exists() && msgFile.isFile) {
                val parsed = runCatching { JSONObject(msgFile.readText()).toString() }.getOrNull()
                if (parsed != null) return parsed
            }
        }
        return "{}"
    }

    /**
     * Intercepts https://appassets.androidplatform.net/ext_<id>/<relPath> requests so
     * chrome.runtime.getURL(...) and background/popup scripts work from any frame.
     */
    fun interceptExtensionAssetRequest(url: String): WebResourceResponse? {
        val prefix = "https://appassets.androidplatform.net/ext_"
        if (!url.startsWith(prefix)) return null
        val rest = url.removePrefix(prefix)
        val slashIdx = rest.indexOf('/')
        if (slashIdx <= 0) return null
        val extId = "ext_" + rest.substring(0, slashIdx)
        val relPath = rest.substring(slashIdx + 1).substringBefore('?').substringBefore('#')
        val ext = listExtensions().firstOrNull { it.id == extId } ?: return null

        if (relPath == "__bg_runner.html") {
            val html = buildBackgroundRunnerHtml(ext)
            val headers = mapOf(
                "Access-Control-Allow-Origin" to "*",
                "Cache-Control" to "no-store",
            )
            return WebResourceResponse("text/html", "utf-8", 200, "OK", headers, ByteArrayInputStream(html.toByteArray()))
        }

        val baseDir = File(ext.folderPath)
        val targetFile = File(baseDir, relPath)
        val canonicalBase = runCatching { baseDir.canonicalPath }.getOrNull() ?: return null
        val canonicalTarget = runCatching { targetFile.canonicalPath }.getOrNull() ?: return null
        if (!canonicalTarget.startsWith(canonicalBase + File.separator) || !targetFile.exists() || !targetFile.isFile) {
            return null
        }

        val mime = guessMimeType(relPath)
        val headers = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, OPTIONS",
        )
        val encoding = if (mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json") || mime.contains("xml")) {
            "utf-8"
        } else {
            null
        }
        return WebResourceResponse(mime, encoding, 200, "OK", headers, FileInputStream(targetFile))
    }

    fun hasEnabledExtensions(): Boolean = listExtensions().any { it.enabled }

    fun matchesContentScriptRule(
        extId: String,
        ruleIndex: Int,
        url: String,
        isTopFrame: Boolean,
    ): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        val ext = listExtensions().firstOrNull { it.id == extId && it.enabled } ?: return false
        val cs = ext.contentScripts.getOrNull(ruleIndex) ?: return false
        if (!isTopFrame && !cs.allFrames && !isKnownCaptchaFrameUrl(url)) return false
        return cs.matches.any { pattern -> matchesUrlPattern(url, pattern) }
    }

    /**
     * Builds Chromium native addDocumentStartJavaScript payloads for each enabled extension's
     * content_scripts rules. Executes inside both top frames and cross-origin iframes (reCAPTCHA,
     * hCaptcha, Turnstile) without touching network requests or hitting eval() CSP blocks.
     */
    fun buildDocumentStartScripts(tabIndex: Int): List<Pair<String, String>> {
        val enabled = listExtensions().filter { it.enabled }
        if (enabled.isEmpty()) return emptyList()

        val out = mutableListOf<Pair<String, String>>()
        for (ext in enabled) {
            val baseDir = File(ext.folderPath)
            if (!baseDir.exists()) continue

            ext.contentScripts.forEachIndexed { ruleIndex, cs ->
                val shim = buildExtensionChromeShimJs(ext, tabIndex, "(window.top === window ? 0 : 1)")
                val bodySb = StringBuilder()
                for (cssRel in cs.cssFiles) {
                    val cleanRel = normalizeRelPath(cssRel)
                    val cssFile = File(baseDir, cleanRel)
                    if (cssFile.exists() && cssFile.isFile) {
                        val cssText = cssFile.readText()
                        bodySb.append(
                            """
                            try {
                              var __injectCss = function() {
                                var st = document.createElement('style');
                                st.textContent = ${JSONObject.quote(cssText)};
                                (document.head || document.documentElement).appendChild(st);
                              };
                              if (document.head || document.documentElement) { __injectCss(); }
                              else { document.addEventListener('DOMContentLoaded', __injectCss, { once: true }); }
                            } catch (e) {}
                            """.trimIndent()
                        ).append("\n")
                    }
                }
                for (jsRel in cs.jsFiles) {
                    val cleanRel = normalizeRelPath(jsRel)
                    val jsFile = File(baseDir, cleanRel)
                    if (jsFile.exists() && jsFile.isFile) {
                        val jsText = jsFile.readText()
                        bodySb.append("try {\n").append(jsText).append(
                            "\n} catch (e) { if (window.__AndroidExtBridge) { try { window.__AndroidExtBridge.logExt(${JSONObject.quote(ext.name)}, 'Error in $cleanRel: ' + (e && e.message ? e.message : e)); } catch (_) {} } }\n"
                        )
                    }
                }

                val stageName = when (cs.runAt) {
                    "document_start" -> "document_start"
                    "document_end" -> "document_end"
                    else -> "document_idle"
                }

                val executeBlock = """
                    var __runRule = function() {
                      var __ruleFlag = '__ext_rule_${ext.id}_${ruleIndex}';
                      if (window[__ruleFlag]) return;
                      window[__ruleFlag] = true;
                      window['__ext_injected_${ext.id}_${stageName}'] = true;
                      $shim
                      var chrome = __extChromeInstance;
                      $bodySb
                    };
                """.trimIndent()

                val scheduler = when (cs.runAt) {
                    "document_start" -> "__runRule();"
                    "document_end" -> """
                        if (document.readyState === 'loading') {
                          document.addEventListener('DOMContentLoaded', __runRule, { once: true });
                        } else {
                          __runRule();
                        }
                    """.trimIndent()
                    else -> """
                        var __scheduleIdle = function() { setTimeout(__runRule, 30); };
                        if (document.readyState === 'complete') {
                          __scheduleIdle();
                        } else {
                          window.addEventListener('load', __scheduleIdle, { once: true });
                          if (document.readyState === 'loading') {
                            document.addEventListener('DOMContentLoaded', function() { setTimeout(__runRule, 350); }, { once: true });
                          } else {
                            setTimeout(__runRule, 350);
                          }
                        }
                    """.trimIndent()
                }

                val fullScript = """
                    (function() {
                      try {
                        if (!window.__AndroidExtBridge) return;
                        var __u = String(location.href || '');
                        if (!__u.startsWith('http://') && !__u.startsWith('https://')) return;
                        if (!window.__AndroidExtBridge.shouldInjectFrame(__u)) return;
                        var __isTop = (window.top === window);
                        if (!window.__AndroidExtBridge.matchesRule(${JSONObject.quote(ext.id)}, $ruleIndex, __u, __isTop)) return;
                        $executeBlock
                        $scheduler
                      } catch (e) {}
                    })();
                """.trimIndent()

                out.add(ext.name to fullScript)
            }
        }
        return out
    }

    /**
     * Builds self-contained JS bundles for main-frame injection on [url] at [runAtStage].
     */
    fun buildInjectionPayloadsForUrl(url: String, runAtStage: String, tabIndex: Int = 1): List<Pair<String, String>> {
        if (url.isBlank() || url == "about:blank") return emptyList()
        if (!url.startsWith("http://") && !url.startsWith("https://")) return emptyList()
        val enabled = listExtensions().filter { it.enabled }
        if (enabled.isEmpty()) return emptyList()

        val payloads = mutableListOf<Pair<String, String>>()
        for (ext in enabled) {
            val baseDir = File(ext.folderPath)
            if (!baseDir.exists()) continue

            val matchingScripts = ext.contentScripts.filter { cs ->
                val stageMatch = when (runAtStage) {
                    "document_start" -> cs.runAt == "document_start"
                    "document_end" -> cs.runAt == "document_end"
                    else -> cs.runAt != "document_start" && cs.runAt != "document_end"
                }
                stageMatch && cs.matches.any { pattern -> matchesUrlPattern(url, pattern) }
            }

            if (matchingScripts.isEmpty()) continue
            val bundle = buildContentScriptBundle(ext, baseDir, matchingScripts, runAtStage, tabIndex, frameId = 0)
            if (bundle.isNotBlank()) {
                payloads.add(ext.name to bundle)
            }
        }
        return payloads
    }

    /**
     * Builds combined JS injected into matching cross-origin <iframe> HTML documents (reCAPTCHA, hCaptcha, Turnstile).
     */
    fun buildIframeScriptBundleForUrl(url: String, tabIndex: Int): String? {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null
        val enabled = listExtensions().filter { it.enabled }
        if (enabled.isEmpty()) return null

        val sb = StringBuilder()
        var matchedAny = false
        val frameId = (url.hashCode() and 0x7FFFFFFF).coerceAtLeast(1)

        for (ext in enabled) {
            val baseDir = File(ext.folderPath)
            if (!baseDir.exists()) continue

            val matchingScripts = ext.contentScripts.filter { cs ->
                (cs.allFrames || isKnownCaptchaFrameUrl(url)) &&
                    cs.matches.any { pattern -> matchesUrlPattern(url, pattern) }
            }
            if (matchingScripts.isEmpty()) continue

            // Sort document_start -> document_end -> document_idle
            val ordered = matchingScripts.sortedBy {
                when (it.runAt) {
                    "document_start" -> 0
                    "document_end" -> 1
                    else -> 2
                }
            }
            val startScripts = ordered.filter { it.runAt == "document_start" }
            val laterScripts = ordered.filter { it.runAt != "document_start" }

            if (startScripts.isNotEmpty()) {
                sb.append(buildContentScriptBundle(ext, baseDir, startScripts, "iframe_start", tabIndex, frameId))
                sb.append("\n")
                matchedAny = true
            }
            if (laterScripts.isNotEmpty()) {
                val laterBundle = buildContentScriptBundle(ext, baseDir, laterScripts, "iframe_idle", tabIndex, frameId)
                sb.append(
                    """
                    (function() {
                      var __runLater = function() {
                        $laterBundle
                      };
                      if (document.readyState === 'loading') {
                        document.addEventListener('DOMContentLoaded', function() { setTimeout(__runLater, 30); }, { once: true });
                      } else {
                        setTimeout(__runLater, 20);
                      }
                    })();
                    """.trimIndent()
                ).append("\n")
                matchedAny = true
            }
        }

        if (!matchedAny) return null
        // Escape </script inside inline HTML <script> tag so HTML parser never truncates the bundle
        return sb.toString().replace(Regex("</script", RegexOption.IGNORE_CASE), "<\\/script")
    }

    private fun buildContentScriptBundle(
        ext: InstalledExtension,
        baseDir: File,
        scripts: List<ExtensionContentScript>,
        stageTag: String,
        tabIndex: Int,
        frameId: Int,
    ): String {
        val sb = StringBuilder()
        sb.append("(function() {\n")
        sb.append("  var __extFlag = '__ext_injected_${ext.id}_$stageTag';\n")
        sb.append("  if (window[__extFlag]) return;\n")
        sb.append("  window[__extFlag] = true;\n")
        sb.append(buildExtensionChromeShimJs(ext, tabIndex, frameId.toString()))
        sb.append("  var chrome = __extChromeInstance;\n")

        for (cs in scripts) {
            for (cssRel in cs.cssFiles) {
                val cleanRel = normalizeRelPath(cssRel)
                val cssFile = File(baseDir, cleanRel)
                if (cssFile.exists() && cssFile.isFile) {
                    val cssText = cssFile.readText()
                    sb.append(
                        """
                        try {
                          var __injectCss = function() {
                            var st = document.createElement('style');
                            st.textContent = ${JSONObject.quote(cssText)};
                            (document.head || document.documentElement).appendChild(st);
                          };
                          if (document.head || document.documentElement) { __injectCss(); }
                          else { document.addEventListener('DOMContentLoaded', __injectCss, { once: true }); }
                        } catch (e) {}
                        """.trimIndent()
                    ).append("\n")
                }
            }
            for (jsRel in cs.jsFiles) {
                val cleanRel = normalizeRelPath(jsRel)
                val jsFile = File(baseDir, cleanRel)
                if (jsFile.exists() && jsFile.isFile) {
                    val jsText = jsFile.readText()
                    sb.append("try {\n").append(jsText).append(
                        "\n} catch (e) { if (window.__AndroidExtBridge) { try { window.__AndroidExtBridge.logExt(${JSONObject.quote(ext.name)}, 'Script error in $cleanRel: ' + (e && e.message ? e.message : e)); } catch (_) {} } console.warn('[Ext:${ext.name}]', e); }\n"
                    )
                }
            }
        }
        sb.append("})();")
        return sb.toString()
    }

    private fun buildExtensionChromeShimJs(ext: InstalledExtension, tabIndex: Int, frameIdExpr: String): String {
        val safeStorage = runCatching { JSONObject(ext.storageJson).toString() }.getOrDefault("{}")
        val extIdQuoted = JSONObject.quote(ext.id)
        val extNameQuoted = JSONObject.quote(ext.name)
        val manifestQuoted = getManifestJsonString(ext)
        val localesQuoted = getLocaleMessagesJson(ext)
        val baseUrl = "https://appassets.androidplatform.net/${ext.id}/"

        return """
            var __extStorageData = $safeStorage;
            var __extManifestObj = $manifestQuoted;
            var __extLocalesObj = $localesQuoted;
            window.__metaExtPendingReplies = window.__metaExtPendingReplies || {};
            window.__metaExtOnMessageMap = window.__metaExtOnMessageMap || {};
            window.__metaExtStorageListeners = window.__metaExtStorageListeners || [];

            if (!window.__metaExtListenerInstalled) {
              window.__metaExtListenerInstalled = true;
              window.__metaExtDeliverReply = function(reqId, respJson) {
                var entry = window.__metaExtPendingReplies[reqId];
                if (entry) {
                  delete window.__metaExtPendingReplies[reqId];
                  var parsed = {};
                  try { parsed = respJson ? JSON.parse(respJson) : {}; } catch (e) { parsed = respJson; }
                  if (typeof entry.cb === 'function') { try { entry.cb(parsed); } catch (e) {} }
                  entry.resolve(parsed);
                }
              };
              window.__metaExtDispatchRuntimeMessage = function(targetExtId, msgJson, senderJson) {
                var listeners = window.__metaExtOnMessageMap[targetExtId] || [];
                var msg = {};
                var sender = {};
                try { msg = JSON.parse(msgJson || '{}'); } catch (e) {}
                try { sender = JSON.parse(senderJson || '{}'); } catch (e) {}
                listeners.forEach(function(fn) {
                  try { fn(msg, sender, function() {}); } catch (e) {}
                });
                // Cascade to child iframes
                try {
                  var frms = document.querySelectorAll('iframe');
                  for (var i = 0; i < frms.length; i++) {
                    try {
                      frms[i].contentWindow.postMessage({
                        __metaExtBroadcast: true,
                        extId: targetExtId,
                        msgJson: msgJson,
                        senderJson: senderJson
                      }, '*');
                    } catch (e) {}
                  }
                } catch (e) {}
              };
              window.addEventListener('message', function(ev) {
                var d = ev.data;
                if (!d || typeof d !== 'object') return;
                if (d.__metaExtReply && d.reqId) {
                  window.__metaExtDeliverReply(d.reqId, d.respJson);
                  try {
                    var frms = document.querySelectorAll('iframe');
                    for (var i = 0; i < frms.length; i++) {
                      try { frms[i].contentWindow.postMessage(d, '*'); } catch (e) {}
                    }
                  } catch (e) {}
                } else if (d.__metaExtBroadcast && d.extId) {
                  window.__metaExtDispatchRuntimeMessage(d.extId, d.msgJson, d.senderJson);
                }
              });
            }

            var __mkStorageArea = function() {
              var _readFresh = function() {
                if (window.__AndroidExtBridge) {
                  try {
                    var raw = window.__AndroidExtBridge.storageGet($extIdQuoted);
                    if (raw) __extStorageData = JSON.parse(raw);
                  } catch (e) {}
                } else if (window.__ExtSettingsBridge) {
                  try {
                    var raw2 = window.__ExtSettingsBridge.storageGet($extIdQuoted);
                    if (raw2) __extStorageData = JSON.parse(raw2);
                  } catch (e) {}
                }
              };
              return {
                get: function(keys, cb) {
                  _readFresh();
                  var out = {};
                  if (!keys) {
                    out = Object.assign({}, __extStorageData);
                  } else if (Array.isArray(keys)) {
                    keys.forEach(function(k) { if (k in __extStorageData) out[k] = __extStorageData[k]; });
                  } else if (typeof keys === 'string') {
                    if (keys in __extStorageData) out[keys] = __extStorageData[keys];
                  } else if (typeof keys === 'object') {
                    Object.keys(keys).forEach(function(k) {
                      out[k] = (k in __extStorageData) ? __extStorageData[k] : keys[k];
                    });
                  }
                  if (typeof cb === 'function') { try { cb(out); } catch (e) {} }
                  return Promise.resolve(out);
                },
                set: function(items, cb) {
                  Object.assign(__extStorageData, items || {});
                  if (window.__AndroidExtBridge) {
                    try { window.__AndroidExtBridge.storageSet($extIdQuoted, JSON.stringify(items || {})); } catch (e) {}
                  } else if (window.__ExtSettingsBridge) {
                    try { window.__ExtSettingsBridge.storageSet($extIdQuoted, JSON.stringify(items || {})); } catch (e) {}
                  }
                  if (typeof cb === 'function') { try { cb(); } catch (e) {} }
                  return Promise.resolve();
                },
                remove: function(keys, cb) {
                  var list = Array.isArray(keys) ? keys : [keys];
                  list.forEach(function(k) { delete __extStorageData[k]; });
                  if (window.__AndroidExtBridge) {
                    try { window.__AndroidExtBridge.storageRemove($extIdQuoted, JSON.stringify(keys)); } catch (e) {}
                  } else if (window.__ExtSettingsBridge) {
                    try { window.__ExtSettingsBridge.storageRemove($extIdQuoted, JSON.stringify(keys)); } catch (e) {}
                  }
                  if (typeof cb === 'function') { try { cb(); } catch (e) {} }
                  return Promise.resolve();
                },
                clear: function(cb) {
                  __extStorageData = {};
                  if (typeof cb === 'function') { try { cb(); } catch (e) {} }
                  return Promise.resolve();
                }
              };
            };

            var __extStorageArea = __mkStorageArea();
            window.__metaExtOnMessageMap[$extIdQuoted] = window.__metaExtOnMessageMap[$extIdQuoted] || [];

            var __extChromeInstance = {
              storage: {
                local: __extStorageArea,
                sync: __extStorageArea,
                session: __extStorageArea,
                onChanged: {
                  addListener: function(fn) {
                    if (typeof fn === 'function') window.__metaExtStorageListeners.push(fn);
                  },
                  removeListener: function() {},
                  hasListener: function() { return false; }
                }
              },
              runtime: {
                id: $extIdQuoted,
                lastError: null,
                getManifest: function() { return __extManifestObj; },
                getURL: function(p) {
                  var clean = String(p || '').replace(/^\.\//, '').replace(/^\/+/, '');
                  return ${JSONObject.quote(baseUrl)} + clean;
                },
                sendMessage: function(extOrMsg, msgOrCb, maybeCb) {
                  var msg = extOrMsg;
                  var cb = typeof msgOrCb === 'function' ? msgOrCb : maybeCb;
                  if (typeof extOrMsg === 'string' && msgOrCb !== undefined && typeof msgOrCb !== 'function') {
                    msg = msgOrCb;
                  }
                  return new Promise(function(resolve) {
                    var reqId = 'extmsg_' + Date.now() + '_' + Math.random().toString(36).slice(2, 8);
                    window.__metaExtPendingReplies[reqId] = { cb: cb, resolve: resolve };
                    if (window.__AndroidExtBridge) {
                      try {
                        window.__AndroidExtBridge.sendRuntimeMessage(
                          $extIdQuoted,
                          $tabIndex,
                          $frameIdExpr,
                          reqId,
                          JSON.stringify(msg === undefined ? null : msg),
                          String(location.href || '')
                        );
                      } catch (e) {
                        window.__metaExtDeliverReply(reqId, '{}');
                        return;
                      }
                      // Guaranteed poll fallback for deeply nested/sandboxed iframes
                      var polls = 0;
                      var timer = setInterval(function() {
                        polls++;
                        if (!window.__metaExtPendingReplies[reqId]) {
                          clearInterval(timer);
                          return;
                        }
                        try {
                          var polled = window.__AndroidExtBridge.pollReply(reqId);
                          if (polled !== null && polled !== undefined && polled !== '') {
                            clearInterval(timer);
                            window.__metaExtDeliverReply(reqId, String(polled));
                            return;
                          }
                        } catch (e) {}
                        if (polls > 600) {
                          clearInterval(timer);
                          window.__metaExtDeliverReply(reqId, '{}');
                        }
                      }, 80);
                    } else {
                      window.__metaExtDeliverReply(reqId, '{}');
                    }
                  });
                },
                connect: function() {
                  return {
                    name: '',
                    postMessage: function(m) { __extChromeInstance.runtime.sendMessage(m); },
                    onMessage: { addListener: function() {} },
                    onDisconnect: { addListener: function() {} },
                    disconnect: function() {}
                  };
                },
                onMessage: {
                  addListener: function(fn) {
                    if (typeof fn === 'function') window.__metaExtOnMessageMap[$extIdQuoted].push(fn);
                  },
                  removeListener: function() {},
                  hasListener: function() { return false; }
                }
              },
              i18n: {
                getMessage: function(key, subs) {
                  var entry = __extLocalesObj && __extLocalesObj[key];
                  var msg = entry && entry.message ? String(entry.message) : '';
                  if (!msg) return '';
                  if (Array.isArray(subs)) {
                    subs.forEach(function(s, idx) {
                      msg = msg.replace('$' + (idx + 1), String(s));
                    });
                  }
                  return msg;
                },
                getUILanguage: function() { return navigator.language || 'en'; }
              },
              extension: {
                getURL: function(p) { return __extChromeInstance.runtime.getURL(p); },
                onMessage: {
                  addListener: function(fn) { __extChromeInstance.runtime.onMessage.addListener(fn); }
                }
              }
            };

            if (!window.chrome) { window.chrome = __extChromeInstance; }
            else {
              window.chrome.storage = window.chrome.storage || __extChromeInstance.storage;
              window.chrome.runtime = window.chrome.runtime || __extChromeInstance.runtime;
              window.chrome.i18n = window.chrome.i18n || __extChromeInstance.i18n;
              window.chrome.extension = window.chrome.extension || __extChromeInstance.extension;
            }
            if (window.__AndroidExtBridge) {
              try {
                window.__AndroidExtBridge.logExt($extNameQuoted, 'Active on ' + (location.hostname || 'frame'));
              } catch (e) {}
            }
        """.trimIndent() + "\n"
    }

    /**
     * Generates __bg_runner.html executed inside ExtensionBackgroundHost on
     * https://appassets.androidplatform.net/ext_<id>/__bg_runner.html
     */
    fun buildBackgroundRunnerHtml(ext: InstalledExtension): String {
        val safeStorage = runCatching { JSONObject(ext.storageJson).toString() }.getOrDefault("{}")
        val extIdQuoted = JSONObject.quote(ext.id)
        val manifestJson = getManifestJsonString(ext)
        val localesJson = getLocaleMessagesJson(ext)
        val baseUrl = "https://appassets.androidplatform.net/${ext.id}/"

        val scriptsHtml = if (ext.backgroundPage != null) {
            val pageFile = File(ext.folderPath, normalizeRelPath(ext.backgroundPage))
            if (pageFile.exists()) {
                // Inline script references from background page or fall back
                pageFile.readText()
            } else ""
        } else ""

        val scriptTags = ext.backgroundScripts.joinToString("\n") { scriptRel ->
            val clean = normalizeRelPath(scriptRel)
            val src = "${baseUrl}${clean}"
            if (ext.backgroundIsModule) {
                """<script type="module" src="$src"></script>"""
            } else {
                """<script src="$src"></script>"""
            }
        }

        return """
            <!doctype html>
            <html>
            <head>
              <meta charset="utf-8" />
              <base href="$baseUrl" />
              <script>
                (function() {
                  window.globalThis = window;
                  window.self = window;
                  window.clients = {
                    matchAll: function() { return Promise.resolve([]); },
                    claim: function() { return Promise.resolve(); }
                  };
                  window.skipWaiting = function() { return Promise.resolve(); };

                  var __extId = $extIdQuoted;
                  var __bgStorage = $safeStorage;
                  var __manifest = $manifestJson;
                  var __locales = $localesJson;
                  var __onMessageListeners = [];
                  var __onInstalledListeners = [];
                  var __storageChangeListeners = [];
                  var __alarmListeners = [];

                  window.__bgFetchPending = {};
                  window.__resolveBgFetch = function(reqId, respJson, isErr) {
                    var p = window.__bgFetchPending[reqId];
                    if (!p) return;
                    delete window.__bgFetchPending[reqId];
                    if (isErr) {
                      var errMsg = 'Network error';
                      try { errMsg = JSON.parse(respJson).error || errMsg; } catch (e) {}
                      p.reject(new Error(errMsg));
                      return;
                    }
                    try {
                      var data = JSON.parse(respJson);
                      var binStr = atob(data.bodyBase64 || '');
                      var bytes = new Uint8Array(binStr.length);
                      for (var i = 0; i < binStr.length; i++) bytes[i] = binStr.charCodeAt(i);
                      var headersObj = new Headers(data.headers || {});
                      var resp = new Response(bytes, {
                        status: data.status || 200,
                        statusText: data.statusText || 'OK',
                        headers: headersObj
                      });
                      p.resolve(resp);
                    } catch (e) {
                      p.reject(e);
                    }
                  };

                  var _nativeFetch = window.fetch.bind(window);
                  window.fetch = function(input, init) {
                    var url = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                    if (!url.startsWith('http://') && !url.startsWith('https://')) {
                      // Relative path -> native fetch against <base href>
                      return _nativeFetch(input, init);
                    }
                    if (url.startsWith('https://appassets.androidplatform.net/')) {
                      return _nativeFetch(input, init);
                    }
                    init = init || {};
                    var method = (init.method || (input && input.method) || 'GET').toUpperCase();
                    var hdrs = {};
                    if (init.headers) {
                      if (init.headers instanceof Headers) {
                        init.headers.forEach(function(v, k) { hdrs[k] = v; });
                      } else if (Array.isArray(init.headers)) {
                        init.headers.forEach(function(pair) { if (pair.length >= 2) hdrs[pair[0]] = pair[1]; });
                      } else {
                        hdrs = Object.assign({}, init.headers);
                      }
                    }
                    var bodyStr = '';
                    if (init.body !== undefined && init.body !== null) {
                      bodyStr = (typeof init.body === 'string') ? init.body : String(init.body);
                    }
                    return new Promise(function(resolve, reject) {
                      var reqId = 'bgf_' + Date.now() + '_' + Math.random().toString(36).slice(2, 8);
                      window.__bgFetchPending[reqId] = { resolve: resolve, reject: reject };
                      window.AndroidExtBgBridge.httpFetch(reqId, url, method, JSON.stringify(hdrs), bodyStr);
                    });
                  };

                  // Shim importScripts for classic MV2/MV3 service workers
                  window.importScripts = function() {
                    for (var i = 0; i < arguments.length; i++) {
                      var src = String(arguments[i] || '');
                      var full = new URL(src, ${baseUrlQuotedOrFallback(baseUrl)}).toString();
                      try {
                        var xhr = new XMLHttpRequest();
                        xhr.open('GET', full, false);
                        xhr.send(null);
                        if (xhr.status >= 200 && xhr.status < 300) {
                          (0, eval)(xhr.responseText);
                        }
                      } catch (e) {
                        console.error('importScripts failed for ' + full, e);
                      }
                    }
                  };

                  var _mkBgStorage = function() {
                    var _refresh = function() {
                      try {
                        var raw = window.AndroidExtBgBridge.storageGet(__extId);
                        if (raw) __bgStorage = JSON.parse(raw);
                      } catch (e) {}
                    };
                    return {
                      get: function(keys, cb) {
                        _refresh();
                        var out = {};
                        if (!keys) out = Object.assign({}, __bgStorage);
                        else if (Array.isArray(keys)) keys.forEach(function(k) { if (k in __bgStorage) out[k] = __bgStorage[k]; });
                        else if (typeof keys === 'string') { if (keys in __bgStorage) out[keys] = __bgStorage[keys]; }
                        else if (typeof keys === 'object') {
                          Object.keys(keys).forEach(function(k) { out[k] = (k in __bgStorage) ? __bgStorage[k] : keys[k]; });
                        }
                        if (typeof cb === 'function') { try { cb(out); } catch (e) {} }
                        return Promise.resolve(out);
                      },
                      set: function(items, cb) {
                        Object.assign(__bgStorage, items || {});
                        try { window.AndroidExtBgBridge.storageSet(__extId, JSON.stringify(items || {})); } catch (e) {}
                        if (typeof cb === 'function') { try { cb(); } catch (e) {} }
                        return Promise.resolve();
                      },
                      remove: function(keys, cb) {
                        var arr = Array.isArray(keys) ? keys : [keys];
                        arr.forEach(function(k) { delete __bgStorage[k]; });
                        try { window.AndroidExtBgBridge.storageRemove(__extId, JSON.stringify(keys)); } catch (e) {}
                        if (typeof cb === 'function') { try { cb(); } catch (e) {} }
                        return Promise.resolve();
                      },
                      clear: function(cb) {
                        __bgStorage = {};
                        if (typeof cb === 'function') { try { cb(); } catch (e) {} }
                        return Promise.resolve();
                      }
                    };
                  };

                  var _bgStorageArea = _mkBgStorage();

                  window.chrome = {
                    runtime: {
                      id: __extId,
                      lastError: null,
                      getManifest: function() { return __manifest; },
                      getURL: function(p) {
                        return ${JSONObject.quote(baseUrl)} + String(p || '').replace(/^\.\//, '').replace(/^\/+/, '');
                      },
                      onInstalled: {
                        addListener: function(fn) { if (typeof fn === 'function') __onInstalledListeners.push(fn); }
                      },
                      onStartup: { addListener: function() {} },
                      onMessage: {
                        addListener: function(fn) { if (typeof fn === 'function') __onMessageListeners.push(fn); },
                        removeListener: function(fn) {
                          __onMessageListeners = __onMessageListeners.filter(function(x) { return x !== fn; });
                        }
                      },
                      onConnect: { addListener: function() {} },
                      sendMessage: function(msg, cb) {
                        if (typeof cb === 'function') cb({});
                        return Promise.resolve({});
                      },
                      openOptionsPage: function() {}
                    },
                    storage: {
                      local: _bgStorageArea,
                      sync: _bgStorageArea,
                      session: _bgStorageArea,
                      onChanged: {
                        addListener: function(fn) { if (typeof fn === 'function') __storageChangeListeners.push(fn); }
                      }
                    },
                    tabs: {
                      query: function(q, cb) {
                        var tabs = [{ id: 1, active: true, url: '' }, { id: 2, active: false, url: '' }];
                        try { tabs = JSON.parse(window.AndroidExtBgBridge.tabsQuery() || '[]'); } catch (e) {}
                        if (typeof cb === 'function') { try { cb(tabs); } catch (e) {} }
                        return Promise.resolve(tabs);
                      },
                      get: function(tabId, cb) {
                        var t = { id: tabId, active: true, url: '' };
                        if (typeof cb === 'function') { try { cb(t); } catch (e) {} }
                        return Promise.resolve(t);
                      },
                      sendMessage: function(tabId, msg, optsOrCb, maybeCb) {
                        var cb = typeof optsOrCb === 'function' ? optsOrCb : maybeCb;
                        try { window.AndroidExtBgBridge.tabsSendMessage(__extId, Number(tabId) || 1, JSON.stringify(msg || {})); } catch (e) {}
                        if (typeof cb === 'function') { try { cb({}); } catch (e) {} }
                        return Promise.resolve({});
                      },
                      onUpdated: { addListener: function() {} },
                      onRemoved: { addListener: function() {} },
                      onActivated: { addListener: function() {} }
                    },
                    scripting: {
                      executeScript: function(inj, cb) {
                        if (typeof cb === 'function') cb([]);
                        return Promise.resolve([]);
                      },
                      registerContentScripts: function() { return Promise.resolve(); },
                      unregisterContentScripts: function() { return Promise.resolve(); }
                    },
                    i18n: {
                      getMessage: function(key, subs) {
                        var entry = __locales && __locales[key];
                        var msg = entry && entry.message ? String(entry.message) : '';
                        if (!msg) return '';
                        if (Array.isArray(subs)) {
                          subs.forEach(function(s, idx) { msg = msg.replace('$' + (idx + 1), String(s)); });
                        }
                        return msg;
                      },
                      getUILanguage: function() { return 'en'; }
                    },
                    alarms: {
                      create: function(name, info) {
                        var mins = (info && (info.periodInMinutes || info.delayInMinutes)) || 1;
                        setTimeout(function() {
                          __alarmListeners.forEach(function(fn) { try { fn({ name: name }); } catch (e) {} });
                        }, Math.max(250, mins * 60000));
                      },
                      clear: function(n, cb) { if (typeof cb === 'function') cb(true); return Promise.resolve(true); },
                      onAlarm: { addListener: function(fn) { if (typeof fn === 'function') __alarmListeners.push(fn); } }
                    },
                    action: {
                      setBadgeText: function() {},
                      setBadgeBackgroundColor: function() {},
                      setIcon: function() {},
                      setTitle: function() {}
                    },
                    browserAction: {
                      setBadgeText: function() {},
                      setBadgeBackgroundColor: function() {},
                      setIcon: function() {},
                      setTitle: function() {}
                    },
                    declarativeNetRequest: {
                      updateDynamicRules: function() { return Promise.resolve(); },
                      getDynamicRules: function() { return Promise.resolve([]); }
                    },
                    webRequest: {
                      onBeforeRequest: { addListener: function() {} },
                      onBeforeSendHeaders: { addListener: function() {} },
                      onHeadersReceived: { addListener: function() {} }
                    },
                    contextMenus: { create: function() {}, removeAll: function(cb) { if (typeof cb === 'function') cb(); }, onClicked: { addListener: function() {} } },
                    notifications: { create: function() {} },
                    windows: { getAll: function(o, cb) { if (typeof cb === 'function') cb([]); return Promise.resolve([]); } },
                    extension: {
                      getURL: function(p) { return window.chrome.runtime.getURL(p); }
                    }
                  };

                  window.__dispatchBgRuntimeMessage = function(reqId, tabIndex, frameId, msgJson, senderUrl) {
                    var msg = {};
                    try { msg = JSON.parse(msgJson || '{}'); } catch (e) {}
                    var sender = {
                      id: __extId,
                      tab: { id: tabIndex, url: senderUrl || '', active: true },
                      frameId: frameId || 0,
                      url: senderUrl || ''
                    };
                    var replied = false;
                    var sendResponse = function(resp) {
                      if (replied) return;
                      replied = true;
                      try {
                        window.AndroidExtBgBridge.onMessageResponse(reqId, JSON.stringify(resp === undefined ? null : resp));
                      } catch (e) {}
                    };

                    var keptOpen = false;
                    for (var i = 0; i < __onMessageListeners.length; i++) {
                      try {
                        var res = __onMessageListeners[i](msg, sender, sendResponse);
                        if (res === true) {
                          keptOpen = true;
                        } else if (res && typeof res.then === 'function') {
                          keptOpen = true;
                          res.then(function(val) { sendResponse(val); }, function() { sendResponse({}); });
                        }
                      } catch (e) {
                        window.AndroidExtBgBridge.logBgError(__extId, String(e && e.message ? e.message : e));
                      }
                    }
                    if (!keptOpen && !replied) {
                      setTimeout(function() { if (!replied) sendResponse({}); }, 20);
                    }
                  };

                  window.__notifyBgStorageChanged = function(changesJson) {
                    try {
                      __bgStorage = JSON.parse(window.AndroidExtBgBridge.storageGet(__extId) || '{}');
                      var incoming = JSON.parse(changesJson || '{}');
                      var changes = {};
                      Object.keys(incoming).forEach(function(k) {
                        changes[k] = { newValue: incoming[k] };
                      });
                      __storageChangeListeners.forEach(function(fn) {
                        try { fn(changes, 'local'); } catch (e) {}
                      });
                    } catch (e) {}
                  };

                  window.addEventListener('error', function(ev) {
                    try { window.AndroidExtBgBridge.logBgError(__extId, ev.message || 'Uncaught error'); } catch (e) {}
                  });
                  window.addEventListener('unhandledrejection', function(ev) {
                    try { window.AndroidExtBgBridge.logBgError(__extId, String(ev.reason || 'Unhandled rejection')); } catch (e) {}
                  });
                  window.addEventListener('load', function() {
                    setTimeout(function() {
                      __onInstalledListeners.forEach(function(fn) {
                        try { fn({ reason: 'install' }); } catch (e) {}
                      });
                    }, 80);
                  });
                })();
              </script>
            </head>
            <body>
              $scriptsHtml
              $scriptTags
            </body>
            </html>
        """.trimIndent()
    }

    private fun baseUrlQuotedOrFallback(baseUrl: String): String = JSONObject.quote(baseUrl)

    private fun parseManifestExtension(
        extId: String,
        fallbackName: String,
        baseDir: File,
        manifestText: String,
    ): InstalledExtension {
        val json = JSONObject(manifestText)
        val defaultLocale = json.optString("default_locale").takeIf { it.isNotBlank() }

        var rawName = json.optString("name").takeIf { it.isNotBlank() }
            ?: fallbackName.removeSuffix(".zip").removeSuffix(".crx")
        var description = json.optString("description")

        // Resolve __MSG_key__ placeholders from _locales if present
        if (rawName.startsWith("__MSG_") || description.startsWith("__MSG_")) {
            val locales = loadLocaleMap(baseDir, defaultLocale)
            if (rawName.startsWith("__MSG_")) {
                val k = rawName.removePrefix("__MSG_").removeSuffix("__")
                rawName = locales[k] ?: fallbackName.removeSuffix(".zip").removeSuffix(".crx")
            }
            if (description.startsWith("__MSG_")) {
                val k = description.removePrefix("__MSG_").removeSuffix("__")
                description = locales[k] ?: "Manual browser extension"
            }
        }
        if (description.isBlank()) description = "Manual browser extension"

        val version = json.optString("version", "1.0")

        val popupPath = (json.optJSONObject("action")?.optString("default_popup")
            ?.takeIf { it.isNotBlank() }
            ?: json.optJSONObject("browser_action")?.optString("default_popup")
                ?.takeIf { it.isNotBlank() })
            ?.let(::normalizeRelPath)

        val optionsPath = (json.optString("options_page").takeIf { it.isNotBlank() }
            ?: json.optJSONObject("options_ui")?.optString("page")?.takeIf { it.isNotBlank() })
            ?.let(::normalizeRelPath)

        val bgObj = json.optJSONObject("background")
        val bgScripts = mutableListOf<String>()
        var bgPage: String? = null
        var bgModule = false
        if (bgObj != null) {
            val sw = bgObj.optString("service_worker").takeIf { it.isNotBlank() }
            if (sw != null) {
                bgScripts.add(normalizeRelPath(sw))
            }
            bgObj.optJSONArray("scripts")?.toStringList()?.forEach {
                bgScripts.add(normalizeRelPath(it))
            }
            bgPage = bgObj.optString("page").takeIf { it.isNotBlank() }?.let(::normalizeRelPath)
            bgModule = bgObj.optString("type").equals("module", ignoreCase = true)
        }

        val warList = mutableListOf<String>()
        val warArr = json.optJSONArray("web_accessible_resources")
        if (warArr != null) {
            for (i in 0 until warArr.length()) {
                val item = warArr.opt(i)
                when (item) {
                    is String -> warList.add(normalizeRelPath(item))
                    is JSONObject -> item.optJSONArray("resources")?.toStringList()?.forEach {
                        warList.add(normalizeRelPath(it))
                    }
                }
            }
        }

        val scripts = mutableListOf<ExtensionContentScript>()
        val csArr = json.optJSONArray("content_scripts")
        if (csArr != null) {
            for (i in 0 until csArr.length()) {
                val csObj = csArr.optJSONObject(i) ?: continue
                val matches = csObj.optJSONArray("matches").toStringList()
                val jsFiles = csObj.optJSONArray("js").toStringList().map(::normalizeRelPath)
                val cssFiles = csObj.optJSONArray("css").toStringList().map(::normalizeRelPath)
                val runAt = csObj.optString("run_at", "document_idle")
                val allFrames = csObj.optBoolean("all_frames", false)
                if (jsFiles.isNotEmpty() || cssFiles.isNotEmpty()) {
                    scripts.add(
                        ExtensionContentScript(
                            matches = matches.ifEmpty { listOf("<all_urls>") },
                            jsFiles = jsFiles,
                            cssFiles = cssFiles,
                            runAt = runAt,
                            allFrames = allFrames,
                        )
                    )
                }
            }
        }

        return InstalledExtension(
            id = extId,
            name = rawName,
            version = version,
            description = description,
            enabled = true,
            folderPath = baseDir.absolutePath,
            popupPath = popupPath,
            optionsPath = optionsPath,
            contentScripts = scripts,
            backgroundScripts = bgScripts.distinct(),
            backgroundPage = bgPage,
            backgroundIsModule = bgModule,
            webAccessibleResources = warList.distinct(),
            defaultLocale = defaultLocale,
        )
    }

    private fun loadLocaleMap(baseDir: File, defaultLocale: String?): Map<String, String> {
        val candidates = listOfNotNull(defaultLocale, "en", "en_US", "en_GB")
        for (loc in candidates) {
            val f = File(baseDir, "_locales/$loc/messages.json")
            if (f.exists() && f.isFile) {
                val map = runCatching {
                    val obj = JSONObject(f.readText())
                    buildMap {
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val msg = obj.optJSONObject(k)?.optString("message") ?: ""
                            if (msg.isNotBlank()) put(k, msg)
                        }
                    }
                }.getOrNull()
                if (!map.isNullOrEmpty()) return map
            }
        }
        return emptyMap()
    }

    private fun findManifestFile(dir: File): File? {
        val direct = File(dir, "manifest.json")
        if (direct.exists()) return direct
        return dir.walkTopDown().maxDepth(3).firstOrNull {
            it.isFile && it.name.equals("manifest.json", ignoreCase = true)
        }
    }

    private fun normalizeRelPath(raw: String): String {
        return raw.trim().replace('\\', '/').removePrefix("./").trimStart('/')
    }

    private fun isZipOrCrx(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val isZip = bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()
        val isCrx = bytes[0] == 'C'.code.toByte() && bytes[1] == 'r'.code.toByte() &&
            bytes[2] == '2'.code.toByte() && bytes[3] == '4'.code.toByte()
        return isZip || isCrx
    }

    private fun openZipStream(bytes: ByteArray): InputStream {
        if (bytes.size >= 4 && bytes[0] == 'C'.code.toByte() && bytes[1] == 'r'.code.toByte()) {
            for (i in 0 until bytes.size - 4) {
                if (bytes[i] == 0x50.toByte() &&
                    bytes[i + 1] == 0x4B.toByte() &&
                    bytes[i + 2] == 0x03.toByte() &&
                    bytes[i + 3] == 0x04.toByte()
                ) {
                    return ByteArrayInputStream(bytes, i, bytes.size - i)
                }
            }
        }
        return ByteArrayInputStream(bytes)
    }

    private fun extractZipSafely(input: InputStream, destDir: File) {
        val canonicalRoot = destDir.canonicalPath
        ZipInputStream(BufferedInputStream(input)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = File(destDir, entry.name)
                val canonicalOut = outFile.canonicalPath
                if (!canonicalOut.startsWith(canonicalRoot + File.separator) && canonicalOut != canonicalRoot) {
                    throw SecurityException("Invalid zip entry path: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        zis.copyTo(fos)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun resolveFileName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }
        }.getOrNull() ?: uri.lastPathSegment
    }

    private fun isKnownCaptchaFrameUrl(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("recaptcha") ||
            u.contains("hcaptcha") ||
            u.contains("challenges.cloudflare.com") ||
            u.contains("turnstile") ||
            u.contains("arkoselabs") ||
            u.contains("funcaptcha")
    }

    /**
     * Chrome match pattern matcher supporting all_urls, wildcard scheme/host/path, and *.domain.com
     * matching both root domain.com and sub.domain.com.
     */
    private fun matchesUrlPattern(url: String, pattern: String): Boolean {
        val p = pattern.trim()
        if (p == "<all_urls>" || p == "*://*/*" || p == "http://*/*" || p == "https://*/*") {
            return url.startsWith("http://") || url.startsWith("https://")
        }
        val schemeSep = p.indexOf("://")
        if (schemeSep <= 0) return false
        val schemePart = p.substring(0, schemeSep)
        val afterScheme = p.substring(schemeSep + 3)
        val pathSep = afterScheme.indexOf('/')
        val hostPart = if (pathSep >= 0) afterScheme.substring(0, pathSep) else afterScheme
        val pathPart = if (pathSep >= 0) afterScheme.substring(pathSep) else "/*"

        val parsedUri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val urlScheme = parsedUri.scheme?.lowercase() ?: return false
        val urlHost = parsedUri.host?.lowercase() ?: return false
        val urlPath = buildString {
            append(parsedUri.path?.ifBlank { "/" } ?: "/")
            if (!parsedUri.query.isNullOrBlank()) {
                append("?").append(parsedUri.query)
            }
        }

        val schemeOk = when (schemePart.lowercase()) {
            "*" -> urlScheme == "http" || urlScheme == "https"
            else -> urlScheme == schemePart.lowercase()
        }
        if (!schemeOk) return false

        val hostLower = hostPart.lowercase()
        val hostOk = when {
            hostLower == "*" -> true
            hostLower.startsWith("*.") -> {
                val baseHost = hostLower.removePrefix("*.")
                urlHost == baseHost || urlHost.endsWith(".$baseHost")
            }
            else -> urlHost == hostLower
        }
        if (!hostOk) return false

        val pathRegexStr = buildString {
            append("^")
            for (ch in pathPart) {
                when (ch) {
                    '*' -> append(".*")
                    '.', '?', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|', '\\' -> append("\\").append(ch)
                    else -> append(ch)
                }
            }
            append("$")
        }
        return runCatching { Regex(pathRegexStr, RegexOption.IGNORE_CASE).matches(urlPath) }.getOrDefault(false)
    }

    private fun guessMimeType(path: String): String {
        val lower = path.lowercase()
        return when {
            lower.endsWith(".js") || lower.endsWith(".mjs") -> "application/javascript"
            lower.endsWith(".css") -> "text/css"
            lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".wasm") -> "application/wasm"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".woff2") -> "font/woff2"
            lower.endsWith(".woff") -> "font/woff"
            else -> "application/octet-stream"
        }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return buildList {
            for (i in 0 until length()) {
                val item = optString(i)
                if (item.isNotBlank()) add(item)
            }
        }
    }
}
