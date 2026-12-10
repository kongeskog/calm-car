package com.kongeskog.car

import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * Made-up cars for demo launches (`--ez demo true`) and builds without credentials, so every screen and
 * multi-vehicle flow can be tried safely without touching stored data. They start asleep and answer in the
 * same JSON shape as Tesla, so the demo goes through the real parser.
 */
class Demo : CarLink {
    private val awake = mutableMapOf(VIN_3 to false, VIN_Y to false)
    private val stateByVin = mapOf(
        VIN_3 to JSONObject(SAMPLE).apply { getJSONObject("drive_state").put("gps_as_of", nowSeconds()) },
        VIN_Y to JSONObject(SAMPLE_Y).apply { getJSONObject("drive_state").put("gps_as_of", nowSeconds()) },
    )

    private fun resolveVin(vin: String): String = if (vin in stateByVin) vin else VIN_3
    private fun carJson(vin: String): JSONObject = stateByVin.getValue(resolveVin(vin))
    private fun block(vin: String, name: String) = carJson(vin).getJSONObject(name)

    override suspend fun cars() = listOf(
        CarRef(VIN_3, "Demo"),
        CarRef(VIN_Y, "Demo Y"),
    )

    override suspend fun state(vin: String): Reading {
        val key = resolveVin(vin)
        delay(600)
        val isAwake = awake[key] == true
        return Reading(JSONObject(carJson(key).toString()), nowSeconds() - if (isAwake) 0 else 3 * 3600, !isAwake)
    }

    override suspend fun wake(vin: String): Boolean {
        val key = resolveVin(vin)
        delay(2000)
        awake[key] = true
        block(key, "drive_state").put("gps_as_of", nowSeconds())
        return true
    }

    override suspend fun alerts(vin: String): List<VehicleAlert> {
        delay(400)
        val now = nowSeconds()
        return listOf(
            VehicleAlert(
                code = "VCSEC_a221_TPMSSoftWarning",
                title = "Air pressure below recommendation for tires",
                detail = "Check pressure and refill air as needed",
                at = now - 3 * 3600,
                needsService = true,
            ),
            VehicleAlert(
                code = "APP_w304_lssCamBlockedStatus",
                title = "Camera blocked or blinded",
                detail = "Clean camera or wait for it to regain visibility",
                at = now - 4 * 86400,
                needsService = false,
            ),
        )
    }

    override suspend fun send(vin: String, command: Command) {
        val key = resolveVin(vin)
        delay(800)
        if (awake[key] != true) throw Asleep()
        val charge = block(key, "charge_state")
        val climate = block(key, "climate_state")
        val vehicle = block(key, "vehicle_state")
        when (command) {
            Command.Lock -> vehicle.put("locked", true)
            Command.Unlock -> vehicle.put("locked", false)
            is Command.Climate -> climate.put("is_climate_on", command.on)
            is Command.Temperature -> climate.put("driver_temp_setting", command.celsius)
            is Command.Defrost -> climate.put("is_front_defroster_on", command.on).put("is_climate_on", command.on || climate.optBoolean("is_climate_on"))
            is Command.SeatHeat -> {
                if (!climate.optBoolean("is_climate_on")) throw CarError("The car refused: climate is off")
                climate.put(command.seat.field, command.level)
            }
            is Command.WheelHeat -> climate.put("steering_wheel_heater", command.on)
            is Command.Keep -> climate.put("climate_keeper_mode", command.mode.api).put("is_climate_on", command.mode != Keeper.OFF || climate.optBoolean("is_climate_on"))
            is Command.OverheatProtection -> climate.put("cabin_overheat_protection", command.mode.api)
            is Command.OverheatFrom -> climate.put("cop_activation_temperature", command.at.api)
            Command.MediaToggle -> vehicle.getJSONObject("media_info").let {
                it.put("media_playback_status", if (it.optString("media_playback_status") == "Playing") "Paused" else "Playing")
            }
            is Command.Volume -> vehicle.getJSONObject("media_info").put("audio_volume", command.level)
            Command.MediaNext, Command.MediaPrevious -> {}
            is Command.Charge -> charge.put("charging_state", if (command.start) "Charging" else "Stopped")
            is Command.ChargeLimit -> charge.put("charge_limit_soc", command.percent)
            is Command.Amps -> charge.put("charge_current_request", command.amps)
            is Command.Port -> charge.put("charge_port_door_open", command.open)
            Command.Trunk -> vehicle.put("rt", if (vehicle.optInt("rt") == 0) 1 else 0)
            Command.Frunk -> vehicle.put("ft", 1)
            is Command.Windows -> listOf("fd_window", "fp_window", "rd_window", "rp_window").forEach { vehicle.put(it, if (command.vent) 1 else 0) }
            is Command.Sentry -> vehicle.put("sentry_mode", command.on)
            is Command.Plan -> {}
            Command.InstallUpdate -> vehicle.getJSONObject("software_update").put("status", "installing")
            Command.Flash, Command.Honk, Command.Start -> {}
        }
    }

    companion object {
        const val VIN_3 = "DEMO0000000000000"
        const val VIN_Y = "DEMO000000000000Y"

        /** The shape of a real `vehicle_data` response, with invented values. Also the parser's test fixture. */
        const val SAMPLE = """{
          "vin": "DEMO0000000000000", "state": "online",
          "charge_state": {"battery_level": 72, "battery_range": 214.6, "charging_state": "Charging",
            "charge_limit_soc": 80, "charge_limit_soc_min": 50, "charge_limit_soc_max": 100,
            "minutes_to_full_charge": 80, "charge_current_request": 32, "charge_current_request_max": 48,
            "charger_power": 7, "charge_energy_added": 12.4, "charge_port_door_open": true, "timestamp": 1},
          "climate_state": {"inside_temp": 17.5, "outside_temp": 10.5, "is_climate_on": false,
            "driver_temp_setting": 21.0, "min_avail_temp": 15, "max_avail_temp": 28,
            "is_front_defroster_on": false, "climate_keeper_mode": "off", "cabin_overheat_protection": "On", "cop_activation_temperature": "High",
            "seat_heater_left": 0, "seat_heater_right": 0, "seat_heater_rear_left": 0,
            "seat_heater_rear_center": 0, "seat_heater_rear_right": 0, "steering_wheel_heater": false, "timestamp": 1},
          "vehicle_state": {"locked": true, "vehicle_name": "Demo", "df": 0, "dr": 0, "pf": 0, "pr": 0, "ft": 0, "rt": 0,
            "fd_window": 0, "fp_window": 0, "rd_window": 0, "rp_window": 0, "sentry_mode": false,
            "odometer": 28394.2, "car_version": "2026.20.6.1 abcdef012345",
            "software_update": {"status": "available", "version": "2026.44.1"},
            "media_info": {"now_playing_title": "A Song", "now_playing_artist": "A Band", "media_playback_status": "Paused",
              "audio_volume": 5.0, "audio_volume_max": 10.333333},
            "tpms_pressure_fl": 2.75, "tpms_pressure_fr": 2.725, "tpms_pressure_rl": 2.7, "tpms_pressure_rr": 2.65,
            "tpms_soft_warning_fl": false, "timestamp": 1},
          "drive_state": {"latitude": 48.8584, "longitude": 2.2945, "gps_as_of": 1795900000, "timestamp": 1},
          "gui_settings": {"gui_distance_units": "mi/hr", "gui_temperature_units": "F", "gui_tirepressure_units": "Psi", "timestamp": 1},
          "vehicle_config": {"car_type": "model3", "rear_seat_heaters": 1, "rhd": false, "plg": true, "timestamp": 1}
        }"""

        const val SAMPLE_Y = """{
          "vin": "DEMO000000000000Y", "state": "online",
          "charge_state": {"battery_level": 54, "battery_range": 171.2, "charging_state": "Disconnected",
            "charge_limit_soc": 80, "charge_limit_soc_min": 50, "charge_limit_soc_max": 100,
            "charge_current_request": 32, "charge_current_request_max": 48,
            "charger_power": 0, "charge_energy_added": 0.0, "charge_port_door_open": false, "timestamp": 1},
          "climate_state": {"inside_temp": 20.0, "outside_temp": 12.0, "is_climate_on": false,
            "driver_temp_setting": 21.5, "min_avail_temp": 15, "max_avail_temp": 28,
            "is_front_defroster_on": false, "climate_keeper_mode": "off", "cabin_overheat_protection": "On", "cop_activation_temperature": "Medium",
            "seat_heater_left": 0, "seat_heater_right": 0, "seat_heater_rear_left": 0,
            "seat_heater_rear_center": 0, "seat_heater_rear_right": 0, "steering_wheel_heater": false, "timestamp": 1},
          "vehicle_state": {"locked": false, "vehicle_name": "Demo Y", "df": 0, "dr": 0, "pf": 0, "pr": 0, "ft": 0, "rt": 0,
            "fd_window": 0, "fp_window": 0, "rd_window": 0, "rp_window": 0, "sentry_mode": false,
            "odometer": 14210.5, "car_version": "2026.20.6.1 abcdef012345",
            "media_info": {"now_playing_title": "Another Song", "now_playing_artist": "Another Band", "media_playback_status": "Paused",
              "audio_volume": 4.0, "audio_volume_max": 10.333333},
            "tpms_pressure_fl": 2.9, "tpms_pressure_fr": 2.9, "tpms_pressure_rl": 2.9, "tpms_pressure_rr": 2.85,
            "tpms_soft_warning_fl": false, "timestamp": 1},
          "drive_state": {"latitude": 37.7749, "longitude": -122.4194, "gps_as_of": 1795900000, "timestamp": 1},
          "gui_settings": {"gui_distance_units": "mi/hr", "gui_temperature_units": "F", "gui_tirepressure_units": "Psi", "timestamp": 1},
          "vehicle_config": {"car_type": "modely", "rear_seat_heaters": 1, "rhd": false, "plg": true, "timestamp": 1}
        }"""
    }
}
