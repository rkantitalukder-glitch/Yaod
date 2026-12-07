package com.example.engine

import android.content.Context
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class OkHttpBridgeClient(private val context: Context) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun executeFetch(
        url: String,
        method: String,
        headersJson: String,
        body: String,
    ): JSONObject {
        // Serve bundled extension assets (such as assets/selfie.jpg) cleanly
        if (url.startsWith("app-asset://") || url.startsWith("https://appassets.androidplatform.net/assets/")) {
            val relPath = url
                .removePrefix("app-asset://")
                .removePrefix("https://appassets.androidplatform.net/assets/")
                .removePrefix("assets/")
                .trimStart('/')
            return runCatching {
                val bytes = context.assets.open(relPath).use { it.readBytes() }
                val mime = when {
                    relPath.endsWith(".jpg", true) || relPath.endsWith(".jpeg", true) -> "image/jpeg"
                    relPath.endsWith(".png", true) -> "image/png"
                    relPath.endsWith(".json", true) -> "application/json"
                    relPath.endsWith(".js", true) -> "application/javascript"
                    else -> "application/octet-stream"
                }
                JSONObject().apply {
                    put("ok", true)
                    put("status", 200)
                    put("statusText", "OK")
                    put("mimeType", mime)
                    put("headers", JSONObject().put("content-type", mime))
                    put("bodyBase64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                }
            }.getOrElse { err ->
                JSONObject().apply {
                    put("ok", false)
                    put("status", 404)
                    put("statusText", err.message ?: "Not Found")
                    put("mimeType", "text/plain")
                    put("headers", JSONObject())
                    put("bodyBase64", "")
                }
            }
        }

        val reqBuilder = Request.Builder().url(url)
        var contentType = "application/json; charset=utf-8"

        val headersObj = runCatching { JSONObject(headersJson) }.getOrDefault(JSONObject())
        val keys = headersObj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = headersObj.optString(key)
            if (key.equals("content-type", ignoreCase = true)) {
                contentType = value
            }
            reqBuilder.header(key, value)
        }

        val upperMethod = method.uppercase()
        if (upperMethod == "GET" || upperMethod == "HEAD") {
            reqBuilder.method(upperMethod, null)
        } else {
            val reqBody = body.toRequestBody(contentType.toMediaTypeOrNull())
            reqBuilder.method(upperMethod, reqBody)
        }

        client.newCall(reqBuilder.build()).execute().use { response ->
            val respBytes = response.body?.bytes() ?: ByteArray(0)
            val respMime = response.header("Content-Type") ?: "application/json"
            val respHeaders = JSONObject()
            for (name in response.headers.names()) {
                respHeaders.put(name.lowercase(), response.header(name) ?: "")
            }
            return JSONObject().apply {
                put("ok", response.isSuccessful)
                put("status", response.code)
                put("statusText", response.message)
                put("mimeType", respMime)
                put("headers", respHeaders)
                put("bodyBase64", Base64.encodeToString(respBytes, Base64.NO_WRAP))
            }
        }
    }
}
