package com.bikehack.nativebridge

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.SignalStrength
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager

class CallMonitor(
  private val context: Context,
  private val mainHandler: Handler,
  private val onLog: (String) -> Unit,
  private val onPhoneStatusChanged: () -> Unit,
  private val onMissedCall: (name: String, number: String) -> Unit,
) {
  var callState: Int = Packets.CALL_NONE
    private set
  var callerName: String = ""
    private set
  var signalLevel: Int = 0
    private set

  private var lastIncomingNumber = ""
  private var wasRinging = false
  private var signalCallback: TelephonyCallback? = null

  @Suppress("DEPRECATION")
  private val legacySignalListener = object : PhoneStateListener() {
    @Deprecated("Deprecated in Java")
    override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
      signalLevel = signalStrength.level.coerceIn(0, 4)
      onPhoneStatusChanged()
    }
  }

  private val phoneReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
      @Suppress("DEPRECATION")
      val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER) ?: ""
      callState = when (state) {
        TelephonyManager.EXTRA_STATE_RINGING -> Packets.CALL_INCOMING
        TelephonyManager.EXTRA_STATE_OFFHOOK -> Packets.CALL_ACTIVE
        else -> Packets.CALL_NONE
      }
      if (callState == Packets.CALL_INCOMING) {
        wasRinging = true
        lastIncomingNumber = number
        resolveCallerName(number)
      }
      if (state == TelephonyManager.EXTRA_STATE_IDLE && wasRinging) {
        val missedName = callerName.ifBlank {
          contactNameForNumber(lastIncomingNumber).ifBlank { "Missed call" }
        }
        onMissedCall(missedName, lastIncomingNumber)
        wasRinging = false
      }
      if (number.isNotBlank()) {
        callerName = contactNameForNumber(number).ifBlank { number }
      } else if (callState == Packets.CALL_NONE) {
        callerName = ""
      }
      onLog("PHONE STATE $callState")
      onPhoneStatusChanged()
    }
  }

  fun start() {
    context.registerReceiver(phoneReceiver, IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED))
    registerSignalListener()
  }

  fun stop() {
    try {
      context.unregisterReceiver(phoneReceiver)
    } catch (_: Exception) {
    }
    unregisterSignalListener()
  }

  fun answerCall() {
    if (callState != Packets.CALL_INCOMING) return
    if (context.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
      onLog("ANSWER CALL PERMISSION MISSING")
      return
    }
    try {
      @Suppress("DEPRECATION")
      context.getSystemService(TelecomManager::class.java).acceptRingingCall()
      onLog("BIKE CALL ANSWER")
    } catch (error: Exception) {
      onLog("CALL ANSWER ERROR ${error.message}")
    }
  }

  fun rejectCall() {
    if (callState == Packets.CALL_NONE) return
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
      onLog("CALL END NEEDS ANDROID P+")
      return
    }
    if (context.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
      onLog("END CALL PERMISSION MISSING")
      return
    }
    try {
      @Suppress("DEPRECATION")
      context.getSystemService(TelecomManager::class.java).endCall()
      onLog("BIKE CALL END")
    } catch (error: Exception) {
      onLog("CALL END ERROR ${error.message}")
    }
  }

  @Suppress("DEPRECATION")
  private fun registerSignalListener() {
    if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
      onLog("PHONE STATE PERMISSION MISSING")
      return
    }
    try {
      val telephony = context.getSystemService(TelephonyManager::class.java)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val callback = object : TelephonyCallback(), TelephonyCallback.SignalStrengthsListener {
          override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
            signalLevel = signalStrength.level.coerceIn(0, 4)
            onPhoneStatusChanged()
          }
        }
        signalCallback = callback
        telephony.registerTelephonyCallback(context.mainExecutor, callback)
      } else {
        telephony.listen(legacySignalListener, PhoneStateListener.LISTEN_SIGNAL_STRENGTHS)
      }
    } catch (error: Exception) {
      onLog("SIGNAL LISTENER ERROR ${error.message}")
    }
  }

  @Suppress("DEPRECATION")
  private fun unregisterSignalListener() {
    try {
      val telephony = context.getSystemService(TelephonyManager::class.java)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        signalCallback?.let { telephony.unregisterTelephonyCallback(it) }
        signalCallback = null
      } else {
        telephony.listen(legacySignalListener, PhoneStateListener.LISTEN_NONE)
      }
    } catch (_: Exception) {
    }
  }

  private fun resolveCallerName(number: String) {
    if (number.isBlank()) return
    Thread {
      val resolved = contactNameForNumber(number).ifBlank { number }
      mainHandler.post {
        if (lastIncomingNumber == number || callerName == number) {
          callerName = resolved
          onPhoneStatusChanged()
          onLog("CALLER $resolved")
        }
      }
    }.start()
  }

  private fun contactNameForNumber(number: String): String {
    if (number.isBlank()) return ""
    if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
      return ""
    }
    return lookupContact(number).ifBlank { lookupContact(lastTenDigits(number)) }
  }

  private fun lookupContact(number: String): String {
    if (number.isBlank()) return ""
    return try {
      context.contentResolver.query(
        Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
        arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
        null,
        null,
        null,
      )?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else ""
      }.orEmpty()
    } catch (_: Exception) {
      ""
    }
  }

  private fun lastTenDigits(number: String): String {
    val digits = number.filter { it.isDigit() }
    return if (digits.length > 10) digits.takeLast(10) else digits
  }
}
