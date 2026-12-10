package com.kongeskog.car

import org.json.JSONArray
import org.json.JSONObject

/**
 * Supported Tesla vehicle body styles for the Home screen's 20-layer E Ink illustration.
 * Serialized by stable [id] so R8 minification never affects persisted preferences.
 */
enum class CarModel(val id: String, val label: String, val shortLabel: String) {
    MODEL_3("model_3", "Model 3 (2017–2023)", "Model 3"),
    MODEL_3_HIGHLAND("model_3_highland", "Model 3 (2024+)", "Model 3"),
    MODEL_Y("model_y", "Model Y (2020–2024)", "Model Y"),
    MODEL_Y_JUNIPER("model_y_juniper", "Model Y (2025+)", "Model Y"),
    MODEL_S("model_s", "Model S", "Model S"),
    MODEL_X("model_x", "Model X", "Model X"),
    CYBERTRUCK("cybertruck", "Cybertruck", "Cybertruck");

    companion object {
        fun fromId(id: String?): CarModel? = entries.firstOrNull { it.id == id }

        private val YEAR_CODES = mapOf(
            'C' to 2012, 'D' to 2013, 'E' to 2014, 'F' to 2015, 'G' to 2016, 'H' to 2017,
            'J' to 2018, 'K' to 2019, 'L' to 2020, 'M' to 2021, 'N' to 2022, 'P' to 2023,
            'R' to 2024, 'S' to 2025, 'T' to 2026, 'V' to 2027, 'W' to 2028, 'X' to 2029,
            'Y' to 2030, '1' to 2031, '2' to 2032, '3' to 2033, '4' to 2034, '5' to 2035,
            '6' to 2036, '7' to 2037, '8' to 2038, '9' to 2039,
        )

        /** Decodes the ISO 3779 model year from character 10 of a 17-character VIN, or null if invalid. */
        fun vinYear(vin: String): Int? =
            if (vin.length == 17) YEAR_CODES[vin[9].uppercaseChar()] else null

        /**
         * Infers the Tesla model from Fleet API `vehicle_config` and/or a 17-character VIN.
         * Works fully offline for Bluetooth-only vehicles.
         */
        fun detect(vin: String, config: JSONObject? = null): CarModel {
            val clean = vin.trim().uppercase()
            val year = vinYear(clean)
            val carType = config?.optString("car_type")?.trim()?.lowercase().orEmpty()
            val wheel = config?.optString("wheel_type")?.trim()?.lowercase().orEmpty()
            val trim = config?.optString("exterior_trim")?.trim()?.lowercase().orEmpty()

            return when {
                carType == "cybertruck" -> CYBERTRUCK
                carType == "modelx" || carType == "tamarind" -> MODEL_X
                carType == "models" || carType == "models2" || carType == "lychee" -> MODEL_S
                carType == "modely" -> {
                    val juniper = "crossflow" in wheel || "helix" in wheel || "e41" in wheel ||
                        "bayberry" in trim || (year != null && year >= 2026)
                    if (juniper) MODEL_Y_JUNIPER else MODEL_Y
                }
                carType == "model3" -> {
                    val highland = "photon" in wheel || "nova" in wheel || "glacier" in wheel ||
                        "warp" in wheel || "poppyseed" in trim || (year != null && year >= 2024)
                    if (highland) MODEL_3_HIGHLAND else MODEL_3
                }
                else -> detectFromVin(clean, year)
            }
        }

        private fun detectFromVin(vin: String, year: Int?): CarModel {
            if (vin.length < 4) return MODEL_3
            return when (vin[3]) {
                'S' -> MODEL_S
                'X' -> MODEL_X
                'C' -> CYBERTRUCK
                'Y' -> if (year != null && year >= 2026) MODEL_Y_JUNIPER else MODEL_Y
                '3' -> if (year != null && year >= 2024) MODEL_3_HIGHLAND else MODEL_3
                else -> MODEL_3
            }
        }
    }
}

/**
 * One vehicle known to the app, whether discovered from the signed-in Tesla account, added manually by VIN
 * for Bluetooth, or both.
 */
data class SavedCar(
    val vin: String,
    /** User-chosen nickname, or blank to use the name from Tesla or a model-based fallback. */
    val customName: String = "",
    /** Last display name reported by Tesla's Fleet API; blank for Bluetooth-only cars. */
    val fleetName: String = "",
    /** True when this VIN was seen on the signed-in Tesla account. */
    val fromFleet: Boolean = false,
    /** True when added manually (or preserved after sign-out because a Bluetooth phone key is paired). */
    val manual: Boolean = false,
    /** User-selected visual model override, or null for automatic detection. */
    val modelOverride: CarModel? = null,
    /** True when Tesla last reported this vehicle checked into service. */
    val inService: Boolean = false,
    /** True when Tesla shares this vehicle as a service loaner (`TESLA_FLEET_CUSTOMER`). */
    val loaner: Boolean = false,
) {
    /** Display name shown in pickers and as fallback when a reading carries no vehicle name. */
    val displayName: String
        get() = customName.ifBlank {
            fleetName.ifBlank {
                when {
                    loaner -> "Loaner"
                    vin.length >= 4 -> "${resolvedModel().shortLabel} · …${vin.takeLast(4)}"
                    else -> "Car"
                }
            }
        }

    fun resolvedModel(detected: CarModel? = null): CarModel =
        modelOverride ?: detected ?: CarModel.detect(vin)

    companion object {
        fun serializeList(cars: List<SavedCar>): String {
            val arr = JSONArray()
            for (c in cars) {
                arr.put(
                    JSONObject()
                        .put("vin", c.vin)
                        .put("custom", c.customName)
                        .put("fleet", c.fleetName)
                        .put("from_fleet", c.fromFleet)
                        .put("manual", c.manual)
                        .put("model", c.modelOverride?.id.orEmpty())
                        .put("in_service", c.inService)
                        .put("loaner", c.loaner),
                )
            }
            return arr.toString()
        }

        fun parseList(raw: String?): List<SavedCar> {
            if (raw.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(raw)
                buildList {
                    val seen = HashSet<String>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val vin = o.optString("vin").trim().uppercase()
                        if (vin.isBlank() || !seen.add(vin)) continue
                        add(
                            SavedCar(
                                vin = vin,
                                customName = o.optString("custom").trim(),
                                fleetName = o.optString("fleet").trim(),
                                fromFleet = o.optBoolean("from_fleet", false),
                                manual = o.optBoolean("manual", false),
                                modelOverride = CarModel.fromId(o.optString("model").takeIf { it.isNotBlank() }),
                                inService = o.optBoolean("in_service", false),
                                loaner = o.optBoolean("loaner", false),
                            ),
                        )
                    }
                }
            } catch (e: Exception) {
                emptyList()
            }
        }
    }
}

/**
 * Pure-Kotlin transitions for the vehicle registry so every edge case (Fleet sync, hybrid manual cars,
 * sign-out preservation of BLE-paired cars, deduplication) is unit-tested on the JVM.
 */
object CarRegistry {
    /**
     * Merges [fleetCars] from `GET /api/1/vehicles` into [existing].
     * Preserves custom names, model overrides, manual flags, and any Bluetooth-paired cars even if no longer
     * on the Fleet account. Returns `(mergedList, removedVins)`.
     */
    fun mergeFleet(
        existing: List<SavedCar>,
        fleetCars: List<CarRef>,
        bluetoothVins: Set<String>,
    ): Pair<List<SavedCar>, List<String>> {
        val byVin = existing.associateBy { it.vin }
        val fleetVins = fleetCars.map { it.vin }.toSet()
        val out = ArrayList<SavedCar>()
        val added = HashSet<String>()

        // Keep Fleet vehicles in Tesla's reported order, preserving local customizations.
        for (ref in fleetCars) {
            if (!added.add(ref.vin)) continue
            val prev = byVin[ref.vin]
            val name = ref.name.takeIf { it.isNotBlank() && it != "Car" && !(ref.loaner && it == "Loaner") }.orEmpty()
            out += if (prev != null) {
                prev.copy(
                    fleetName = name.ifBlank { prev.fleetName },
                    fromFleet = true,
                    inService = ref.inService,
                    loaner = ref.loaner,
                )
            } else {
                SavedCar(vin = ref.vin, fleetName = name, fromFleet = true, inService = ref.inService, loaner = ref.loaner)
            }
        }

        val removed = ArrayList<String>()
        for (prev in existing) {
            if (prev.vin in added) continue
            if (prev.manual || prev.vin in bluetoothVins) {
                // Keep manual or BLE-paired vehicles as local Bluetooth cars.
                out += prev.copy(fromFleet = false, manual = true, inService = false, loaner = false)
                added.add(prev.vin)
            } else {
                removed += prev.vin
            }
        }
        return out to removed
    }

    /** Adds or updates a manually entered vehicle without duplicating its VIN. */
    fun upsertManual(
        existing: List<SavedCar>,
        vin: String,
        customName: String,
        modelOverride: CarModel?,
    ): List<SavedCar> {
        val cleanName = customName.trim()
        val idx = existing.indexOfFirst { it.vin == vin }
        if (idx >= 0) {
            val prev = existing[idx]
            val updated = prev.copy(
                customName = cleanName.ifBlank { prev.customName },
                manual = true,
                modelOverride = modelOverride ?: prev.modelOverride,
            )
            return existing.toMutableList().apply { this[idx] = updated }
        }
        return existing + SavedCar(vin = vin, customName = cleanName, manual = true, modelOverride = modelOverride)
    }

    /** Updates nickname and model override for an existing saved car. */
    fun updateCar(
        existing: List<SavedCar>,
        vin: String,
        customName: String,
        modelOverride: CarModel?,
    ): List<SavedCar> = existing.map {
        if (it.vin == vin) it.copy(customName = customName.trim(), modelOverride = modelOverride) else it
    }

    /**
     * Removes Fleet access after signing out or changing Tesla client ID.
     * Any vehicle that was manually added or has an active Bluetooth phone key is preserved as a manual car
     * so signing out of Tesla never breaks a working phone key.
     */
    fun afterSignOut(
        existing: List<SavedCar>,
        bluetoothVins: Set<String>,
    ): Pair<List<SavedCar>, List<String>> {
        val kept = ArrayList<SavedCar>()
        val removed = ArrayList<String>()
        for (car in existing) {
            if (car.manual || car.vin in bluetoothVins) {
                kept += car.copy(fromFleet = false, manual = true, inService = false, loaner = false)
            } else {
                removed += car.vin
            }
        }
        return kept to removed
    }

    /** Removes a manually added non-Fleet car. Fleet cars stay managed by the Tesla account. */
    fun removeManual(existing: List<SavedCar>, vin: String): Pair<List<SavedCar>, Boolean> {
        val target = existing.firstOrNull { it.vin == vin } ?: return existing to false
        if (target.fromFleet) return existing to false
        return existing.filterNot { it.vin == vin } to true
    }
}
