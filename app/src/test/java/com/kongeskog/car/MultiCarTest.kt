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

    @Test fun resolvesScannedVinAcrossSingleAndMultiVehicleResults() {
        val name3 = bleName(vin3)
        val nameY = bleName(vinY)
        val otherTesla = bleName(vinX)

        // Single pending car: matches exact BLE name, or falls back when Android reports null or bonded Classic BT name.
        val singlePending = listOf(vin3)
        val singleMap = mapOf(name3 to vin3)
        assertEquals(vin3, resolveScannedVin(singlePending, singleMap, name3, null))
        assertEquals(vin3, resolveScannedVin(singlePending, singleMap, null, name3))
        assertEquals(vin3, resolveScannedVin(singlePending, singleMap, null, "Tesla Model 3 Appa"))
        assertEquals(vin3, resolveScannedVin(singlePending, singleMap, null, null))
        // Still rejects a different car's Tesla BLE beacon even for a single-car scan.
        assertNull(resolveScannedVin(singlePending, singleMap, otherTesla, null))

        // Multiple pending cars: requires an exact match to disambiguate.
        val multiPending = listOf(vin3, vinY)
        val multiMap = mapOf(name3 to vin3, nameY to vinY)
        assertEquals(vin3, resolveScannedVin(multiPending, multiMap, name3, "Tesla Model 3"))
        assertEquals(vinY, resolveScannedVin(multiPending, multiMap, nameY, null))
        assertNull(resolveScannedVin(multiPending, multiMap, null, "Tesla Model 3 Appa"))
        assertNull(resolveScannedVin(multiPending, multiMap, otherTesla, null))
    }

    @Test fun promotesBootStartedPhoneKeyServiceFromForeground() {
        val cars = setOf(vin3)
        // Boot/update-started service (startedFromForeground=false) MUST be re-started when opened from foreground.
        assertTrue(
            shouldStartPhoneKeyService(
                running = true, paused = false, wantedVins = cars, watchedVins = cars,
                fromForeground = true, startedFromForeground = false,
            ),
        )
        // Already foreground-promoted and watching the same cars: no redundant startForegroundService IPC.
        assertFalse(
            shouldStartPhoneKeyService(
                running = true, paused = false, wantedVins = cars, watchedVins = cars,
                fromForeground = true, startedFromForeground = true,
            ),
        )
        // Set of watched cars changed or service paused: must start/wake.
        assertTrue(
            shouldStartPhoneKeyService(
                running = true, paused = false, wantedVins = setOf(vin3, vinY), watchedVins = cars,
                fromForeground = true, startedFromForeground = true,
            ),
        )
        assertTrue(
            shouldStartPhoneKeyService(
                running = true, paused = true, wantedVins = cars, watchedVins = cars,
                fromForeground = true, startedFromForeground = true,
            ),
        )
        assertTrue(
            shouldStartPhoneKeyService(
                running = false, paused = false, wantedVins = cars, watchedVins = cars,
                fromForeground = false, startedFromForeground = false,
            ),
        )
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

    @Test fun approachBackoffDecaysAndBypassesWhenWalkingCloser() {
        // Unreachable ghost ads (-92..-100 dBm through walls) are always ignored even with no backoff.
        assertFalse(shouldAttemptApproachConnect(null, rssi = -100, now = 10_000L))
        assertFalse(shouldAttemptApproachConnect(null, rssi = -92, now = 10_000L))
        assertTrue(shouldAttemptApproachConnect(null, rssi = -91, now = 10_000L))
        assertTrue(shouldAttemptApproachConnect(null, rssi = -89, now = 10_000L))

        // Edge-of-range failures (-91..-86 dBm) build backoff: 2s -> 4s -> 10s.
        val f1 = nextApproachBackoff(null, connected = false, rssi = -90, now = 10_000L)
        assertEquals(1, f1.tries)
        assertEquals(12_000L, f1.retryAfter)

        val f2 = nextApproachBackoff(f1, connected = false, rssi = -89, now = 15_000L)
        assertEquals(2, f2.tries)
        assertEquals(19_000L, f2.retryAfter)

        val f3 = nextApproachBackoff(f2, connected = false, rssi = -89, now = 25_000L)
        assertEquals(3, f3.tries)
        assertEquals(35_000L, f3.retryAfter)

        // While staying at the edge (-88 dBm, only +1 dB), backoff suppresses reconnects until retryAfter.
        assertFalse(shouldAttemptApproachConnect(f3, rssi = -88, now = 27_000L))
        assertTrue(shouldAttemptApproachConnect(f3, rssi = -88, now = 35_000L))

        // Walking closer (+4 dB stronger -> -85 dBm) bypasses the 10s backoff once the 1.0s spin floor passes.
        assertFalse(shouldAttemptApproachConnect(f3, rssi = -85, now = 25_800L))
        assertTrue(shouldAttemptApproachConnect(f3, rssi = -85, now = 26_000L))

        // Failures older than 60s decay back to tries=1 so earlier building drops never penalize a later walk-up.
        val later = nextApproachBackoff(f3, connected = false, rssi = -88, now = 90_000L)
        assertEquals(1, later.tries)
        assertEquals(92_000L, later.retryAfter)

        // Close-range failures (>=-85 dBm) use tight backoff: 1.2s -> 2s -> 4s -> 8s, with strong (-80 dBm)
        // bypass on early tries (tries <= 3) and capped 8s wait on tries >= 4 unless signal keeps jumping.
        val close1 = nextApproachBackoff(null, connected = false, rssi = -81, now = 100_000L)
        assertEquals(101_200L, close1.retryAfter)
        val close2 = nextApproachBackoff(close1, connected = false, rssi = -81, now = 102_000L)
        assertEquals(104_000L, close2.retryAfter)
        val close3 = nextApproachBackoff(close2, connected = false, rssi = -80, now = 104_000L)
        assertEquals(108_000L, close3.retryAfter)
        val close4 = nextApproachBackoff(close3, connected = false, rssi = -80, now = 108_000L)
        assertEquals(116_000L, close4.retryAfter)

        assertTrue(shouldAttemptApproachConnect(close2, rssi = -80, now = 103_000L))
        assertTrue(shouldAttemptApproachConnect(close3, rssi = -80, now = 105_000L))
        assertFalse(shouldAttemptApproachConnect(close4, rssi = -80, now = 110_000L))
        assertTrue(shouldAttemptApproachConnect(close4, rssi = -76, now = 110_000L))
        assertTrue(shouldAttemptApproachConnect(close4, rssi = -80, now = 116_000L))

        // Normal walk-away disconnect always honors the 2s cooldown regardless of RSSI.
        val disc = nextApproachBackoff(f3, connected = true, rssi = -60, now = 200_000L)
        assertEquals(0, disc.tries)
        assertFalse(shouldAttemptApproachConnect(disc, rssi = -55, now = 201_800L))
        assertTrue(shouldAttemptApproachConnect(disc, rssi = -55, now = 202_000L))
    }

    @Test fun scanRateLimiterAllowsImmediateBoostAndRespectsAndroidWindow() {
        val limiter = ScanRateLimiter(windowMs = 30_500L, maxStarts = 4, minBoostGapMs = 1_000L)

        // Boost just expired and restarted LOW_POWER at t=10_000.
        limiter.recordStart(10_000L)
        // Motion 200ms later is deferred only for the remaining 800ms anti-bounce gap, never dropped.
        assertEquals(800L, limiter.waitMsForBoostRestart(10_200L))
        // Motion 1s later upgrades to BALANCED immediately (old 10s guard would have dropped this).
        assertEquals(0L, limiter.waitMsForBoostRestart(11_000L))

        limiter.recordStart(11_000L)
        limiter.recordStart(15_000L)
        // 3 starts in window: boost restarts wait until oldest expires (leaving 1 slot spare for connect recovery).
        assertEquals(24_500L, limiter.waitMsForBoostRestart(16_000L))
        // Regular scan start still has the 4th slot free.
        assertEquals(0L, limiter.waitMsForScan(16_000L))

        limiter.recordStart(16_000L)
        // 4 starts in window: regular scan waits exact ms until t=10_000 ages out at t=40_500.
        assertEquals(23_500L, limiter.waitMsForScan(17_000L))
        assertEquals(0L, limiter.waitMsForScan(40_500L))
    }

    @Test fun detectsRevokedOrExpiredTeslaSignInWithoutNaggingIntentionalSignOut() {
        // Configured developer app with no refresh token and not explicitly signed out -> needs sign-in.
        assertTrue(needsTeslaSignIn(clientId = "cid-123", hasRefreshToken = false, signedOutByUser = false))
        // User explicitly tapped Sign out -> do not nag.
        assertFalse(needsTeslaSignIn(clientId = "cid-123", hasRefreshToken = false, signedOutByUser = true))
        // Signed in normally -> does not need sign-in.
        assertFalse(needsTeslaSignIn(clientId = "cid-123", hasRefreshToken = true, signedOutByUser = false))
        // Bluetooth-only setup (no client ID) -> does not need sign-in.
        assertFalse(needsTeslaSignIn(clientId = "", hasRefreshToken = false, signedOutByUser = false))
    }
}
