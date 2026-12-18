package com.bikehack.nativebridge

import java.util.Calendar

data class NavPayload(
  val instruction: String,
  val maneuver: Int,
  val roundaboutExit: Int,
  val nextDistanceMeters: Int,
  val remainingDistanceMeters: Int,
  val etaHour12: Int,
  val etaMinutes: Int,
  val etaIsPm: Boolean,
)

class GoogleMapsNavParser(
  private val clock: () -> Calendar = { Calendar.getInstance() },
) {
  private var lastInstruction = ""
  private var lastManeuver = Packets.TURN_STRAIGHT
  private var lastRoundaboutExit = 0
  private var lastNextDistanceMeters = 0

  fun reset() {
    lastInstruction = ""
    lastManeuver = Packets.TURN_STRAIGHT
    lastRoundaboutExit = 0
    lastNextDistanceMeters = 0
  }

  fun parse(
    titleRaw: String,
    bodyRaw: String,
    lineExtras: List<String> = emptyList(),
    subRaw: String = "",
  ): NavPayload? {
    val cleanTitle = titleRaw.cleanText()
    val cleanBody = bodyRaw.cleanText()
    val cleanLines = lineExtras.map { it.cleanText() }.filter { it.isNotBlank() }
    val cleanSub = subRaw.cleanText()

    val allJoined = listOf(cleanTitle, cleanBody, cleanSub)
      .filter { it.isNotBlank() }
      .joinToString(" ")
      .lowercase()
    if (allJoined.isBlank()) return null
    if (
      "rerouting" in allJoined ||
      "searching for gps" in allJoined ||
      "starting navigation" in allJoined
    ) {
      return null
    }

    val titleParts = splitNotificationLine(cleanTitle)
    val bodyParts = splitNotificationLine(cleanBody) + cleanLines.flatMap { splitNotificationLine(it) }
    val subParts = splitNotificationLine(cleanSub)

    val nextDistance = (titleParts + bodyParts)
      .asSequence()
      .filterNot { looksLikeEta(it) }
      .firstNotNullOfOrNull { parseDistanceMeters(it) }
      ?: lastNextDistanceMeters.takeIf { it > 0 }
      ?: 200

    val remainingDistance = subParts
      .asSequence()
      .mapNotNull { parseDistanceMeters(it) }
      .firstOrNull()
      ?: (bodyParts + titleParts)
        .asSequence()
        .mapNotNull { parseDistanceMeters(it) }
        .filter { it > nextDistance }
        .maxOrNull()
      ?: nextDistance

    val instructionCandidate = (bodyParts + titleParts)
      .firstOrNull { part ->
        !looksLikeEta(part) &&
          !isPureDistance(part) &&
          classifyManeuver(part) != null
      }
      ?: (bodyParts + titleParts)
        .firstOrNull { part ->
          !looksLikeEta(part) && !isPureDistance(part)
        }
      ?: cleanBody.cleanInstruction().takeIf { it.isNotBlank() && !isPureDistance(it) }
      ?: cleanTitle.cleanInstruction().takeIf { it.isNotBlank() && !isPureDistance(it) }
      ?: "Google Maps"

    val cleanInstruction = instructionCandidate.cleanInstruction().ifBlank { "Google Maps" }

    val classified = classifyManeuver(instructionCandidate)
      ?: classifyManeuver(cleanBody)
      ?: classifyManeuver(cleanTitle)

    val maneuver = when {
      classified != null -> classified.first
      cleanInstruction.equals(lastInstruction, ignoreCase = true) -> lastManeuver
      else -> Packets.TURN_STRAIGHT
    }

    val roundaboutExit = when {
      classified != null -> classified.second
      maneuver == Packets.TURN_ROUNDABOUT_LEFT || maneuver == Packets.TURN_ROUNDABOUT_RIGHT -> lastRoundaboutExit
      else -> 0
    }

    val eta = parseEta(cleanSub)
      ?: parseEta(cleanBody)
      ?: parseEta(cleanTitle)
      ?: defaultEta()

    val resolvedNext = nextDistance.coerceIn(1, 999999)
    lastInstruction = cleanInstruction
    lastManeuver = maneuver
    lastRoundaboutExit = roundaboutExit
    lastNextDistanceMeters = resolvedNext

    return NavPayload(
      instruction = cleanInstruction,
      maneuver = maneuver,
      roundaboutExit = roundaboutExit,
      nextDistanceMeters = resolvedNext,
      remainingDistanceMeters = remainingDistance.coerceAtLeast(resolvedNext).coerceIn(1, 999999),
      etaHour12 = eta.hour12,
      etaMinutes = eta.minutes,
      etaIsPm = eta.isPm,
    )
  }

  internal fun classifyManeuver(raw: String): Pair<Int, Int>? {
    if (raw.isBlank()) return null
    val full = raw.lowercase()
    val action = stripStreetSuffix(full)

    if (REGEX_DESTINATION.containsMatchIn(full)) {
      return Packets.TURN_DESTINATION_REACHED to 0
    }

    if (REGEX_ROUNDABOUT.containsMatchIn(full)) {
      val exit = extractRoundaboutExit(full)
      val turn = if (REGEX_RIGHT_WORD.containsMatchIn(action)) {
        Packets.TURN_ROUNDABOUT_RIGHT
      } else {
        Packets.TURN_ROUNDABOUT_LEFT
      }
      return turn to exit
    }

    if (REGEX_UTURN.containsMatchIn(action) || REGEX_UTURN.containsMatchIn(full)) {
      val turn = if (REGEX_RIGHT_WORD.containsMatchIn(action)) {
        Packets.TURN_U_TURN_RIGHT
      } else {
        Packets.TURN_U_TURN_LEFT
      }
      return turn to 0
    }

    if (REGEX_RAMP.containsMatchIn(action)) {
      val turn = when {
        REGEX_LEFT_WORD.containsMatchIn(action) -> Packets.TURN_RAMP_LEFT
        REGEX_RIGHT_WORD.containsMatchIn(action) -> Packets.TURN_RAMP_RIGHT
        else -> Packets.TURN_MERGE
      }
      return turn to 0
    }

    if (REGEX_FORK.containsMatchIn(action)) {
      val turn = when {
        REGEX_RIGHT_WORD.containsMatchIn(action) -> Packets.TURN_FORK_RIGHT
        REGEX_LEFT_WORD.containsMatchIn(action) -> Packets.TURN_FORK_LEFT
        else -> Packets.TURN_STRAIGHT
      }
      return turn to 0
    }

    if (REGEX_SHARP_LEFT.containsMatchIn(action)) return Packets.TURN_SHARP_LEFT to 0
    if (REGEX_SHARP_RIGHT.containsMatchIn(action)) return Packets.TURN_SHARP_RIGHT to 0
    if (REGEX_SLIGHT_LEFT.containsMatchIn(action)) return Packets.TURN_SLIGHT_LEFT to 0
    if (REGEX_SLIGHT_RIGHT.containsMatchIn(action)) return Packets.TURN_SLIGHT_RIGHT to 0
    if (REGEX_KEEP_LEFT.containsMatchIn(action)) return Packets.TURN_KEEP_LEFT to 0
    if (REGEX_KEEP_RIGHT.containsMatchIn(action)) return Packets.TURN_KEEP_RIGHT to 0
    if (REGEX_MERGE.containsMatchIn(action)) return Packets.TURN_MERGE to 0
    if (REGEX_LEFT_WORD.containsMatchIn(action)) return Packets.TURN_LEFT to 0
    if (REGEX_RIGHT_WORD.containsMatchIn(action)) return Packets.TURN_RIGHT to 0
    if (REGEX_STRAIGHT.containsMatchIn(action)) return Packets.TURN_STRAIGHT to 0

    return null
  }

  private fun stripStreetSuffix(text: String): String {
    val cut = REGEX_STREET_CONNECTOR.find(text) ?: return text
    val prefix = text.substring(0, cut.range.first).trim()
    return if (prefix.isNotEmpty()) prefix else text
  }

  private fun extractRoundaboutExit(text: String): Int {
    REGEX_EXIT_NUMBER.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
      return it.coerceIn(1, 7)
    }
    return when {
      "1st" in text || "first" in text -> 1
      "2nd" in text || "second" in text -> 2
      "3rd" in text || "third" in text -> 3
      "4th" in text || "fourth" in text -> 4
      "5th" in text || "fifth" in text -> 5
      "6th" in text || "sixth" in text -> 6
      "7th" in text || "seventh" in text -> 7
      else -> 0
    }
  }

  private fun parseEta(raw: String): EtaTime? {
    if (raw.isBlank()) return null
    val lower = raw.lowercase()

    REGEX_CLOCK_TIME.find(lower)?.let { match ->
      val rawHour = match.groupValues[1].toIntOrNull() ?: return@let
      val minute = match.groupValues[2].toIntOrNull() ?: return@let
      val amPm = match.groupValues[3].trim()
      if (minute !in 0..59 || rawHour !in 0..23) return@let
      return when (amPm) {
        "pm" -> EtaTime(if (rawHour == 0) 12 else if (rawHour > 12) rawHour - 12 else rawHour, minute, true)
        "am" -> EtaTime(if (rawHour == 0 || rawHour == 12) 12 else rawHour, minute, false)
        else -> {
          val isPm = rawHour >= 12
          val h12 = when {
            rawHour == 0 -> 12
            rawHour > 12 -> rawHour - 12
            else -> rawHour
          }
          EtaTime(h12, minute, isPm)
        }
      }
    }

    var addedMinutes = 0
    var matchedDuration = false
    REGEX_HOURS_MINUTES.find(lower)?.let { match ->
      addedMinutes += (match.groupValues[1].toIntOrNull() ?: 0) * 60
      addedMinutes += match.groupValues[2].toIntOrNull() ?: 0
      matchedDuration = true
    } ?: run {
      REGEX_HOURS.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
        addedMinutes += it * 60
        matchedDuration = true
      }
      REGEX_MINUTES.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
        addedMinutes += it
        matchedDuration = true
      }
    }
    if (!matchedDuration) return null

    val cal = (clock().clone() as Calendar)
    cal.add(Calendar.MINUTE, addedMinutes)
    val h = cal.get(Calendar.HOUR)
    return EtaTime(
      hour12 = if (h == 0) 12 else h,
      minutes = cal.get(Calendar.MINUTE),
      isPm = cal.get(Calendar.AM_PM) == Calendar.PM,
    )
  }

  private fun defaultEta(): EtaTime {
    val cal = clock()
    val h = cal.get(Calendar.HOUR)
    return EtaTime(
      hour12 = if (h == 0) 12 else h,
      minutes = cal.get(Calendar.MINUTE),
      isPm = cal.get(Calendar.AM_PM) == Calendar.PM,
    )
  }

  private fun splitNotificationLine(value: String): List<String> =
    value.split("·", "•", "|", "\n", "  ")
      .map { it.trim() }
      .filter { it.isNotBlank() }

  private fun looksLikeEta(value: String): Boolean {
    val text = value.lowercase()
    return "eta" in text ||
      REGEX_CLOCK_TIME.containsMatchIn(text) ||
      REGEX_MINUTES.containsMatchIn(text) ||
      REGEX_HOURS.containsMatchIn(text)
  }

  private fun isPureDistance(value: String): Boolean {
    val clean = value.lowercase().replace(",", "").trim()
    return REGEX_PURE_DISTANCE.matches(clean)
  }

  private fun parseDistanceMeters(value: String): Int? {
    val clean = value.lowercase().replace(",", "")
    REGEX_DISTANCE.find(clean)?.let { match ->
      val amount = match.groupValues[1].toDoubleOrNull() ?: return@let null
      val unit = match.groupValues[2]
      return when (unit) {
        "km", "kilometer", "kilometers" -> (amount * 1000).toInt()
        "mi", "mile", "miles" -> (amount * 1609.34).toInt()
        "ft", "feet" -> (amount * 0.3048).toInt()
        else -> amount.toInt()
      }.coerceIn(1, 999999)
    }
    return null
  }

  private fun String.cleanText(): String =
    replace(Regex("\\s+"), " ").trim()

  private fun String.cleanInstruction(): String =
    cleanText()
      .replace(REGEX_LEADING_DISTANCE, "")
      .trim()
      .ifBlank { this.cleanText() }

  private data class EtaTime(
    val hour12: Int,
    val minutes: Int,
    val isPm: Boolean,
  )

  companion object {
    private val REGEX_DESTINATION = Regex("""\b(arrived|destination|you have arrived)\b""")
    private val REGEX_ROUNDABOUT = Regex("""\b(roundabout|rotary|traffic circle)\b""")
    private val REGEX_UTURN = Regex("""\bu[\s-]*turn\b""")
    private val REGEX_RAMP = Regex("""\b(ramp|take exit|exit)\b""")
    private val REGEX_FORK = Regex("""\bfork\b""")
    private val REGEX_SHARP_LEFT = Regex("""\bsharp\s+left\b""")
    private val REGEX_SHARP_RIGHT = Regex("""\bsharp\s+right\b""")
    private val REGEX_SLIGHT_LEFT = Regex("""\b(slight|bear)\s+left\b""")
    private val REGEX_SLIGHT_RIGHT = Regex("""\b(slight|bear)\s+right\b""")
    private val REGEX_KEEP_LEFT = Regex("""\bkeep\s+left\b""")
    private val REGEX_KEEP_RIGHT = Regex("""\bkeep\s+right\b""")
    private val REGEX_MERGE = Regex("""\bmerge\b""")
    private val REGEX_LEFT_WORD = Regex("""\bleft\b""")
    private val REGEX_RIGHT_WORD = Regex("""\bright\b""")
    private val REGEX_STRAIGHT = Regex("""\b(straight|continue|head|proceed|follow)\b""")
    private val REGEX_STREET_CONNECTOR = Regex("""\b(onto|toward|towards|into|along)\b""")
    private val REGEX_EXIT_NUMBER = Regex("""\bexit\s+(\d)\b""")
    private val REGEX_CLOCK_TIME = Regex("""\b(\d{1,2}):(\d{2})\s*(am|pm)?\b""")
    private val REGEX_HOURS_MINUTES = Regex("""\b(\d+)\s*(?:hr|hrs|hour|hours|h)\s*(\d+)\s*(?:min|mins|minute|minutes|m)\b""")
    private val REGEX_HOURS = Regex("""\b(\d+)\s*(?:hr|hrs|hour|hours|h)\b""")
    private val REGEX_MINUTES = Regex("""\b(\d+)\s*(?:min|mins|minute|minutes)\b""")
    private val REGEX_DISTANCE = Regex("""\b(\d+(?:\.\d+)?)\s*(km|kilometer|kilometers|m|meter|meters|mi|mile|miles|ft|feet)\b""")
    private val REGEX_PURE_DISTANCE = Regex("""^(\d+(?:\.\d+)?)\s*(km|kilometer|kilometers|m|meter|meters|mi|mile|miles|ft|feet)$""")
    private val REGEX_LEADING_DISTANCE = Regex("""^\d+(?:\.\d+)?\s*(km|kilometer|kilometers|m|meter|meters|mi|mile|miles|ft|feet)\s*[·•|-]?\s*""", RegexOption.IGNORE_CASE)
  }
}
