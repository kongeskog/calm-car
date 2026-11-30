package com.kongeskog.car

import com.google.protobuf.ByteString
import com.kongeskog.car.passive.Passive
import com.tesla.generated.universalmessage.UniversalMessage.Destination
import com.tesla.generated.universalmessage.UniversalMessage.Domain
import com.tesla.generated.universalmessage.UniversalMessage.RoutableMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun bytes(hex: String) = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

class PassiveTest {
    /** FromVCSECMessage field 3: a token, level unlock, reason exterior handle pull. Built by hand from the field numbers. */
    private val asked = bytes("1a 0d" + "12 06 0a 04 aabbccdd" + "18 01" + "22 01 05")

    @Test fun theCarsRequestIsRead() {
        val request = readPassive(asked)!!
        assertEquals("aabbccdd", request.sessionInfo.token.toByteArray().hexString())
        assertEquals(Passive.AuthenticationLevel_E.AUTHENTICATION_LEVEL_UNLOCK, request.requestedLevel)
        assertEquals(listOf(Passive.AuthenticationReason_E.AUTHENTICATIONREASON_PASSIVE_UNLOCK_EXTERIOR_HANDLE_PULL), request.reasonsForAuthList)
    }

    @Test fun aRequestInsideARoutableMessageIsReadToo() {
        val routed = RoutableMessage.newBuilder().setFromDestination(Destination.newBuilder().setDomain(Domain.DOMAIN_VEHICLE_SECURITY))
            .setProtobufMessageAsBytes(ByteString.copyFrom(asked)).build().toByteArray()
        assertEquals(Passive.AuthenticationLevel_E.AUTHENTICATION_LEVEL_UNLOCK, readPassive(routed)!!.requestedLevel)
    }

    @Test fun otherThingsTheCarSaysAreNotRequests() {
        // A vehicle status (field 1) and a command status (field 4).
        assertNull(readPassive(bytes("0a 02 10 01")))
        assertNull(readPassive(bytes("22 00")))
    }

    @Test fun onlyAddressedRepliesCountAsAnswers() {
        val reply = RoutableMessage.newBuilder()
            .setToDestination(Destination.newBuilder().setRoutingAddress(ByteString.copyFrom(ByteArray(16) { 1 })))
            .setFromDestination(Destination.newBuilder().setDomain(Domain.DOMAIN_VEHICLE_SECURITY)).build().toByteArray()
        val broadcast = RoutableMessage.newBuilder()
            .setFromDestination(Destination.newBuilder().setDomain(Domain.DOMAIN_VEHICLE_SECURITY)).build().toByteArray()
        assertTrue(isAnswer(reply))
        assertFalse(isAnswer(broadcast))
        assertFalse(isAnswer(asked))
    }

    /** UnsignedMessage field 3, level as asked: never more than the car requested. */
    @Test fun theAnswerGrantsWhatWasAsked() {
        assertEquals("1a020801", passiveAnswer(readPassive(asked)!!).hexString())
    }

    @Test fun theOlderWrappingCarriesTokenCounterAndTag() {
        var nonceSeen = ByteArray(0)
        val sent = legacyReply(readPassive(asked)!!, ByteArray(65) { 4 }, 7, withToken = true) { nonce, plain ->
            nonceSeen = nonce
            plain + ByteArray(16) { 9 }
        }
        val signed = Passive.ToCar.parseFrom(sent).signedMessage
        assertEquals("00000007aabbccdd", nonceSeen.hexString())
        assertEquals("aabbccdd", signed.token.toByteArray().hexString())
        assertEquals("1a020801", signed.protobufMessageAsBytes.toByteArray().hexString())
        assertEquals(16, signed.signature.size())
        assertEquals(4, signed.keyId.size())
        assertEquals(7, signed.counter)
        assertEquals(3, signed.signatureType)
    }

    /** Two messages the car really sent while the phone key was connected. */
    @Test fun theCarsNewsOfItsLocksIsRead() {
        val open = readStatus(bytes("320208003a020802520e0a0c0a0208011801200142020801"))!!
        val car = parseState(nearJson("V", open, null, null))
        assertEquals(false, car.locked)
        assertEquals(listOf("Driver door"), car.doorsOpen)
        val locked = readStatus(bytes("320208003a020802520c0a0a10011801200142020801"))!!
        val after = parseState(nearJson("V", locked, null, nearJson("V", open, null, null)))
        assertEquals(true, after.locked)
        // No doors mentioned means all shut, so the open door from before must not linger.
        assertEquals(emptyList<String>(), after.doorsOpen)
        assertNull(readStatus(asked))
    }
}
