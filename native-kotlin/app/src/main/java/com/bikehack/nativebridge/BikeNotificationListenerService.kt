package com.bikehack.nativebridge

import android.app.Notification
import android.content.Intent
import android.media.session.MediaSession
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class BikeNotificationListenerService : NotificationListenerService() {
  private val navParser = GoogleMapsNavParser()
  private var lastAlertKey = ""
  private var lastNavKey = ""

  override fun onListenerConnected() {
    super.onListenerConnected()
    try {
      activeNotifications.orEmpty().forEach { processNotification(it) }
    } catch (_: SecurityException) {
    } catch (_: Exception) {
    }
  }

  override fun onNotificationPosted(sbn: StatusBarNotification) {
    processNotification(sbn)
  }

  override fun onNotificationRemoved(sbn: StatusBarNotification) {
    val notification = sbn.notification ?: return
    if (sbn.packageName == MAPS_PACKAGE &&
      notification.category == Notification.CATEGORY_NAVIGATION &&
      (notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0
    ) {
      stopNavigation()
    }
  }

  private fun processNotification(sbn: StatusBarNotification) {
    val packageName = sbn.packageName ?: return
    if (packageName == this.packageName) return

    val notification = sbn.notification ?: return
    if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

    val extras = notification.extras ?: return
    val title = extras.firstNonBlank(Notification.EXTRA_TITLE, Notification.EXTRA_TITLE_BIG)
    val text = extras.firstNonBlank(
      Notification.EXTRA_BIG_TEXT,
      Notification.EXTRA_TEXT,
      Notification.EXTRA_SUB_TEXT,
    )

    val mediaToken = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      extras.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java)
    } else {
      @Suppress("DEPRECATION")
      extras.getParcelable(Notification.EXTRA_MEDIA_SESSION)
    }

    if (mediaToken != null || notification.category == Notification.CATEGORY_TRANSPORT) {
      startBridge(
        Intent(this, BikeBridgeService::class.java)
          .setAction(BikeBridgeService.ACTION_MEDIA_SESSION)
          .putExtra(BikeBridgeService.EXTRA_MEDIA_TOKEN, mediaToken)
          .putExtra(BikeBridgeService.EXTRA_TITLE, title)
          .putExtra(BikeBridgeService.EXTRA_TEXT, text),
      )
      return
    }

    if (packageName == MAPS_PACKAGE) {
      if (notification.category != Notification.CATEGORY_NAVIGATION) {
        return
      }
      val payload = navParser.parse(
        titleRaw = title,
        bodyRaw = extras.firstNonBlank(Notification.EXTRA_BIG_TEXT, Notification.EXTRA_TEXT),
        lineExtras = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
          ?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotBlank() } }
          .orEmpty(),
        subRaw = extras.firstNonBlank(
          Notification.EXTRA_SUB_TEXT,
          Notification.EXTRA_SUMMARY_TEXT,
          "android.infoText",
        ),
      ) ?: return

      val key = listOf(
        payload.maneuver,
        payload.roundaboutExit,
        payload.instruction,
        payload.nextDistanceMeters,
        payload.remainingDistanceMeters,
        payload.etaHour12,
        payload.etaMinutes,
        payload.etaIsPm,
      ).joinToString("|")
      if (key == lastNavKey) return
      lastNavKey = key

      startBridge(
        Intent(this, BikeBridgeService::class.java)
          .setAction(BikeBridgeService.ACTION_NAV)
          .putExtra(BikeBridgeService.EXTRA_MANEUVER, payload.maneuver)
          .putExtra(BikeBridgeService.EXTRA_ROUNDABOUT_EXIT, payload.roundaboutExit)
          .putExtra(BikeBridgeService.EXTRA_TEXT, payload.instruction)
          .putExtra(BikeBridgeService.EXTRA_NEXT_DISTANCE_METERS, payload.nextDistanceMeters)
          .putExtra(BikeBridgeService.EXTRA_ROUTE_DISTANCE_METERS, payload.remainingDistanceMeters)
          .putExtra(BikeBridgeService.EXTRA_ETA_HOUR, payload.etaHour12)
          .putExtra(BikeBridgeService.EXTRA_ETA_MINUTE, payload.etaMinutes)
          .putExtra(BikeBridgeService.EXTRA_ETA_IS_PM, payload.etaIsPm),
      )
      return
    }

    if (title.isBlank() && text.isBlank()) return
    if (packageName == "com.whatsapp" && title == "WhatsApp") return

    val alertKey = "$packageName|$title|$text"
    if (alertKey == lastAlertKey) return
    lastAlertKey = alertKey

    startBridge(
      Intent(this, BikeBridgeService::class.java)
        .setAction(BikeBridgeService.ACTION_ALERT)
        .putExtra(BikeBridgeService.EXTRA_PACKAGE, packageName)
        .putExtra(BikeBridgeService.EXTRA_TITLE, title)
        .putExtra(BikeBridgeService.EXTRA_TEXT, text),
    )
  }

  private fun Bundle.firstNonBlank(vararg keys: String): String =
    keys.asSequence()
      .mapNotNull { key ->
        getCharSequence(key)?.toString()?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotBlank() }
      }
      .firstOrNull()
      .orEmpty()

  private fun startBridge(intent: Intent) {
    startForegroundService(intent)
  }

  private fun stopNavigation() {
    lastNavKey = ""
    navParser.reset()
    startBridge(Intent(this, BikeBridgeService::class.java).setAction(BikeBridgeService.ACTION_NAV_STOP))
  }

  companion object {
    private const val MAPS_PACKAGE = "com.google.android.apps.maps"
  }
}
