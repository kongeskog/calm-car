package com.kongeskog.car

import com.tesla.generated.universalmessage.UniversalMessage.MessageFault_E
import com.tesla.generated.universalmessage.UniversalMessage.RoutableMessage
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * One token renewal at a time in the whole app, not per [Fleet]: a refresh token works once, and the charge
 * watch makes a [Fleet] of its own.
 */
private val tokens = Mutex()

/** When each car was last seen online, in epoch seconds. Shared across [Fleet] instances and trusted for a minute per VIN. */
private val seenOnline = java.util.concurrent.ConcurrentHashMap<String, Long>()

/** The login is gone or was never there. Signing in again happens on the PC. */
class SignedOut : Exception("Not signed in")

/**
 * Tesla's Fleet API. Reading uses plain REST; commands go through `signed_command`, wrapped by [Session].
 * Every URL and JSON field of the API that is not in [parseState] is in this file.
 */
class Fleet(
    private val base: String,
    private val key: CommandKey?,
    private val timeoutMs: Int? = null,
    private val onVehicleAccessError: (() -> Unit)? = null,
) : CarLink {

    private suspend fun token(failedToken: String? = null): String = tokens.withLock {
        repeat(2) {
            val current = Store.accessToken
            if (current.isNotBlank() && current != failedToken && Store.accessExpiry > nowSeconds() + 60) return current
            // An owner's login, when the PC has handed one over; otherwise the app's own identity, which Tesla
            // lets act on the cars of the account the developer app belongs to.
            val refresh = Store.refreshToken
            val secret = Store.clientSecret
            val form = when {
                refresh.isNotBlank() -> "grant_type=refresh_token&client_id=${enc(Store.clientId)}&refresh_token=${enc(refresh)}"
                secret.isNotBlank() ->
                    "grant_type=client_credentials&client_id=${enc(Store.clientId)}&client_secret=${enc(secret)}" +
                        "&scope=${enc(SCOPES)}&audience=${enc(base)}"
                else -> throw SignedOut()
            }
            val reply = try {
                Http.request("POST", "$AUTH/oauth2/v3/token", body = form, contentType = "application/x-www-form-urlencoded", timeoutMs = timeoutMs)
            } catch (e: ApiError) {
                if (e.code == 400 || e.code == 401) {
                    if (refresh.isBlank()) throw CarError("Tesla rejected the client ID or secret")
                    // Someone else renewed or signed in meanwhile: use their access token or retry with the new refresh token.
                    if (Store.refreshToken.isNotBlank() && Store.refreshToken != refresh) {
                        Store.accessToken.takeIf { it.isNotBlank() }?.let { return it }
                        return@repeat
                    }
                    // The refresh token was used up or revoked. It cannot be recovered from here.
                    android.util.Log.w("Car", "token refresh rejected (${e.code}): ${e.body.take(200)}")
                    Store.signIn("", byUser = false)
                    throw SignedOut()
                }
                throw explain(e)
            }
            val o = JSONObject(reply)
            val access = o.getString("access_token")
            Store.saveTokens(access, nowSeconds() + o.optLong("expires_in", 3600), o.optString("refresh_token"))
            Store.saveScopes(scopes(access))
            return access
        }
        throw SignedOut()
    }

    /** The permissions inside an access token, which is a JWT. Empty if it cannot be read. */
    private fun scopes(token: String): List<String> = try {
        val claims = JSONObject(String(Base64.getUrlDecoder().decode(token.split('.')[1])))
        claims.getJSONArray("scp").let { a -> List(a.length()) { a.getString(it) } }
    } catch (e: Exception) {
        emptyList()
    }

    private suspend fun call(method: String, path: String, body: JSONObject? = null): JSONObject = withContext(Dispatchers.IO) {
        val billed = Usage.kind(path)
        if (billed != null && !Usage.allows(billed)) throw CarError("This month's Tesla budget is used up")
        var usedToken: String? = null
        suspend fun once(failedToken: String?) = try {
            val tok = token(failedToken).also { usedToken = it }
            Http.request(
                method, base + path,
                // Tesla answers 406 without the content type, even on requests with no body.
                mapOf("Authorization" to "Bearer $tok", "Content-Type" to "application/json"), body?.toString(),
                timeoutMs = timeoutMs,
            ).also { billed?.let(Usage::record) }
        } catch (e: ApiError) {
            if (e.code < 500) billed?.let(Usage::record)
            throw e
        }
        val text = try {
            once(null)
        } catch (e: ApiError) {
            if (e.code != 401) throw explain(e, path)
            try {
                once(usedToken)
            } catch (again: ApiError) {
                throw explain(again, path, afterRefresh = true)
            }
        }
        JSONObject(text)
    }

    private fun explain(e: ApiError, path: String = "", afterRefresh: Boolean = false): Exception {
        val said = try {
            JSONObject(e.body).optString("error")
        } catch (x: Exception) {
            ""
        }
        if (e.code in setOf(401, 403, 404) && !isAccountAuthPath(path)) {
            onVehicleAccessError?.invoke()
        }
        return when (e.code) {
            408 -> Asleep()
            401 -> if (shouldTreat401AsSignedOut(path, afterRefresh, Store.refreshToken.isNotBlank())) {
                SignedOut()
            } else {
                CarError(said.take(90).ifBlank { "Tesla denied access to this car" })
            }
            402 -> CarError("Tesla's API billing limit is reached")
            412 -> CarError("The app is not registered with Tesla for this region")
            421 -> CarError("The account belongs to another Tesla region")
            422 -> CarError("The car does not accept signed commands")
            429 -> CarError("Too many requests. Wait a moment.")
            in 500..599 -> CarError("Tesla is not responding (${e.code})")
            else -> CarError(said.take(90).ifBlank { "Tesla refused the request (${e.code})" })
        }
    }

    override suspend fun cars(): List<CarRef> {
        val cars = call("GET", "/api/1/vehicles").optJSONArray("response")
        if (cars == null || cars.length() == 0) throw CarError("No car on this Tesla account")
        return parseVehicleRefs(cars)
    }

    /**
     * Asking whether the car is online and reading Tesla's saved copy are both free and never wake it; only
     * the live reading of an online car is billed. When Tesla marks the car `in_service`, `service_data` is
     * checked for an estimated completion time or stage.
     */
    override suspend fun state(vin: String): Reading {
        val status = check(vin)
        // Near the budget, looking falls back to Tesla's free saved copy.
        val reading = if (status.online && Usage.allows(Usage.Kind.READ)) {
            try {
                // The position rides along in the same request, so it costs nothing extra.
                val blocks = if (Store.locationAllowed) "$BLOCKS;location_data" else BLOCKS
                val live = call("GET", "/api/1/vehicles/$vin/vehicle_data?endpoints=" + enc(blocks)).getJSONObject("response")
                if (live.optString("vin").isBlank()) live.put("vin", vin)
                seenOnline[vin] = nowSeconds()
                Reading(live, nowSeconds(), false)
            } catch (e: Asleep) {
                // It fell asleep in between; fall through to the saved copy.
                seenOnline.remove(vin)
                savedOrServiceStub(vin, status.inService)
            } catch (e: CarError) {
                if (!status.inService) throw e
                savedOrServiceStub(vin, inService = true)
            }
        } else {
            savedOrServiceStub(vin, status.inService)
        }
        val inService = status.inService || reading.data.optBoolean("in_service", false)
        reading.data.put("in_service", inService)
        if (inService) {
            serviceData(vin)?.let { reading.data.put("service_data", it) }
        } else {
            reading.data.remove("service_data")
        }
        return reading
    }

    private suspend fun savedOrServiceStub(vin: String, inService: Boolean): Reading = try {
        saved(vin)
    } catch (e: Asleep) {
        if (!inService) throw e
        Reading(JSONObject().put("vin", vin), nowSeconds(), true)
    }

    /** Optional details of an active service visit (`service_etc`, `service_status`). Only called while in service. */
    private suspend fun serviceData(vin: String): JSONObject? {
        if (!Usage.allows(Usage.Kind.READ)) return null
        return try {
            call("GET", "/api/1/vehicles/$vin/service_data").optJSONObject("response")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun alerts(vin: String): List<VehicleAlert> {
        val body = call("GET", "/api/1/vehicles/$vin/recent_alerts").optJSONObject("response")
        return parseAlerts(body)
    }

    /** Tesla's saved copy of the car: free, never wakes it, and may be some hours old. */
    suspend fun saved(vin: String): Reading {
        val saved = try {
            call("GET", "/api/1/vehicles/$vin/vehicle_data_cached").getJSONObject("response")
        } catch (e: CarError) {
            throw Asleep()
        }
        // Each block carries its own time in milliseconds; the reading is as old as its oldest block.
        val at = BLOCKS.split(';').mapNotNull { saved.optJSONObject(it)?.optLong("timestamp")?.takeIf { t -> t > 0 } }.minOrNull()
        // Tesla's saved copy does not say whose it is. Everything that joins it to an earlier reading goes by the VIN.
        saved.put("vin", vin)
        return Reading(saved, at?.div(1000) ?: throw Asleep(), true)
    }

    private data class VehicleCheck(val online: Boolean, val inService: Boolean)

    /** Checks whether the car is online and whether it is in service. Free and never wakes it. */
    private suspend fun check(vin: String, reply: JSONObject? = null): VehicleCheck {
        val resp = (reply ?: call("GET", "/api/1/vehicles/$vin")).optJSONObject("response")
        val online = resp?.optString("state") == "online"
        val inService = resp?.optBoolean("in_service", false) == true
        if (online) seenOnline[vin] = nowSeconds() else seenOnline.remove(vin)
        return VehicleCheck(online = online, inService = inService)
    }

    override suspend fun wake(vin: String): Boolean {
        // A wake is the dearest request there is, so never for an in-service or already-awake car.
        val before = check(vin)
        if (before.inService) throw CarError("Car is in service")
        if (before.online) return true
        val waking = check(vin, call("POST", "/api/1/vehicles/$vin/wake_up"))
        if (waking.inService) throw CarError("Car is in service")
        if (waking.online) return true
        // Tesla says a car takes 10 to 60 seconds to connect. Asking for its state does not cost a second wake.
        repeat(15) {
            delay(4000)
            val now = check(vin)
            if (now.inService) throw CarError("Car is in service")
            if (now.online) return true
        }
        return false
    }

    /**
     * Whether this app's key is on the car, asked of Tesla for free the first time, so that a command the
     * car is bound to reject is never sent and billed.
     */
    private suspend fun requirePaired(vin: String) {
        if (Store.paired(vin)) return
        if (!askPaired(vin)) throw CarError(NOT_PAIRED)
    }

    /** Asks Tesla afresh whether this app's key is on the car, and remembers the answer. Free. */
    suspend fun askPaired(vin: String): Boolean {
        val status = call("POST", "/api/1/vehicles/fleet_status", JSONObject().put("vins", org.json.JSONArray().put(vin)))
            .optJSONObject("response")
        val paired = status?.optJSONArray("key_paired_vins")
        val yes = paired != null && (0 until paired.length()).any { paired.optString(it) == vin }
        Store.setPaired(vin, yes)
        return yes
    }

    private suspend fun exchange(vin: String, message: RoutableMessage): RoutableMessage {
        val body = JSONObject().put("routable_message", Base64.getEncoder().encodeToString(message.toByteArray()))
        val reply = call("POST", "/api/1/vehicles/$vin/signed_command", body).getString("response")
        return RoutableMessage.parseFrom(Base64.getDecoder().decode(reply))
    }

    override suspend fun send(vin: String, command: Command) {
        val key = key ?: throw CarError("This phone has no command key")
        requirePaired(vin)
        // A command to a sleeping or in-service car is refused (or unwelcome in the bay), so check for free first.
        if (nowSeconds() - (seenOnline[vin] ?: 0L) > 60) {
            val status = check(vin)
            if (status.inService) throw CarError("Car is in service")
            if (!status.online) throw Asleep()
        }
        val encoded = command.encode()
        val domain = encoded.domain
        val session = Session(key, vin, domain, ::nowSeconds, Store.session(vin, domain.number))
        fun save() = Store.saveSession(vin, domain.number, session.export())
        var last: Exception = CarError("The car did not answer")
        repeat(4) { attempt ->
            if (attempt > 0) delay(1000)
            var resynced = false
            try {
                if (!session.ready) {
                    val hello = session.hello()
                    val reply = exchange(vin, hello.message)
                    if (!session.accept(hello, reply)) {
                        val fault = reply.signedMessageStatus.signedMessageFault
                        throw if (fault != MessageFault_E.MESSAGEFAULT_ERROR_NONE) Fault(fault) else Untrusted("no session info")
                    }
                }
                val out = session.authorize(encoded.payload, COMMAND_LIFETIME)
                save() // the counter is spent whether or not the request arrives
                val reply = exchange(vin, out.message)
                resynced = session.accept(out, reply)
                if (resynced) save()
                val opened = session.open(out, reply)
                seenOnline[vin] = nowSeconds()
                checkReply(domain, opened)
                return
            } catch (e: Asleep) {
                seenOnline.remove(vin)
                throw e
            } catch (e: Fault) {
                if (e.code == MessageFault_E.MESSAGEFAULT_ERROR_UNKNOWN_KEY_ID) Store.setPaired(vin, false)
                if (e.code !in RETRY) throw explain(e)
                // The car normally sends its current session along with these; without it, start over.
                if (e.code in DESYNC && !resynced) {
                    session.forget()
                    save()
                }
                last = explain(e)
            } catch (e: Busy) {
                last = CarError("The car is busy. Try again.")
            } catch (e: Untrusted) {
                throw CarError("The car's reply could not be verified")
            }
        }
        throw last
    }

    private fun explain(e: Fault) = CarError(
        when (e.code) {
            MessageFault_E.MESSAGEFAULT_ERROR_UNKNOWN_KEY_ID -> NOT_PAIRED
            MessageFault_E.MESSAGEFAULT_ERROR_INACTIVE_KEY -> "This app's key is disabled in the car"
            MessageFault_E.MESSAGEFAULT_ERROR_INSUFFICIENT_PRIVILEGES -> "The car does not allow that right now"
            MessageFault_E.MESSAGEFAULT_ERROR_REMOTE_ACCESS_DISABLED -> "Mobile access is turned off in the car"
            else -> "The car rejected the command (${words(e.code.name.removePrefix("MESSAGEFAULT_ERROR_"))})"
        },
    )

    private companion object {
        const val NOT_PAIRED = "This app's key is not paired with the car"
        const val AUTH = "https://fleet-auth.prd.vn.cloud.tesla.com"
        const val SCOPES = "openid vehicle_device_data vehicle_cmds vehicle_charging_cmds"
        const val BLOCKS = "charge_state;climate_state;vehicle_state;gui_settings;vehicle_config"

        /** Seconds a command stays valid. Long enough for a slow connection, short enough not to act late. */
        const val COMMAND_LIFETIME = 15

        val DESYNC = setOf(
            MessageFault_E.MESSAGEFAULT_ERROR_INVALID_SIGNATURE,
            MessageFault_E.MESSAGEFAULT_ERROR_INVALID_TOKEN_OR_COUNTER,
            MessageFault_E.MESSAGEFAULT_ERROR_INCORRECT_EPOCH,
            MessageFault_E.MESSAGEFAULT_ERROR_TIME_EXPIRED,
            MessageFault_E.MESSAGEFAULT_ERROR_TIME_TO_LIVE_TOO_LONG,
        )

        /** The faults Tesla's client retries. */
        val RETRY = DESYNC + setOf(
            MessageFault_E.MESSAGEFAULT_ERROR_BUSY,
            MessageFault_E.MESSAGEFAULT_ERROR_TIMEOUT,
            MessageFault_E.MESSAGEFAULT_ERROR_INTERNAL,
        )
    }
}

/** True for account-level endpoints where a 401 after token refresh means the account login is invalid. */
internal fun isAccountAuthPath(path: String): Boolean {
    val clean = path.substringBefore('?').trimEnd('/')
    return clean.isEmpty() || clean == "/api/1/vehicles"
}

/**
 * Decides whether an HTTP 401 should sign the whole app out.
 * When OAuth token refresh just succeeded ([afterRefresh] and [hasRefreshToken]), a 401 on a specific vehicle
 * path (such as a returned/revoked service loaner) indicates denied access to that vehicle rather than a signed-out account.
 */
internal fun shouldTreat401AsSignedOut(path: String, afterRefresh: Boolean, hasRefreshToken: Boolean): Boolean =
    !afterRefresh || !hasRefreshToken || isAccountAuthPath(path)

/** Parses Tesla's `GET /api/1/vehicles` `response` array, detecting loaners and in-service status. */
fun parseVehicleRefs(cars: org.json.JSONArray): List<CarRef> = List(cars.length()) { cars.getJSONObject(it) }.map { o ->
    val loaner = o.optString("share_type_s").equals("TESLA_FLEET_CUSTOMER", ignoreCase = true)
    val rawName = if (o.isNull("display_name")) "" else o.optString("display_name").trim()
    CarRef(
        vin = o.getString("vin").trim().uppercase(),
        name = rawName.ifBlank { if (loaner) "Loaner" else "Car" },
        inService = o.optBoolean("in_service", false),
        loaner = loaner,
    )
}
