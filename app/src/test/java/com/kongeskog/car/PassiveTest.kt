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
        assertTrue(parseAnswer(reply)!!.toDestination.routingAddress.toByteArray().contentEquals(ByteArray(16) { 1 }))
        assertFalse(isAnswer(broadcast))
        assertNull(parseAnswer(broadcast))
        assertFalse(isAnswer(asked))
        assertNull(parseAnswer(asked))
    }

    /** UnsignedMessage field 3, level as asked: never more than the car requested. */
    @Test fun theAnswerGrantsWhatWasAsked() {
        assertEquals("1a020801", passiveAnswer(readPassive(asked)!!).hexString())
    }

    /** Field 3 of the response is the reason for saying no; 1 is "device stationary". No level is granted. */
    @Test fun aStillPhoneRefuses() {
        assertEquals("1a021801", passiveAnswer(readPassive(asked)!!, still = true).hexString())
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

        // Bare (non-routed) FromVCSECMessage.vehicleStatus captured from the car on approach.
        val bare = readStatus(bytes("0a180a0c08031003180320032803300310011802200142020801"))!!
        val bareCar = parseState(nearJson("V", bare, null, null))
        assertEquals(true, bareCar.locked)
        assertEquals(emptyList<String>(), bareCar.doorsOpen)
    }

    /** Real AppDeviceInfoRequest and AlertHandlePulledWithoutAuth frames captured from the car. */
    @Test fun deviceInfoRequestsAndHandleAlertsAreParsed() {
        assertEquals(1, readDeviceInfoRequest(bytes("320208003a0208025203e00201")))
        assertEquals(2, readDeviceInfoRequest(bytes("320208003a0208025203e00202")))
        assertNull(readDeviceInfoRequest(asked))

        val encoded = appDeviceInfoAnswer("Kompakt", osVersion = "12", appVersion = "1.6.0")
        val decoded = Passive.Unsigned.parseFrom(encoded)
        assertTrue(decoded.hasAppDeviceInfo())
        assertEquals(32, decoded.appDeviceInfo.hardwareModelSha256.size())
        assertEquals(Passive.AppOperatingSystem.APP_OS_ANDROID, decoded.appDeviceInfo.os)
        assertEquals(Passive.UWBAvailability.UWB_AVAILABILITY_UNAVAILABLE_UNSUPPORTED_DEVICE, decoded.appDeviceInfo.uwbAvailable)
        assertTrue(decoded.appDeviceInfo.hasPhoneVersion())
        assertEquals(12, decoded.appDeviceInfo.phoneVersion.osVersionMajor)
        assertEquals(0, decoded.appDeviceInfo.phoneVersion.osVersionMinor)
        assertEquals(1, decoded.appDeviceInfo.phoneVersion.appVersionMajor)
        assertEquals(6, decoded.appDeviceInfo.phoneVersion.appVersionMinor)
        assertEquals(0, decoded.appDeviceInfo.phoneVersion.appVersionPatch)

        val alert = readHandleAlert(
            bytes("320208003a020802521aea02170a15088b081801320e080a20810128a101309701388f01"),
        )!!
        assertEquals(1035, alert.timeSinceAlertSetMs)
        assertEquals(1, alert.connectionCount)
        assertFalse(alert.authRequested)
        val dev = alert.deviceSpecificPayloadList.single()
        assertEquals(10, dev.keyChannel)
        assertFalse(dev.present)
        assertEquals(-65, dev.rssiLeft)
        assertEquals(-81, dev.rssiRight)
        assertEquals(-76, dev.rssiRear)
        assertEquals(-72, dev.rssiCenter)
        assertEquals(
            "handle pulled without auth (1035ms ago, conns=1, present=false, L=-65 R=-81 Rear=-76 C=-72)",
            formatHandleAlert(alert),
        )

        // Sentinel RSSI values (127 = N/A) are omitted from the formatted summary.
        val sparse = readHandleAlert(
            bytes("320208003a020802521aea02170a1508940c1801320e080920fe0128fe0130fe01389101"),
        )!!
        assertEquals(1556, sparse.timeSinceAlertSetMs)
        assertEquals(
            "handle pulled without auth (1556ms ago, conns=1, present=false, C=-73)",
            formatHandleAlert(sparse),
        )
    }
}
