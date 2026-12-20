package com.kongeskog.car

import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarModelTest {
    @Test fun detectsModelFromVinOffline() {
        assertEquals(CarModel.MODEL_3, CarModel.detect("5YJ3E1EA8MF000001"))
        assertEquals(CarModel.MODEL_3_HIGHLAND, CarModel.detect("5YJ3E1EA8RF000002"))
        assertEquals(CarModel.MODEL_Y, CarModel.detect("7SAYGDEE5PF000003"))
        assertEquals(CarModel.MODEL_Y, CarModel.detect("7SAYGDEE5SF000004"))
        assertEquals(CarModel.MODEL_Y_JUNIPER, CarModel.detect("7SAYGDEE5TF000005"))
        assertEquals(CarModel.MODEL_S, CarModel.detect("5YJSA1E58MF000006"))
        assertEquals(CarModel.MODEL_X, CarModel.detect("7SAXCDE58NF000007"))
        assertEquals(CarModel.CYBERTRUCK, CarModel.detect("7G2CEHED5RA000008"))
        assertEquals(CarModel.MODEL_3, CarModel.detect("DEMO0000000000000"))
    }

    @Test fun detectsModelFromFleetVehicleConfig() {
        assertEquals(
            CarModel.MODEL_3_HIGHLAND,
            CarModel.detect("LRW3E7EK0PC000001", JSONObject("""{"car_type":"model3","wheel_type":"Photon18"}""")),
        )
        assertEquals(
            CarModel.MODEL_Y_JUNIPER,
            CarModel.detect("7SAYGDEE5SF000004", JSONObject("""{"car_type":"modely","wheel_type":"Crossflow19"}""")),
        )
        assertEquals(CarModel.MODEL_S, CarModel.detect("UNKNOWN", JSONObject("""{"car_type":"lychee"}""")))
        assertEquals(CarModel.MODEL_X, CarModel.detect("UNKNOWN", JSONObject("""{"car_type":"tamarind"}""")))
        assertEquals(CarModel.CYBERTRUCK, CarModel.detect("UNKNOWN", JSONObject("""{"car_type":"cybertruck"}""")))
    }

    @Test fun stableIdsRoundTripAndOverridesWin() {
        for (m in CarModel.entries) {
            assertEquals(m, CarModel.fromId(m.id))
        }
        assertNull(CarModel.fromId(null))
        assertNull(CarModel.fromId("unknown"))

        val auto = SavedCar("7SAYGDEE5PF000003")
        assertEquals(CarModel.MODEL_Y, auto.resolvedModel())
        assertEquals(CarModel.MODEL_Y_JUNIPER, auto.copy(modelOverride = CarModel.MODEL_Y_JUNIPER).resolvedModel())
    }

    @Test fun allBundledModelVisualAssetsAreValid() {
        val candidates = listOf(
            File("src/main/assets/car_models"),
            File("app/src/main/assets/car_models"),
        )
        val dir = candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate assets/car_models from ${File(".").absolutePath}")

        val requiredLayers = listOf(
            "body",
            "door_fl_open_win_closed",
            "door_rl_open_win_closed",
            "frunk_open",
            "trunk_open",
            "charging_cable",
            "climate_on",
            "sentry_on",
            "headlights_on",
        )
        for (model in CarModel.entries) {
            val file = File(dir, "${model.id}.json")
            assertTrue("Missing visual asset ${file.path}", file.isFile)
            val root = JSONObject(file.readText())
            assertEquals(440.0, root.getDouble("w"), 0.1)
            assertEquals(254.0, root.getDouble("h"), 0.1)
            val layers = root.getJSONObject("layers")
            for (layer in requiredLayers) {
                val ops = layers.optJSONArray(layer)
                assertTrue("${model.id} missing or empty layer $layer", ops != null && ops.length() > 0)
            }
        }
    }
}

class CarRegistryTest {
    private val vin3 = "5YJ3E1EA8MF000001"
    private val vinY = "7SAYGDEE5PF000002"
    private val vinX = "7SAXCDE58NF000003"

    @Test fun serializesAndDeduplicatesSavedCars() {
        val list = listOf(
            SavedCar(vin3, customName = "Daily 3", fleetName = "Model 3", fromFleet = true, manual = false, modelOverride = CarModel.MODEL_3_HIGHLAND),
            SavedCar(vinY, customName = "Family Y", manual = true),
        )
        val parsed = SavedCar.parseList(SavedCar.serializeList(list))
        assertEquals(list, parsed)
        assertEquals("Daily 3", parsed[0].displayName)
        assertEquals("Family Y", parsed[1].displayName)
        assertEquals("Model X · …0003", SavedCar(vinX, manual = true).displayName)
    }

    @Test fun mergeFleetPreservesCustomizationsAndHybridManualCars() {
        val existing = listOf(
            SavedCar(vin3, customName = "My 3", fromFleet = true, modelOverride = CarModel.MODEL_3_HIGHLAND),
            SavedCar(vinY, customName = "Spouse Y", manual = true),
            SavedCar(vinX, fleetName = "Old X", fromFleet = true, manual = false),
        )
        val (merged, removed) = CarRegistry.mergeFleet(
            existing = existing,
            fleetCars = listOf(CarRef(vin3, "Tesla 3")),
            bluetoothVins = emptySet(),
        )
        assertEquals(listOf(vinX), removed)
        assertEquals(2, merged.size)
        val c3 = merged.first { it.vin == vin3 }
        assertEquals("My 3", c3.customName)
        assertEquals("Tesla 3", c3.fleetName)
        assertTrue(c3.fromFleet)
        assertEquals(CarModel.MODEL_3_HIGHLAND, c3.modelOverride)

        val cY = merged.first { it.vin == vinY }
        assertFalse(cY.fromFleet)
        assertTrue(cY.manual)
        assertEquals("Spouse Y", cY.customName)
    }

    @Test fun signOutPreservesManualAndBluetoothPairedCars() {
        val existing = listOf(
            SavedCar(vin3, fleetName = "Fleet+BT 3", fromFleet = true, manual = false),
            SavedCar(vinY, customName = "Manual Y", fromFleet = false, manual = true),
            SavedCar(vinX, fleetName = "Fleet-only X", fromFleet = true, manual = false),
        )
        val (kept, removed) = CarRegistry.afterSignOut(existing, bluetoothVins = setOf(vin3))
        assertEquals(listOf(vinX), removed)
        assertEquals(setOf(vin3, vinY), kept.map { it.vin }.toSet())
        assertTrue(kept.all { !it.fromFleet && it.manual })
    }

    @Test fun upsertManualDeduplicatesAndRemoveGuardsFleetCars() {
        val initial = listOf(SavedCar(vin3, fleetName = "Fleet 3", fromFleet = true))
        val updated = CarRegistry.upsertManual(initial, vin3, "Custom 3", CarModel.MODEL_3)
        assertEquals(1, updated.size)
        assertTrue(updated[0].fromFleet && updated[0].manual)
        assertEquals("Custom 3", updated[0].customName)

        // Fleet cars cannot be manually removed, only non-Fleet manual cars.
        val (_, removedFleet) = CarRegistry.removeManual(updated, vin3)
        assertFalse(removedFleet)

        val withManual = CarRegistry.upsertManual(updated, vinY, "BT Y", null)
        val (afterRemove, removedManual) = CarRegistry.removeManual(withManual, vinY)
        assertTrue(removedManual)
        assertEquals(listOf(vin3), afterRemove.map { it.vin })
    }

    @Test fun demoSupportsTwoIndependentVehicles() = runBlocking {
        val demo = Demo()
        val cars = demo.cars()
        assertEquals(2, cars.size)
        assertEquals(Demo.VIN_3, cars[0].vin)
        assertEquals(Demo.VIN_Y, cars[1].vin)

        val s3 = parseState(demo.state(Demo.VIN_3).data)
        val sY = parseState(demo.state(Demo.VIN_Y).data)
        assertEquals(CarModel.MODEL_3, s3.model)
        assertEquals(CarModel.MODEL_Y, sY.model)
        assertNotEquals(s3.battery, sY.battery)

        // Waking and locking Demo Y does not wake or alter Demo 3.
        assertTrue(demo.wake(Demo.VIN_Y))
        assertFalse(demo.state(Demo.VIN_Y).asleep)
        assertTrue(demo.state(Demo.VIN_3).asleep)
        demo.send(Demo.VIN_Y, Command.Lock)
        assertEquals(true, parseState(demo.state(Demo.VIN_Y).data).locked)
    }

    @Test fun parsesFleetVehiclesWithLoanerAndInServiceAndMergesCleanly() {
        val raw = org.json.JSONArray(
            """[
              {"vin": "$vinY", "display_name": "", "in_service": false, "share_type_s": "TESLA_FLEET_CUSTOMER", "access_type": null},
              {"vin": "$vin3", "display_name": "Appa", "in_service": true, "access_type": "OWNER"}
            ]""",
        )
        val refs = parseVehicleRefs(raw)
        assertEquals(2, refs.size)
        assertEquals(CarRef(vinY, "Loaner", inService = false, loaner = true), refs[0])
        assertEquals(CarRef(vin3, "Appa", inService = true, loaner = false), refs[1])

        val (merged, removed) = CarRegistry.mergeFleet(emptyList(), refs, emptySet())
        assertTrue(removed.isEmpty())
        val loaner = merged.first { it.vin == vinY }
        val appa = merged.first { it.vin == vin3 }
        assertTrue(loaner.loaner)
        assertFalse(loaner.inService)
        assertEquals("Loaner", loaner.displayName)
        assertEquals("", loaner.fleetName)
        assertTrue(appa.inService)
        assertFalse(appa.loaner)
        assertEquals("Appa", appa.displayName)

        // Round-trips inService and loaner through SharedPreferences JSON serialization.
        val roundTripped = SavedCar.parseList(SavedCar.serializeList(merged))
        assertEquals(merged, roundTripped)

        // When Tesla takes back the loaner and finishes service on Appa, mergeFleet cleans up automatically.
        val (afterService, removedAfter) = CarRegistry.mergeFleet(
            merged,
            listOf(CarRef(vin3, "Appa", inService = false, loaner = false)),
            emptySet(),
        )
        assertEquals(listOf(vinY), removedAfter)
        assertEquals(1, afterService.size)
        assertFalse(afterService[0].inService)
    }

    @Test fun vehicle401AfterTokenRefreshDoesNotSignOutWholeAccount() {
        assertTrue(isAccountAuthPath("/api/1/vehicles"))
        assertTrue(isAccountAuthPath("/api/1/vehicles?page=1"))
        assertFalse(isAccountAuthPath("/api/1/vehicles/$vinY"))
        assertFalse(isAccountAuthPath("/api/1/vehicles/$vinY/vehicle_data"))

        // Vehicle-specific 401 after OAuth refresh succeeded (e.g. revoked loaner) keeps the account signed in.
        assertFalse(shouldTreat401AsSignedOut("/api/1/vehicles/$vinY", afterRefresh = true, hasRefreshToken = true))
        assertFalse(shouldTreat401AsSignedOut("/api/1/vehicles/$vinY/signed_command", afterRefresh = true, hasRefreshToken = true))
        // Account-level 401 or missing refresh token still signs out.
        assertTrue(shouldTreat401AsSignedOut("/api/1/vehicles", afterRefresh = true, hasRefreshToken = true))
        assertTrue(shouldTreat401AsSignedOut("/api/1/vehicles/$vinY", afterRefresh = true, hasRefreshToken = false))
    }
}
