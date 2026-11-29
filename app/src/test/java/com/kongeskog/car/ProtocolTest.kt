package com.kongeskog.car

import com.google.protobuf.ByteString
import com.tesla.generated.carserver.server.CarServer
import com.tesla.generated.signatures.Signatures
import com.tesla.generated.universalmessage.UniversalMessage.Destination
import com.tesla.generated.universalmessage.UniversalMessage.Domain
import com.tesla.generated.universalmessage.UniversalMessage.MessageFault_E
import com.tesla.generated.universalmessage.UniversalMessage.OperationStatus_E
import com.tesla.generated.universalmessage.UniversalMessage.MessageStatus
import com.tesla.generated.universalmessage.UniversalMessage.RoutableMessage
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

/** The test vectors published in Tesla's protocol.md, plus a stand-in car built from the same document. */
class ProtocolTest {
    // The published test client key (SEC1), rewrapped as PKCS#8.
    private val clientKey = CommandKey.parse(
        "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgJTjNwpqXwZwemaY31s9PjJcMEYtW7eHmMj5tFixLMNuhRANCAASytrxowtoGZc5laBVZSZbGI5Tt2L6pBf54GnVP5qhFpxQzCQLyJekmnUZuBbNJmB/anYXMI8b7REqnO2KRBdxu",
    )
    private val clientPublic =
        "04b2b6bc68c2da0665ce656815594996c62394edd8bea905fe781a754fe6a845a714330902f225e9269d466e05b349981fda9d85cc23c6fb444aa73b629105dc6e"
    private val vehiclePublic =
        "04c7a1f47138486aa4729971494878d33b1a24e39571f748a6e16c5955b3d877d3a6aaa0e955166474af5d32c410f439a2234137ad1bb085fd4e8813c958f11d97"
    private val k = hex("1b2fce19967b79db696f909cff89ea9a")
    private val vin = "5YJ30123456789ABC"
    private val sessionInfo = hex(
        "0806124104c7a1f47138486aa4729971494878d33b1a24e39571f748a6e16c5955b3d877d3a6aaa0e955166474af5d32c410f439a2234137ad1bb085fd4e8813c958f11d971a104c463f9cc0d3d26906e982ed224adde6255a0a0000",
    )
    private val helloUuid = hex("1588d5a30eabc6f8fc9a951b11f6fd11")
    private val helloTag = hex("996c1fe38331be138f8039c194b14db2198846ed7d8251e6749284d7b32ea002")
    private val hvacOn = hex("120452020801")

    private fun hello(tag: ByteArray = helloTag, info: ByteArray = sessionInfo) = RoutableMessage.newBuilder()
        .setFromDestination(Destination.newBuilder().setDomain(Domain.DOMAIN_INFOTAINMENT))
        .setSessionInfo(ByteString.copyFrom(info))
        .setRequestUuid(ByteString.copyFrom(helloUuid))
        .setSignatureData(
            Signatures.SignatureData.newBuilder()
                .setSessionInfoTag(Signatures.HMAC_Signature_Data.newBuilder().setTag(ByteString.copyFrom(tag))),
        ).build()

    private fun sentHello() = Outgoing(RoutableMessage.getDefaultInstance(), helloUuid, null)

    /** A session after the documented handshake, with the local clock at [now]. */
    private fun session(now: () -> Long = { 1000 }, domain: Domain = Domain.DOMAIN_INFOTAINMENT, info: ByteArray = sessionInfo): Session {
        val s = Session(clientKey, vin, domain, now)
        val tag = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(hex("fceb679ee7bca756fcd441bf238bf2f338629b41d9eb9c67be1b32c9672ce300"), "HmacSHA256"))
            update(hex("000106021135594a333031323334353637383941424306101588d5a30eabc6f8fc9a951b11f6fd11ff"))
            doFinal(info)
        }
        assertTrue(s.accept(sentHello(), hello(tag, info)))
        return s
    }

    @Test fun publicKeyIsDerivedFromThePrivateKey() = assertEquals(clientPublic, clientKey.publicBytes.hex())

    @Test fun sharedKeyMatchesTheSpecification() = assertArrayEquals(k, clientKey.sharedKey(hex(vehiclePublic)))

    @Test fun commandEncodingMatchesTheSpecification() {
        val action = CarServer.Action.newBuilder().setVehicleAction(
            CarServer.VehicleAction.newBuilder().setHvacAutoAction(CarServer.HvacAutoAction.newBuilder().setPowerOn(true)),
        ).build()
        assertArrayEquals(hvacOn, action.toByteArray())
    }

    @Test fun commandSplitsIntoPrefixAndParameters() {
        val (prefix, inner) = splitCommand(hvacOn, 2)
        assertEquals("12025200", prefix.hex())
        assertEquals("0801", inner.hex())
        // A command with no parameters, and one with a three-byte field number.
        val port = CarServer.Action.newBuilder().setVehicleAction(
            CarServer.VehicleAction.newBuilder().setChargePortDoorOpen(CarServer.ChargePortDoorOpen.getDefaultInstance()),
        ).build().toByteArray()
        val (portPrefix, portInner) = splitCommand(port, 2)
        assertArrayEquals(port, portPrefix)
        assertEquals(0, portInner.size)
    }

    @Test fun handshakeAcceptsTheDocumentedReply() {
        val s = Session(clientKey, vin, Domain.DOMAIN_INFOTAINMENT, { 5000 })
        assertFalse(s.ready)
        assertTrue(s.accept(sentHello(), hello()))
        val state = s.export()!!
        assertEquals(6, state.counter)
        assertEquals("4c463f9cc0d3d26906e982ed224adde6", state.epoch.hex())
        assertEquals(5000L - 2650, state.timeZero)
        assertFalse(state.detached)
    }

    @Test fun handshakeRejectsAForgedTag() {
        val s = Session(clientKey, vin, Domain.DOMAIN_INFOTAINMENT, { 5000 })
        assertThrows(Untrusted::class.java) { s.accept(sentHello(), hello(tag = ByteArray(32))) }
        assertFalse(s.ready)
    }

    @Test fun handshakeRejectsAReplyToAnotherRequest() {
        val s = Session(clientKey, vin, Domain.DOMAIN_INFOTAINMENT, { 5000 })
        assertThrows(Untrusted::class.java) { s.accept(Outgoing(RoutableMessage.getDefaultInstance(), ByteArray(16), null), hello()) }
    }

    @Test fun staleSessionInfoDoesNotRollBack() {
        val s = Session(clientKey, vin, Domain.DOMAIN_INFOTAINMENT, { 5000 })
        s.accept(sentHello(), hello())
        s.authorize(hvacOn, 5)
        s.authorize(hvacOn, 5)
        s.accept(sentHello(), hello()) // the same info again: counter 6, but two commands have gone out
        assertEquals(8, s.export()!!.counter)
    }

    /** Plain authenticated mode, checked the way the car would: recompute the tag from the documented metadata. */
    @Test fun hmacCommandCarriesTheDocumentedMetadata() {
        // Local time 1000 when the car's clock read 2650; the command lives 5 seconds, so it expires at 2655.
        val out = session().authorize(hvacOn, 5)
        val m = out.message
        assertEquals(2, m.flags)
        assertArrayEquals(hvacOn, m.protobufMessageAsBytes.toByteArray())
        assertEquals(clientPublic, m.signatureData.signerIdentity.publicKey.toByteArray().hex())
        val data = m.signatureData.getHMACPersonalizedData()
        assertEquals(7, data.counter)
        assertEquals(2655, data.expiresAt)
        // The specification's metadata string for these values, with the signature type swapped to HMAC (08).
        val metadata = hex(
            "000108010103021135594a333031323334353637383941424303104c463f9cc0d3d26906e982ed224adde6040400000a5f050400000007070400000002ff",
        )
        val key = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(k, "HmacSHA256"))
            doFinal("authenticated command".toByteArray())
        }
        val expected = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            update(metadata)
            doFinal(hvacOn)
        }
        assertArrayEquals(expected, data.tag.toByteArray())
        assertArrayEquals(byteArrayOf(8) + expected, out.requestHash)
    }

    @Test fun securityDomainTruncatesTheRequestHash() {
        val out = session(domain = Domain.DOMAIN_VEHICLE_SECURITY).authorize(hex("1001"), 5)
        assertEquals(17, out.requestHash!!.size)
    }

    private fun detachedInfo() =
        Signatures.SessionInfo.parseFrom(sessionInfo).toBuilder().setFlags(1).build().toByteArray()

    private fun gcm(mode: Int, nonce: ByteArray, aad: ByteArray, input: ByteArray) =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, SecretKeySpec(k, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(aad)
            doFinal(input)
        }

    @Test fun detachedCommandDecryptsWithTheDocumentedMetadata() {
        val out = session(info = detachedInfo()).authorize(hvacOn, 5)
        val data = out.message.signatureData.getAESGCMDetachedData()
        assertEquals("12025200", data.prefix.toByteArray().hex())
        assertEquals(7, data.counter)
        assertEquals(2655, data.expiresAt)
        // Signature type 0a, then the documented fields, then the prefix under tag 0a.
        val metadata = hex(
            "00010a010103021135594a333031323334353637383941424303104c463f9cc0d3d26906e982ed224adde6040400000a5f050400000007070400000002" +
                "0a0412025200" + "ff",
        )
        val aad = MessageDigest.getInstance("SHA-256").digest(metadata)
        val plain = gcm(
            Cipher.DECRYPT_MODE, data.nonce.toByteArray(), aad,
            out.message.protobufMessageAsBytes.toByteArray() + data.tag.toByteArray(),
        )
        assertEquals("0801", plain.hex())
        assertArrayEquals(byteArrayOf(10) + data.tag.toByteArray(), out.requestHash)
    }

    /** An encrypted reply as the car builds it, from the response metadata table in the specification. */
    private fun encryptedReply(out: Outgoing, plain: ByteArray, fault: MessageFault_E = MessageFault_E.MESSAGEFAULT_ERROR_NONE): RoutableMessage {
        val nonce = hex("000102030405060708090a0b")
        val hash = out.requestHash!!
        val metadata = hex("000109" + "010103" + "0211") + vin.toByteArray() +
            hex("050400000001" + "070400000000" + "08") + byteArrayOf(hash.size.toByte()) + hash +
            hex("0904000000") + byteArrayOf(fault.number.toByte()) + hex("ff")
        val sealed = gcm(Cipher.ENCRYPT_MODE, nonce, MessageDigest.getInstance("SHA-256").digest(metadata), plain)
        return RoutableMessage.newBuilder()
            .setFromDestination(Destination.newBuilder().setDomain(Domain.DOMAIN_INFOTAINMENT))
            .setProtobufMessageAsBytes(ByteString.copyFrom(sealed, 0, plain.size))
            .setRequestUuid(ByteString.copyFrom(out.uuid))
            .setSignedMessageStatus(MessageStatus.newBuilder().setSignedMessageFault(fault))
            .setSignatureData(
                Signatures.SignatureData.newBuilder().setAESGCMResponseData(
                    Signatures.AES_GCM_Response_Signature_Data.newBuilder().setNonce(ByteString.copyFrom(nonce))
                        .setCounter(1).setTag(ByteString.copyFrom(sealed, plain.size, 16)),
                ),
            ).build()
    }

    @Test fun encryptedReplyIsOpened() {
        val s = session(info = detachedInfo())
        val out = s.authorize(hvacOn, 5)
        assertEquals("0a00", s.open(out, encryptedReply(out, hex("0a00"))).hex())
    }

    @Test fun replyToAnotherCommandIsRejected() {
        val s = session(info = detachedInfo())
        val first = s.authorize(hvacOn, 5)
        val second = s.authorize(hvacOn, 5)
        val reply = encryptedReply(first, hex("0a00")).toBuilder().setRequestUuid(ByteString.copyFrom(second.uuid)).build()
        assertThrows(Untrusted::class.java) { s.open(second, reply) }
    }

    @Test fun faultIsReported() {
        val s = session()
        val out = s.authorize(hvacOn, 5)
        val reply = RoutableMessage.newBuilder()
            .setSignedMessageStatus(MessageStatus.newBuilder().setSignedMessageFault(MessageFault_E.MESSAGEFAULT_ERROR_INCORRECT_EPOCH))
            .build()
        assertEquals(MessageFault_E.MESSAGEFAULT_ERROR_INCORRECT_EPOCH, assertThrows(Fault::class.java) { s.open(out, reply) }.code)
    }

    /** The worked example in the specification, nonce included, so the ciphertext and tag must match exactly. */
    @Test fun bluetoothCommandMatchesTheSpecificationsExample() {
        val s = Session(clientKey, vin, Domain.DOMAIN_INFOTAINMENT, { 1000 }, direct = true)
        assertTrue(s.accept(sentHello(), hello()))
        val out = s.authorize(hvacOn, 5, nonce = hex("dbf79447fa156674dae1caed"))
        val data = out.message.signatureData.getAESGCMPersonalizedData()
        assertEquals("38038e8c0f2e", out.message.protobufMessageAsBytes.toByteArray().hex())
        assertEquals("c228e0ff64991481db3a7bbc133696c5", data.tag.toByteArray().hex())
        assertEquals(7, data.counter)
        assertEquals(2655, data.expiresAt)
        assertEquals("4c463f9cc0d3d26906e982ed224adde6", data.epoch.toByteArray().hex())
        assertEquals(2, out.message.flags)
        assertEquals(16, out.address.size)
        assertArrayEquals(byteArrayOf(5) + data.tag.toByteArray(), out.requestHash)
    }

    @Test fun aGeneratedKeyWorksLikeAnyOther() {
        val made = CommandKey.parse(CommandKey.generate())
        assertEquals(65, made.publicBytes.size)
        assertEquals(4, made.publicBytes[0].toInt())
        // Both sides of an exchange must arrive at the same key.
        assertArrayEquals(made.sharedKey(clientKey.publicBytes), clientKey.sharedKey(made.publicBytes))
    }

    /** "Wait" with no fault and nothing inside must not read as an empty, successful answer. */
    @Test fun aBareWaitIsNotAnAnswer() {
        val s = session()
        val out = s.authorize(hvacOn, 5)
        val reply = RoutableMessage.newBuilder().setSignedMessageStatus(
            MessageStatus.newBuilder().setOperationStatus(OperationStatus_E.OPERATIONSTATUS_WAIT),
        ).build()
        assertThrows(Busy::class.java) { s.open(out, reply) }
    }

    @Test fun savedSessionResumes() {
        val saved = session().export()!!
        val out = Session(clientKey, vin, Domain.DOMAIN_INFOTAINMENT, { 1010 }, saved).authorize(hvacOn, 5)
        assertEquals(7, out.message.signatureData.getHMACPersonalizedData().counter)
        assertEquals(2665, out.message.signatureData.getHMACPersonalizedData().expiresAt)
    }
}
