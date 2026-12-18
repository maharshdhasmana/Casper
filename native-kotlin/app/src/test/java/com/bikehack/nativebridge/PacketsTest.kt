package com.bikehack.nativebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class PacketsTest {
  @Test
  fun navPacketSetsMeterFlagWhenUnderOneKilometerAndBlinksUnderHundredMeters() {
    val packet = Packets.nav(
      maneuver = Packets.TURN_RIGHT,
      instruction = "Turn right onto MG Rd",
      nextDistanceMeters = 80,
      routeDistanceMeters = 2450,
      etaHour12 = 1,
      etaMinutes = 15,
      etaIsPm = true,
    )

    assertEquals(48, packet.size)
    // bit0=1 (active), bit4=1 (meters), bit7=1 (PM) => 0x91
    assertEquals(0x91.toByte(), packet[0])
    // TURN_RIGHT (74) + 32 blink = 106
    assertEquals((Packets.TURN_RIGHT + 32).toByte(), packet[1])
    // 80m => decimal=0, whole=80
    assertEquals(0, packet[2].toInt() and 0xff)
    assertEquals(0, packet[3].toInt() and 0xff)
    assertEquals(80, packet[4].toInt() and 0xff)
    assertEquals(0, packet[5].toInt() and 0xff)
    // ETA 1:15 PM
    assertEquals(15.toByte(), packet[6])
    assertEquals(1.toByte(), packet[7])
    // 2450m => 2.45 km => route meterFlag=0, | 0x04 => 0x04
    assertEquals(45, packet[8].toInt() and 0xff)
    assertEquals(2, packet[10].toInt() and 0xff)
    assertEquals(0x04.toByte(), packet[12])
    assertChecksumValid(packet)
  }

  @Test
  fun navPacketClearsMeterFlagWhenKilometersAndEncodesRoundaboutExit() {
    val packet = Packets.nav(
      maneuver = Packets.TURN_ROUNDABOUT_LEFT,
      instruction = "Take the 3rd exit",
      nextDistanceMeters = 1996,
      routeDistanceMeters = 850,
      etaHour12 = 9,
      etaMinutes = 5,
      etaIsPm = false,
      roundaboutExit = 3,
    )

    // bit0=1, bit4=0 (km), bit7=0 (AM) => 0x01
    assertEquals(0x01.toByte(), packet[0])
    // >= 100m => not blinking
    assertEquals(Packets.TURN_ROUNDABOUT_LEFT.toByte(), packet[1])
    // 1996m rounds up cleanly to 2.00 km (whole=2, decimal=0)
    assertEquals(0, packet[2].toInt() and 0xff)
    assertEquals(2, packet[4].toInt() and 0xff)
    // Roundabout exit 3 in upper nibble + hour 9 in lower nibble => 0x39
    assertEquals(0x39.toByte(), packet[7])
    // Route distance < 1km => meterFlag=1 | 0x04 => 0x05
    assertEquals(0x05.toByte(), packet[12])
    assertChecksumValid(packet)
  }

  @Test
  fun navPacketTruncatesLongInstructionWithTrailingDot() {
    val packet = Packets.nav(
      maneuver = Packets.TURN_STRAIGHT,
      instruction = "Continue straight onto Mahatma Gandhi Ring Road Extension",
      nextDistanceMeters = 300,
    )
    val len = packet[14].toInt() and 0xff
    val text = String(packet, 15, len, StandardCharsets.UTF_8)
    assertEquals(32, len)
    assertTrue(text.endsWith("."))
    assertChecksumValid(packet)
  }

  @Test
  fun navStopReturns48ZeroBytes() {
    val stop = Packets.navStop()
    assertEquals(48, stop.size)
    assertTrue(stop.all { it == 0.toByte() })
  }

  private fun assertChecksumValid(packet: ByteArray) {
    var sum = 0
    for (i in 0 until 47) {
      sum = (sum + (packet[i].toInt() and 0xff)) and 0xff
    }
    assertEquals(sum.toByte(), packet[47])
  }
}
