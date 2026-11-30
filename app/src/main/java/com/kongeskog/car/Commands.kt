package com.kongeskog.car

import com.tesla.generated.carserver.common.Common
import com.tesla.generated.carserver.server.CarServer
import com.tesla.generated.carserver.vehicle.Vehicle
import com.tesla.generated.universalmessage.UniversalMessage.Domain
import com.tesla.generated.vcsec.Vcsec

/** A command as the car wants it: which of its systems handles it, and the encoded message. */
class Encoded(val domain: Domain, val payload: ByteArray)

private fun action(build: CarServer.VehicleAction.Builder.() -> Unit) = Encoded(
    Domain.DOMAIN_INFOTAINMENT,
    CarServer.Action.newBuilder().setVehicleAction(CarServer.VehicleAction.newBuilder().apply(build)).build().toByteArray(),
)

private fun remote(a: Vcsec.RKEAction_E) =
    Encoded(Domain.DOMAIN_VEHICLE_SECURITY, Vcsec.UnsignedMessage.newBuilder().setRKEAction(a).build().toByteArray())

private val void = Common.Void.getDefaultInstance()

private fun closure(build: Vcsec.ClosureMoveRequest.Builder.() -> Unit) = Encoded(
    Domain.DOMAIN_VEHICLE_SECURITY,
    Vcsec.UnsignedMessage.newBuilder().setClosureMoveRequest(Vcsec.ClosureMoveRequest.newBuilder().apply(build)).build().toByteArray(),
)

private val MOVE = Vcsec.ClosureMoveType_E.CLOSURE_MOVE_TYPE_MOVE

/** The same messages Tesla's own client builds; see pkg/vehicle in teslamotors/vehicle-command. */
fun Command.encode(): Encoded = when (this) {
    Command.Lock -> remote(Vcsec.RKEAction_E.RKE_ACTION_LOCK)
    Command.Unlock -> remote(Vcsec.RKEAction_E.RKE_ACTION_UNLOCK)
    Command.Start -> remote(Vcsec.RKEAction_E.RKE_ACTION_REMOTE_DRIVE)
    Command.Trunk -> closure { setRearTrunk(MOVE) }
    Command.Frunk -> closure { setFrontTrunk(MOVE) }
    is Command.Climate -> action { setHvacAutoAction(CarServer.HvacAutoAction.newBuilder().setPowerOn(on)) }
    is Command.Temperature -> action {
        setHvacTemperatureAdjustmentAction(
            CarServer.HvacTemperatureAdjustmentAction.newBuilder()
                .setDriverTempCelsius(celsius.toFloat()).setPassengerTempCelsius(celsius.toFloat())
                .setLevel(CarServer.HvacTemperatureAdjustmentAction.Temperature.newBuilder().setTEMPMAX(void)),
        )
    }
    is Command.Defrost -> action {
        setHvacSetPreconditioningMaxAction(CarServer.HvacSetPreconditioningMaxAction.newBuilder().setOn(on))
    }
    is Command.SeatHeat -> action {
        val one = CarServer.HvacSeatHeaterActions.HvacSeatHeaterAction.newBuilder()
        when (level) {
            0 -> one.setSEATHEATEROFF(void)
            1 -> one.setSEATHEATERLOW(void)
            2 -> one.setSEATHEATERMED(void)
            else -> one.setSEATHEATERHIGH(void)
        }
        when (seat) {
            Seat.FRONT_LEFT -> one.setCARSEATFRONTLEFT(void)
            Seat.FRONT_RIGHT -> one.setCARSEATFRONTRIGHT(void)
            Seat.REAR_LEFT -> one.setCARSEATREARLEFT(void)
            Seat.REAR_MIDDLE -> one.setCARSEATREARCENTER(void)
            Seat.REAR_RIGHT -> one.setCARSEATREARRIGHT(void)
        }
        setHvacSeatHeaterActions(CarServer.HvacSeatHeaterActions.newBuilder().addHvacSeatHeaterAction(one))
    }
    is Command.WheelHeat -> action {
        setHvacSteeringWheelHeaterAction(CarServer.HvacSteeringWheelHeaterAction.newBuilder().setPowerOn(on))
    }
    is Command.Keep -> action {
        val wanted = when (mode) {
            Keeper.OFF -> CarServer.HvacClimateKeeperAction.ClimateKeeperAction_E.ClimateKeeperAction_Off
            Keeper.KEEP -> CarServer.HvacClimateKeeperAction.ClimateKeeperAction_E.ClimateKeeperAction_On
            Keeper.DOG -> CarServer.HvacClimateKeeperAction.ClimateKeeperAction_E.ClimateKeeperAction_Dog
            Keeper.CAMP -> CarServer.HvacClimateKeeperAction.ClimateKeeperAction_E.ClimateKeeperAction_Camp
        }
        setHvacClimateKeeperAction(CarServer.HvacClimateKeeperAction.newBuilder().setClimateKeeperAction(wanted))
    }
    is Command.OverheatProtection -> action {
        setSetCabinOverheatProtectionAction(
            CarServer.SetCabinOverheatProtectionAction.newBuilder().setOn(mode != Overheat.OFF).setFanOnly(mode == Overheat.FAN),
        )
    }
    is Command.OverheatFrom -> action {
        val level = when (at) {
            OverheatAt.LOW -> Vehicle.ClimateState.CopActivationTemp.CopActivationTempLow
            OverheatAt.MEDIUM -> Vehicle.ClimateState.CopActivationTemp.CopActivationTempMedium
            OverheatAt.HIGH -> Vehicle.ClimateState.CopActivationTemp.CopActivationTempHigh
        }
        setSetCopTempAction(CarServer.SetCopTempAction.newBuilder().setCopActivationTemp(level))
    }
    Command.MediaToggle -> action { setMediaPlayAction(CarServer.MediaPlayAction.getDefaultInstance()) }
    Command.MediaNext -> action { setMediaNextTrack(CarServer.MediaNextTrack.getDefaultInstance()) }
    Command.MediaPrevious -> action { setMediaPreviousTrack(CarServer.MediaPreviousTrack.getDefaultInstance()) }
    is Command.Volume -> action {
        setMediaUpdateVolume(CarServer.MediaUpdateVolume.newBuilder().setVolumeAbsoluteFloat(level.toFloat()))
    }
    is Command.Charge -> action {
        val wanted = CarServer.ChargingStartStopAction.newBuilder()
        setChargingStartStopAction(if (start) wanted.setStart(void) else wanted.setStop(void))
    }
    is Command.ChargeLimit -> action { setChargingSetLimitAction(CarServer.ChargingSetLimitAction.newBuilder().setPercent(percent)) }
    is Command.Amps -> action { setSetChargingAmpsAction(CarServer.SetChargingAmpsAction.newBuilder().setChargingAmps(amps)) }
    is Command.Port -> action {
        if (open) setChargePortDoorOpen(CarServer.ChargePortDoorOpen.getDefaultInstance())
        else setChargePortDoorClose(CarServer.ChargePortDoorClose.getDefaultInstance())
    }
    is Command.Windows -> action {
        val wanted = CarServer.VehicleControlWindowAction.newBuilder()
        setVehicleControlWindowAction(if (vent) wanted.setVent(void) else wanted.setClose(void))
    }
    is Command.Sentry -> action {
        setVehicleControlSetSentryModeAction(CarServer.VehicleControlSetSentryModeAction.newBuilder().setOn(on))
    }
    Command.Flash -> action { setVehicleControlFlashLightsAction(CarServer.VehicleControlFlashLightsAction.getDefaultInstance()) }
    Command.Honk -> action { setVehicleControlHonkHornAction(CarServer.VehicleControlHonkHornAction.getDefaultInstance()) }
    is Command.Plan -> action {
        // Tesla ties a schedule to a place, so that it only applies where the car is parked when it is set.
        when (kind) {
            Timed.WARM -> setAddPreconditionScheduleAction(
                Common.PreconditionSchedule.newBuilder().setId(schedule.id).setName(SCHEDULE_NAME).setDaysOfWeek(schedule.days)
                    .setPreconditionTime(schedule.minutes).setEnabled(schedule.enabled)
                    .setLatitude(latitude.toFloat()).setLongitude(longitude.toFloat()),
            )
            Timed.CHARGE -> setAddChargeScheduleAction(
                Common.ChargeSchedule.newBuilder().setId(schedule.id).setName(SCHEDULE_NAME).setDaysOfWeek(schedule.days)
                    .setStartEnabled(true).setStartTime(schedule.minutes).setEnabled(schedule.enabled)
                    .setLatitude(latitude.toFloat()).setLongitude(longitude.toFloat()),
            )
        }
    }
    Command.InstallUpdate -> action {
        setVehicleControlScheduleSoftwareUpdateAction(CarServer.VehicleControlScheduleSoftwareUpdateAction.getDefaultInstance())
    }
}

/** What the app's schedules are called in the car's own list. */
private const val SCHEDULE_NAME = "Car app"

/** The car answered a command itself and refused it, with [reason] as it gave it. */
class Refused(val reason: String) : CarError("The car refused: ${reason.ifBlank { "no reason given" }}")

/**
 * Whether the car's refusal [reason] means it is already in the state [this] asked for — for example
 * `"already closed"` on a stale reading after the charge port shut itself before sleep.
 */
fun Command.alreadySo(reason: String): Boolean {
    val r = reason.trim().lowercase().replace('_', ' ')
    return when (this) {
        is Command.Port -> if (open) r == "already open" else r == "already closed"
        is Command.Charge -> if (start) r == "already started" || r == "charging" else r == "not charging" || r == "already stopped"
        is Command.ChargeLimit -> r == "already set"
        is Command.Climate -> if (on) r == "already on" else r == "already off"
        is Command.Defrost -> if (on) r == "already on" else r == "already off"
        is Command.Sentry -> if (on) r == "already on" else r == "already off"
        is Command.Windows -> if (vent) r == "already open" || r == "already vented" else r == "already closed"
        Command.Lock -> r == "already locked"
        Command.Unlock -> r == "already unlocked"
        else -> false
    }
}

/** Checks the car's own answer to a command. An empty answer means it was done. */
fun checkReply(domain: Domain, reply: ByteArray) {
    if (domain == Domain.DOMAIN_VEHICLE_SECURITY) {
        val m = Vcsec.FromVCSECMessage.parseFrom(reply)
        if (m.hasNominalError()) throw Refused(words(m.nominalError.genericError.name.removePrefix("GENERICERROR_")))
        if (m.hasCommandStatus()) when (m.commandStatus.operationStatus) {
            Vcsec.OperationStatus_E.OPERATIONSTATUS_WAIT -> throw Busy()
            Vcsec.OperationStatus_E.OPERATIONSTATUS_ERROR -> throw CarError("The car could not do that")
            else -> {}
        }
    } else {
        val status = CarServer.Response.parseFrom(reply).actionStatus
        if (status.result == CarServer.OperationStatus_E.OPERATIONSTATUS_ERROR) {
            throw Refused(status.resultReason.plainText)
        }
    }
}

/** The car is in the middle of something else; the command can be sent again shortly. */
class Busy : Exception("The car is busy")

/** `ALREADY_ON` to "already on". */
fun words(constant: String) = constant.lowercase().replace('_', ' ')
