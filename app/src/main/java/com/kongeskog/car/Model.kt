package com.kongeskog.car

import org.json.JSONObject

enum class Charging { DISCONNECTED, STOPPED, STARTING, CHARGING, COMPLETE, NO_POWER, UNKNOWN }

/** Whether a powered rear trunk is currently moving, so a second tap does not pause it mid-way. */
enum class TrunkMotion { NONE, OPENING, CLOSING }

/** Climate that stays on after leaving the car. [api] is the name Tesla reports. */
enum class Keeper(val label: String, val api: String) {
    OFF("Off", "off"), KEEP("Keep on", "keep"), DOG("Dog", "dog"), CAMP("Camp", "camp"),
}

/** Cabin overheat protection. */
enum class Overheat(val label: String, val api: String) {
    OFF("Off", "Off"), FAN("Fan only", "FanOnly"), ON("On", "On"),
}

/** The cabin temperature at which overheat protection steps in. */
enum class OverheatAt(val label: String, val api: String) {
    LOW("90°F · 30°C", "Low"), MEDIUM("95°F · 35°C", "Medium"), HIGH("100°F · 40°C", "High"),
}

/** A heated seat, by where it is in the car. [field] is its name in `climate_state`. */
enum class Seat(val field: String, val rear: Boolean) {
    FRONT_LEFT("seat_heater_left", false),
    FRONT_RIGHT("seat_heater_right", false),
    REAR_LEFT("seat_heater_rear_left", true),
    REAR_MIDDLE("seat_heater_rear_center", true),
    REAR_RIGHT("seat_heater_rear_right", true),
}

/** Where the car was, and when it knew that, in epoch seconds. */
data class Position(val latitude: Double, val longitude: Double, val at: Long, /** What the place is called, when something says. */ val name: String? = null)

/**
 * What the screens show. Distances are in miles, temperatures in Celsius and pressures in bar, as Tesla
 * reports them; [miles], [fahrenheit] and [psi] are the units chosen in the car, used only for display.
 */
data class CarState(
    val vin: String,
    val name: String,
    val battery: Int? = null,
    val rangeMiles: Double? = null,
    val charging: Charging = Charging.UNKNOWN,
    val chargeLimit: Int? = null,
    val limitMin: Int = 50,
    val limitMax: Int = 100,
    val minutesToFull: Int? = null,
    val amps: Int? = null,
    val ampsMax: Int? = null,
    val powerKw: Int? = null,
    val addedKwh: Double? = null,
    val portOpen: Boolean? = null,
    /** When a scheduled charge will begin, in epoch seconds; null if none is waiting. */
    val startsAt: Long? = null,
    val locked: Boolean? = null,
    val climateOn: Boolean? = null,
    val insideC: Double? = null,
    val outsideC: Double? = null,
    val setC: Double? = null,
    val minC: Double = 15.0,
    val maxC: Double = 28.0,
    val defrost: Boolean? = null,
    val keeper: Keeper? = null,
    val overheat: Overheat? = null,
    val overheatAt: OverheatAt? = null,
    /** What the car's media player is on; null title when it reports nothing. */
    val mediaTitle: String? = null,
    val mediaArtist: String? = null,
    val mediaPlaying: Boolean? = null,
    val volume: Int? = null,
    val volumeMax: Int = 10,
    val seats: Map<Seat, Int> = emptyMap(),
    val wheelHeat: Boolean? = null,
    /** Doors standing open, worded for the screen. */
    val doorsOpen: List<String> = emptyList(),
    val frontLeftDoorOpen: Boolean = false,
    val frontRightDoorOpen: Boolean = false,
    val rearLeftDoorOpen: Boolean = false,
    val rearRightDoorOpen: Boolean = false,
    val trunkOpen: Boolean? = null,
    val trunkMotion: TrunkMotion = TrunkMotion.NONE,
    val frunkOpen: Boolean? = null,
    val windowsOpen: Boolean? = null,
    val frontLeftWindowOpen: Boolean = false,
    val frontRightWindowOpen: Boolean = false,
    val rearLeftWindowOpen: Boolean = false,
    val rearRightWindowOpen: Boolean = false,
    val sentry: Boolean? = null,
    val odometerMiles: Double? = null,
    val version: String? = null,
    /** The version of a software update that is waiting, downloading or installing. */
    val update: String? = null,
    /** True once the waiting update can be installed. */
    val updateReady: Boolean = false,
    /** What the update is doing, worded for the screen; empty when it is only waiting to be installed. */
    val updateProgress: String = "",
    val clock24: Boolean = false,
    /** Front left, front right, rear left, rear right. */
    val tiresBar: List<Double?> = emptyList(),
    val tireWarning: Boolean = false,
    /** Only in a live reading, and only if the sign-in allows location. */
    val position: Position? = null,
    /** True when the car is in gear; null when the reading does not say. */
    val driving: Boolean? = null,
    val rightHandDrive: Boolean = false,
    val miles: Boolean = true,
    val fahrenheit: Boolean = true,
    val psi: Boolean = true,
) {
    val pluggedIn get() = charging != Charging.DISCONNECTED && charging != Charging.UNKNOWN
    val isCharging get() = charging == Charging.CHARGING || charging == Charging.STARTING
}

/**
 * Reads the `response` object of Fleet API's `vehicle_data`. Every JSON field name the app depends on is in
 * this function and in [Seat], [Keeper] and [Overheat], so a change on Tesla's side is a change here.
 * Anything missing stays null.
 */
fun parseState(o: JSONObject): CarState {
    val charge = o.optJSONObject("charge_state") ?: JSONObject()
    val climate = o.optJSONObject("climate_state") ?: JSONObject()
    val vehicle = o.optJSONObject("vehicle_state") ?: JSONObject()
    val gui = o.optJSONObject("gui_settings") ?: JSONObject()
    val config = o.optJSONObject("vehicle_config") ?: JSONObject()
    val software = vehicle.optJSONObject("software_update") ?: JSONObject()
    val drive = o.optJSONObject("drive_state") ?: JSONObject()
    val media = vehicle.optJSONObject("media_info") ?: JSONObject()
    fun JSONObject.int(k: String) = if (isNull(k)) null else optInt(k)
    fun JSONObject.num(k: String) = if (isNull(k)) null else optDouble(k).takeUnless { it.isNaN() }
    fun JSONObject.flag(k: String) = if (isNull(k)) null else optBoolean(k)
    fun JSONObject.text(k: String) = if (isNull(k)) null else optString(k).takeIf { it.isNotBlank() }
    /** Doors, trunks and windows report 0 when shut. */
    fun open(k: String) = vehicle.int(k)?.let { it != 0 }
    val rightHand = config.flag("rhd") == true
    val doors = listOf(
        "df" to if (rightHand) "Passenger door" else "Driver door",
        "pf" to if (rightHand) "Driver door" else "Passenger door",
        "dr" to "Rear left door", "pr" to "Rear right door",
    ).filter { open(it.first) == true }.map { it.second }
    val windows = listOf("fd_window", "fp_window", "rd_window", "rp_window").mapNotNull(::open)
    val updateStatus = software.text("status")
    val rearHeaters = (config.int("rear_seat_heaters") ?: 0) != 0
    return CarState(
        vin = o.text("vin").orEmpty(),
        name = vehicle.text("vehicle_name") ?: o.text("display_name") ?: "Car",
        battery = charge.int("battery_level"),
        rangeMiles = charge.num("battery_range"),
        charging = when (charge.text("charging_state")) {
            "Disconnected" -> Charging.DISCONNECTED
            "Stopped" -> Charging.STOPPED
            "Starting" -> Charging.STARTING
            "Charging" -> Charging.CHARGING
            "Complete" -> Charging.COMPLETE
            "NoPower" -> Charging.NO_POWER
            else -> Charging.UNKNOWN
        },
        chargeLimit = charge.int("charge_limit_soc"),
        limitMin = charge.int("charge_limit_soc_min") ?: 50,
        limitMax = charge.int("charge_limit_soc_max") ?: 100,
        minutesToFull = charge.int("minutes_to_full_charge"),
        amps = charge.int("charge_current_request"),
        ampsMax = charge.int("charge_current_request_max"),
        powerKw = charge.int("charger_power"),
        addedKwh = charge.num("charge_energy_added"),
        portOpen = charge.flag("charge_port_door_open"),
        startsAt = charge.num("scheduled_charging_start_time")?.toLong()?.takeIf { charge.flag("scheduled_charging_pending") == true && it > 0 },
        locked = vehicle.flag("locked"),
        climateOn = climate.flag("is_climate_on"),
        insideC = climate.num("inside_temp"),
        outsideC = climate.num("outside_temp"),
        setC = climate.num("driver_temp_setting"),
        minC = climate.num("min_avail_temp") ?: 15.0,
        maxC = climate.num("max_avail_temp") ?: 28.0,
        defrost = climate.flag("is_front_defroster_on"),
        keeper = climate.text("climate_keeper_mode")?.let { m -> Keeper.entries.firstOrNull { it.api == m } },
        overheat = climate.text("cabin_overheat_protection")?.let { m -> Overheat.entries.firstOrNull { it.api == m } },
        overheatAt = climate.text("cop_activation_temperature")?.let { m -> OverheatAt.entries.firstOrNull { it.api == m } },
        mediaTitle = media.text("now_playing_title") ?: media.text("now_playing_station"),
        mediaArtist = media.text("now_playing_artist"),
        mediaPlaying = media.text("media_playback_status")?.let { it == "Playing" },
        volume = media.num("audio_volume")?.let { Math.round(it).toInt() },
        volumeMax = media.num("audio_volume_max")?.toInt() ?: 10,
        seats = Seat.entries.filter { !it.rear || rearHeaters }
            .mapNotNull { seat -> climate.int(seat.field)?.let { seat to it } }.toMap(),
        wheelHeat = climate.flag("steering_wheel_heater"),
        doorsOpen = doors,
        frontLeftDoorOpen = open("df") == true,
        frontRightDoorOpen = open("pf") == true,
        rearLeftDoorOpen = open("dr") == true,
        rearRightDoorOpen = open("pr") == true,
        trunkOpen = open("rt"),
        trunkMotion = when (vehicle.text("rt_motion")) {
            "opening" -> TrunkMotion.OPENING
            "closing" -> TrunkMotion.CLOSING
            else -> TrunkMotion.NONE
        },
        frunkOpen = open("ft"),
        windowsOpen = if (windows.isEmpty()) null else windows.any { it },
        frontLeftWindowOpen = open("fd_window") == true,
        frontRightWindowOpen = open("fp_window") == true,
        rearLeftWindowOpen = open("rd_window") == true,
        rearRightWindowOpen = open("rp_window") == true,
        sentry = vehicle.flag("sentry_mode"),
        odometerMiles = vehicle.num("odometer"),
        version = vehicle.text("car_version")?.substringBefore(' '),
        update = software.text("version")?.takeIf { updateStatus != null },
        updateReady = updateStatus == "available",
        updateProgress = when (updateStatus) {
            "scheduled" -> "Scheduled"
            "installing" -> "Installing ${software.int("install_perc") ?: 0}%"
            "downloading" -> "Downloading ${software.int("download_perc") ?: 0}%"
            "downloading_wifi_wait" -> "Waiting for Wi-Fi"
            else -> ""
        },
        clock24 = gui.flag("gui_24_hour_time") == true,
        tiresBar = listOf("fl", "fr", "rl", "rr").map { vehicle.num("tpms_pressure_$it") },
        tireWarning = listOf("fl", "fr", "rl", "rr").any {
            vehicle.flag("tpms_soft_warning_$it") == true || vehicle.flag("tpms_hard_warning_$it") == true
        },
        position = drive.num("latitude")?.let { lat ->
            drive.num("longitude")?.let { lon -> Position(lat, lon, drive.optLong("gps_as_of").takeIf { it > 0 } ?: nowSeconds()) }
        },
        driving = drive.text("shift_state")?.let { it != "P" },
        rightHandDrive = rightHand,
        miles = gui.text("gui_distance_units")?.startsWith("km") != true,
        fahrenheit = gui.text("gui_temperature_units") != "C",
        psi = gui.text("gui_tirepressure_units")?.lowercase() != "bar",
    )
}

/**
 * Tesla's saved copy of a sleeping car leaves out some things a live reading has. This copies the ones worth
 * keeping from the [earlier] reading into the [saved] one, so that the odometer and tire pressures do not
 * vanish from the screen every time the car dozes off. Only values that do not change while parked.
 */
fun carryOver(saved: JSONObject, earlier: JSONObject?): JSONObject {
    if (earlier == null) return saved
    // Never from another car: an account can have several.
    if (saved.optString("vin").isBlank() || saved.optString("vin") != earlier.optString("vin")) return saved
    val was = earlier.optJSONObject("vehicle_state") ?: return saved
    val now = saved.optJSONObject("vehicle_state") ?: JSONObject().also { saved.put("vehicle_state", it) }
    for (key in listOf("odometer", "tpms_pressure_fl", "tpms_pressure_fr", "tpms_pressure_rl", "tpms_pressure_rr")) {
        if (now.isNull(key) && !was.isNull(key)) now.put(key, was.get(key))
    }
    if (saved.isNull("vehicle_config") && !earlier.isNull("vehicle_config")) saved.put("vehicle_config", earlier.get("vehicle_config"))
    return saved
}

sealed interface Command {
    data object Lock : Command
    data object Unlock : Command
    data class Climate(val on: Boolean) : Command
    data class Temperature(val celsius: Double) : Command
    data class Defrost(val on: Boolean) : Command
    data class SeatHeat(val seat: Seat, val level: Int) : Command
    data class WheelHeat(val on: Boolean) : Command
    data class Keep(val mode: Keeper) : Command
    data class OverheatProtection(val mode: Overheat) : Command
    data class OverheatFrom(val at: OverheatAt) : Command

    /** Plays if paused and pauses if playing; the car offers no separate commands. */
    data object MediaToggle : Command
    data object MediaNext : Command
    data object MediaPrevious : Command
    data class Volume(val level: Int) : Command
    data class Charge(val start: Boolean) : Command
    data class ChargeLimit(val percent: Int) : Command
    data class Amps(val amps: Int) : Command
    data class Port(val open: Boolean) : Command

    /** Opens the trunk, or closes it on a car with a powered one. */
    data object Trunk : Command

    /** Opens the front trunk. It can only be closed by hand. */
    data object Frunk : Command
    data class Windows(val vent: Boolean) : Command
    data class Sentry(val on: Boolean) : Command
    data object Flash : Command
    data object Honk : Command

    /** Lets the car be driven without a key for two minutes. */
    data object Start : Command

    /** Sets, or replaces, the app's one schedule of [kind] in the car. */
    data class Plan(val kind: Timed, val schedule: Schedule, val latitude: Double, val longitude: Double) : Command
    data object InstallUpdate : Command
}

/**
 * Whether sending [this] a second time does no harm, because it sets something to a value. Not the ones that
 * flip or step whatever is there: those must never be sent again on a doubt.
 */
val Command.repeatable
    get() = this != Command.MediaToggle && this != Command.MediaNext && this != Command.MediaPrevious && this != Command.Trunk

/** The two things the car can be told to do at a set time. */
enum class Timed(val label: String) { WARM("Warm the car"), CHARGE("Start charging") }

/**
 * A time of day for the car to do something, as the app sets it. [id] is the schedule's name in the car,
 * which is how setting it again replaces it. [days] is Tesla's mask: Sunday is 1, Monday 2, up to Saturday 64.
 */
data class Schedule(val id: Long, val minutes: Int, val days: Int, val enabled: Boolean) {
    companion object {
        const val EVERY_DAY = 127
        const val WEEKDAYS = 62
    }
}

/** What the car should look like once [c] has gone through, shown until the next real reading. */
fun CarState.after(c: Command): CarState = when (c) {
    Command.Lock -> copy(locked = true)
    Command.Unlock -> copy(locked = false)
    is Command.Climate -> copy(climateOn = c.on, keeper = if (c.on) keeper else Keeper.OFF, defrost = if (c.on) defrost else false)
    is Command.Temperature -> copy(setC = c.celsius)
    is Command.Defrost -> copy(defrost = c.on, climateOn = if (c.on) true else climateOn)
    is Command.SeatHeat -> copy(seats = seats + (c.seat to c.level))
    is Command.WheelHeat -> copy(wheelHeat = c.on)
    is Command.Keep -> copy(keeper = c.mode, climateOn = if (c.mode != Keeper.OFF) true else climateOn)
    is Command.OverheatProtection -> copy(overheat = c.mode)
    is Command.OverheatFrom -> copy(overheatAt = c.at)
    Command.MediaToggle -> copy(mediaPlaying = mediaPlaying?.not())
    is Command.Volume -> copy(volume = c.level)
    Command.MediaNext, Command.MediaPrevious -> this
    is Command.Charge -> copy(charging = if (c.start) Charging.STARTING else Charging.STOPPED)
    is Command.ChargeLimit -> copy(chargeLimit = c.percent)
    is Command.Amps -> copy(amps = c.amps)
    is Command.Port -> copy(portOpen = c.open)
    Command.Trunk -> copy(trunkOpen = trunkOpen?.not())
    Command.Frunk -> copy(frunkOpen = true)
    is Command.Windows -> copy(
        windowsOpen = c.vent,
        frontLeftWindowOpen = c.vent,
        frontRightWindowOpen = c.vent,
        rearLeftWindowOpen = c.vent,
        rearRightWindowOpen = c.vent,
    )
    is Command.Sentry -> copy(sentry = c.on)
    Command.InstallUpdate -> copy(updateReady = false)
    Command.Flash, Command.Honk, Command.Start -> this
    is Command.Plan -> this
}

/**
 * One reading of the car: the `response` object of `vehicle_data`, the time it describes in epoch seconds,
 * and whether the car was asleep, in which case the reading is Tesla's last saved one.
 */
class Reading(val data: JSONObject, val at: Long, val asleep: Boolean)

/** The car is asleep or out of reach; nothing was read or done. */
class Asleep : Exception("The car is asleep")

/** Something the person can act on, already worded for the screen. */
open class CarError(message: String) : Exception(message)

/** One of the cars on the account, for choosing between them. */
data class CarRef(val vin: String, val name: String)

/** The seam between the app and Tesla: swap the implementation to change how the car is reached. */
interface CarLink {
    /** Every car on the account. Free to ask. */
    suspend fun cars(): List<CarRef>

    /** Reads the car without ever waking it. Throws [Asleep] if it is asleep and nothing is saved for it. */
    suspend fun state(vin: String): Reading

    /** Asks the car to wake. True once it is online. */
    suspend fun wake(vin: String): Boolean

    /** Throws [Asleep] if the car has to be woken first. */
    suspend fun send(vin: String, command: Command)
}
