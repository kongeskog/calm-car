package com.kongeskog.car

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
private fun Command.hex() = encode().payload.hex()

class ModelTest {
    /** Byte-for-byte what Tesla's own client sends for each command. */
    @Test fun commandsEncodeAsTeslaSendsThem() {
        assertEquals("1001", Command.Lock.hex())
        // Unlock is the enum's zero value; it must still be written out or the message is empty.
        assertEquals("1000", Command.Unlock.hex())
        assertEquals("1014", Command.Start.hex())
        assertEquals("22022801", Command.Trunk.hex())
        assertEquals("22023001", Command.Frunk.hex())
        assertEquals("120452020801", Command.Climate(true).hex())
        assertEquals("12025200", Command.Climate(false).hex())
        // 21 °C for both seats, as 32-bit floats, plus the level field Tesla's client always sets.
        assertEquals("1210720e" + "2a021a00" + "350000a841" + "3d0000a841", Command.Temperature(21.0).hex())
        assertEquals("120462020801", Command.Defrost(true).hex())
        assertEquals("1209a20206" + "0a042a003a00", Command.SeatHeat(Seat.FRONT_LEFT, 3).hex())
        assertEquals("1209a20206" + "0a0412006200", Command.SeatHeat(Seat.REAR_RIGHT, 0).hex())
        assertEquals("12046a020801", Command.WheelHeat(true).hex())
        assertEquals("1205e202020802", Command.Keep(Keeper.DOG).hex())
        assertEquals("1203e20200", Command.Keep(Keeper.OFF).hex())
        assertEquals("12079203" + "0408011001", Command.OverheatProtection(Overheat.FAN).hex())
        assertEquals("12059204020803", Command.OverheatFrom(OverheatAt.HIGH).hex())
        assertEquals("12027a00", Command.MediaToggle.hex())
        assertEquals("12039a0100", Command.MediaNext.hex())
        assertEquals("1203a20100", Command.MediaPrevious.hex())
        assertEquals("12043202" + "1200", Command.Charge(true).hex())
        assertEquals("12043202" + "2a00", Command.Charge(false).hex())
        assertEquals("12042a02" + "0850", Command.ChargeLimit(80).hex())
        assertEquals("1205da02020820", Command.Amps(32).hex())
        assertEquals("1203f20300", Command.Port(true).hex())
        assertEquals("1203ea0300", Command.Port(false).hex())
        assertEquals("12059202021a00", Command.Windows(vent = true).hex())
        assertEquals("12059202022200", Command.Windows(vent = false).hex())
        assertEquals("1205f201020801", Command.Sentry(true).hex())
        assertEquals("1203d20100", Command.Flash.hex())
        assertEquals("1203da0100", Command.Honk.hex())
        assertEquals("1203ea0100", Command.InstallUpdate.hex())
    }

    @Test fun locksAndTrunksGoToTheSecurityDomainAndTheRestToInfotainment() {
        listOf(Command.Lock, Command.Unlock, Command.Start, Command.Trunk, Command.Frunk).forEach {
            assertEquals(2, it.encode().domain.number)
        }
        assertEquals(3, Command.Port(true).encode().domain.number)
    }

    /** Every infotainment command must split for detached encryption: two envelopes and nothing outside them. */
    @Test fun everyInfotainmentCommandSplits() {
        listOf(
            Command.Climate(false), Command.Temperature(20.0), Command.Defrost(false), Command.SeatHeat(Seat.REAR_MIDDLE, 2),
            Command.WheelHeat(false), Command.Keep(Keeper.CAMP), Command.OverheatProtection(Overheat.OFF), Command.Charge(true),
            Command.ChargeLimit(90), Command.Amps(16), Command.Port(false), Command.Windows(true), Command.Sentry(false),
            Command.Flash, Command.Honk, Command.InstallUpdate, Command.OverheatFrom(OverheatAt.LOW), Command.MediaToggle,
            Command.MediaNext, Command.MediaPrevious, Command.Volume(4),
        ).forEach { splitCommand(it.encode().payload, 2) }
    }

    private val sample get() = parseState(JSONObject(Demo.SAMPLE))

    @Test fun readsAVehicleDataResponse() {
        val car = sample
        assertEquals("Demo", car.name)
        assertEquals(72, car.battery)
        assertEquals(Charging.CHARGING, car.charging)
        assertEquals(true, car.locked)
        assertEquals("215 mi", car.range())
        assertEquals("64°", car.degrees(car.insideC))
        assertEquals("Charging · 1h 20m left", car.chargingText())
        assertEquals(32, car.amps)
        assertEquals(Keeper.OFF, car.keeper)
        assertEquals(Overheat.ON, car.overheat)
        assertEquals(5, car.seats.size)
        assertEquals(false, car.trunkOpen)
        assertEquals(false, car.windowsOpen)
        assertEquals("28,394 mi", car.distance(car.odometerMiles))
        assertEquals("2026.20.6.1", car.version)
        assertEquals("2026.44.1", car.update)
        assertTrue(car.updateReady)
        assertEquals("40 · 40 psi", car.pressures(0))
        assertEquals("39 · 38 psi", car.pressures(2))
        assertEquals(listOf("Charging · 1h 20m left"), car.notices())
        // A low battery leads, unless the car is already charging.
        assertEquals("Low battery", car.copy(battery = 15, charging = Charging.DISCONNECTED).notices().first())
        assertEquals("Charging · 1h 20m left", car.copy(battery = 15).notices().first())
    }

    @Test fun metricUnitsAndOpenThings() {
        val o = JSONObject(Demo.SAMPLE)
        o.getJSONObject("gui_settings").put("gui_distance_units", "km/hr").put("gui_temperature_units", "C").put("gui_tirepressure_units", "Bar")
        o.getJSONObject("vehicle_state").put("df", 1).put("pr", 1).put("rt", 1).put("rp_window", 2).put("tpms_soft_warning_fl", true)
        o.getJSONObject("vehicle_config").put("rear_seat_heaters", 0)
        val car = parseState(o)
        assertEquals("345 km", car.range())
        assertEquals("17.5°", car.degrees(car.insideC))
        assertEquals("2.8 · 2.7 bar", car.pressures(0))
        assertEquals(listOf("Driver door", "Rear right door"), car.doorsOpen)
        assertTrue(car.frontLeftDoorOpen)
        assertTrue(car.rearRightDoorOpen)
        assertEquals(false, car.frontRightDoorOpen)
        assertEquals(false, car.rearLeftDoorOpen)
        assertTrue(car.rearRightWindowOpen)
        assertEquals(false, car.frontLeftWindowOpen)
        assertEquals(2, car.seats.size)
        assertEquals(listOf("2 doors open", "Trunk open", "Windows open", "Check tires"), car.notices().take(4))
    }

    @Test fun aSleepingCarKeepsItsOdometerAndTires() {
        val live = JSONObject(Demo.SAMPLE)
        val text = """{"vin":"DEMO0000000000000","vehicle_state":{"locked":false,"tpms_pressure_fl":2.0},"charge_state":{"battery_level":50}}"""
        val saved = JSONObject(text)
        val car = parseState(carryOver(saved, live))
        // Nothing is carried from another car on the same account.
        assertNull(parseState(carryOver(JSONObject(text).put("vin", "OTHER"), live)).odometerMiles)
        assertEquals("28,394 mi", car.distance(car.odometerMiles))
        // What the saved copy does carry wins over what was seen before.
        assertEquals("29 · 40 psi", car.pressures(0))
        assertEquals(false, car.locked)
        assertEquals(50, car.battery)
        // Things that can change while parked are not carried over.
        assertNull(car.update)
    }

    @Test fun aWaitingScheduledChargeAndAnUpdateInProgressAreWorded() {
        val o = JSONObject(Demo.SAMPLE)
        o.getJSONObject("charge_state").put("charging_state", "Stopped").put("scheduled_charging_pending", true)
            .put("scheduled_charging_start_time", 1795900000)
        o.getJSONObject("vehicle_state").getJSONObject("software_update").put("status", "installing").put("install_perc", 40)
        o.getJSONObject("gui_settings").put("gui_24_hour_time", true)
        val car = parseState(o)
        assertTrue(car.chargingText().matches(Regex("Starts \\d{1,2}:\\d{2}")))
        assertEquals("Installing 40%", car.updateProgress)
        assertEquals(false, car.updateReady)
    }

    @Test fun missingFieldsStayUnknown() {
        val car = parseState(JSONObject("""{"vin":"X","charge_state":{"battery_level":null},"vehicle_state":{}}"""))
        assertNull(car.battery)
        assertNull(car.locked)
        assertNull(car.windowsOpen)
        assertNull(car.update)
        assertEquals(Charging.UNKNOWN, car.charging)
        assertEquals("Car", car.name)
        assertEquals("–", car.range())
        assertTrue(car.seats.isEmpty())
        assertTrue(car.notices().isEmpty())
        // With nothing from the car, the units fall back to miles and Fahrenheit.
        assertEquals("70°", car.degrees(21.0))
    }

    /** After a command, what the screen shows straight away must agree with what the car then reports. */
    @Test fun whatIsShownAfterACommandMatchesTheCar() = runBlocking {
        val demo = Demo()
        demo.wake("")
        var shown = parseState(demo.state("").data)
        listOf(
            Command.Unlock, Command.Climate(true), Command.Temperature(22.5), Command.SeatHeat(Seat.FRONT_LEFT, 2),
            Command.WheelHeat(true), Command.Keep(Keeper.DOG), Command.OverheatProtection(Overheat.FAN), Command.ChargeLimit(90),
            Command.Amps(16), Command.Port(false), Command.Trunk, Command.Frunk, Command.Windows(true), Command.Sentry(true),
            Command.Defrost(true), Command.OverheatFrom(OverheatAt.LOW), Command.MediaToggle, Command.Volume(7), Command.MediaNext,
        ).forEach { command ->
            demo.send("", command)
            shown = shown.after(command)
            assertEquals("after $command", parseState(demo.state("").data), shown)
        }
    }

    @Test fun parsesInServiceServiceModeAndServiceData() {
        val o = JSONObject(Demo.SAMPLE)
            .put("in_service", true)
            .put(
                "service_data",
                JSONObject()
                    .put("service_status", "waiting_for_parts")
                    .put("service_etc", "2026-12-11T22:15:00Z")
                    .put("service_visit_number", "SV013279DF"),
            )
        o.getJSONObject("vehicle_state").put("service_mode", true)
        val car = parseState(o)
        assertTrue(car.inService)
        assertTrue(car.serviceMode)
        assertTrue(car.servicing)
        assertEquals("waiting_for_parts", car.serviceInfo?.status)
        assertEquals("SV013279DF", car.serviceInfo?.visitNumber)
        assertEquals("Waiting for parts", car.serviceDetailStatus())
        val etc = car.serviceInfo?.etcEpochSeconds!!
        val utc = java.time.ZoneOffset.UTC
        val now = java.time.Instant.parse("2026-12-09T21:00:00Z").epochSecond
        assertEquals("Fri 10:15 PM", formatServiceEtc(etc, clock24 = false, nowEpochSeconds = now, zone = utc))
        assertEquals("Fri 22:15", formatServiceEtc(etc, clock24 = true, nowEpochSeconds = now, zone = utc))
        assertEquals("In service · Fri 10:15 PM", car.serviceSummary(nowEpochSeconds = now, zone = utc))

        // Real Tesla response when in_service is true but the advisor hasn't set stage/ETC yet.
        assertNull(
            parseServiceInfo(
                JSONObject("""{"service_etc":null,"service_status":null,"service_visit_number":null,"status_id":null}"""),
            ),
        )
        assertNull(parseServiceInfo(JSONObject("{}")))

        // Service mode without in_service still reports service mode.
        val modeOnly = car.copy(inService = false, serviceInfo = null)
        assertTrue(modeOnly.servicing)
        assertEquals("Service mode", modeOnly.serviceSummary(nowEpochSeconds = now, zone = utc))
        assertEquals("Service mode", modeOnly.serviceDetailStatus())

        // Today / tomorrow / distant date ETC formatting.
        val todayEtc = java.time.Instant.parse("2026-12-09T23:30:00Z").epochSecond
        val tomorrowEtc = java.time.Instant.parse("2026-12-10T16:00:00Z").epochSecond
        val farEtc = java.time.Instant.parse("2026-12-20T16:00:00Z").epochSecond
        assertEquals("today 11:30 PM", formatServiceEtc(todayEtc, clock24 = false, nowEpochSeconds = now, zone = utc))
        assertEquals("tomorrow 4:00 PM", formatServiceEtc(tomorrowEtc, clock24 = false, nowEpochSeconds = now, zone = utc))
        assertEquals("Dec 20, 4:00 PM", formatServiceEtc(farEtc, clock24 = false, nowEpochSeconds = now, zone = utc))
    }

    @Test fun parsesRealTeslaAlertsAndSplitsSlashGuidanceSafely() {
        val body = JSONObject(
            """{
              "recent_alerts": [
                {
                  "audiences": ["customer", "service-fix"],
                  "name": "BMS_a079_Max_Charge_Level_Exceeded",
                  "time": "Wed, 09 Dec 2026 20:17:17 +0000",
                  "user_text": "Unable to charge - Maximum charge level reached/Reduced maximum charge level - Schedule service"
                },
                {
                  "audiences": ["customer", "service"],
                  "name": "UI_a112_badUSBDevice",
                  "time": "Thu, 19 Nov 2026 17:41:49 +0000",
                  "user_text": "USB device malfunction - I/O Error/Try removing and re-inserting USB device"
                },
                {
                  "audiences": ["customer", "service"],
                  "name": "APP_w050_aeb_event",
                  "time": "Thu, 03 Dec 2026 02:49:46 +0000",
                  "user_text": "Automatic Emergency Braking in progress"
                }
              ]
            }""",
        )
        val alerts = parseAlerts(body)
        assertEquals(3, alerts.size)

        assertTrue(alerts[0].needsService)
        assertEquals("BMS_a079", shortAlertCode(alerts[0].code))
        assertEquals("Unable to charge - Maximum charge level reached", alerts[0].title)
        assertEquals("Reduced maximum charge level - Schedule service", alerts[0].detail)
        assertEquals(java.time.Instant.parse("2026-12-09T20:17:17Z").epochSecond, alerts[0].at)

        // Preserves "I/O" in the headline and splits on the guidance slash.
        assertEquals(false, alerts[1].needsService)
        assertEquals("UI_a112", shortAlertCode(alerts[1].code))
        assertEquals("USB device malfunction - I/O Error", alerts[1].title)
        assertEquals("Try removing and re-inserting USB device", alerts[1].detail)

        assertEquals("Automatic Emergency Braking in progress", alerts[2].title)
        assertNull(alerts[2].detail)

        val utc = java.time.ZoneOffset.UTC
        val now = java.time.Instant.parse("2026-12-09T22:17:17Z").epochSecond
        val car = sample
        assertEquals("2h ago", car.alertTime(alerts[0].at!!, nowEpochSeconds = now, zone = utc))
        assertEquals("Nov 19, 5:41 PM", car.alertTime(alerts[1].at!!, nowEpochSeconds = now, zone = utc))
        assertEquals("Nov 19, 17:41", car.copy(clock24 = true).alertTime(alerts[1].at!!, nowEpochSeconds = now, zone = utc))
    }
}

class UsageTest {
    @Test fun onlyTeslasBilledRequestsCount() {
        assertEquals(Usage.Kind.READ, Usage.kind("/api/1/vehicles/X/vehicle_data?endpoints=charge_state"))
        assertEquals(Usage.Kind.READ, Usage.kind("/api/1/vehicles/X/service_data"))
        assertEquals(Usage.Kind.READ, Usage.kind("/api/1/vehicles/X/recent_alerts"))
        assertEquals(Usage.Kind.COMMAND, Usage.kind("/api/1/vehicles/X/signed_command"))
        assertEquals(Usage.Kind.WAKE, Usage.kind("/api/1/vehicles/X/wake_up"))
        // Free: the list, the online check, the saved copy, and the pairing check.
        assertNull(Usage.kind("/api/1/vehicles"))
        assertNull(Usage.kind("/api/1/vehicles/X"))
        assertNull(Usage.kind("/api/1/vehicles/X/vehicle_data_cached"))
        assertNull(Usage.kind("/api/1/vehicles/fleet_status"))
    }

    @Test fun positionIsReadFromALiveReading() {
        val car = parseState(JSONObject(Demo.SAMPLE))
        assertEquals(Position(48.8584, 2.2945, 1795900000), car.position)
        assertNull(parseState(JSONObject("""{"vin":"X"}""")).position)
    }
}

class ChargeWatchTest {
    private val charging = CarState("X", "Car", battery = 60, rangeMiles = 180.0, charging = Charging.CHARGING, chargeLimit = 80, minutesToFull = 45)

    @Test fun aChargingCarIsLookedAtAgainWhenItExpectsToBeFull() {
        assertEquals(Verdict.Later(45), judgeCharge(charging, 1))
        // Never sooner than ten minutes or later than three hours, whatever the car says.
        assertEquals(Verdict.Later(10), judgeCharge(charging.copy(minutesToFull = 2), 1))
        assertEquals(Verdict.Later(180), judgeCharge(charging.copy(minutesToFull = 600), 1))
    }

    @Test fun aFullCarIsAnnounced() {
        val done = charging.copy(battery = 80, charging = Charging.COMPLETE)
        assertEquals(Verdict.Tell("Car is charged", "At 80%, 180 mi."), judgeCharge(done, 1))
    }

    @Test fun aChargeThatStoppedShortIsAnnounced() {
        val stopped = charging.copy(battery = 64, charging = Charging.STOPPED)
        assertEquals(Verdict.Tell("Car stopped charging", "At 64%, short of the 80% limit."), judgeCharge(stopped, 1))
    }

    @Test fun unpluggingIsNotNews() = assertEquals(Verdict.Quiet, judgeCharge(charging.copy(charging = Charging.DISCONNECTED), 1))

    @Test fun aStaleReadingProvesNothing() = assertEquals(Verdict.Later(20), judgeCharge(charging, 90))
}

class BluetoothTest {
    /** The example in Tesla's specification. */
    @Test fun advertisedNameComesFromTheVin() = assertEquals("S1a87a5a75f3df858C", bleName("5YJS0000000000000"))

    @Test fun messagesAreFramedAndCutToSize() {
        val message = ByteArray(300) { it.toByte() }
        val chunks = bleChunks(message, 128)
        assertEquals(listOf(128, 128, 46), chunks.map { it.size })
        assertEquals(1, chunks[0][0].toInt())
        assertEquals(44, chunks[0][1].toInt())
    }

    @Test fun piecesAreJoinedBackIntoMessages() {
        val frames = BleFrames { 0 }
        val first = ByteArray(300) { it.toByte() }
        val second = byteArrayOf(9, 8, 7)
        val air = (bleChunks(first, 100) + bleChunks(second, 100)).reduce { a, b -> a + b }
        // Delivered in pieces that do not line up with how they were sent.
        val got = air.asList().chunked(77).flatMap { frames.take(it.toByteArray()) }
        assertEquals(2, got.size)
        assertTrue(got[0].contentEquals(first))
        assertTrue(got[1].contentEquals(second))
    }

    @Test fun anAbandonedMessageDoesNotPoisonTheNext() {
        var clock = 0L
        val frames = BleFrames { clock }
        assertTrue(frames.take(byteArrayOf(0, 10, 1, 2)).isEmpty())
        clock = 5000
        assertEquals(1, frames.take(byteArrayOf(0, 1, 42)).size)
    }

    @Test fun theAddKeyRequestCarriesTheKeyAsADriversPhoneKey() {
        val key = ByteArray(65) { 4 }
        val envelope = com.tesla.generated.vcsec.Vcsec.ToVCSECMessage.parseFrom(addKeyRequest(key))
        assertEquals(com.tesla.generated.vcsec.Vcsec.SignatureType.SIGNATURE_TYPE_PRESENT_KEY, envelope.signedMessage.signatureType)
        val operation = com.tesla.generated.vcsec.Vcsec.UnsignedMessage.parseFrom(envelope.signedMessage.protobufMessageAsBytes).whitelistOperation
        assertTrue(operation.addKeyToWhitelistAndAddPermissions.key.publicKeyRaw.toByteArray().contentEquals(key))
        assertEquals(com.tesla.generated.keys.Keys.Role.ROLE_DRIVER, operation.addKeyToWhitelistAndAddPermissions.keyRole)
        assertEquals(com.tesla.generated.vcsec.Vcsec.KeyFormFactor.KEY_FORM_FACTOR_ANDROID_DEVICE, operation.metadataForKey.keyFormFactor)
    }

    @Test fun anEmptyAnswerIsTheLastOne() {
        assertEquals(BleAnswer.DONE, readBleAnswer(ByteArray(0)))
        val waiting = com.tesla.generated.vcsec.Vcsec.FromVCSECMessage.newBuilder().setCommandStatus(
            com.tesla.generated.vcsec.Vcsec.CommandStatus.newBuilder()
                .setOperationStatus(com.tesla.generated.vcsec.Vcsec.OperationStatus_E.OPERATIONSTATUS_WAIT),
        ).build().toByteArray()
        assertEquals(BleAnswer.BUSY, readBleAnswer(waiting))
    }

    /** An old-style error is only the forerunner of the real reason, and an acknowledgement is not "done". */
    @Test fun onlyAnEmptyAnswerMeansDone() {
        fun status(s: com.tesla.generated.vcsec.Vcsec.OperationStatus_E) = com.tesla.generated.vcsec.Vcsec.FromVCSECMessage.newBuilder()
            .setCommandStatus(com.tesla.generated.vcsec.Vcsec.CommandStatus.newBuilder().setOperationStatus(s)).build().toByteArray()
        assertEquals(BleAnswer.FAILING, readBleAnswer(status(com.tesla.generated.vcsec.Vcsec.OperationStatus_E.OPERATIONSTATUS_ERROR)))
        assertEquals(BleAnswer.MORE, readBleAnswer(status(com.tesla.generated.vcsec.Vcsec.OperationStatus_E.OPERATIONSTATUS_OK)))
        assertEquals("The car's reply made no sense. It may still have acted.", org.junit.Assert.assertThrows(CarError::class.java) { readBleAnswer(byteArrayOf(-1, -1, -1)) }.message)
    }
}

class ScheduleTest {
    /** The schedule goes out as Tesla's own message, with the days mask, the time in minutes and the place. */
    @Test fun aWarmingScheduleIsEncoded() {
        val sent = Command.Plan(Timed.WARM, Schedule(1700000000, 7 * 60 + 30, Schedule.WEEKDAYS, true), 48.8584, 2.2945).encode()
        val s = com.tesla.generated.carserver.server.CarServer.Action.parseFrom(sent.payload).vehicleAction.addPreconditionScheduleAction
        assertEquals(1700000000L, s.id)
        assertEquals(450, s.preconditionTime)
        assertEquals(62, s.daysOfWeek)
        assertTrue(s.enabled)
        assertEquals(48.8584f, s.latitude, 0f)
    }

    @Test fun aChargingScheduleStartsAtTheTime() {
        val sent = Command.Plan(Timed.CHARGE, Schedule(5, 23 * 60, Schedule.EVERY_DAY, false), 48.8584, 2.2945).encode()
        val s = com.tesla.generated.carserver.server.CarServer.Action.parseFrom(sent.payload).vehicleAction.addChargeScheduleAction
        assertTrue(s.startEnabled)
        assertEquals(1380, s.startTime)
        assertEquals(127, s.daysOfWeek)
        assertEquals(false, s.enabled)
    }

    @Test fun onlyValueSettingCommandsMayBeRepeated() {
        assertTrue(Command.Lock.repeatable)
        assertTrue(Command.Unlock.repeatable)
        assertTrue(Command.Climate(true).repeatable)
        assertTrue(Command.ChargeLimit(80).repeatable)
        assertEquals(false, Command.MediaToggle.repeatable)
        assertEquals(false, Command.MediaNext.repeatable)
        assertEquals(false, Command.MediaPrevious.repeatable)
        assertEquals(false, Command.Trunk.repeatable)
        assertEquals(false, Command.Frunk.repeatable)
        assertEquals(false, Command.Start.repeatable)
    }

    @Test fun checkReplyThrowsRefusedWithCarReason() {
        val reply = com.tesla.generated.carserver.server.CarServer.Response.newBuilder()
            .setActionStatus(
                com.tesla.generated.carserver.server.CarServer.ActionStatus.newBuilder()
                    .setResult(com.tesla.generated.carserver.server.CarServer.OperationStatus_E.OPERATIONSTATUS_ERROR)
                    .setResultReason(
                        com.tesla.generated.carserver.server.CarServer.ResultReason.newBuilder().setPlainText("already closed"),
                    ),
            ).build().toByteArray()
        val e = org.junit.Assert.assertThrows(Refused::class.java) {
            checkReply(com.tesla.generated.universalmessage.UniversalMessage.Domain.DOMAIN_INFOTAINMENT, reply)
        }
        assertEquals("already closed", e.reason)
        assertEquals("The car refused: already closed", e.message)
    }

    @Test fun alreadySoMatchesIdempotentRefusalsOnly() {
        assertTrue(Command.Port(open = false).alreadySo("already closed"))
        assertTrue(Command.Port(open = false).alreadySo("ALREADY_CLOSED"))
        assertEquals(false, Command.Port(open = false).alreadySo("cable connected"))
        assertEquals(false, Command.Port(open = false).alreadySo("already open"))
        assertTrue(Command.Port(open = true).alreadySo("already open"))
        assertTrue(Command.ChargeLimit(80).alreadySo("already_set"))
        assertTrue(Command.Charge(start = false).alreadySo("not_charging"))
        assertEquals(false, Command.Charge(start = true).alreadySo("complete"))
        assertTrue(Command.Windows(vent = false).alreadySo("already closed"))
        assertTrue(Command.Climate(on = false).alreadySo("already_off"))
        assertEquals(false, Command.Trunk.alreadySo("already closed"))
    }

    @Test fun batteryTextSwitchesBetweenPercentAndRangeWithFallback() {
        val us = CarState("X", "Car", battery = 72, rangeMiles = 214.6, miles = true)
        assertEquals("72%", us.batteryText(asRange = false))
        assertEquals("215 mi", us.batteryText(asRange = true))

        val metric = us.copy(miles = false)
        assertEquals("72%", metric.batteryText(asRange = false))
        assertEquals("345 km", metric.batteryText(asRange = true))

        val noRange = us.copy(rangeMiles = null)
        assertEquals("72%", noRange.batteryText(asRange = true))
        assertEquals("–", noRange.copy(battery = null).batteryText(asRange = true))
    }
}

class CarVisualTest {
    @Test fun lockedFoldsBothMirrorsAndUnlockedUnfoldsBoth() {
        val locked = visibleCarLayers(CarVisualSpec(locked = true))
        assertTrue("mirror_left_folded" in locked)
        assertTrue("mirror_right_folded" in locked)
        assertTrue("mirror_left_unfolded" !in locked)
        assertTrue("mirror_right_unfolded" !in locked)

        val unlocked = visibleCarLayers(CarVisualSpec(locked = false))
        assertTrue("mirror_left_unfolded" in unlocked)
        assertTrue("mirror_right_unfolded" in unlocked)
        assertTrue("mirror_left_folded" !in unlocked)
        assertTrue("mirror_right_folded" !in unlocked)
    }

    @Test fun openDoorsWindowsTrunksAndChargePortToggleMatchingLayers() {
        val openAll = visibleCarLayers(
            CarVisualSpec(
                locked = false,
                frontLeftDoorOpen = true,
                frontLeftWindowOpen = true,
                rearLeftDoorOpen = false,
                rearLeftWindowOpen = true,
                frunkOpen = true,
                trunkOpen = true,
                chargePortOpen = true,
                charging = true,
                climateOn = true,
                sentryOn = true,
                headlightsOn = true,
            ),
        )
        assertTrue("door_fl_open" in openAll)
        assertTrue("door_fl_open_win_open" in openAll)
        assertTrue("mirror_left_unfolded" !in openAll) // mirror moves with the open front-left door
        assertTrue("door_rl_closed" in openAll)
        assertTrue("win_rl_open" in openAll)
        assertTrue("frunk_open" in openAll)
        assertTrue("trunk_open" in openAll)
        assertTrue("charge_port_open" in openAll)
        assertTrue("charging_cable" in openAll)
        assertTrue("climate_on" in openAll)
        assertTrue("sentry_on" in openAll)
        assertTrue("headlights_on" in openAll)
    }
}

class QuickControlsTest {
    @Test fun parseFallsBackAndDeduplicatesToFourSlots() {
        assertEquals(QuickControl.DEFAULT, QuickControl.parse(null))
        assertEquals(QuickControl.DEFAULT, QuickControl.parse(""))
        assertEquals(
            listOf(QuickControl.FRUNK, QuickControl.SENTRY, QuickControl.LOCK, QuickControl.CLIMATE),
            QuickControl.parse("FRUNK,UNKNOWN,SENTRY,FRUNK"),
        )
        assertEquals(
            listOf(QuickControl.DEFROST, QuickControl.WINDOWS, QuickControl.FLASH, QuickControl.HONK),
            QuickControl.parse(QuickControl.serialize(listOf(QuickControl.DEFROST, QuickControl.WINDOWS, QuickControl.FLASH, QuickControl.HONK))),
        )
    }

    @Test fun replaceAndSwapNeverDuplicateSlots() {
        val start = QuickControl.DEFAULT // LOCK, CLIMATE, PORT, TRUNK
        assertEquals(
            listOf(QuickControl.LOCK, QuickControl.CLIMATE, QuickControl.FRUNK, QuickControl.TRUNK),
            QuickControl.replace(start, 2, QuickControl.FRUNK),
        )
        // Placing an already-active control into another slot swaps the two slots.
        assertEquals(
            listOf(QuickControl.PORT, QuickControl.CLIMATE, QuickControl.LOCK, QuickControl.TRUNK),
            QuickControl.replace(start, 2, QuickControl.LOCK),
        )
        assertEquals(
            listOf(QuickControl.TRUNK, QuickControl.CLIMATE, QuickControl.PORT, QuickControl.LOCK),
            QuickControl.swap(start, 0, 3),
        )
    }

    @Test fun quickControlsMapCommandsSafetyAndGuards() {
        val lockedUnplugged = CarState("V", "Car", locked = true, charging = Charging.DISCONNECTED, frunkOpen = false)
        assertEquals(Command.Unlock, QuickControl.LOCK.command(lockedUnplugged))
        assertEquals(Command.Lock, QuickControl.LOCK.command(CarState("V", "Car", locked = null)))
        assertEquals("Not plugged in", QuickControl.CHARGE.blocked(lockedUnplugged))
        assertNull(QuickControl.CHARGE.blocked(lockedUnplugged.copy(charging = Charging.STOPPED)))
        assertTrue(QuickControl.FRUNK.confirm() != null)
        assertTrue(QuickControl.START.confirm() != null)
        assertNull(QuickControl.TRUNK.confirm())
        assertNull(QuickControl.TRUNK.blocked(lockedUnplugged))
        assertEquals("Trunk is opening", QuickControl.TRUNK.blocked(lockedUnplugged.copy(trunkOpen = true, trunkMotion = TrunkMotion.OPENING)))
        assertEquals("Trunk is closing", QuickControl.TRUNK.blocked(lockedUnplugged.copy(trunkOpen = true, trunkMotion = TrunkMotion.CLOSING)))
        assertTrue(QuickControl.TRUNK.active(lockedUnplugged.copy(trunkOpen = false, trunkMotion = TrunkMotion.OPENING)))
        assertEquals("Frunk is already open", QuickControl.FRUNK.blocked(lockedUnplugged.copy(frunkOpen = true)))
        assertEquals("Car is in service", QuickControl.LOCK.blocked(lockedUnplugged.copy(inService = true)))
        assertEquals("Car is in service mode", QuickControl.LOCK.blocked(lockedUnplugged.copy(serviceMode = true)))
    }
}
