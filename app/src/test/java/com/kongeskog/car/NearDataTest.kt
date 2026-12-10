package com.kongeskog.car

import com.tesla.generated.carserver.common.Common
import com.tesla.generated.carserver.vehicle.Vehicle
import com.tesla.generated.vcsec.Vcsec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val VIN = "5YJ3E1EA0MF000000"
private val void = Common.Void.getDefaultInstance()

class NearDataTest {
    private fun awake() = Vehicle.VehicleData.newBuilder()
        .setChargeState(
            Vehicle.ChargeState.newBuilder().setBatteryLevel(72).setBatteryRange(201.25f).setChargeLimitSoc(80)
                .setChargingState(Vehicle.ChargeState.ChargingState.newBuilder().setCharging(void))
                .setMinutesToFullCharge(45).setChargeCurrentRequest(32).setChargeCurrentRequestMax(48),
        )
        .setClimateState(
            Vehicle.ClimateState.newBuilder().setIsClimateOn(true).setInsideTempCelsius(21.5f).setDriverTempSetting(20.5f)
                .setClimateKeeperMode(Vehicle.ClimateState.ClimateKeeperMode.newBuilder().setDog(void))
                .setCabinOverheatProtection(Vehicle.ClimateState.CabinOverheatProtection_E.CabinOverheatProtectionFanOnly)
                .setSeatHeaterLeft(3).setSeatHeaterRearLeft(1).setSeatHeaterRearRight(0),
        )
        .setClosuresState(
            Vehicle.ClosuresState.newBuilder().setDoorOpenDriverFront(true).setDoorOpenTrunkRear(false).setLocked(false)
                .setWindowOpenDriverFront(false).setSentryModeState(Vehicle.ClosuresState.SentryModeState.newBuilder().setArmed(void)),
        )
        .setLocationState(Vehicle.LocationState.newBuilder().setLatitude(48.8584f).setLongitude(2.2945f).setGpsAsOf(1_700_000_000))
        .setDriveState(Vehicle.DriveState.newBuilder().setOdometerInHundredthsOfAMile(1234567))
        .setTirePressureState(Vehicle.TirePressureState.newBuilder().setTpmsPressureFl(2.9f).setTpmsSoftWarningRr(true))
        .setMediaState(Vehicle.MediaState.newBuilder().setNowPlayingTitle("Song").setAudioVolume(4f).setMediaPlaybackStatus(Common.MediaPlaybackStatus.Playing))
        .build()

    private fun status(locked: Boolean, asleep: Boolean) = Vcsec.VehicleStatus.newBuilder()
        .setVehicleLockState(if (locked) Vcsec.VehicleLockState_E.VEHICLELOCKSTATE_LOCKED else Vcsec.VehicleLockState_E.VEHICLELOCKSTATE_UNLOCKED)
        .setVehicleSleepStatus(if (asleep) Vcsec.VehicleSleepStatus_E.VEHICLE_SLEEP_STATUS_ASLEEP else Vcsec.VehicleSleepStatus_E.VEHICLE_SLEEP_STATUS_AWAKE)
        .setClosureStatuses(Vcsec.ClosureStatuses.newBuilder().setRearTrunk(Vcsec.ClosureState_E.CLOSURESTATE_OPEN))
        .build()

    /** A Bluetooth reading goes through the same parser as one from Tesla and comes out as the same car. */
    @Test fun aBluetoothReadingParsesLikeTeslas() {
        val car = parseState(nearJson(VIN, null, awake(), null))
        assertEquals(VIN, car.vin)
        assertEquals(72, car.battery)
        assertEquals(201.25, car.rangeMiles!!, 0.0)
        assertEquals(Charging.CHARGING, car.charging)
        assertEquals(80, car.chargeLimit)
        assertEquals(45, car.minutesToFull)
        assertEquals(32, car.amps)
        assertEquals(true, car.climateOn)
        assertEquals(21.5, car.insideC!!, 0.0)
        assertEquals(20.5, car.setC!!, 0.0)
        assertEquals(Keeper.DOG, car.keeper)
        assertEquals(Overheat.FAN, car.overheat)
        // Rear heaters show because the car mentioned them.
        assertEquals(mapOf(Seat.FRONT_LEFT to 3, Seat.REAR_LEFT to 1, Seat.REAR_RIGHT to 0), car.seats)
        assertEquals(listOf("Driver door"), car.doorsOpen)
        assertEquals(false, car.trunkOpen)
        assertEquals(false, car.locked)
        assertEquals(false, car.windowsOpen)
        assertEquals(true, car.sentry)
        assertEquals(12345.67, car.odometerMiles!!, 0.0)
        assertEquals(2.9, car.tiresBar[0]!!, 0.0)
        assertTrue(car.tireWarning)
        assertEquals("Song", car.mediaTitle)
        assertEquals(true, car.mediaPlaying)
        assertEquals(4, car.volume)
        // Floats must not pick up noise on the way: this is what the map link is made from.
        assertEquals(48.8584, car.position!!.latitude, 0.0)
        assertEquals(2.2945, car.position!!.longitude, 0.0)
        assertEquals(1_700_000_000L, car.position!!.at)
    }

    /** A sleeping car gives only its locks and doors; everything else stays as last seen. */
    @Test fun aSleepingCarKeepsTheLastReading() {
        val earlier = nearJson(VIN, null, awake(), null)
        val car = parseState(nearJson(VIN, status(locked = true, asleep = true), null, earlier))
        assertEquals(72, car.battery)
        assertEquals(true, car.locked)
        assertEquals(true, car.trunkOpen)
        assertEquals(emptyList<String>(), car.doorsOpen)
        // The earlier reading itself is not written on.
        assertEquals(false, parseState(earlier).locked)
    }

    @Test fun anotherCarsReadingIsNotCarriedOver() {
        val earlier = nearJson("5YJ3E1EA0MF999999", null, awake(), null)
        val car = parseState(nearJson(VIN, status(locked = true, asleep = true), null, earlier))
        assertNull(car.battery)
        assertEquals(true, car.locked)
    }

    @Test fun unknownClosureStatesDoNotMarkClosuresOpen() {
        val earlier = nearJson(
            VIN, null,
            Vehicle.VehicleData.newBuilder()
                .setChargeState(Vehicle.ChargeState.newBuilder().setChargePortDoorOpen(false))
                .build(),
            null,
        )
        val statusWithUnknown = Vcsec.VehicleStatus.newBuilder()
            .setVehicleLockState(Vcsec.VehicleLockState_E.VEHICLELOCKSTATE_LOCKED)
            .setClosureStatuses(
                Vcsec.ClosureStatuses.newBuilder()
                    .setChargePort(Vcsec.ClosureState_E.CLOSURESTATE_UNKNOWN)
                    .setFrontDriverDoor(Vcsec.ClosureState_E.CLOSURESTATE_UNKNOWN)
                    .setRearTrunk(Vcsec.ClosureState_E.CLOSURESTATE_FAILED_UNLATCH),
            )
            .build()
        val asleepCar = parseState(nearJson(VIN, statusWithUnknown, null, earlier))
        assertEquals(false, asleepCar.portOpen)
        assertEquals(emptyList<String>(), asleepCar.doorsOpen)
        assertEquals(false, asleepCar.trunkOpen)

        // Awake reading with explicit chargeState.chargePortDoorOpen=false is never overwritten by VCSEC status.
        val awakeData = Vehicle.VehicleData.newBuilder()
            .setChargeState(Vehicle.ChargeState.newBuilder().setChargePortDoorOpen(false))
            .build()
        val awakeStatus = Vcsec.VehicleStatus.newBuilder()
            .setClosureStatuses(Vcsec.ClosureStatuses.newBuilder().setChargePort(Vcsec.ClosureState_E.CLOSURESTATE_OPEN))
            .build()
        val awakeCar = parseState(nearJson(VIN, awakeStatus, awakeData, earlier))
        assertEquals(false, awakeCar.portOpen)
    }

    @Test fun trunkOpeningAndClosingStatesTrackMotionAndClearWhenSettled() {
        fun trunkStatus(s: Vcsec.ClosureState_E) = Vcsec.VehicleStatus.newBuilder()
            .setVehicleLockState(Vcsec.VehicleLockState_E.VEHICLELOCKSTATE_UNLOCKED)
            .setClosureStatuses(Vcsec.ClosureStatuses.newBuilder().setRearTrunk(s))
            .build()

        val openingJson = nearJson(VIN, trunkStatus(Vcsec.ClosureState_E.CLOSURESTATE_OPENING), null, null)
        val opening = parseState(openingJson)
        assertEquals(true, opening.trunkOpen)
        assertEquals(TrunkMotion.OPENING, opening.trunkMotion)
        assertEquals(listOf("Trunk opening"), opening.notices())

        val openJson = nearJson(VIN, trunkStatus(Vcsec.ClosureState_E.CLOSURESTATE_OPEN), null, openingJson)
        val open = parseState(openJson)
        assertEquals(true, open.trunkOpen)
        assertEquals(TrunkMotion.NONE, open.trunkMotion)
        assertEquals(listOf("Trunk open"), open.notices())

        val closingJson = nearJson(VIN, trunkStatus(Vcsec.ClosureState_E.CLOSURESTATE_CLOSING), null, openJson)
        val closing = parseState(closingJson)
        assertEquals(true, closing.trunkOpen)
        assertEquals(TrunkMotion.CLOSING, closing.trunkMotion)
        assertEquals(listOf("Trunk closing"), closing.notices())

        // Paused mid-way from the car dashboard reports AJAR, which clears motion so the user can still act.
        val ajarJson = nearJson(VIN, trunkStatus(Vcsec.ClosureState_E.CLOSURESTATE_AJAR), null, closingJson)
        val ajar = parseState(ajarJson)
        assertEquals(true, ajar.trunkOpen)
        assertEquals(TrunkMotion.NONE, ajar.trunkMotion)

        val closedJson = nearJson(VIN, trunkStatus(Vcsec.ClosureState_E.CLOSURESTATE_CLOSED), null, closingJson)
        val closed = parseState(closedJson)
        assertEquals(false, closed.trunkOpen)
        assertEquals(TrunkMotion.NONE, closed.trunkMotion)

        // A reading without VCSEC status clears any stale trunk motion from an earlier snapshot.
        val withoutStatus = parseState(nearJson(VIN, null, awake(), closingJson))
        assertEquals(TrunkMotion.NONE, withoutStatus.trunkMotion)
    }

    @Test fun windowOpenStatesParseAndClearFromClosuresState() {
        val openData = Vehicle.VehicleData.newBuilder()
            .setClosuresState(
                Vehicle.ClosuresState.newBuilder()
                    .setWindowOpenDriverFront(true)
                    .setWindowOpenPassengerFront(false)
                    .setWindowOpenDriverRear(true)
                    .setWindowOpenPassengerRear(false),
            )
            .build()
        val openJson = nearJson(VIN, null, openData, null)
        val openCar = parseState(openJson)
        assertEquals(true, openCar.windowsOpen)
        assertTrue(openCar.frontLeftWindowOpen)
        assertTrue(openCar.rearLeftWindowOpen)
        assertEquals(false, openCar.frontRightWindowOpen)
        assertEquals(false, openCar.rearRightWindowOpen)
        assertEquals(listOf("Windows open"), openCar.notices())

        val closedData = Vehicle.VehicleData.newBuilder()
            .setClosuresState(
                Vehicle.ClosuresState.newBuilder()
                    .setWindowOpenDriverFront(false)
                    .setWindowOpenPassengerFront(false)
                    .setWindowOpenDriverRear(false)
                    .setWindowOpenPassengerRear(false),
            )
            .build()
        val closedCar = parseState(nearJson(VIN, null, closedData, openJson))
        assertEquals(false, closedCar.windowsOpen)
        assertEquals(false, closedCar.frontLeftWindowOpen)
        assertEquals(false, closedCar.rearLeftWindowOpen)
    }

    @Test fun vinsAreTidiedAndChecked() {
        assertEquals(VIN, tidyVin(" 5yj3e1ea0mf000000 "))
        assertEquals(VIN, tidyVin("5YJ3E1EA-0MF000000"))
        assertNull(tidyVin("5YJ3E1EA0MF00000"))
        assertNull(tidyVin("5YJ3E1EA0MF00000O"))
        assertNull(tidyVin(""))
    }
}
