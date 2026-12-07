package com.example.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.model.ExtensionContentScript
import com.example.model.InstalledExtension
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Manages manually added browser extensions (.zip / .crx / .js userscripts) such as
 * Captcha Solvers, persisting their files, manifest content_scripts, and per-extension
 * chrome.storage settings so they run on both T1 and T2 WebViews.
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
        val extension = if (lowerName.endsWith(".js") || (!isZipOrCrx(rawBytes) && !lowerName.endsWith(".zip") && !lowerName.endsWith(".crx"))) {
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
                // No manifest.json — collect all .js files in archive as content scripts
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

    /**
     * Builds self-contained JS bundles for all enabled extensions matching [url] and [runAtStage].
     * Each bundle provides an isolated chrome.storage shim preloaded with the user's saved settings
     * for that extension, injects CSS styles, and runs the extension's JS scripts on both T1 and T2.
     */
    fun buildInjectionPayloadsForUrl(url: String, runAtStage: String): List<Pair<String, String>> {
        if (url.isBlank() || url == "about:blank") return emptyList()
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

            val sb = StringBuilder()
            sb.append("(function() {\n")
            sb.append("  var __extFlag = '__ext_injected_${ext.id}_${runAtStage}';\n")
            sb.append("  if (window[__extFlag]) return;\n")
            sb.append("  window[__extFlag] = true;\n")
            sb.append(buildExtensionChromeShimJs(ext))

            for (cs in matchingScripts) {
                for (cssRel in cs.cssFiles) {
                    val cssFile = File(baseDir, cssRel)
                    if (cssFile.exists() && cssFile.isFile) {
                        val cssText = cssFile.readText()
                        sb.append(
                            """
                            try {
                              var st = document.createElement('style');
                              st.textContent = ${JSONObject.quote(cssText)};
                              (document.head || document.documentElement).appendChild(st);
                            } catch (e) {}
                            """.trimIndent()
                        ).append("\n")
                    }
                }
                for (jsRel in cs.jsFiles) {
                    val jsFile = File(baseDir, jsRel)
                    if (jsFile.exists() && jsFile.isFile) {
                        val jsText = jsFile.readText()
                        sb.append("try {\n").append(jsText).append("\n} catch (e) { console.warn('[Ext:${ext.name}]', e); }\n")
                    }
                }
            }
            sb.append("})();")
            payloads.add(ext.name to sb.toString())
        }
        return payloads
    }

    private fun buildExtensionChromeShimJs(ext: InstalledExtension): String {
        val safeStorage = runCatching { JSONObject(ext.storageJson).toString() }.getOrDefault("{}")
        return """
            var __extStorageData = $safeStorage;
            if (typeof window.chrome === 'undefined') { window.chrome = {}; }
            var __mkStorageArea = function() {
              return {
                get: function(keys, cb) {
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
                  if (typeof window.__ExtSettingsBridge !== 'undefined') {
                    try { window.__ExtSettingsBridge.storageSet(${JSONObject.quote(ext.id)}, JSON.stringify(items || {})); } catch (e) {}
                  }
                  if (typeof cb === 'function') { try { cb(); } catch (e) {} }
                  return Promise.resolve();
                },
                remove: function(keys, cb) {
                  var list = Array.isArray(keys) ? keys : [keys];
                  list.forEach(function(k) { delete __extStorageData[k]; });
                  if (typeof cb === 'function') { try { cb(); } catch (e) {} }
                  return Promise.resolve();
                }
              };
            };
            if (!window.chrome.storage) {
              window.chrome.storage = {
                local: __mkStorageArea(),
                sync: __mkStorageArea(),
                onChanged: { addListener: function() {} }
              };
            }
            if (!window.chrome.runtime) {
              window.chrome.runtime = {
                id: ${JSONObject.quote(ext.id)},
                lastError: null,
                getURL: function(p) { return p; },
                sendMessage: function(msg, cb) {
                  if (typeof cb === 'function') { try { cb({}); } catch (e) {} }
                  return Promise.resolve({});
                },
                onMessage: { addListener: function() {} }
              };
            }
        """.trimIndent() + "\n"
    }

    private fun parseManifestExtension(
        extId: String,
        fallbackName: String,
        baseDir: File,
        manifestText: String,
    ): InstalledExtension {
        val json = JSONObject(manifestText)
        val rawName = json.optString("name").takeIf { it.isNotBlank() && !it.startsWith("__MSG_") }
            ?: fallbackName.removeSuffix(".zip").removeSuffix(".crx")
        val version = json.optString("version", "1.0")
        val description = json.optString("description").takeIf { !it.startsWith("__MSG_") }
            ?: "Manual browser extension"

        val popupPath = json.optJSONObject("action")?.optString("default_popup")
            ?.takeIf { it.isNotBlank() }
            ?: json.optJSONObject("browser_action")?.optString("default_popup")
                ?.takeIf { it.isNotBlank() }

        val optionsPath = json.optString("options_page").takeIf { it.isNotBlank() }
            ?: json.optJSONObject("options_ui")?.optString("page")?.takeIf { it.isNotBlank() }

        val scripts = mutableListOf<ExtensionContentScript>()
        val csArr = json.optJSONArray("content_scripts")
        if (csArr != null) {
            for (i in 0 until csArr.length()) {
                val csObj = csArr.optJSONObject(i) ?: continue
                val matches = csObj.optJSONArray("matches").toStringList()
                val jsFiles = csObj.optJSONArray("js").toStringList()
                val cssFiles = csObj.optJSONArray("css").toStringList()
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
        )
    }

    private fun findManifestFile(dir: File): File? {
        val direct = File(dir, "manifest.json")
        if (direct.exists()) return direct
        return dir.walkTopDown().maxDepth(3).firstOrNull {
            it.isFile && it.name.equals("manifest.json", ignoreCase = true)
        }
    }

    private fun isZipOrCrx(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val isZip = bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()
        val isCrx = bytes[0] == 'C'.code.toByte() && bytes[1] == 'r'.code.toByte() &&
            bytes[2] == '2'.code.toByte() && bytes[3] == '4'.code.toByte()
        return isZip || isCrx
    }

    private fun openZipStream(bytes: ByteArray): InputStream {
        // Handle Chrome .crx wrapper by locating the embedded PK\x03\x04 ZIP header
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

    private fun matchesUrlPattern(url: String, pattern: String): Boolean {
        val p = pattern.trim()
        if (p == "<all_urls>" || p == "*://*/*" || p == "http://*/*" || p == "https://*/*") {
            return url.startsWith("http://") || url.startsWith("https://")
        }
        val regexStr = buildString {
            append("^")
            for (ch in p) {
                when (ch) {
                    '*' -> append(".*")
                    '.', '?', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|', '\\' -> append("\\").append(ch)
                    else -> append(ch)
                }
            }
            append("$")
        }
        return runCatching { Regex(regexStr, RegexOption.IGNORE_CASE).matches(url) }.getOrDefault(false)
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
