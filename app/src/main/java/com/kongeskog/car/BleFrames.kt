package com.kongeskog.car

import com.google.protobuf.ByteString
import com.tesla.generated.keys.Keys
import com.kongeskog.car.passive.Passive
import com.tesla.generated.universalmessage.UniversalMessage.RoutableMessage
import com.tesla.generated.vcsec.Vcsec
import java.security.MessageDigest

/*
 * The parts of talking to the car over Bluetooth that need no Bluetooth: names, framing, and the request to
 * add a key. From "BLE" in protocol.md of teslamotors/vehicle-command, and that repository's Go client.
 */

/** The name the car advertises: `S`, the first eight bytes of the SHA-1 of its VIN in hex, `C`. */
fun bleName(vin: String): String =
    "S" + MessageDigest.getInstance("SHA-1").digest(vin.toByteArray()).take(8).joinToString("") { "%02x".format(it) } + "C"

/** A message as it goes over the air: its length in two bytes, then the message, cut into [block]-sized writes. */
fun bleChunks(message: ByteArray, block: Int): List<ByteArray> {
    require(message.size <= BleFrames.LARGEST) { "message too long for the car" }
    val framed = byteArrayOf((message.size shr 8).toByte(), message.size.toByte()) + message
    return framed.asList().chunked(block.coerceAtLeast(1)).map { it.toByteArray() }
}

/** Puts incoming pieces back together into whole messages. [now] is a monotonic clock in milliseconds. */
class BleFrames(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private var buffer = ByteArray(0)
    private var last = 0L

    /** Takes one piece as it arrives and returns every message it completes. */
    @Synchronized
    fun take(piece: ByteArray): List<ByteArray> {
        // A long silence means the rest of an unfinished message is never coming.
        val t = now()
        if (buffer.isNotEmpty() && t - last > STALE_MS) buffer = ByteArray(0)
        last = t
        buffer += piece
        val whole = ArrayList<ByteArray>()
        while (buffer.size >= 2) {
            val length = (buffer[0].toInt() and 0xff shl 8) or (buffer[1].toInt() and 0xff)
            if (length > LARGEST) {
                buffer = ByteArray(0)
                break
            }
            if (buffer.size < 2 + length) break
            whole += buffer.copyOfRange(2, 2 + length)
            buffer = buffer.copyOfRange(2 + length, buffer.size)
        }
        return whole
    }

    companion object {
        const val LARGEST = 1024
        const val STALE_MS = 1000L
    }
}

/**
 * Asks the car to add [publicKey] as a driver's phone key. The car acts on it only when a key card is then
 * tapped on the console, which is the proof that whoever asks may have a key. Unlike everything else, this
 * goes to the car bare, not inside a routable message.
 */
fun addKeyRequest(publicKey: ByteArray): ByteArray {
    val operation = Vcsec.WhitelistOperation.newBuilder()
        .setAddKeyToWhitelistAndAddPermissions(
            Vcsec.PermissionChange.newBuilder()
                .setKey(Vcsec.PublicKey.newBuilder().setPublicKeyRaw(ByteString.copyFrom(publicKey)))
                .setKeyRole(Keys.Role.ROLE_DRIVER),
        )
        .setMetadataForKey(Vcsec.KeyMetadata.newBuilder().setKeyFormFactor(Vcsec.KeyFormFactor.KEY_FORM_FACTOR_ANDROID_DEVICE))
    val unsigned = Vcsec.UnsignedMessage.newBuilder().setWhitelistOperation(operation).build()
    return Vcsec.ToVCSECMessage.newBuilder().setSignedMessage(
        Vcsec.SignedMessage.newBuilder().setProtobufMessageAsBytes(unsigned.toByteString())
            .setSignatureType(Vcsec.SignatureType.SIGNATURE_TYPE_PRESENT_KEY),
    ).build().toByteArray()
}

/** What one answer from the car's security system means for a command sent over Bluetooth. */
enum class BleAnswer { DONE, MORE, FAILING, BUSY }

/**
 * The security system may answer a command up to three times. An empty answer is the last one and means
 * done. One that only carries a status means more is coming; an error status is sent for the benefit of
 * older apps and is followed by the real reason, so it means failing but not yet why. Throws [CarError] if
 * the car refused, or sent something unreadable.
 */
fun readBleAnswer(reply: ByteArray): BleAnswer {
    val m = try {
        Vcsec.FromVCSECMessage.parseFrom(reply)
    } catch (e: com.google.protobuf.InvalidProtocolBufferException) {
        throw CarError("The car's reply made no sense. It may still have acted.")
    }
    if (m.hasNominalError()) throw Refused(words(m.nominalError.genericError.name.removePrefix("GENERICERROR_")))
    if (!m.hasCommandStatus()) return BleAnswer.DONE
    return when (m.commandStatus.operationStatus) {
        Vcsec.OperationStatus_E.OPERATIONSTATUS_WAIT -> BleAnswer.BUSY
        Vcsec.OperationStatus_E.OPERATIONSTATUS_ERROR -> BleAnswer.FAILING
        else -> BleAnswer.MORE
    }
}

/*
 * Unlock on approach. None of this is in Tesla's published protocol: the messages are in passive.proto,
 * with where they come from. The answer goes back like any command: inside the session, encrypted, in a
 * routable message. That was found by trying it against a car.
 */

/**
 * Parses [frame] as an answer to something the app asked: a routable message addressed back to a request.
 * Returns null for everything else (unprompted car broadcasts and passive auth requests).
 */
fun parseAnswer(frame: ByteArray): RoutableMessage? {
    val m = runCatching { RoutableMessage.parseFrom(frame) }.getOrNull() ?: return null
    return if (m.hasFromDestination() && !m.toDestination.routingAddress.isEmpty) m else null
}

/**
 * Whether [frame] is an answer to something the app asked: a routable message addressed back to a request.
 * Everything else is the car talking unprompted, which is how it asks a phone key to prove it is there.
 */
fun isAnswer(frame: ByteArray): Boolean = parseAnswer(frame) != null

/** The car's request for the phone key to authenticate, if [frame] is one, bare or inside a routable message. */
fun readPassive(frame: ByteArray): Passive.AuthenticationRequest? {
    fun from(bytes: ByteArray) = runCatching { Passive.FromCar.parseFrom(bytes) }.getOrNull()
        ?.takeIf { it.hasAuthenticationRequest() }?.authenticationRequest
    from(frame)?.let { return it }
    val routed = runCatching { RoutableMessage.parseFrom(frame) }.getOrNull() ?: return null
    if (routed.protobufMessageAsBytes.isEmpty) return null
    return from(routed.protobufMessageAsBytes.toByteArray())
}

/**
 * The car's own news of its locks and doors, if [frame] is that. A connected phone key is told whenever
 * they change, either in a routable message addressed to nobody in particular or bare.
 */
fun readStatus(frame: ByteArray): Vcsec.VehicleStatus? {
    val routed = runCatching { RoutableMessage.parseFrom(frame) }.getOrNull()
    if (routed != null && routed.hasFromDestination() && !routed.protobufMessageAsBytes.isEmpty) {
        return runCatching { Vcsec.FromVCSECMessage.parseFrom(routed.protobufMessageAsBytes) }.getOrNull()
            ?.takeIf { it.hasVehicleStatus() }?.vehicleStatus
    }
    return runCatching { Vcsec.FromVCSECMessage.parseFrom(frame) }.getOrNull()
        ?.takeIf { it.hasVehicleStatus() }?.vehicleStatus
}

/** Parses an unprompted `FromCar` message whether sent bare or inside a [RoutableMessage]. */
private fun readFromCar(frame: ByteArray): Passive.FromCar? {
    val routed = runCatching { RoutableMessage.parseFrom(frame) }.getOrNull()
    if (routed != null && routed.hasFromDestination() && !routed.protobufMessageAsBytes.isEmpty) {
        return runCatching { Passive.FromCar.parseFrom(routed.protobufMessageAsBytes) }.getOrNull()
    }
    return runCatching { Passive.FromCar.parseFrom(frame) }.getOrNull()
}

/** Non-zero request code when the car asks for the phone's OS / model info for RSSI calibration, or null. */
fun readDeviceInfoRequest(frame: ByteArray): Int? =
    readFromCar(frame)?.appDeviceInfoRequest?.takeIf { it != 0 }

/** Diagnostic handle-pulled-without-auth alert sent by VCSEC when a pull failed proximity/auth, or null. */
fun readHandleAlert(frame: ByteArray): Passive.AlertHandlePulledWithoutAuth? =
    readFromCar(frame)?.takeIf { it.hasAlert() && it.alert.hasAlertHandlePulledWithoutAuth() }
        ?.alert?.alertHandlePulledWithoutAuth

/** Formats a VCSEC handle-pulled-without-auth alert concisely for `approach.log`. */
fun formatHandleAlert(alert: Passive.AlertHandlePulledWithoutAuth): String {
    val parts = mutableListOf("${alert.timeSinceAlertSetMs}ms ago", "conns=${alert.connectionCount}")
    if (alert.authRequested) parts += "authReq"
    alert.deviceSpecificPayloadList.firstOrNull()?.let { d ->
        fun rssi(label: String, v: Int): String? = if (v in -120..-1) "$label=$v" else null
        val readings = listOfNotNull(
            rssi("L", d.rssiLeft),
            rssi("R", d.rssiRight),
            rssi("Rear", d.rssiRear),
            rssi("C", d.rssiCenter),
        )
        if (d.authenticationLevel != Passive.AuthenticationLevel_E.AUTHENTICATION_LEVEL_NONE) {
            parts += "auth=${d.authenticationLevel.name.removePrefix("AUTHENTICATION_LEVEL_").lowercase()}"
        }
        parts += "present=${d.present}"
        if (readings.isNotEmpty()) parts += readings.joinToString(" ")
    }
    return "handle pulled without auth (${parts.joinToString(", ")})"
}

private fun parseVersionTriplet(raw: String): Triple<Int, Int, Int>? {
    val nums = Regex("\\d+").findAll(raw).mapNotNull { it.value.toIntOrNull() }.take(3).toList()
    if (nums.isEmpty()) return null
    return Triple(nums.getOrElse(0) { 0 }, nums.getOrElse(1) { 0 }, nums.getOrElse(2) { 0 })
}

/**
 * Encodes the phone's device info (`UnsignedMessage.appDeviceInfo`, field 40) so VCSEC knows this is an
 * Android device without UWB and applies its Android RSSI calibration rather than falling back to UNKNOWN.
 */
fun appDeviceInfoAnswer(model: String, osVersion: String = "", appVersion: String = ""): ByteArray {
    val hash = MessageDigest.getInstance("SHA-256").digest(model.toByteArray(Charsets.UTF_8))
    val info = Passive.AppDeviceInfo.newBuilder()
        .setHardwareModelSha256(ByteString.copyFrom(hash))
        .setOs(Passive.AppOperatingSystem.APP_OS_ANDROID)
        .setUWBAvailable(Passive.UWBAvailability.UWB_AVAILABILITY_UNAVAILABLE_UNSUPPORTED_DEVICE)
    val osTriplet = parseVersionTriplet(osVersion)
    val appTriplet = parseVersionTriplet(appVersion)
    if (osTriplet != null || appTriplet != null) {
        val ver = Passive.PhoneVersionInfo.newBuilder()
        osTriplet?.let { (maj, min, pat) ->
            ver.setOsVersionMajor(maj).setOsVersionMinor(min).setOsVersionPatch(pat)
        }
        appTriplet?.let { (maj, min, pat) ->
            ver.setAppVersionMajor(maj).setAppVersionMinor(min).setAppVersionPatch(pat)
        }
        info.setPhoneVersion(ver)
    }
    return Passive.Unsigned.newBuilder().setAppDeviceInfo(info).build().toByteArray()
}

/**
 * What the phone says back. Yes, to the level the car asked for and no further; or, with [still], no,
 * because the phone has not moved, which is a refusal the car's own protocol provides for.
 */
fun passiveAnswer(request: Passive.AuthenticationRequest, still: Boolean = false): ByteArray {
    val answer = Passive.AuthenticationResponse.newBuilder()
    if (still) answer.setAuthenticationRejection(Passive.AuthenticationRejection_E.AUTHENTICATIONREJECTION_DEVICE_STATIONARY)
    else answer.setAuthenticationLevel(request.requestedLevel)
    return Passive.Unsigned.newBuilder().setAuthenticationResponse(answer).build().toByteArray()
}

fun ByteArray.hexString() = joinToString("") { "%02x".format(it) }
