package com.kongeskog.car

import com.tesla.generated.carserver.common.Common
import com.tesla.generated.carserver.vehicle.Vehicle
import com.tesla.generated.vcsec.Vcsec
import org.json.JSONObject

/** A float as the number it was meant to be: 21.5, not 21.5 with the noise of a wider type after it. */
private fun Float.plain(): Double? = if (isFinite()) toString().toDouble() else null

private fun JSONObject.putPlain(key: String, value: Float): JSONObject {
    value.plain()?.let { put(key, it) }
    return this
}

private fun JSONObject.child(name: String) = optJSONObject(name) ?: JSONObject().also { put(name, it) }

/**
 * Writes what the car said over Bluetooth in the shape of Fleet API's `vehicle_data`, so one parser,
 * [parseState], serves both ways of reaching the car, and a stored reading looks the same whichever way it
 * came.
 *
 * It starts from the [earlier] reading of the same car and replaces what is known now. A sleeping car gives
 * only [status]: the locks and doors change, the rest stays as it was last seen. The car's name, software
 * version and display units are not offered over Bluetooth at all.
 */
fun nearJson(vin: String, status: Vcsec.VehicleStatus?, data: Vehicle.VehicleData?, earlier: JSONObject?): JSONObject {
    val o = earlier?.takeIf { it.optString("vin") == vin }?.let { JSONObject(it.toString()) } ?: JSONObject()
    o.put("vin", vin)
    val vehicle = o.child("vehicle_state")

    if (data != null && data.hasChargeState()) {
        val c = data.chargeState
        val j = JSONObject()
        if (c.hasBatteryLevel()) j.put("battery_level", c.batteryLevel)
        if (c.hasBatteryRange()) j.putPlain("battery_range", c.batteryRange)
        val state = c.chargingState
        when {
            state.hasDisconnected() -> "Disconnected"
            state.hasStopped() -> "Stopped"
            state.hasStarting() -> "Starting"
            state.hasCharging() -> "Charging"
            state.hasComplete() -> "Complete"
            state.hasNoPower() -> "NoPower"
            else -> null
        }?.let { j.put("charging_state", it) }
        if (c.hasChargeLimitSoc()) j.put("charge_limit_soc", c.chargeLimitSoc)
        if (c.hasChargeLimitSocMin()) j.put("charge_limit_soc_min", c.chargeLimitSocMin)
        if (c.hasChargeLimitSocMax()) j.put("charge_limit_soc_max", c.chargeLimitSocMax)
        if (c.hasMinutesToFullCharge()) j.put("minutes_to_full_charge", c.minutesToFullCharge)
        if (c.hasChargeCurrentRequest()) j.put("charge_current_request", c.chargeCurrentRequest)
        if (c.hasChargeCurrentRequestMax()) j.put("charge_current_request_max", c.chargeCurrentRequestMax)
        if (c.hasChargerPower()) j.put("charger_power", c.chargerPower)
        if (c.hasChargeEnergyAdded()) j.putPlain("charge_energy_added", c.chargeEnergyAdded)
        if (c.hasChargePortDoorOpen()) j.put("charge_port_door_open", c.chargePortDoorOpen)
        if (c.hasScheduledChargingStartTime()) j.put("scheduled_charging_start_time", c.scheduledChargingStartTime)
        if (c.hasScheduledChargingPending()) j.put("scheduled_charging_pending", c.scheduledChargingPending)
        o.put("charge_state", j)
    }

    if (data != null && data.hasClimateState()) {
        val c = data.climateState
        val j = JSONObject()
        if (c.hasIsClimateOn()) j.put("is_climate_on", c.isClimateOn)
        if (c.hasInsideTempCelsius()) j.putPlain("inside_temp", c.insideTempCelsius)
        if (c.hasOutsideTempCelsius()) j.putPlain("outside_temp", c.outsideTempCelsius)
        if (c.hasDriverTempSetting()) j.putPlain("driver_temp_setting", c.driverTempSetting)
        if (c.hasMinAvailTempCelsius()) j.putPlain("min_avail_temp", c.minAvailTempCelsius)
        if (c.hasMaxAvailTempCelsius()) j.putPlain("max_avail_temp", c.maxAvailTempCelsius)
        if (c.hasIsFrontDefrosterOn()) j.put("is_front_defroster_on", c.isFrontDefrosterOn)
        val keep = c.climateKeeperMode
        when {
            keep.hasOff() -> Keeper.OFF
            keep.hasOn() -> Keeper.KEEP
            keep.hasDog() -> Keeper.DOG
            keep.hasParty() -> Keeper.CAMP
            else -> null
        }?.let { j.put("climate_keeper_mode", it.api) }
        if (c.hasCabinOverheatProtection()) when (c.cabinOverheatProtection) {
            Vehicle.ClimateState.CabinOverheatProtection_E.CabinOverheatProtectionOff -> Overheat.OFF
            Vehicle.ClimateState.CabinOverheatProtection_E.CabinOverheatProtectionOn -> Overheat.ON
            Vehicle.ClimateState.CabinOverheatProtection_E.CabinOverheatProtectionFanOnly -> Overheat.FAN
            else -> null
        }?.let { j.put("cabin_overheat_protection", it.api) }
        if (c.hasCopActivationTemperature()) when (c.copActivationTemperature) {
            Vehicle.ClimateState.CopActivationTemp.CopActivationTempLow -> OverheatAt.LOW
            Vehicle.ClimateState.CopActivationTemp.CopActivationTempMedium -> OverheatAt.MEDIUM
            Vehicle.ClimateState.CopActivationTemp.CopActivationTempHigh -> OverheatAt.HIGH
            else -> null
        }?.let { j.put("cop_activation_temperature", it.api) }
        if (c.hasSeatHeaterLeft()) j.put(Seat.FRONT_LEFT.field, c.seatHeaterLeft)
        if (c.hasSeatHeaterRight()) j.put(Seat.FRONT_RIGHT.field, c.seatHeaterRight)
        if (c.hasSeatHeaterRearLeft()) j.put(Seat.REAR_LEFT.field, c.seatHeaterRearLeft)
        if (c.hasSeatHeaterRearCenter()) j.put(Seat.REAR_MIDDLE.field, c.seatHeaterRearCenter)
        if (c.hasSeatHeaterRearRight()) j.put(Seat.REAR_RIGHT.field, c.seatHeaterRearRight)
        if (c.hasSteeringWheelHeater()) j.put("steering_wheel_heater", c.steeringWheelHeater)
        o.put("climate_state", j)
        // The car only mentions the heaters it has, which is what Tesla's servers say in so many words.
        if (c.hasSeatHeaterRearLeft() || c.hasSeatHeaterRearRight()) o.child("vehicle_config").put("rear_seat_heaters", 1)
    }

    if (data != null && data.hasClosuresState()) {
        val c = data.closuresState
        fun door(key: String, has: Boolean, open: Boolean) {
            if (has) vehicle.put(key, if (open) 1 else 0)
        }
        door("df", c.hasDoorOpenDriverFront(), c.doorOpenDriverFront)
        door("pf", c.hasDoorOpenPassengerFront(), c.doorOpenPassengerFront)
        door("dr", c.hasDoorOpenDriverRear(), c.doorOpenDriverRear)
        door("pr", c.hasDoorOpenPassengerRear(), c.doorOpenPassengerRear)
        door("ft", c.hasDoorOpenTrunkFront(), c.doorOpenTrunkFront)
        door("rt", c.hasDoorOpenTrunkRear(), c.doorOpenTrunkRear)
        door("fd_window", c.hasWindowOpenDriverFront(), c.windowOpenDriverFront)
        door("fp_window", c.hasWindowOpenPassengerFront(), c.windowOpenPassengerFront)
        door("rd_window", c.hasWindowOpenDriverRear(), c.windowOpenDriverRear)
        door("rp_window", c.hasWindowOpenPassengerRear(), c.windowOpenPassengerRear)
        if (c.hasLocked()) vehicle.put("locked", c.locked)
        if (c.hasSentryModeState()) vehicle.put("sentry_mode", !c.sentryModeState.hasOff())
    }

    // The security system answers even when the rest is asleep, and it is the one that works the locks.
    if (status != null) {
        vehicle.put("locked", status.vehicleLockState != Vcsec.VehicleLockState_E.VEHICLELOCKSTATE_UNLOCKED &&
            status.vehicleLockState != Vcsec.VehicleLockState_E.VEHICLELOCKSTATE_SELECTIVE_UNLOCKED)
        // Shut is the value that is left out, so a status with no doors in it means every door is shut.
        // Unknown states are left alone rather than marked open, so they never clobber a real reading.
        run {
            val c = status.closureStatuses
            fun open(s: Vcsec.ClosureState_E): Boolean? = when (s) {
                Vcsec.ClosureState_E.CLOSURESTATE_CLOSED,
                Vcsec.ClosureState_E.CLOSURESTATE_FAILED_UNLATCH -> false
                Vcsec.ClosureState_E.CLOSURESTATE_OPEN,
                Vcsec.ClosureState_E.CLOSURESTATE_AJAR,
                Vcsec.ClosureState_E.CLOSURESTATE_OPENING,
                Vcsec.ClosureState_E.CLOSURESTATE_CLOSING -> true
                Vcsec.ClosureState_E.CLOSURESTATE_UNKNOWN,
                Vcsec.ClosureState_E.UNRECOGNIZED -> null
            }
            fun door(key: String, s: Vcsec.ClosureState_E) {
                open(s)?.let { vehicle.put(key, if (it) 1 else 0) }
            }
            door("df", c.frontDriverDoor)
            door("pf", c.frontPassengerDoor)
            door("dr", c.rearDriverDoor)
            door("pr", c.rearPassengerDoor)
            door("rt", c.rearTrunk)
            when (c.rearTrunk) {
                Vcsec.ClosureState_E.CLOSURESTATE_OPENING -> vehicle.put("rt_motion", "opening")
                Vcsec.ClosureState_E.CLOSURESTATE_CLOSING -> vehicle.put("rt_motion", "closing")
                Vcsec.ClosureState_E.CLOSURESTATE_CLOSED,
                Vcsec.ClosureState_E.CLOSURESTATE_OPEN,
                Vcsec.ClosureState_E.CLOSURESTATE_AJAR,
                Vcsec.ClosureState_E.CLOSURESTATE_FAILED_UNLATCH -> vehicle.remove("rt_motion")
                Vcsec.ClosureState_E.CLOSURESTATE_UNKNOWN,
                Vcsec.ClosureState_E.UNRECOGNIZED -> {}
            }
            door("ft", c.frontTrunk)
            val fromChargeState = data != null && data.hasChargeState() && data.chargeState.hasChargePortDoorOpen()
            if (!fromChargeState) open(c.chargePort)?.let { o.child("charge_state").put("charge_port_door_open", it) }
        }
    } else {
        vehicle.remove("rt_motion")
    }

    if (data != null && data.hasDriveState() && data.driveState.hasOdometerInHundredthsOfAMile()) {
        vehicle.put("odometer", data.driveState.odometerInHundredthsOfAMile / 100.0)
    }

    if (data != null && data.hasTirePressureState()) {
        val t = data.tirePressureState
        fun tire(at: String, has: Boolean, bar: Float) {
            if (has) vehicle.putPlain("tpms_pressure_$at", bar)
        }
        tire("fl", t.hasTpmsPressureFl(), t.tpmsPressureFl)
        tire("fr", t.hasTpmsPressureFr(), t.tpmsPressureFr)
        tire("rl", t.hasTpmsPressureRl(), t.tpmsPressureRl)
        tire("rr", t.hasTpmsPressureRr(), t.tpmsPressureRr)
        vehicle.put("tpms_soft_warning_fl", t.tpmsSoftWarningFl || t.tpmsSoftWarningFr || t.tpmsSoftWarningRl || t.tpmsSoftWarningRr)
        vehicle.put("tpms_hard_warning_fl", t.tpmsHardWarningFl || t.tpmsHardWarningFr || t.tpmsHardWarningRl || t.tpmsHardWarningRr)
    }

    if (data != null && data.hasMediaState()) {
        val m = data.mediaState
        val j = JSONObject()
        if (m.hasNowPlayingTitle()) j.put("now_playing_title", m.nowPlayingTitle)
        if (m.hasNowPlayingArtist()) j.put("now_playing_artist", m.nowPlayingArtist)
        if (m.hasMediaPlaybackStatus()) j.put("media_playback_status", if (m.mediaPlaybackStatus == Common.MediaPlaybackStatus.Playing) "Playing" else "Paused")
        if (m.hasAudioVolume()) j.putPlain("audio_volume", m.audioVolume)
        if (m.hasAudioVolumeMax()) j.putPlain("audio_volume_max", m.audioVolumeMax)
        vehicle.put("media_info", j)
    }

    if (data != null && data.hasSoftwareUpdateState()) {
        val s = data.softwareUpdateState
        val j = JSONObject()
        val state = s.status
        when {
            state.hasAvailable() -> "available"
            state.hasScheduled() -> "scheduled"
            state.hasInstalling() -> "installing"
            state.hasDownloading() -> "downloading"
            state.hasDownloadingWifiWait() -> "downloading_wifi_wait"
            else -> null
        }?.let { j.put("status", it) }
        if (s.hasVersion()) j.put("version", s.version)
        if (s.hasInstallPerc()) j.put("install_perc", s.installPerc)
        if (s.hasDownloadPerc()) j.put("download_perc", s.downloadPerc)
        vehicle.put("software_update", j)
    }

    if (data != null && data.hasLocationState()) {
        val l = data.locationState
        if (l.hasLatitude() && l.hasLongitude()) {
            val lat = l.latitude.plain()
            val lon = l.longitude.plain()
            if (lat != null && lon != null) {
                val j = JSONObject().put("latitude", lat).put("longitude", lon)
                if (l.hasGpsAsOf()) j.put("gps_as_of", l.gpsAsOf)
                o.put("drive_state", j)
            }
        }
    }
    return o
}

/** Where the car says it is, if it said. The time is the car's own, or now if it gave none. */
fun positionOf(data: Vehicle.VehicleData): Position? {
    if (!data.hasLocationState()) return null
    val l = data.locationState
    if (!l.hasLatitude() || !l.hasLongitude()) return null
    val lat = l.latitude.plain() ?: return null
    val lon = l.longitude.plain() ?: return null
    return Position(
        lat, lon, l.gpsAsOf.takeIf { l.hasGpsAsOf() && it > 0 } ?: nowSeconds(),
        l.locationName.takeIf { l.hasLocationName() && it.isNotBlank() },
    )
}

/** A VIN as typed, tidied: seventeen letters and digits, never I, O or Q. Null if it cannot be one. */
fun tidyVin(typed: String): String? {
    val vin = typed.trim().uppercase().filter { !it.isWhitespace() && it != '-' }
    return vin.takeIf { it.length == 17 && it.all { c -> (c in 'A'..'Z' || c in '0'..'9') && c !in "IOQ" } }
}

/** The car reached over Bluetooth alone: no account, no internet, and only from nearby. */
class Nearby(private val context: android.content.Context) : CarLink {
    override suspend fun cars(): List<CarRef> {
        val saved = Store.savedCars
        if (saved.isNotEmpty()) return saved.map { CarRef(it.vin, it.displayName) }
        return Store.vin.takeIf { it.isNotBlank() }?.let { listOf(CarRef(it, "Car")) } ?: emptyList()
    }

    override suspend fun state(vin: String) = state(vin, whole = true)

    /** With [whole] false, only the battery, climate, locks and doors are asked for; the rest stays as last read. */
    suspend fun state(vin: String, whole: Boolean): Reading {
        val read = try {
            Bluetooth.read(context, vin, quick = true, whole = whole)
        } catch (e: NotReached) {
            throw CarError(e.message ?: "The car is not in Bluetooth range")
        }
        val earlier = Store.reading(vin)
        val json = nearJson(vin, read.status, read.data, earlier?.first)
        // A sleeping car is left asleep: what is shown is the last full reading, with today's locks and doors.
        return if (read.data == null) Reading(json, earlier?.second ?: nowSeconds(), asleep = true)
        else Reading(json, nowSeconds(), asleep = false)
    }

    override suspend fun wake(vin: String) = Bluetooth.wake(context, vin)

    override suspend fun send(vin: String, command: Command) = Bluetooth.send(context, vin, command)
}
