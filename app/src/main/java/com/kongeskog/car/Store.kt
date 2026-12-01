package com.kongeskog.car

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import org.json.JSONObject

/**
 * What survives between launches: the credentials and login, the last reading of the car, and the command
 * sessions. Anything secret is stored encrypted by [Vault] and kept decrypted only in memory.
 */
object Store {
    private lateinit var prefs: SharedPreferences
    private var inbox: File? = null

    /** The application, for the few things that need one outside a screen. */
    lateinit var app: Context
        private set
    private val secrets = java.util.concurrent.ConcurrentHashMap<String, String>()

    private const val REFRESH = "refresh"
    private const val ACCESS = "access"
    private const val SECRET = "client_secret"
    private const val COMMAND_KEY = "command_key"
    private const val POSITION = "position"
    private const val BLUETOOTH_KEY = "bluetooth_key"

    @Volatile private var ready = false

    /** Safe to call from anywhere, more than once: the screen and the charge alarm can both start the app. */
    @Synchronized
    fun init(c: Context) {
        if (ready) return
        app = c.applicationContext
        prefs = c.getSharedPreferences("car", Context.MODE_PRIVATE)
        // Only adb and this app can reach this folder. tools/tesla.py leaves credentials and logins here.
        inbox = c.getExternalFilesDir(null)
        val edit = prefs.edit()
        for (name in listOf(REFRESH, ACCESS, SECRET, COMMAND_KEY, POSITION, BLUETOOTH_KEY)) {
            // Versions before the vault kept these readable; move any that are left.
            prefs.getString(name, null)?.let {
                edit.putString("sealed_$name", Vault.seal(it)).remove(name)
                secrets[name] = it
            }
            prefs.getString("sealed_$name", null)?.let { sealed -> Vault.open(sealed)?.let { secrets[name] = it } }
        }
        edit.apply()
        clientId = prefs.getString("client_id", "").orEmpty()
        locationAllowed = prefs.getBoolean("location_allowed", false)
        chargeNotices = prefs.getBoolean("charge_notices", false)
        bluetoothCar = prefs.getString("bluetooth_car", "").orEmpty()
        bluetoothAtLimit = prefs.getBoolean("bluetooth_at_limit", false)
        buzz = prefs.getBoolean("buzz", true)
        quickControls = QuickControl.parse(prefs.getString("quick_controls", null))
        statusBar = prefs.getBoolean("status_bar", false)
        shareSummary = prefs.getBoolean("share_summary", false)
        showRange = prefs.getBoolean("unit_battery_range", false)
        unitChoices = Unit3(choice("unit_miles"), choice("unit_fahrenheit"), choice("unit_psi"))
        approach = prefs.getBoolean("approach", false)
        approachMoved = prefs.getBoolean("approach_moved", false)
        pairedState = prefs.getBoolean("paired", false)
        hasCommandKey = !secrets[COMMAND_KEY].isNullOrBlank()
        ready = true
        hasSecret = !secrets[SECRET].isNullOrBlank()
    }

    private fun secret(name: String) = secrets[name].orEmpty()

    private fun SharedPreferences.Editor.seal(name: String, value: String): SharedPreferences.Editor {
        if (value.isBlank()) {
            secrets.remove(name)
            remove("sealed_$name")
        } else {
            secrets[name] = value
            putString("sealed_$name", Vault.seal(value))
        }
        return this
    }

    /** The Tesla developer app's client ID. Not a secret, and what decides whether the app is set up. */
    var clientId by mutableStateOf("")
        private set

    /** Whether there is a client secret, for the settings screen; the secret itself is never shown. */
    var hasSecret by mutableStateOf(false)
        private set
    val clientSecret get() = secret(SECRET)

    /** The key that signs commands, as the base64 body of its PKCS#8 file; empty if none was set up. */
    val commandKey get() = secret(COMMAND_KEY)

    /** A different client ID is a different account, so everything that came with the old one goes. The same ID only gets its secret replaced. */
    fun saveCredentials(id: String, secret: String) {
        if (id.trim() == clientId && clientId.isNotBlank()) {
            hasSecret = secret.isNotBlank()
            prefs.edit().seal(SECRET, secret.trim()).commit()
            return
        }
        clientId = id.trim()
        hasSecret = secret.isNotBlank()
        pairedState = false
        prefs.edit().putString("client_id", clientId).seal(SECRET, secret.trim()).seal(REFRESH, "").seal(ACCESS, "").seal(POSITION, "")
            .remove("access_expiry").remove("vin").remove("reading").remove("reading_at").remove("paired").commit()
    }

    val refreshToken get() = secret(REFRESH)
    val accessToken get() = secret(ACCESS)

    /** Epoch seconds after which [accessToken] is no good. */
    val accessExpiry get() = prefs.getLong("access_expiry", 0)

    /** Refresh tokens are single use, so the new one is on disk before this returns. */
    fun saveTokens(access: String, expiry: Long, refresh: String?) {
        val edit = prefs.edit().seal(ACCESS, access).putLong("access_expiry", expiry)
        if (!refresh.isNullOrBlank()) edit.seal(REFRESH, refresh)
        edit.commit()
    }

    /** A new owner sign-in, or with an empty [refresh] the end of one. Everything that came with the old one goes. */
    fun signIn(refresh: String) {
        pairedState = false
        prefs.edit().seal(REFRESH, refresh).seal(ACCESS, "").seal(POSITION, "")
            .remove("access_expiry").remove("vin").remove("paired").remove("reading").remove("reading_at").commit()
    }

    /** Whether the sign-in lets the app see where the car is. */
    var locationAllowed by mutableStateOf(false)
        private set

    fun saveScopes(scopes: List<String>) {
        locationAllowed = "vehicle_location" in scopes
        prefs.edit().putBoolean("location_allowed", locationAllowed).apply()
    }

    /** The last place the car reported, kept apart from the reading because Tesla's saved copy has none. */
    fun position(): Position? = try {
        secret(POSITION).takeIf { it.isNotBlank() }?.let { JSONObject(it) }?.let { Position(it.getDouble("lat"), it.getDouble("lon"), it.getLong("at"), it.optString("name").takeIf { n -> n.isNotBlank() }) }
    } catch (e: Exception) {
        null
    }

    fun savePosition(p: Position) {
        prefs.edit().seal(POSITION, JSONObject().put("lat", p.latitude).put("lon", p.longitude).put("at", p.at).put("name", p.name.orEmpty()).toString()).apply()
    }

    /** This phone's own key for talking to the car over Bluetooth, made here and never leaving the phone. */
    val bluetoothKey get() = secret(BLUETOOTH_KEY)

    fun saveBluetoothKey(key: String) {
        prefs.edit().seal(BLUETOOTH_KEY, key).commit()
    }

    /** The VIN of the car that has been seen to accept the Bluetooth key; empty if none. */
    private var bluetoothCar by mutableStateOf("")

    /** Whether the car now being shown has this phone's Bluetooth key. Another car on the account does not. */
    val bluetoothAdded get() = bluetoothCar.isNotBlank() && bluetoothCar == vin

    fun saveBluetoothAdded(added: Boolean) {
        bluetoothCar = if (added) vin else ""
        prefs.edit().putString("bluetooth_car", bluetoothCar).apply()
    }

    /** Whether the line at the foot of each page shows progress and the age of the reading, for finding faults. Problems show regardless. */
    var statusBar by mutableStateOf(false)
        private set

    fun saveStatusBar(on: Boolean) {
        statusBar = on
        prefs.edit().putBoolean("status_bar", on).apply()
    }

    /** Whether the app stays connected to the car when near, so that a pulled handle unlocks it. */
    var approach by mutableStateOf(false)
        private set

    fun saveApproach(on: Boolean) {
        approach = on
        prefs.edit().putBoolean("approach", on).apply()
    }

    /** Whether a locked car is refused when this phone has not been carried for a while, against a relayed signal. */
    var approachMoved by mutableStateOf(false)
        private set

    fun saveApproachMoved(on: Boolean) {
        approachMoved = on
        prefs.edit().putBoolean("approach_moved", on).apply()
    }

    /** The units chosen in the app: miles, Fahrenheit, psi. Null where nothing has been chosen yet. */
    data class Unit3(val miles: Boolean? = null, val fahrenheit: Boolean? = null, val psi: Boolean? = null)

    var unitChoices by mutableStateOf(Unit3())
        private set

    private fun choice(key: String) = if (prefs.contains(key)) prefs.getBoolean(key, true) else null

    fun saveUnits(miles: Boolean, fahrenheit: Boolean, psi: Boolean) {
        unitChoices = Unit3(miles, fahrenheit, psi)
        prefs.edit().putBoolean("unit_miles", miles).putBoolean("unit_fahrenheit", fahrenheit).putBoolean("unit_psi", psi).apply()
    }

    /** The schedule of [kind] as last set from this phone, for the car now shown. The car's own list is not read. */
    fun schedule(kind: Timed): Schedule? = try {
        prefs.getString("schedule_${kind.name}_$vin", null)?.let { JSONObject(it) }?.let {
            Schedule(it.getLong("id"), it.getInt("minutes"), it.getInt("days"), it.getBoolean("enabled"))
        }
    } catch (e: Exception) {
        null
    }

    fun saveSchedule(kind: Timed, s: Schedule) {
        val o = JSONObject().put("id", s.id).put("minutes", s.minutes).put("days", s.days).put("enabled", s.enabled)
        prefs.edit().putString("schedule_${kind.name}_$vin", o.toString()).apply()
    }

    /** Whether other apps on the phone, a home screen for one, may be told the battery level and whether the car is locked. */
    var shareSummary by mutableStateOf(false)
        private set

    fun saveShareSummary(on: Boolean) {
        shareSummary = on
        prefs.edit().putBoolean("share_summary", on).commit()
        SummaryProvider.changed()
    }

    /** Whether the phone buzzes when a command is over. */
    var buzz by mutableStateOf(true)
        private set

    fun saveBuzz(on: Boolean) {
        buzz = on
        prefs.edit().putBoolean("buzz", on).apply()
    }

    /** Whether the battery readout shows estimated range (miles/km) instead of percent. */
    var showRange by mutableStateOf(false)
        private set

    fun saveShowRange(on: Boolean) {
        showRange = on
        prefs.edit().putBoolean("unit_battery_range", on).apply()
    }

    /** The four quick controls shown on the home screen, in order. */
    var quickControls by mutableStateOf(QuickControl.DEFAULT)
        private set

    fun saveQuickControls(controls: List<QuickControl>) {
        val clean = QuickControl.parse(QuickControl.serialize(controls))
        quickControls = clean
        prefs.edit().putString("quick_controls", QuickControl.serialize(clean)).apply()
    }

    /** Whether to say when the car has finished charging. Off unless asked for. */
    var chargeNotices by mutableStateOf(false)
        private set

    fun saveChargeNotices(on: Boolean) {
        chargeNotices = on
        prefs.edit().putBoolean("charge_notices", on).apply()
    }

    /** How many times the charge watch has looked without anything to say. */
    var watchTries: Int
        get() = prefs.getInt("watch_tries", 0)
        set(v) = prefs.edit().putInt("watch_tries", v).apply()

    val usageMonth get() = prefs.getString("usage_month", "").orEmpty()

    fun usageCount(kind: String) = prefs.getInt("usage_$kind", 0)

    /** The month's total as version 1.0 kept it, as one sum with no counts; zero once it has been carried over. */
    fun takeOldUsage(): Double = prefs.getFloat("usage_spent", 0f).toDouble().also { prefs.edit().remove("usage_spent").apply() }

    /** A new month starts every count again. */
    fun saveUsage(month: String, kind: String, count: Int) {
        val edit = prefs.edit()
        if (usageMonth != month) prefs.all.keys.filter { it.startsWith("usage_") }.forEach { edit.remove(it) }
        edit.putString("usage_month", month).putInt("usage_$kind", count).apply()
    }

    var vin: String
        get() = prefs.getString("vin", "").orEmpty()
        set(v) = prefs.edit().putString("vin", v).apply()

    /** How many cars the account had when last asked, so the choice is only offered when there is one to make. */
    var carCount: Int
        get() = prefs.getInt("car_count", 1)
        set(v) = prefs.edit().putInt("car_count", v).apply()

    /** Whether to leave Tesla's servers alone once the month's credit is nearly used, and reach the car by Bluetooth only. */
    var bluetoothAtLimit by mutableStateOf(false)
        private set

    fun saveBluetoothAtLimit(on: Boolean) {
        bluetoothAtLimit = on
        prefs.edit().putBoolean("bluetooth_at_limit", on).apply()
    }

    /** Switches to another car: one on the account, or one whose VIN was typed. What was known about the old one goes. */
    fun chooseCar(vin: String) {
        pairedState = false
        prefs.edit().putString("vin", vin).seal(POSITION, "").remove("reading").remove("reading_at").remove("paired").commit()
    }

    /** Whether Tesla has said this app's key is on the car, so it is asked once and not before every command. */
    var paired: Boolean
        get() = pairedState
        set(v) {
            pairedState = v
            prefs.edit().putBoolean("paired", v).apply()
        }
    private var pairedState by mutableStateOf(false)

    /** Whether there is a command key on this phone; the key itself is never shown. */
    var hasCommandKey by mutableStateOf(false)
        private set

    /**
     * Takes what the PC left over adb, if anything, and removes the files: `setup.json` with the client ID,
     * client secret and command key, and `token.json` with a login. True if anything was taken.
     */
    fun takeDelivery(): Boolean {
        var taken = false
        fun take(name: String, use: (JSONObject) -> Unit) {
            val file = inbox?.let { File(it, name) }?.takeIf { it.exists() } ?: return
            try {
                use(JSONObject(file.readText()))
                taken = true
            } catch (e: Exception) {
                Log.w("Car", "could not take $name left by the PC: $e")
            } finally {
                file.delete()
            }
        }
        take("setup.json") { o ->
            val id = o.getString("client_id")
            // A different account starts clean. The same one, or the first one, keeps any login there is.
            if (clientId.isBlank()) {
                clientId = id
                prefs.edit().putString("client_id", id).commit()
            }
            saveCredentials(id, o.optString("client_secret"))
            prefs.edit().seal(COMMAND_KEY, o.optString("command_key")).commit()
            hasCommandKey = o.optString("command_key").isNotBlank()
        }
        take("token.json") { o -> signIn(o.getString("refresh_token")) }
        return taken
    }

    /** The last `vehicle_data` reading and when it was fetched, in epoch seconds. */
    fun reading(): Pair<JSONObject, Long>? = try {
        prefs.getString("reading", null)?.let { JSONObject(it) to prefs.getLong("reading_at", 0) }
    } catch (e: Exception) {
        null
    }

    /** Saved without the car's position, which is kept encrypted on its own. */
    fun saveReading(o: JSONObject, at: Long) {
        o.remove("drive_state")
        prefs.edit().putString("reading", o.toString()).putLong("reading_at", at).apply()
        SummaryProvider.changed()
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)

    fun session(vin: String, domain: Int): SessionState? = try {
        prefs.getString("session_${vin}_$domain", null)?.let { JSONObject(it) }?.let {
            SessionState(
                unb64(it.getString("public")), unb64(it.getString("epoch")), it.getInt("counter"),
                it.getInt("clock"), it.getLong("zero"), it.getBoolean("detached"),
            )
        }
    } catch (e: Exception) {
        null
    }

    fun saveSession(vin: String, domain: Int, s: SessionState?) {
        val key = "session_${vin}_$domain"
        if (s == null) {
            prefs.edit().remove(key).apply()
            return
        }
        val o = JSONObject().put("public", b64(s.vehiclePublic)).put("epoch", b64(s.epoch)).put("counter", s.counter)
            .put("clock", s.clockTime).put("zero", s.timeZero).put("detached", s.detached)
        // commit, not apply: a counter that is reused after a crash would be rejected by the car.
        prefs.edit().putString(key, o.toString()).commit()
    }
}
