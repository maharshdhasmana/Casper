package com.bikehack.nativebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class GoogleMapsNavParserTest {
  private fun fixedClock(hour24: Int = 10, minute: Int = 20): () -> Calendar = {
    Calendar.getInstance().apply {
      set(Calendar.HOUR_OF_DAY, hour24)
      set(Calendar.MINUTE, minute)
      set(Calendar.SECOND, 0)
    }
  }

  @Test
  fun streetNameContainingLeftOrRightDoesNotOverrideTurnIcon() {
    val parser = GoogleMapsNavParser(fixedClock())
    val payload = parser.parse(
      titleRaw = "450 m",
      bodyRaw = "Continue straight onto Left Bank Rd",
      subRaw = "12 min · 3.4 km · 10:32 AM",
    )
    assertNotNull(payload)
    assertEquals(Packets.TURN_STRAIGHT, payload!!.maneuver)
    assertEquals(450, payload.nextDistanceMeters)
    assertEquals(3400, payload.remainingDistanceMeters)
    assertEquals(10, payload.etaHour12)
    assertEquals(32, payload.etaMinutes)
    assertEquals(false, payload.etaIsPm)
  }

  @Test
  fun parsesRoundaboutAndExitNumber() {
    val parser = GoogleMapsNavParser(fixedClock())
    val payload = parser.parse(
      titleRaw = "180 m",
      bodyRaw = "At the roundabout, take the 2nd exit onto Outer Ring Rd",
      subRaw = "8 min · 2.1 km",
    )
    assertNotNull(payload)
    assertEquals(Packets.TURN_ROUNDABOUT_LEFT, payload!!.maneuver)
    assertEquals(2, payload.roundaboutExit)
    assertEquals(180, payload.nextDistanceMeters)
    assertEquals(2100, payload.remainingDistanceMeters)
    assertEquals(10, payload.etaHour12)
    assertEquals(28, payload.etaMinutes)
  }

  @Test
  fun parsesSharpSlightForkRampUturnAndArrival() {
    val parser = GoogleMapsNavParser(fixedClock())
    assertEquals(Packets.TURN_SLIGHT_LEFT, parser.parse("300 m", "Slight left toward Wright St")!!.maneuver)
    assertEquals(Packets.TURN_SHARP_RIGHT, parser.parse("120 m", "Sharp right onto 5th Ave")!!.maneuver)
    assertEquals(Packets.TURN_FORK_LEFT, parser.parse("500 m", "Keep at the fork left")!!.maneuver)
    assertEquals(Packets.TURN_RAMP_RIGHT, parser.parse("600 m", "Take the exit right onto NH44")!!.maneuver)
    assertEquals(Packets.TURN_U_TURN_LEFT, parser.parse("90 m", "Make a U-turn")!!.maneuver)
    assertEquals(Packets.TURN_DESTINATION_REACHED, parser.parse("0 m", "You have arrived at your destination")!!.maneuver)
  }

  @Test
  fun ignoresReroutingAndDoesNotConfuseMetersWithMinutes() {
    val parser = GoogleMapsNavParser(fixedClock(13, 10))
    assertNull(parser.parse("Rerouting...", ""))
    val payload = parser.parse("250 m", "Turn left onto MG Rd")
    assertNotNull(payload)
    assertEquals(Packets.TURN_LEFT, payload!!.maneuver)
    assertEquals(250, payload.nextDistanceMeters)
    // Fallback clock 13:10 -> 1:10 PM (not +250 minutes!)
    assertEquals(1, payload.etaHour12)
    assertEquals(10, payload.etaMinutes)
    assertTrue(payload.etaIsPm)
  }

  @Test
  fun distanceJumpIsNotFrozenAcrossUpdates() {
    val parser = GoogleMapsNavParser(fixedClock())
    val close = parser.parse("30 m", "Turn right onto Main Rd")!!
    assertEquals(30, close.nextDistanceMeters)
    val nextTurn = parser.parse("900 m", "Turn right onto Main Rd")!!
    assertEquals(900, nextTurn.nextDistanceMeters)
  }
}
