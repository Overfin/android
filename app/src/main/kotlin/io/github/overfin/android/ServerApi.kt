package io.github.overfin.android

import android.webkit.CookieManager
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * ServerApi is the app's own calls to a server's API, for its downloads: with the sign-in cookies as they are
 * at that moment (the site's, which the server slides), and keeping those the server sends back. Nothing of a
 * request (its address, cookies, ticket) is ever logged.
 */
class ServerApi(private val origin: String) {
    /** Answer is a call's answer: its status (0, no answer), its body, and a refusal's type and detail. */
    class Answer(val status: Int, val body: ByteArray = ByteArray(0)) {
        val text: String get() = String(body, Charsets.UTF_8)
        val ok: Boolean get() = status in 200..299

        private val problem: JSONObject? by lazy {
            try {
                if (status >= 400 && body.isNotEmpty()) JSONObject(text) else null
            } catch (_: JSONException) {
                null
            }
        }
        val type: String? get() = problem?.optString("type")?.takeIf { it.isNotEmpty() }
        val detail: String? get() = problem?.optString("detail")?.takeIf { it.isNotEmpty() }

        fun json(): JSONObject? = try {
            JSONObject(text)
        } catch (_: JSONException) {
            null
        }
    }

    fun get(path: String, limit: Int = JSON_MOST, timeoutMs: Int = TIMEOUT): Answer = call("GET", "/api/v1$path", null, limit, timeoutMs)

    fun post(path: String, body: JSONObject): Answer = call("POST", "/api/v1$path", body, JSON_MOST, TIMEOUT)

    /** image fetches a title's picture at the address the API gave (one of its images only). */
    fun image(address: String): Answer {
        if (!address.startsWith("/api/v1/images/")) return Answer(404)
        return call("GET", address + (if ('?' in address) "&" else "?") + "size=medium", null, JSON_MOST, TIMEOUT)
    }

    /** call asks the server (path from its root); a body past limit isn't read, and counts as no answer. */
    private fun call(method: String, path: String, body: JSONObject?, limit: Int, timeoutMs: Int): Answer {
        val conn = try {
            URL("$origin$path").openConnection() as HttpURLConnection
        } catch (_: IOException) {
            return Answer(0)
        }
        return try {
            conn.requestMethod = method
            conn.instanceFollowRedirects = false
            conn.connectTimeout = TIMEOUT
            conn.readTimeout = timeoutMs
            conn.useCaches = false
            conn.setRequestProperty("Accept", "application/json")
            cookies(origin)?.let { conn.setRequestProperty("Cookie", it) }
            if (body != null) {
                val bytes = body.toString().toByteArray()
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val status = conn.responseCode
            keepCookies(origin, conn.headerFields)
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val read = stream?.use { readAtMost(it, limit) } ?: ByteArray(0)
            if (read.size > limit) Answer(0) else Answer(status, read)
        } catch (_: IOException) {
            Answer(0)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val TIMEOUT = 15_000
        private const val JSON_MOST = 4 shl 20

        /** cookies are the server's sign-in cookies now. */
        fun cookies(origin: String): String? = CookieManager.getInstance().getCookie(origin)

        /** keepCookies keeps the cookies the server sent back (a sliding sign-in) for the site and the next request. */
        fun keepCookies(origin: String, headers: Map<out String?, List<String>>?) {
            val set = headers?.entries?.firstOrNull { it.key.equals("Set-Cookie", ignoreCase = true) }?.value ?: return
            val manager = CookieManager.getInstance()
            set.forEach { manager.setCookie(origin, it) }
            manager.flush()
        }

        // One more byte than limit, to tell a body too big.
        private fun readAtMost(input: java.io.InputStream, limit: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (out.size() <= limit) {
                val n = input.read(buffer, 0, minOf(buffer.size, limit + 1 - out.size()))
                if (n < 0) break
                out.write(buffer, 0, n)
            }
            return out.toByteArray()
        }
    }
}
