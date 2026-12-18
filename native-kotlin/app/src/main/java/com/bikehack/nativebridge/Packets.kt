package com.bikehack.nativebridge

import java.nio.charset.StandardCharsets
import java.util.Calendar
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object BleIds {
  const val SERVICE = "0010676e-6972-6565-6e69-676e4543544f"
  const val TBT_INFO = "0110676e-6972-6565-6e69-676e4543544f"
  const val PHONE_STATUS = "0210676e-6972-6565-6e69-676e4543544f"
  const val MISSED_CALL = "0310676e-6972-6565-6e69-676e4543544f"
  const val ALERTS = "0410676e-6972-6565-6e69-676e4543544f"
  const val MEDIA_INFO = "0610676e-6972-6565-6e69-676e4543544f"
  const val CONTROL = "0a10676e-6972-6565-6e69-676e4543544f"
}

object Packets {
  const val ALERT_SMS = 1
  const val ALERT_APP = 2
  const val CALL_NONE = 0
  const val CALL_INCOMING = 1
  const val CALL_OUTGOING = 2
  const val CALL_ACTIVE = 3
  const val PLAY_NONE = 0
  const val PLAY_PAUSED = 1
  const val PLAYING = 2

  const val TURN_WRONG_WAY = 66
  const val TURN_SLIGHT_LEFT = 67
  const val TURN_SLIGHT_RIGHT = 68
  const val TURN_SHARP_LEFT = 69
  const val TURN_SHARP_RIGHT = 70
  const val TURN_STRAIGHT = 71
  const val TURN_DESTINATION_REACHED = 72
  const val TURN_LEFT = 73
  const val TURN_RIGHT = 74
  const val TURN_RAMP_LEFT = 75
  const val TURN_RAMP_RIGHT = 76
  const val TURN_ROUNDABOUT_LEFT = 78
  const val TURN_U_TURN_LEFT = 79
  const val TURN_U_TURN_RIGHT = 80
  const val TURN_FORK_LEFT = 81
  const val TURN_FORK_RIGHT = 82
  const val TURN_ROUNDABOUT_RIGHT = 85
  const val TURN_MERGE = 86
  const val TURN_KEEP_RIGHT = 88
  const val TURN_FERRY = 89
  const val TURN_KEEP_LEFT = 90

  fun phoneStatus(
    callState: Int = CALL_NONE,
    signalStrength: Int = 0,
    batteryLevel: Int = 0,
    currentVolume: Int = 5,
    headsetConnected: Boolean = false,
    callerName: String = "",
    heartbeat: Int = 0,
  ): ByteArray {
    val packet = ByteArray(55)
    packet[0] = (0xc0 or ((if (headsetConnected) 1 else 0) shl 4) or (currentVolume and 0x0f)).toByte()
    packet[1] = ((callState and 0x07) or ((batteryLevel and 0x07) shl 3)).toByte()
    packet[2] = signalStrength.coerceIn(0, 4).toByte()
    packet[3] = if (callState == CALL_ACTIVE) 1 else 0
    packet[4] = if (callState == CALL_ACTIVE) 0 else 1

    if (callState == CALL_INCOMING || callState == CALL_ACTIVE) {
      writeUtf8(packet, callerName.replace(Regex("[-+^]"), ""), 20, 21, 30)
    }

    packet[53] = heartbeat.toByte()
    return packet
  }

  fun alert(type: Int, text: String): ByteArray {
    val packet = ByteArray(40)
    packet[0] = type.toByte()
    writeUtf8(packet, text, 1, 2, 32)
    return packet
  }

  fun missedCall(name: String, number: String): ByteArray {
    val packet = ByteArray(74)
    packet[0] = 1
    writeUtf8(packet, name, 1, 2, 32)
    writeUtf8(packet, number, 34, 35, 18)
    return packet
  }

  fun musicInfo(
    title: String,
    album: String,
    artist: String,
    currentSeconds: Int,
    totalSeconds: Int,
    playStatus: Int,
  ): ByteArray {
    val packet = ByteArray(105)
    packet[0] = 1
    writeUtf8(packet, title, 1, 2, 32)
    writeUtf8(packet, album, 34, 35, 32)
    writeUtf8(packet, artist, 67, 68, 32)
    writeShort(packet, 100, currentSeconds)
    writeShort(packet, 102, totalSeconds)
    packet[104] = playStatus.toByte()
    return packet
  }

  fun nav(
    maneuver: Int,
    instruction: String,
    nextDistanceMeters: Int = 200,
    routeDistanceMeters: Int = 3200,
    etaHour12: Int = -1,
    etaMinutes: Int = -1,
    etaIsPm: Boolean? = null,
    roundaboutExit: Int = 0,
  ): ByteArray {
    val packet = ByteArray(48)
    val next = distanceBytes(nextDistanceMeters)
    val route = distanceBytes(routeDistanceMeters)

    val cal = Calendar.getInstance()
    val resolvedMinutes = if (etaMinutes in 0..59) etaMinutes else cal.get(Calendar.MINUTE)
    val resolvedHour12 = if (etaHour12 in 1..12) {
      etaHour12
    } else {
      val h = cal.get(Calendar.HOUR)
      if (h == 0) 12 else h
    }
    val resolvedIsPm = etaIsPm ?: (cal.get(Calendar.AM_PM) == Calendar.PM)

    val unitBit = (next.meterFlag and 0x01) shl 4
    val pmBit = if (resolvedIsPm) 0x80 else 0
    packet[0] = (0x01 or unitBit or pmBit).toByte()

    val encodedManeuver = if (
      maneuver != TURN_DESTINATION_REACHED &&
      nextDistanceMeters in 1..99
    ) {
      maneuver + 32
    } else {
      maneuver
    }
    packet[1] = encodedManeuver.toByte()

    packet[2] = next.bytes[0]
    packet[3] = next.bytes[1]
    packet[4] = next.bytes[2]
    packet[5] = next.bytes[3]

    packet[6] = resolvedMinutes.coerceIn(0, 59).toByte()
    packet[7] = (((roundaboutExit.coerceIn(0, 7)) shl 4) or (resolvedHour12 and 0x0f)).toByte()

    packet[8] = route.bytes[0]
    packet[9] = route.bytes[1]
    packet[10] = route.bytes[2]
    packet[11] = route.bytes[3]
    packet[12] = (route.meterFlag or 0x04).toByte()

    val sanitized = instruction
      .replace(Regex("[^0-9a-zA-Z.]"), " ")
      .replace(Regex("\\s+"), " ")
      .trim()
    val formatted = if (sanitized.length > 31) {
      sanitized.substring(0, 31) + "."
    } else {
      sanitized
    }
    writeUtf8(packet, formatted, 14, 15, 32)
    packet[47] = checksum(packet, 47)
    return packet
  }

  fun navStop(): ByteArray = ByteArray(48)

  private fun writeUtf8(
    packet: ByteArray,
    text: String,
    lengthIndex: Int,
    dataIndex: Int,
    maxBytes: Int,
  ) {
    val bytes = text.toByteArray(StandardCharsets.UTF_8)
    val length = min(bytes.size, maxBytes)
    packet[lengthIndex] = length.toByte()
    System.arraycopy(bytes, 0, packet, dataIndex, length)
  }

  private fun writeShort(packet: ByteArray, index: Int, value: Int) {
    val clean = max(0, min(65535, value))
    packet[index] = ((clean and 0xff00) shr 8).toByte()
    packet[index + 1] = (clean and 0xff).toByte()
  }

  private fun checksum(packet: ByteArray, checksumIndex: Int): Byte {
    var sum = 0
    for (i in 0 until checksumIndex) {
      sum = (sum + (packet[i].toInt() and 0xff)) and 0xff
    }
    return sum.toByte()
  }

  private fun distanceBytes(meters: Int): Distance {
    if (meters <= 0) {
      return Distance(
        meterFlag = 1,
        bytes = byteArrayOf(0, 0, 0, 0),
      )
    }
    val useMeters = meters < 1000
    val value = if (useMeters) meters.toDouble() else meters.toDouble() / 1000.0
    var whole = floor(value).toInt()
    var decimal = ((value - whole) * 100.0).roundToInt()
    if (decimal >= 100) {
      whole += 1
      decimal = 0
    }
    return Distance(
      meterFlag = if (useMeters) 1 else 0,
      bytes = byteArrayOf(
        (decimal and 0xff).toByte(),
        ((decimal shr 8) and 0xff).toByte(),
        (whole and 0xff).toByte(),
        ((whole shr 8) and 0xff).toByte(),
      ),
    )
  }

  private data class Distance(
    val meterFlag: Int,
    val bytes: ByteArray,
  )
}
