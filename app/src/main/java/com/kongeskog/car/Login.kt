package com.kongeskog.car

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * Signing in to Tesla on the phone itself. Tesla's page opens in the phone's browser; when it is done, Tesla
 * sends the browser to an address on this phone, where the app is listening for a few minutes to take the
 * result. Nothing listens outside the phone.
 */
object Login {
    private const val PORT = 8765
    const val REDIRECT = "http://localhost:$PORT/callback"
    private const val SCOPES = "openid offline_access vehicle_device_data vehicle_location vehicle_cmds vehicle_charging_cmds"
    private const val WAIT_MS = 10 * 60 * 1000

    /** What the sign-in is doing or how it ended; null before the first attempt. */
    var status by mutableStateOf<String?>(null)
        private set

    @Volatile private var sockets = listOf<ServerSocket>()
    private val main = Handler(Looper.getMainLooper())

    fun start(context: Context) {
        stop()
        val state = randomBytes(16).joinToString("") { "%02x".format(it) }
        // "localhost" may mean either loopback address to the browser, so listen on both.
        sockets = listOf("127.0.0.1", "::1").mapNotNull { address ->
            try {
                ServerSocket(PORT, 4, InetAddress.getByName(address)).also { it.soTimeout = WAIT_MS }
            } catch (e: Exception) {
                Log.i("Car", "not listening on $address: $e")
                null
            }
        }
        if (sockets.isEmpty()) {
            status = "Could not start the sign-in"
            return
        }
        sockets.forEach { socket -> thread(isDaemon = true) { listen(socket, state) } }
        val url = "https://auth.tesla.com/oauth2/v3/authorize?response_type=code&client_id=${enc(Store.clientId)}" +
            "&redirect_uri=${enc(REDIRECT)}&scope=${enc(SCOPES)}&state=$state&prompt_missing_scopes=true"
        status = "Waiting for the sign-in"
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            stop()
            status = "No browser on this phone"
        }
    }

    @Synchronized
    private fun stop() {
        val old = sockets
        sockets = emptyList()
        old.forEach { runCatching { it.close() } }
    }

    private fun listen(server: ServerSocket, state: String) {
        try {
            while (true) {
                val socket = server.accept()
                // A browser may open a connection and say nothing, or drop it. That is not the answer; keep listening.
                val query = try {
                    socket.use { answer(it) }
                } catch (e: Exception) {
                    null
                } ?: continue
                finish(query, state)
                return
            }
        } catch (e: Exception) {
            // Closed by the other listener finishing, by a new attempt, or after the wait ran out.
            if (sockets.contains(server)) main.post { if (status == "Waiting for the sign-in") status = "Not signed in" }
        } finally {
            runCatching { server.close() }
        }
    }

    /** Answers one browser request. Returns the query string if it was the redirect from Tesla. */
    private fun answer(socket: Socket): Map<String, String>? {
        socket.soTimeout = 10_000
        val target = socket.getInputStream().bufferedReader().readLine()?.split(' ')?.getOrNull(1).orEmpty()
        val hit = target.substringBefore('?') == "/callback"
        val body = if (hit) "<!doctype html><meta name=viewport content='width=device-width'><h2>Done. Go back to Car.</h2>" else ""
        socket.getOutputStream().write(
            ("HTTP/1.1 ${if (hit) "200 OK" else "404 Not Found"}\r\nContent-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body").toByteArray(),
        )
        if (!hit) return null
        return target.substringAfter('?', "").split('&').filter { '=' in it }.associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
    }

    private fun finish(query: Map<String, String>, state: String) {
        val outcome = try {
            val code = query["code"]
            when {
                query["state"] != state -> "That sign-in was not started here"
                code == null -> "Tesla did not grant access"
                else -> {
                    val reply = Http.request(
                        "POST", "https://fleet-auth.prd.vn.cloud.tesla.com/oauth2/v3/token",
                        body = "grant_type=authorization_code&client_id=${enc(Store.clientId)}" +
                            "&client_secret=${enc(Store.clientSecret)}&code=${enc(code)}" +
                            "&audience=${enc(BuildConfig.API_BASE)}&redirect_uri=${enc(REDIRECT)}",
                        contentType = "application/x-www-form-urlencoded",
                    )
                    val token = JSONObject(reply).optString("refresh_token")
                    if (token.isBlank()) "Tesla gave no lasting sign-in" else {
                        Store.signIn(token)
                        null
                    }
                }
            }
        } catch (e: ApiError) {
            Log.w("Car", "sign-in refused: ${e.code} ${e.body.take(200)}")
            "Tesla refused the sign-in (${e.code})"
        } catch (e: Exception) {
            "No connection"
        }
        stop()
        main.post {
            status = outcome
            if (outcome == null) {
                Repo.init()
                Repo.resume()
            }
        }
    }
}
