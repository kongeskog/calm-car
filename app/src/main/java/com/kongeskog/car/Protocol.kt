package com.kongeskog.car

import com.google.protobuf.ByteString
import com.tesla.generated.signatures.Signatures
import com.tesla.generated.universalmessage.UniversalMessage.Destination
import com.tesla.generated.universalmessage.UniversalMessage.Domain
import com.tesla.generated.universalmessage.UniversalMessage.MessageFault_E
import com.tesla.generated.universalmessage.UniversalMessage.OperationStatus_E
import com.tesla.generated.universalmessage.UniversalMessage.RoutableMessage
import com.tesla.generated.universalmessage.UniversalMessage.SessionInfoRequest
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * Tesla's Vehicle Command Protocol, as specified in protocol.md of github.com/teslamotors/vehicle-command and
 * following that repository's Go client where the document is silent. Nothing here touches the network or
 * Android, so the test vectors from the specification run on the JVM.
 */

/** The car rejected the message itself, before looking at the command inside. */
class Fault(val code: MessageFault_E) : Exception(code.name)

/** The reply could not be trusted: a bad tag, a replay, or an answer to a different request. */
class Untrusted(message: String) : Exception(message)

private const val FLAG_ENCRYPT_RESPONSE = 1 shl 1
private val random = SecureRandom()

fun randomBytes(n: Int) = ByteArray(n).also { random.nextBytes(it) }

/** The app's own key pair. Its public half is what gets paired with the car. */
class CommandKey(private val private: ECPrivateKey) {
    /** `0x04 || x || y`, each 32 bytes. */
    val publicBytes: ByteArray = run {
        // The public point is the private scalar times the generator; the JDK only offers that through a
        // key agreement, so it is read back from the PKCS#8 structure when present and computed otherwise.
        encodePoint(publicPoint(private))
    }

    /** The 128-bit session key: `SHA1(ECDH x)[:16]`. */
    fun sharedKey(vehiclePublic: ByteArray): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(private)
        agreement.doPhase(decodePoint(vehiclePublic, private), true)
        return MessageDigest.getInstance("SHA-1").digest(agreement.generateSecret()).copyOf(16)
    }

    companion object {
        /** A new key, as the base64 of its PKCS#8 form, for [parse]. */
        fun generate(): String {
            val pair = java.security.KeyPairGenerator.getInstance("EC").run {
                initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
                generateKeyPair()
            }
            return Base64.getEncoder().encodeToString(pair.private.encoded)
        }

        /** From the base64 body of a PKCS#8 PEM (`openssl genpkey -algorithm EC ...`). */
        fun parse(base64: String): CommandKey {
            val der = Base64.getDecoder().decode(base64.filterNot { it.isWhitespace() })
            return CommandKey(KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der)) as ECPrivateKey)
        }

        private fun fixed(n: BigInteger): ByteArray {
            val raw = n.toByteArray()
            return when {
                raw.size == 32 -> raw
                raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
                else -> ByteArray(32 - raw.size) + raw
            }
        }

        private fun encodePoint(p: ECPoint) = byteArrayOf(4) + fixed(p.affineX) + fixed(p.affineY)

        private fun decodePoint(bytes: ByteArray, like: ECPrivateKey): ECPublicKey {
            require(bytes.size == 65 && bytes[0] == 4.toByte()) { "not an uncompressed P-256 point" }
            val point = ECPoint(BigInteger(1, bytes.copyOfRange(1, 33)), BigInteger(1, bytes.copyOfRange(33, 65)))
            return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, like.params)) as ECPublicKey
        }

        /** Scalar multiplication of the generator by the private key, by double-and-add over the curve's field. */
        private fun publicPoint(key: ECPrivateKey): ECPoint {
            val curve = key.params.curve
            val p = (curve.field as java.security.spec.ECFieldFp).p
            val a = curve.a
            fun add(u: ECPoint?, v: ECPoint?): ECPoint? {
                if (u == null) return v
                if (v == null) return u
                val slope = if (u.affineX == v.affineX) {
                    if ((u.affineY + v.affineY).mod(p).signum() == 0) return null
                    (u.affineX.pow(2) * BigInteger.valueOf(3) + a) * (u.affineY * BigInteger.valueOf(2)).modInverse(p)
                } else {
                    (v.affineY - u.affineY) * (v.affineX - u.affineX).modInverse(p)
                }.mod(p)
                val x = (slope.pow(2) - u.affineX - v.affineX).mod(p)
                return ECPoint(x, (slope * (u.affineX - x) - u.affineY).mod(p))
            }
            var result: ECPoint? = null
            var addend: ECPoint? = key.params.generator
            val d = key.s
            for (i in 0 until d.bitLength()) {
                if (d.testBit(i)) result = add(result, addend)
                addend = add(addend, addend)
            }
            return result!!
        }
    }
}

/** Tag-length-value metadata, fed into a hash as it is added. Tags must come in ascending order. */
private class Metadata(private val sink: (ByteArray) -> Unit) {
    fun add(tag: Signatures.Tag, value: ByteArray) {
        require(value.size <= 255)
        sink(byteArrayOf(tag.number.toByte(), value.size.toByte()))
        sink(value)
    }

    fun add(tag: Signatures.Tag, value: Int) = add(tag, be32(value))

    fun end() = sink(byteArrayOf(Signatures.Tag.TAG_END.number.toByte()))
}

private fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        parts.forEach(::update)
        doFinal()
    }

private fun sha256(build: Metadata.() -> Unit): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    Metadata(digest::update).apply(build).end()
    return digest.digest()
}

/** What is kept between launches for one domain of one car, so most commands need no handshake. */
class SessionState(
    val vehiclePublic: ByteArray,
    val epoch: ByteArray,
    val counter: Int,
    /** The car's clock reading in the last session info, and the local time, in seconds, when that clock read zero. */
    val clockTime: Int,
    val timeZero: Long,
    val detached: Boolean,
)

/** A request ready to send, with what is needed to check its reply. */
class Outgoing(val message: RoutableMessage, val uuid: ByteArray, val requestHash: ByteArray?) {
    /** The return address in the request. Over Bluetooth the car talks unprompted too, and this picks out the answer. */
    val address: ByteArray get() = message.fromDestination.routingAddress.toByteArray()
}

/**
 * An authenticated session with one domain of one car. Not thread safe: use one command at a time.
 * [now] is the local clock in seconds.
 */
class Session(
    private val key: CommandKey,
    private val vin: String,
    val domain: Domain,
    private val now: () -> Long,
    saved: SessionState? = null,
    /**
     * True when talking to the car directly over Bluetooth. Commands are then encrypted whole, as nobody
     * in between needs to read them; through Tesla's servers the command's type has to stay readable.
     */
    private val direct: Boolean = false,
) {
    private var vehiclePublic: ByteArray? = saved?.vehiclePublic
    private var shared: ByteArray? = saved?.let { key.sharedKey(it.vehiclePublic) }
    private var epoch: ByteArray = saved?.epoch ?: ByteArray(0)
    private var counter: Int = saved?.counter ?: 0
    private var clockTime: Int = saved?.clockTime ?: 0
    private var timeZero: Long = saved?.timeZero ?: 0
    private var detached: Boolean = saved?.detached ?: false

    val ready get() = shared != null

    fun export(): SessionState? =
        vehiclePublic?.let { SessionState(it, epoch, counter, clockTime, timeZero, detached) }

    fun forget() {
        vehiclePublic = null
        shared = null
    }

    private fun envelope(): RoutableMessage.Builder = RoutableMessage.newBuilder()
        .setToDestination(Destination.newBuilder().setDomain(domain))
        .setFromDestination(Destination.newBuilder().setRoutingAddress(ByteString.copyFrom(randomBytes(16))))
        .setUuid(ByteString.copyFrom(randomBytes(16)))

    /** The handshake request. Its reply goes to [accept]. */
    fun hello(): Outgoing {
        val m = envelope()
            .setSessionInfoRequest(SessionInfoRequest.newBuilder().setPublicKey(ByteString.copyFrom(key.publicBytes)))
            .build()
        return Outgoing(m, m.uuid.toByteArray(), null)
    }

    private fun sessionInfoTag(shared: ByteArray, challenge: ByteArray?, info: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hmac(shared, "session info".toByteArray()), "HmacSHA256"))
        Metadata(mac::update).apply {
            add(Signatures.Tag.TAG_SIGNATURE_TYPE, byteArrayOf(Signatures.SignatureType.SIGNATURE_TYPE_HMAC_VALUE.toByte()))
            add(Signatures.Tag.TAG_PERSONALIZATION, vin.toByteArray())
            if (challenge != null) add(Signatures.Tag.TAG_CHALLENGE, challenge)
            end()
        }
        return mac.doFinal(info)
    }

    /**
     * Takes session info from a reply to [sent], whether it is the answer to [hello] or came along with a
     * fault. Returns false if the reply carried none. Throws [Untrusted] if it fails authentication.
     */
    fun accept(sent: Outgoing, reply: RoutableMessage): Boolean {
        if (!reply.hasSessionInfo()) return false
        val echoed = reply.requestUuid.toByteArray()
        if (echoed.isNotEmpty() && !echoed.contentEquals(sent.uuid)) throw Untrusted("session info for another request")
        val encoded = reply.sessionInfo.toByteArray()
        val info = Signatures.SessionInfo.parseFrom(encoded)
        if (info.status == Signatures.Session_Info_Status.SESSION_INFO_STATUS_KEY_NOT_ON_WHITELIST) {
            throw Fault(MessageFault_E.MESSAGEFAULT_ERROR_UNKNOWN_KEY_ID)
        }
        val public = info.publicKey.toByteArray()
        val candidate = if (vehiclePublic?.contentEquals(public) == true) shared!! else key.sharedKey(public)
        val tag = reply.signatureData.sessionInfoTag.tag.toByteArray()
        // The challenge is the request's UUID. The security domain may leave it out of its reply, and the
        // reference client then hashes without one, so both forms are accepted.
        val valid = MessageDigest.isEqual(sessionInfoTag(candidate, sent.uuid, encoded), tag) ||
            (echoed.isEmpty() && MessageDigest.isEqual(sessionInfoTag(candidate, null, encoded), tag))
        if (!valid) throw Untrusted("session info tag does not match")

        val sameEpoch = vehiclePublic?.contentEquals(public) == true && epoch.contentEquals(info.epoch.toByteArray())
        // Stale session info for the current epoch must not move the clock or counter backwards.
        if (sameEpoch && Integer.compareUnsigned(info.clockTime, clockTime) < 0) return true
        counter = if (sameEpoch && Integer.compareUnsigned(counter, info.counter) > 0) counter else info.counter
        vehiclePublic = public
        shared = candidate
        epoch = info.epoch.toByteArray()
        clockTime = info.clockTime
        timeZero = now() - Integer.toUnsignedLong(info.clockTime)
        detached = info.flags and (1 shl Signatures.SessionInfoFlags.SESSION_INFO_FLAG_SUPPORTS_DETACHED_ENCRYPTION_VALUE) != 0
        return true
    }

    private fun Metadata.common(type: Int, counter: Int, expiresAt: Int, flags: Int) {
        add(Signatures.Tag.TAG_SIGNATURE_TYPE, byteArrayOf(type.toByte()))
        add(Signatures.Tag.TAG_DOMAIN, byteArrayOf(domain.number.toByte()))
        add(Signatures.Tag.TAG_PERSONALIZATION, vin.toByteArray())
        add(Signatures.Tag.TAG_EPOCH, epoch)
        add(Signatures.Tag.TAG_EXPIRES_AT, expiresAt)
        add(Signatures.Tag.TAG_COUNTER, counter)
        if (flags != 0) add(Signatures.Tag.TAG_FLAGS, flags)
    }

    /**
     * Wraps a command for sending through Fleet API. Where the domain supports it the parameters are
     * encrypted and only the command's type stays readable (Tesla's servers need the type to enforce the
     * login's scopes); otherwise the command is sent readable with an authentication tag.
     * [payload] is an encoded `CarServer.Action` or `VCSEC.UnsignedMessage`.
     */
    fun authorize(payload: ByteArray, lifetimeSeconds: Int, nonce: ByteArray = randomBytes(12)): Outgoing {
        val k = checkNotNull(shared) { "no session" }
        check(counter != -1) { "counter exhausted" }
        counter++
        val expiresAt = (now() + lifetimeSeconds - timeZero).toInt()
        val flags = FLAG_ENCRYPT_RESPONSE
        val identity = Signatures.KeyIdentity.newBuilder().setPublicKey(ByteString.copyFrom(key.publicBytes))
        val signature = Signatures.SignatureData.newBuilder().setSignerIdentity(identity)
        val m = envelope().setFlags(flags)
        val hash: ByteArray

        if (direct) {
            val type = Signatures.SignatureType.SIGNATURE_TYPE_AES_GCM_PERSONALIZED_VALUE
            val sealed = gcm(Cipher.ENCRYPT_MODE, k, nonce, sha256 { common(type, counter, expiresAt, flags) }, payload)
            val tag = sealed.copyOfRange(payload.size, sealed.size)
            m.setProtobufMessageAsBytes(ByteString.copyFrom(sealed, 0, payload.size))
            signature.setAESGCMPersonalizedData(
                Signatures.AES_GCM_Personalized_Signature_Data.newBuilder()
                    .setEpoch(ByteString.copyFrom(epoch)).setNonce(ByteString.copyFrom(nonce)).setCounter(counter)
                    .setExpiresAt(expiresAt).setTag(ByteString.copyFrom(tag)),
            )
            hash = byteArrayOf(type.toByte()) + tag
        } else if (detached) {
            val (prefix, inner) = splitCommand(payload, if (domain == Domain.DOMAIN_INFOTAINMENT) 2 else 1)
            val type = Signatures.SignatureType.SIGNATURE_TYPE_AES_GCM_DETACHED_VALUE
            val aad = sha256 {
                common(type, counter, expiresAt, flags)
                add(Signatures.Tag.TAG_COMMAND_PREFIX, prefix)
            }
            val sealed = gcm(Cipher.ENCRYPT_MODE, k, nonce, aad, inner)
            val tag = sealed.copyOfRange(inner.size, sealed.size)
            m.setProtobufMessageAsBytes(ByteString.copyFrom(sealed, 0, inner.size))
            signature.setAESGCMDetachedData(
                Signatures.AES_GCM_Detached_Signature_Data.newBuilder()
                    .setNonce(ByteString.copyFrom(nonce)).setCounter(counter).setExpiresAt(expiresAt)
                    .setTag(ByteString.copyFrom(tag)).setPrefix(ByteString.copyFrom(prefix)),
            )
            hash = byteArrayOf(type.toByte()) + tag
        } else {
            val type = Signatures.SignatureType.SIGNATURE_TYPE_HMAC_PERSONALIZED_VALUE
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(hmac(k, "authenticated command".toByteArray()), "HmacSHA256"))
            Metadata(mac::update).apply { common(type, counter, expiresAt, flags) }.end()
            val tag = mac.doFinal(payload)
            m.setProtobufMessageAsBytes(ByteString.copyFrom(payload))
            signature.setHMACPersonalizedData(
                Signatures.HMAC_Personalized_Signature_Data.newBuilder()
                    .setEpoch(ByteString.copyFrom(epoch)).setCounter(counter).setExpiresAt(expiresAt)
                    .setTag(ByteString.copyFrom(tag)),
            )
            // The security domain only keeps the first 16 bytes of the tag.
            hash = byteArrayOf(type.toByte()) + if (domain == Domain.DOMAIN_VEHICLE_SECURITY) tag.copyOf(16) else tag
        }
        val built = m.setSignatureData(signature).build()
        return Outgoing(built, built.uuid.toByteArray(), hash)
    }

    /**
     * The command's own reply, decrypted if the car encrypted it. Throws [Fault] when the car reports a
     * protocol error; call [accept] first so a fault's session info is not lost.
     */
    fun open(sent: Outgoing, reply: RoutableMessage): ByteArray {
        val echoed = reply.requestUuid.toByteArray()
        if (echoed.isNotEmpty() && !echoed.contentEquals(sent.uuid)) throw Untrusted("reply to another request")
        val fault = reply.signedMessageStatus.signedMessageFault
        val response = reply.signatureData.takeIf { reply.hasSignatureData() && it.hasAESGCMResponseData() }?.getAESGCMResponseData()
        // The car can also say only "wait", with no fault and nothing inside. That is not an answer to read.
        val wait = reply.signedMessageStatus.operationStatus == OperationStatus_E.OPERATIONSTATUS_WAIT
        if (response == null) {
            if (fault != MessageFault_E.MESSAGEFAULT_ERROR_NONE) throw Fault(fault)
            if (wait) throw Busy()
            return reply.protobufMessageAsBytes.toByteArray()
        }
        val k = checkNotNull(shared) { "no session" }
        val aad = sha256 {
            add(Signatures.Tag.TAG_SIGNATURE_TYPE, byteArrayOf(Signatures.SignatureType.SIGNATURE_TYPE_AES_GCM_RESPONSE_VALUE.toByte()))
            add(Signatures.Tag.TAG_DOMAIN, byteArrayOf(reply.fromDestination.domain.number.toByte()))
            add(Signatures.Tag.TAG_PERSONALIZATION, vin.toByteArray())
            add(Signatures.Tag.TAG_COUNTER, response.counter)
            add(Signatures.Tag.TAG_FLAGS, reply.flags)
            add(Signatures.Tag.TAG_REQUEST_HASH, sent.requestHash ?: ByteArray(0))
            add(Signatures.Tag.TAG_FAULT, reply.signedMessageStatus.signedMessageFaultValue)
        }
        val plain = try {
            gcm(
                Cipher.DECRYPT_MODE, k, response.nonce.toByteArray(), aad,
                reply.protobufMessageAsBytes.toByteArray() + response.tag.toByteArray(),
            )
        } catch (e: java.security.GeneralSecurityException) {
            throw Untrusted("reply does not decrypt")
        }
        if (fault != MessageFault_E.MESSAGEFAULT_ERROR_NONE) throw Fault(fault)
        if (wait) throw Busy()
        return plain
    }

    /**
     * Encrypts [plain] with the session's key the way the car's security system took messages before
     * sessions moved to routable messages. Returns the ciphertext with the 16-byte tag after it.
     */
    fun sealLegacy(nonce: ByteArray, plain: ByteArray): ByteArray =
        gcm(Cipher.ENCRYPT_MODE, checkNotNull(shared) { "no session" }, nonce, ByteArray(0), plain)

    private fun gcm(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray, input: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(aad)
            doFinal(input)
        }
}

/**
 * Splits an encoded command into its readable prefix (the nested field numbers, with the innermost field
 * emptied) and the innermost field's contents. [depth] is how many envelopes there are.
 */
fun splitCommand(command: ByteArray, depth: Int): Pair<ByteArray, ByteArray> {
    var rest = command
    val fields = ArrayList<Int>()
    repeat(depth) {
        var pos = 0
        fun varint(): Long {
            var value = 0L
            var shift = 0
            while (true) {
                val b = rest[pos++].toInt()
                value = value or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return value
                shift += 7
            }
        }
        val tag = varint()
        require(tag and 7 == 2L) { "command is not a nested message" }
        val length = varint().toInt()
        require(pos + length == rest.size) { "command has data outside its innermost envelope" }
        fields += (tag ushr 3).toInt()
        rest = rest.copyOfRange(pos, pos + length)
    }
    var prefix = ByteArray(0)
    for (field in fields.asReversed()) {
        val out = ByteArrayOutputStream()
        fun varint(v: Int) {
            var n = v
            while (n >= 0x80) {
                out.write(n and 0x7f or 0x80)
                n = n ushr 7
            }
            out.write(n)
        }
        varint(field shl 3 or 2)
        varint(prefix.size)
        out.write(prefix)
        prefix = out.toByteArray()
    }
    return prefix to rest
}
