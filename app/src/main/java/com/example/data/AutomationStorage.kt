package com.example.data

import android.content.Context
import android.content.SharedPreferences
import com.example.model.VaultAccount
import org.json.JSONArray
import org.json.JSONObject

/**
 * Thread-safe persistent storage backing chrome.storage.local for both tabs.
 * Transient state (state, workerState, recentLogs, tempMailSession) is isolated per tabIndex,
 * while accountPassword, selectedCountry, savedAccounts, and recentGeneratedEmails are shared.
 */
class AutomationStorage(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("meta_auto_storage", Context.MODE_PRIVATE)
    private val lock = Any()

    companion object {
        private val TAB_SCOPED_KEYS = setOf(
            "state",
            "workerState",
            "workerStartTime",
            "currentTabId",
            "recentLogs",
            "tempMailSession",
            "workerSession",
        )
    }

    private fun storageKeyFor(tabIndex: Int, rawKey: String): String {
        return if (TAB_SCOPED_KEYS.contains(rawKey)) {
            "tab_${tabIndex}_$rawKey"
        } else {
            "global_$rawKey"
        }
    }

    fun getForBridge(tabIndex: Int, keysJson: String?): String {
        synchronized(lock) {
            val result = JSONObject()
            val keyList = mutableListOf<String>()

            if (keysJson == null || keysJson == "null" || keysJson.isBlank()) {
                for ((k, v) in prefs.all) {
                    val prefixTab = "tab_${tabIndex}_"
                    if (k.startsWith(prefixTab)) {
                        val logicalKey = k.removePrefix(prefixTab)
                        putRawJsonValue(result, logicalKey, v as? String)
                    } else if (k.startsWith("global_")) {
                        val logicalKey = k.removePrefix("global_")
                        putRawJsonValue(result, logicalKey, v as? String)
                    }
                }
                return result.toString()
            }

            val trimmed = keysJson.trim()
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                for (i in 0 until arr.length()) {
                    keyList.add(arr.optString(i))
                }
            } else if (trimmed.startsWith("{")) {
                val obj = JSONObject(trimmed)
                val it = obj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    keyList.add(k)
                    result.put(k, obj.get(k))
                }
            } else {
                val single = trimmed.removeSurrounding("\"")
                if (single.isNotEmpty()) keyList.add(single)
            }

            for (logicalKey in keyList) {
                if (logicalKey.isEmpty()) continue
                val prefKey = storageKeyFor(tabIndex, logicalKey)
                val raw = prefs.getString(prefKey, null)
                if (raw != null) {
                    putRawJsonValue(result, logicalKey, raw)
                }
            }
            return result.toString()
        }
    }

    fun setFromBridge(tabIndex: Int, itemsJson: String) {
        synchronized(lock) {
            val obj = JSONObject(itemsJson)
            val editor = prefs.edit()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val logicalKey = keys.next()
                val value = obj.get(logicalKey)
                val prefKey = storageKeyFor(tabIndex, logicalKey)

                // Keep savedAccounts deduplicated when written concurrently by T1 & T2
                if (logicalKey == "savedAccounts" && value is JSONArray) {
                    val existingRaw = prefs.getString(prefKey, null)
                    val merged = mergeSavedAccounts(existingRaw, value)
                    editor.putString(prefKey, merged.toString())
                } else {
                    val wrapper = JSONObject()
                    wrapper.put("v", value)
                    editor.putString(prefKey, wrapper.toString())
                }
            }
            editor.apply()
        }
    }

    fun removeFromBridge(tabIndex: Int, keysJson: String) {
        synchronized(lock) {
            val editor = prefs.edit()
            val trimmed = keysJson.trim()
            val keysToRemove = mutableListOf<String>()
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                for (i in 0 until arr.length()) {
                    keysToRemove.add(arr.optString(i))
                }
            } else {
                keysToRemove.add(trimmed.removeSurrounding("\""))
            }
            for (logicalKey in keysToRemove) {
                if (logicalKey.isNotEmpty()) {
                    editor.remove(storageKeyFor(tabIndex, logicalKey))
                }
            }
            editor.apply()
        }
    }

    fun getSavedPassword(): String {
        synchronized(lock) {
            val raw = prefs.getString(storageKeyFor(1, "accountPassword"), null) ?: return ""
            return parseWrappedString(raw)
        }
    }

    fun savePassword(password: String) {
        synchronized(lock) {
            val wrapper = JSONObject().put("v", password)
            prefs.edit().putString(storageKeyFor(1, "accountPassword"), wrapper.toString()).apply()
        }
    }

    fun getSelectedCountry(): String {
        synchronized(lock) {
            val raw = prefs.getString(storageKeyFor(1, "selectedCountry"), null) ?: return "US"
            val parsed = parseWrappedString(raw)
            return parsed.ifBlank { "US" }
        }
    }

    fun saveSelectedCountry(countryCode: String) {
        synchronized(lock) {
            val wrapper = JSONObject().put("v", countryCode)
            prefs.edit().putString(storageKeyFor(1, "selectedCountry"), wrapper.toString()).apply()
        }
    }

    fun getSavedAccounts(): List<VaultAccount> {
        synchronized(lock) {
            val rawAccounts = prefs.getString(storageKeyFor(1, "savedAccounts"), null)
                ?: prefs.getString(storageKeyFor(1, "savedCredentials"), null)
                ?: return emptyList()
            return parseAccountsList(rawAccounts)
        }
    }

    fun clearSavedAccounts() {
        synchronized(lock) {
            prefs.edit()
                .remove(storageKeyFor(1, "savedAccounts"))
                .remove(storageKeyFor(1, "savedCredentials"))
                .remove(storageKeyFor(1, "latestCredentials"))
                .apply()
        }
    }

    private fun mergeSavedAccounts(existingRaw: String?, incoming: JSONArray): JSONObject {
        val existingArr = if (existingRaw != null) {
            runCatching { JSONObject(existingRaw).optJSONArray("v") }.getOrNull() ?: JSONArray()
        } else {
            JSONArray()
        }

        val map = LinkedHashMap<String, JSONObject>()
        for (i in 0 until existingArr.length()) {
            val item = existingArr.optJSONObject(i) ?: continue
            val key = "${item.optString("phone")}|${item.optString("twoFaKey")}"
            map[key] = item
        }
        for (i in 0 until incoming.length()) {
            val item = incoming.optJSONObject(i) ?: continue
            val key = "${item.optString("phone")}|${item.optString("twoFaKey")}"
            map[key] = item
        }

        val merged = JSONArray()
        map.values.forEach { merged.put(it) }
        return JSONObject().put("v", merged)
    }

    private fun parseAccountsList(raw: String): List<VaultAccount> {
        return runCatching {
            val arr = JSONObject(raw).optJSONArray("v") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        VaultAccount(
                            phone = o.optString("phone"),
                            password = o.optString("password"),
                            twoFaKey = o.optString("twoFaKey"),
                            initialGmail = o.optString("initialGmail"),
                            email = o.optString("email"),
                            username = o.optString("username"),
                            country = o.optString("country", "US"),
                            createdAt = o.optString("createdAt"),
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun parseWrappedString(raw: String): String {
        return runCatching {
            JSONObject(raw).optString("v", "")
        }.getOrDefault("")
    }

    private fun putRawJsonValue(target: JSONObject, key: String, wrappedRaw: String?) {
        if (wrappedRaw == null) return
        runCatching {
            val obj = JSONObject(wrappedRaw)
            if (obj.has("v")) {
                target.put(key, obj.get("v"))
            }
        }
    }
}
