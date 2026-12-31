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
 * What survives between launches: the credentials and login, the vehicle registry, per-vehicle readings,
 * positions, Bluetooth phone keys, approach settings, schedules, and command sessions. Anything secret is
 * stored encrypted by [Vault] and kept decrypted only in memory.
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

    private const val SAVED_CARS = "saved_cars"
    private const val BLUETOOTH_CARS = "bluetooth_cars"
    private const val APPROACH_CARS = "approach_cars"
    private const val PAIRED_VINS = "paired_vins"

    @Volatile private var ready = false

    /** Safe to call from anywhere, more than once: the screen, charge alarm, and phone key service can all start the app. */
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
        // Load all per-VIN sealed positions into memory cache.
        for ((k, v) in prefs.all) {
            if (k.startsWith("sealed_${POSITION}_") && v is String) {
                Vault.open(v)?.let { secrets[k.removePrefix("sealed_")] = it }
            }
        }
        edit.apply()

        clientId = prefs.getString("client_id", "").orEmpty()
        locationAllowed = prefs.getBoolean("location_allowed", false)
        chargeNotices = prefs.getBoolean("charge_notices", false)
        bluetoothAtLimit = prefs.getBoolean("bluetooth_at_limit", false)
        buzz = prefs.getBoolean("buzz", true)
        quickControls = QuickControl.parse(prefs.getString("quick_controls", null))
        statusBar = prefs.getBoolean("status_bar", false)
        shareSummary = prefs.getBoolean("share_summary", false)
        showRange = prefs.getBoolean("unit_battery_range", false)
        unitChoices = Unit3(choice("unit_miles"), choice("unit_fahrenheit"), choice("unit_psi"))
        approachMoved = prefs.getBoolean("approach_moved", false)

        migrateSingleCarPrefsIfNeeded()

        vinState = prefs.getString("vin", "").orEmpty()
        savedCars = SavedCar.parseList(prefs.getString(SAVED_CARS, null))
        bluetoothCars = readVinSet(BLUETOOTH_CARS)
        approachCars = readVinSet(APPROACH_CARS)
        pairedVins = readVinSet(PAIRED_VINS)

        // Ensure active VIN points at an existing vehicle when vehicles exist.
        if (vinState.isBlank() && savedCars.isNotEmpty()) {
            vinState = savedCars.first().vin
            prefs.edit().putString("vin", vinState).apply()
        }
        // Carry over any pre-v1.6.0 unkeyed schedules that were left behind by earlier migrations.
        if (vinState.isNotBlank()) {
            val schedEdit = prefs.edit()
            var moved = false
            for (kind in Timed.entries) {
                val oldKey = "schedule_${kind.name}"
                val raw = prefs.getString(oldKey, null) ?: continue
                val newKey = "schedule_${kind.name}_$vinState"
                if (!prefs.contains(newKey)) schedEdit.putString(newKey, raw)
                schedEdit.remove(oldKey)
                moved = true
            }
            if (moved) schedEdit.apply()
        }

        hasCommandKey = !secrets[COMMAND_KEY].isNullOrBlank()
        hasSecret = !secrets[SECRET].isNullOrBlank()
        hasRefreshToken = !secrets[REFRESH].isNullOrBlank()
        signedOutByUser = prefs.getBoolean("signed_out_by_user", false)
        ready = true
    }

    /**
     * One-time seamless migration from v1.5.2 single-car keys (`reading`, `sealed_position`, `paired`,
     * `bluetooth_car`, `approach`, `watch_tries`) into per-VIN keys and `saved_cars`.
     */
    private fun migrateSingleCarPrefsIfNeeded() {
        if (prefs.contains(SAVED_CARS)) return
        val edit = prefs.edit()
        val oldVin = prefs.getString("vin", "").orEmpty().trim().uppercase()
        val oldBtCar = prefs.getString("bluetooth_car", "").orEmpty().trim().uppercase()
        val oldApproach = prefs.getBoolean("approach", false)
        val oldPaired = prefs.getBoolean("paired", false)
        val oldReading = prefs.getString("reading", null)
        val oldReadingAt = prefs.getLong("reading_at", 0L)
        val oldPos = secrets[POSITION].orEmpty()
        val oldTries = prefs.getInt("watch_tries", 0)

        val cars = ArrayList<SavedCar>()
        if (oldVin.isNotBlank()) {
            val extractedName = runCatching {
                oldReading?.let { JSONObject(it) }?.let { o ->
                    if (o.optString("vin").equals(oldVin, ignoreCase = true)) {
                        o.optJSONObject("vehicle_state")?.optString("vehicle_name")?.takeIf { it.isNotBlank() }
                            ?: o.optString("display_name").takeIf { it.isNotBlank() }
                    } else null
                }
            }.getOrNull().orEmpty()
            val hasAccount = clientId.isNotBlank()
            cars += SavedCar(
                vin = oldVin,
                fleetName = if (hasAccount) extractedName else "",
                customName = if (!hasAccount) extractedName else "",
                fromFleet = hasAccount,
                manual = !hasAccount,
            )
            if (oldReading != null) {
                val matches = runCatching { JSONObject(oldReading).optString("vin") == oldVin }.getOrDefault(true)
                if (matches) {
                    edit.putString(readingKey(oldVin), oldReading).putLong(readingAtKey(oldVin), oldReadingAt)
                }
            }
            if (oldPos.isNotBlank()) edit.seal(positionKey(oldVin), oldPos)
            if (oldPaired) edit.putStringSet(PAIRED_VINS, setOf(oldVin))
            if (oldTries > 0) edit.putInt(watchTriesKey(oldVin), oldTries)
        }

        if (oldBtCar.isNotBlank()) {
            if (cars.none { it.vin == oldBtCar }) {
                cars += SavedCar(vin = oldBtCar, fromFleet = clientId.isNotBlank(), manual = clientId.isBlank())
            }
            edit.putStringSet(BLUETOOTH_CARS, setOf(oldBtCar))
            if (oldApproach) edit.putStringSet(APPROACH_CARS, setOf(oldBtCar))
        }

        edit.putString(SAVED_CARS, SavedCar.serializeList(cars))
            .remove("reading").remove("reading_at").remove("paired")
            .remove("bluetooth_car").remove("approach").remove("watch_tries")
            .seal(POSITION, "")
            .commit()
    }

    private fun readVinSet(key: String): Set<String> =
        prefs.getStringSet(key, emptySet())?.mapNotNull { it.trim().uppercase().takeIf(String::isNotBlank) }?.toSet().orEmpty()

    private fun readingKey(vin: String) = "reading_$vin"
    private fun readingAtKey(vin: String) = "reading_at_$vin"
    private fun positionKey(vin: String) = "${POSITION}_$vin"
    private fun watchTriesKey(vin: String) = "watch_tries_$vin"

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

    private fun SharedPreferences.Editor.purgeVinData(vin: String): SharedPreferences.Editor {
        remove(readingKey(vin))
        remove(readingAtKey(vin))
        seal(positionKey(vin), "")
        remove(watchTriesKey(vin))
        for (kind in Timed.entries) remove("schedule_${kind.name}_$vin")
        prefs.all.keys.filter { it.startsWith("session_${vin}_") }.forEach { remove(it) }
        return this
    }

    /** The Tesla developer app's client ID. Not a secret, and what decides whether a Tesla account is configured. */
    var clientId by mutableStateOf("")
        private set

    /** Whether there is a client secret, for the settings screen; the secret itself is never shown. */
    var hasSecret by mutableStateOf(false)
        private set
    val clientSecret get() = secret(SECRET)

    /** The key that signs commands, as the base64 body of its PKCS#8 file; empty if none was set up. */
    val commandKey get() = secret(COMMAND_KEY)

    /** Whether the phone holds a Tesla OAuth refresh token (reactive for Compose). */
    var hasRefreshToken by mutableStateOf(false)
        private set

    /** True when the user explicitly tapped Sign out rather than Tesla revoking/expiring the token. */
    var signedOutByUser by mutableStateOf(false)
        private set

    /** True when a Tesla developer app is configured on this phone but its sign-in expired or was revoked. */
    val accountNeedsSignIn: Boolean
        get() = needsTeslaSignIn(clientId, hasRefreshToken, signedOutByUser)

    /** A different client ID is a different account, so Fleet-only data from the old one goes while manual/BLE cars stay. */
    fun saveCredentials(id: String, secret: String) {
        if (id.trim() == clientId && clientId.isNotBlank()) {
            hasSecret = secret.isNotBlank()
            prefs.edit().seal(SECRET, secret.trim()).commit()
            return
        }
        clientId = id.trim()
        hasSecret = secret.isNotBlank()
        hasRefreshToken = false
        signedOutByUser = false
        val (kept, removed) = CarRegistry.afterSignOut(savedCars, bluetoothCars)
        savedCars = kept
        pairedVins = emptySet()
        val nextVin = if (vinState in kept.map { it.vin }) vinState else kept.firstOrNull()?.vin.orEmpty()
        vinState = nextVin
        val edit = prefs.edit()
            .putString("client_id", clientId)
            .seal(SECRET, secret.trim())
            .seal(REFRESH, "")
            .seal(ACCESS, "")
            .putBoolean("signed_out_by_user", false)
            .remove("access_expiry")
            .putString(SAVED_CARS, SavedCar.serializeList(kept))
            .putStringSet(PAIRED_VINS, emptySet())
            .putString("vin", nextVin)
        removed.forEach { edit.purgeVinData(it) }
        edit.commit()
        SummaryProvider.changed()
    }

    val refreshToken get() = secret(REFRESH)
    val accessToken get() = secret(ACCESS)

    /** Epoch seconds after which [accessToken] is no good. */
    val accessExpiry get() = prefs.getLong("access_expiry", 0)

    /** Refresh tokens are single use, so the new one is on disk before this returns. */
    fun saveTokens(access: String, expiry: Long, refresh: String?) {
        val edit = prefs.edit().seal(ACCESS, access).putLong("access_expiry", expiry)
        if (!refresh.isNullOrBlank()) {
            edit.seal(REFRESH, refresh)
            hasRefreshToken = true
            signedOutByUser = false
            edit.putBoolean("signed_out_by_user", false)
        }
        edit.commit()
    }

    /**
     * A new owner sign-in, or with an empty [refresh] the end of one. Fleet-only vehicles from the old login
     * go, while manually added and Bluetooth-paired vehicles stay intact. Pass [byUser] = true only when the
     * user explicitly signed out so automatic token revocations (e.g. after an email or password change) stay
     * visible on the Home screen instead of silently dropping into Bluetooth-only mode.
     */
    fun signIn(refresh: String, byUser: Boolean = false) {
        val signed = refresh.isNotBlank()
        hasRefreshToken = signed
        signedOutByUser = !signed && byUser
        val (kept, removed) = CarRegistry.afterSignOut(savedCars, bluetoothCars)
        savedCars = kept
        pairedVins = emptySet()
        // On fresh sign-in, clear active VIN only if it was removed (or if none is set); Fleet sync will pick up the account's cars.
        val nextVin = if (signed) {
            if (vinState in kept.map { it.vin }) vinState else ""
        } else {
            if (vinState in kept.map { it.vin }) vinState else kept.firstOrNull()?.vin.orEmpty()
        }
        vinState = nextVin
        val edit = prefs.edit()
            .seal(REFRESH, refresh)
            .seal(ACCESS, "")
            .putBoolean("signed_out_by_user", signedOutByUser)
            .remove("access_expiry")
            .putString(SAVED_CARS, SavedCar.serializeList(kept))
            .putStringSet(PAIRED_VINS, emptySet())
            .putString("vin", nextVin)
        removed.forEach { edit.purgeVinData(it) }
        edit.commit()
        SummaryProvider.changed()
    }

    /** Whether the sign-in lets the app see where the car is. */
    var locationAllowed by mutableStateOf(false)
        private set

    fun saveScopes(scopes: List<String>) {
        locationAllowed = "vehicle_location" in scopes
        prefs.edit().putBoolean("location_allowed", locationAllowed).apply()
    }

    /** All vehicles known to the app (from the Tesla account, manually added by VIN, or both). */
    var savedCars by mutableStateOf<List<SavedCar>>(emptyList())
        private set

    private fun norm(vin: String) = vin.trim().uppercase()

    fun savedCar(vin: String = this.vin): SavedCar? {
        val clean = norm(vin)
        return savedCars.firstOrNull { it.vin == clean }
    }

    val hasFleetCars get() = savedCars.any { it.fromFleet }

    /** True when [vin] is reachable via the signed-in Tesla Fleet API account. */
    fun isFleetCar(vin: String = this.vin): Boolean {
        val clean = norm(vin)
        if (clientId.isBlank() || clean.isBlank()) return false
        val car = savedCar(clean)
        return car?.fromFleet ?: savedCars.isEmpty()
    }

    /** Active vehicle's VIN (reactive in Compose). */
    private var vinState by mutableStateOf("")

    var vin: String
        get() = vinState
        set(v) {
            val clean = v.trim().uppercase()
            if (vinState == clean) return
            vinState = clean
            prefs.edit().putString("vin", clean).apply()
        }

    val carCount: Int get() = savedCars.size

    /** Merges the Tesla account's vehicle list into [savedCars], preserving local names, models, and BLE keys. */
    fun syncFleetCars(fleetCars: List<CarRef>) {
        val (merged, removed) = CarRegistry.mergeFleet(savedCars, fleetCars, bluetoothCars)
        savedCars = merged
        val nextVin = when {
            vinState.isNotBlank() && merged.any { it.vin == vinState } -> vinState
            merged.isNotEmpty() -> merged.first().vin
            else -> ""
        }
        vinState = nextVin
        val edit = prefs.edit()
            .putString(SAVED_CARS, SavedCar.serializeList(merged))
            .putString("vin", nextVin)
        removed.forEach { edit.purgeVinData(it) }
        edit.commit()
        SummaryProvider.changed()
    }

    /** Adds or updates a manually entered vehicle (VIN + optional nickname + optional model override). */
    fun upsertManualCar(vin: String, customName: String = "", modelOverride: CarModel? = null): SavedCar {
        val cleanVin = vin.trim().uppercase()
        val updated = CarRegistry.upsertManual(savedCars, cleanVin, customName, modelOverride)
        savedCars = updated
        prefs.edit().putString(SAVED_CARS, SavedCar.serializeList(updated)).commit()
        return updated.first { it.vin == cleanVin }
    }

    /** Updates nickname and model override for an existing vehicle. */
    fun updateCar(vin: String, customName: String, modelOverride: CarModel?) {
        val updated = CarRegistry.updateCar(savedCars, vin, customName, modelOverride)
        savedCars = updated
        prefs.edit().putString(SAVED_CARS, SavedCar.serializeList(updated)).commit()
    }

    /** Records Tesla's latest `in_service` flag for [vin] so the Cars switcher stays current without a full sync. */
    fun setInService(vin: String, inService: Boolean) {
        if (vin.isBlank()) return
        val existing = savedCar(vin) ?: return
        if (existing.inService == inService) return
        val updated = savedCars.map { if (it.vin == vin) it.copy(inService = inService) else it }
        savedCars = updated
        prefs.edit().putString(SAVED_CARS, SavedCar.serializeList(updated)).apply()
    }

    /** Removes a non-Fleet vehicle and purges all of its stored state. Returns true if removed. */
    fun removeCar(vin: String): Boolean {
        val (remaining, removed) = CarRegistry.removeManual(savedCars, vin)
        if (!removed) return false
        savedCars = remaining
        bluetoothCars = bluetoothCars - vin
        approachCars = approachCars - vin
        pairedVins = pairedVins - vin
        val nextVin = if (vinState == vin) remaining.firstOrNull()?.vin.orEmpty() else vinState
        vinState = nextVin
        prefs.edit()
            .putString(SAVED_CARS, SavedCar.serializeList(remaining))
            .putStringSet(BLUETOOTH_CARS, bluetoothCars.toSet())
            .putStringSet(APPROACH_CARS, approachCars.toSet())
            .putStringSet(PAIRED_VINS, pairedVins.toSet())
            .putString("vin", nextVin)
            .purgeVinData(vin)
            .commit()
        SummaryProvider.changed()
        return true
    }

    /** Switches the active vehicle without erasing cached readings, positions, or alarms for other vehicles. */
    fun chooseCar(vin: String) {
        val clean = vin.trim().uppercase()
        vinState = clean
        prefs.edit().putString("vin", clean).commit()
        SummaryProvider.changed()
    }

    /** The last place [vin] reported, kept apart from the reading because Tesla's saved copy has none. */
    fun position(vin: String = this.vin): Position? {
        if (vin.isBlank()) return null
        val key = positionKey(vin)
        val raw = secrets[key] ?: prefs.getString("sealed_$key", null)?.let { Vault.open(it) }?.also { secrets[key] = it }
        return try {
            raw?.takeIf { it.isNotBlank() }?.let { JSONObject(it) }?.let {
                Position(it.getDouble("lat"), it.getDouble("lon"), it.getLong("at"), it.optString("name").takeIf { n -> n.isNotBlank() })
            }
        } catch (e: Exception) {
            null
        }
    }

    fun savePosition(vin: String, p: Position) {
        if (vin.isBlank()) return
        val json = JSONObject().put("lat", p.latitude).put("lon", p.longitude).put("at", p.at).put("name", p.name.orEmpty()).toString()
        prefs.edit().seal(positionKey(vin), json).apply()
    }

    /** This phone's own key for talking to Teslas over Bluetooth, made here and never leaving the phone. */
    val bluetoothKey get() = secret(BLUETOOTH_KEY)

    fun saveBluetoothKey(key: String) {
        prefs.edit().seal(BLUETOOTH_KEY, key).commit()
    }

    /** VINs of vehicles that have been seen to accept this phone's Bluetooth key. */
    var bluetoothCars by mutableStateOf<Set<String>>(emptySet())
        private set

    fun bluetoothAdded(vin: String = this.vin): Boolean {
        val clean = norm(vin)
        return clean.isNotBlank() && clean in bluetoothCars
    }

    /** Convenience for the currently active vehicle. */
    val bluetoothAdded get() = bluetoothAdded(vinState)

    fun setBluetoothAdded(vin: String, added: Boolean) {
        val clean = norm(vin)
        if (clean.isBlank()) return
        val nextBt = if (added) bluetoothCars + clean else bluetoothCars - clean
        val nextApproach = if (added) approachCars else approachCars - clean
        bluetoothCars = nextBt
        approachCars = nextApproach
        prefs.edit()
            .putStringSet(BLUETOOTH_CARS, nextBt.toSet())
            .putStringSet(APPROACH_CARS, nextApproach.toSet())
            .commit()
    }

    /** VINs with "Unlock on approach" enabled. */
    var approachCars by mutableStateOf<Set<String>>(emptySet())
        private set

    fun approachEnabled(vin: String = this.vin): Boolean {
        val clean = norm(vin)
        return clean.isNotBlank() && clean in approachCars
    }

    /** Vehicles that have both a paired phone key and Unlock on approach enabled. */
    val approachVins: Set<String> get() = approachCars.intersect(bluetoothCars)

    fun setApproach(vin: String, on: Boolean) {
        val clean = norm(vin)
        if (clean.isBlank()) return
        val next = if (on) approachCars + clean else approachCars - clean
        approachCars = next
        prefs.edit().putStringSet(APPROACH_CARS, next.toSet()).commit()
    }

    /** Whether the line at the foot of each page shows progress and the age of the reading, for finding faults. Problems show regardless. */
    var statusBar by mutableStateOf(false)
        private set

    fun saveStatusBar(on: Boolean) {
        statusBar = on
        prefs.edit().putBoolean("status_bar", on).apply()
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

    /** The schedule of [kind] as last set from this phone, for [vin]. The car's own list is not read. */
    fun schedule(kind: Timed, vin: String = this.vin): Schedule? = try {
        prefs.getString("schedule_${kind.name}_$vin", null)?.let { JSONObject(it) }?.let {
            Schedule(it.getLong("id"), it.getInt("minutes"), it.getInt("days"), it.getBoolean("enabled"))
        }
    } catch (e: Exception) {
        null
    }

    fun saveSchedule(kind: Timed, s: Schedule, vin: String = this.vin) {
        if (vin.isBlank()) return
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

    /** Whether to say when a charging Fleet car has finished charging. Off unless asked for. */
    var chargeNotices by mutableStateOf(false)
        private set

    fun saveChargeNotices(on: Boolean) {
        chargeNotices = on
        prefs.edit().putBoolean("charge_notices", on).apply()
    }

    /** How many times the charge watch has looked at [vin] without anything to say. */
    fun watchTries(vin: String): Int = prefs.getInt(watchTriesKey(vin), 0)

    fun setWatchTries(vin: String, tries: Int) {
        if (vin.isBlank()) return
        prefs.edit().putInt(watchTriesKey(vin), tries).apply()
    }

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

    /** Whether to leave Tesla's servers alone once the month's credit is nearly used, and reach the car by Bluetooth only. */
    var bluetoothAtLimit by mutableStateOf(false)
        private set

    fun saveBluetoothAtLimit(on: Boolean) {
        bluetoothAtLimit = on
        prefs.edit().putBoolean("bluetooth_at_limit", on).apply()
    }

    /** VINs for which Tesla has confirmed this app's Fleet command key is paired. */
    var pairedVins by mutableStateOf<Set<String>>(emptySet())
        private set

    fun paired(vin: String = this.vin): Boolean {
        val clean = norm(vin)
        return clean.isNotBlank() && clean in pairedVins
    }

    fun setPaired(vin: String, yes: Boolean) {
        val clean = norm(vin)
        if (clean.isBlank()) return
        val next = if (yes) pairedVins + clean else pairedVins - clean
        pairedVins = next
        prefs.edit().putStringSet(PAIRED_VINS, next.toSet()).apply()
    }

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

    /** The last `vehicle_data` reading for [vin] and when it was fetched, in epoch seconds. */
    fun reading(vin: String = this.vin): Pair<JSONObject, Long>? {
        if (vin.isBlank()) return null
        return try {
            prefs.getString(readingKey(vin), null)?.let { JSONObject(it) to prefs.getLong(readingAtKey(vin), 0) }
        } catch (e: Exception) {
            null
        }
    }

    /** Cached battery percentage for [vin] (used for quick subtitles in the Cars switcher). */
    fun cachedBattery(vin: String): Int? = reading(vin)?.first?.optJSONObject("charge_state")
        ?.let { if (it.isNull("battery_level")) null else it.optInt("battery_level") }

    /** Saved without the car's position, which is kept encrypted on its own. */
    fun saveReading(vin: String, o: JSONObject, at: Long) {
        if (vin.isBlank()) return
        val copy = JSONObject(o.toString())
        copy.remove("drive_state")
        prefs.edit().putString(readingKey(vin), copy.toString()).putLong(readingAtKey(vin), at).apply()
        if (vin == vinState) SummaryProvider.changed()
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

    fun saveSession(vin: String, domain: Int, s: SessionState?, sync: Boolean = true) {
        val key = "session_${vin}_$domain"
        if (s == null) {
            prefs.edit().remove(key).apply()
            return
        }
        val o = JSONObject().put("public", b64(s.vehiclePublic)).put("epoch", b64(s.epoch)).put("counter", s.counter)
            .put("clock", s.clockTime).put("zero", s.timeZero).put("detached", s.detached)
        val edit = prefs.edit().putString(key, o.toString())
        // Use commit on normal paths for crash durability; latency-critical passive unlock replies use
        // apply() before radio transmit and follow up with commit() once the reply is on the wire.
        if (sync) edit.commit() else edit.apply()
    }
}

/** True when a Tesla developer app is configured on this phone but its sign-in expired or was revoked. */
internal fun needsTeslaSignIn(clientId: String, hasRefreshToken: Boolean, signedOutByUser: Boolean): Boolean =
    clientId.isNotBlank() && !hasRefreshToken && !signedOutByUser
