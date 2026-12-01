package com.kongeskog.car

import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** A reply the server refused, with its body. No connection at all is a plain IOException instead. */
class ApiError(val code: Int, val body: String) : Exception("HTTP $code")

object Http {
    /** Blocking request. One log line each, without the query, so request counts can be checked. */
    fun request(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        contentType: String = "application/json",
        timeoutMs: Int? = null,
    ): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = timeoutMs ?: 10_000
        c.readTimeout = timeoutMs ?: 30_000
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        try {
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", contentType)
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            Log.i("Car", "$method ${c.url.host}${c.url.path} $code")
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw ApiError(code, text)
            return text
        } finally {
            c.disconnect()
        }
    }
}

fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

fun nowSeconds() = System.currentTimeMillis() / 1000
