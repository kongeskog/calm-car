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

/** Puts incoming pieces back together into whole messages. [now] is a clock in milliseconds. */
class BleFrames(private val now: () -> Long = System::currentTimeMillis) {
    private var buffer = ByteArray(0)
    private var last = 0L

    /** Takes one piece as it arrives and returns every message it completes. */
    fun take(piece: ByteArray): List<ByteArray> {
        // A long silence means the rest of an unfinished message is never coming.
        if (now() - last > STALE_MS) buffer = ByteArray(0)
        last = now()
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
    if (m.hasNominalError()) throw CarError("The car refused: ${words(m.nominalError.genericError.name.removePrefix("GENERICERROR_"))}")
    if (!m.hasCommandStatus()) return BleAnswer.DONE
    return when (m.commandStatus.operationStatus) {
        Vcsec.OperationStatus_E.OPERATIONSTATUS_WAIT -> BleAnswer.BUSY
        Vcsec.OperationStatus_E.OPERATIONSTATUS_ERROR -> BleAnswer.FAILING
        else -> BleAnswer.MORE
    }
}

/*
 * Unlock on approach. None of this is in Tesla's published protocol: the messages are in passive.proto,
 * with where they come from, and how the answer has to be wrapped is not written down anywhere. So there
 * are several ways of answering here, to be tried against the car.
 */

/**
 * Whether [frame] is an answer to something the app asked: a routable message addressed back to a request.
 * Everything else is the car talking unprompted, which is how it asks a phone key to prove it is there.
 */
fun isAnswer(frame: ByteArray): Boolean {
    val m = runCatching { RoutableMessage.parseFrom(frame) }.getOrNull() ?: return false
    return m.hasFromDestination() && !m.toDestination.routingAddress.isEmpty
}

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
 * they change, in a routable message addressed to nobody in particular.
 */
fun readStatus(frame: ByteArray): Vcsec.VehicleStatus? {
    val routed = runCatching { RoutableMessage.parseFrom(frame) }.getOrNull() ?: return null
    if (!routed.hasFromDestination() || routed.protobufMessageAsBytes.isEmpty) return null
    return runCatching { Vcsec.FromVCSECMessage.parseFrom(routed.protobufMessageAsBytes) }.getOrNull()
        ?.takeIf { it.hasVehicleStatus() }?.vehicleStatus
}

/** The ways of answering the car that are worth trying. [label] is for the page that chooses between them. */
enum class Reply(val label: String) {
    /** Like any command: inside the session, encrypted, in a routable message. */
    SESSION("Session"),

    /** The older wrapping, with the car's token passed back and the counter as the nonce. */
    LEGACY("Legacy"),

    /** The older wrapping, with the counter and the car's token together as the nonce. */
    LEGACY_TOKEN("Legacy+token"),

    /** Record what the car says and answer nothing. */
    LISTEN("Listen only"),
}

/** What the phone says back: yes, to the level the car asked for and no further. */
fun passiveAnswer(request: Passive.AuthenticationRequest): ByteArray = Passive.Unsigned.newBuilder()
    .setAuthenticationResponse(Passive.AuthenticationResponse.newBuilder().setAuthenticationLevel(request.requestedLevel))
    .build().toByteArray()

/** [passiveAnswer] in the older wrapping. [seal] encrypts with the session key and returns ciphertext then tag. */
fun legacyReply(
    request: Passive.AuthenticationRequest, publicKey: ByteArray, counter: Int, withToken: Boolean,
    seal: (nonce: ByteArray, plain: ByteArray) -> ByteArray,
): ByteArray {
    val plain = passiveAnswer(request)
    val token = request.sessionInfo.token
    val count = byteArrayOf((counter ushr 24).toByte(), (counter ushr 16).toByte(), (counter ushr 8).toByte(), counter.toByte())
    val sealed = seal(if (withToken) count + token.toByteArray() else count, plain)
    val signed = Passive.LegacySigned.newBuilder()
        .setToken(token)
        .setProtobufMessageAsBytes(ByteString.copyFrom(sealed, 0, plain.size))
        .setSignatureType(3) // SIGNATURE_TYPE_AES_GCM_TOKEN
        .setSignature(ByteString.copyFrom(sealed, plain.size, sealed.size - plain.size))
        .setKeyId(ByteString.copyFrom(MessageDigest.getInstance("SHA-1").digest(publicKey), 0, 4))
        .setCounter(counter)
    return Passive.ToCar.newBuilder().setSignedMessage(signed).build().toByteArray()
}

fun ByteArray.hexString() = joinToString("") { "%02x".format(it) }
