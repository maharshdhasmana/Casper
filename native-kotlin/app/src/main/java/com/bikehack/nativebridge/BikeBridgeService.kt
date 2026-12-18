package com.bikehack.nativebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.media.session.MediaSession
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log

class BikeBridgeService : Service() {
  private val mainHandler = Handler(Looper.getMainLooper())
  private val prefs by lazy {
    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  }

  private lateinit var bleClient: BleGattClient
  private lateinit var mediaBridge: MediaBridge
  private lateinit var callMonitor: CallMonitor

  private var wakeLock: PowerManager.WakeLock? = null
  private var heartbeat = 0
  private var batteryLevel = 0
  private var headsetConnected = false
  private var lastControl: ByteArray? = null
  private var lastNavKey = ""
  private var lastNavAt = 0L
  private var activeNavPacket: ByteArray? = null
  private var lastSentMusic: MusicState? = null
  private var lastMusicSentAt = 0L

  private val headsetReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      headsetConnected = detectHeadsetConnected()
      writePhoneStatus()
    }
  }

  private val bluetoothStateReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
      val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
      bleClient.onBluetoothStateChanged(
        state = state,
        savedAddress = prefs.getString(PREF_REGISTERED_ADDRESS, "").orEmpty(),
      )
    }
  }

  private val statusLoop = object : Runnable {
    override fun run() {
      if (bleClient.isConnected) {
        heartbeat += 1
        updateBatteryLevel()
        writePhoneStatus()
        val now = SystemClock.elapsedRealtime()
        val shouldSyncMusic = mediaBridge.music != lastSentMusic ||
          (mediaBridge.music.playStatus == Packets.PLAYING && now - lastMusicSentAt >= 3000L)
        if (shouldSyncMusic) {
          writeMusic()
        }
      }
      mainHandler.postDelayed(this, 1000L)
    }
  }

  private val mediaLoop = object : Runnable {
    override fun run() {
      mediaBridge.refresh()
      mainHandler.postDelayed(this, 1000L)
    }
  }

  private val controlLoop = object : Runnable {
    override fun run() {
      bleClient.pollControls()
      mainHandler.postDelayed(this, CONTROL_POLL_MS)
    }
  }

  override fun onCreate() {
    super.onCreate()
    createChannel()
    startBridgeForeground()
    acquireWakeLock()

    bleClient = BleGattClient(
      context = this,
      mainHandler = mainHandler,
      onLog = ::log,
      onStateChanged = { state ->
        if (state == "CONNECTED" || state == "DISCONNECTED") {
          lastControl = null
          mediaBridge.resetButtonState()
        }
        broadcastState(state)
      },
      onDeviceFound = ::broadcastDevice,
      onReady = {
        writePhoneStatus()
        writeMusic()
        activeNavPacket?.let { bleClient.writeNavigation(it) }
      },
      onControlBytes = ::processControl,
    )

    mediaBridge = MediaBridge(
      context = this,
      mainHandler = mainHandler,
      onLog = ::log,
      onMusicUpdated = { broadcastMusic(it) },
      onVolumeAdjusted = ::writePhoneStatus,
    )

    callMonitor = CallMonitor(
      context = this,
      mainHandler = mainHandler,
      onLog = ::log,
      onPhoneStatusChanged = ::writePhoneStatus,
      onMissedCall = { name, number ->
        bleClient.writeMissedCall(Packets.missedCall(name, number))
      },
    )

    callMonitor.start()
    registerHeadsetReceiver()
    registerReceiver(bluetoothStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    updateBatteryLevel()
    headsetConnected = detectHeadsetConnected()
    mediaBridge.start()

    mainHandler.post(statusLoop)
    mainHandler.postDelayed(controlLoop, 1200L)
    mainHandler.postDelayed(mediaLoop, 1500L)

    val savedAddress = prefs.getString(PREF_REGISTERED_ADDRESS, "").orEmpty()
    if (savedAddress.isNotBlank()) {
      bleClient.armAutoConnect(savedAddress, prefs.getString(PREF_REGISTERED_NAME, "").orEmpty())
    }
    broadcastState(bleClient.currentState)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_SCAN -> bleClient.startScan()
      ACTION_CONNECT -> bleClient.connect(intent.getStringExtra(EXTRA_ADDRESS).orEmpty())
      ACTION_REGISTER -> {
        val address = intent.getStringExtra(EXTRA_ADDRESS).orEmpty()
        val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
        registerBike(address, name)
      }
      ACTION_FORGET_REGISTERED -> forgetRegisteredBike()
      ACTION_DISCONNECT -> bleClient.disconnect(keepRegistered = false)
      ACTION_DISCONNECT_BIKE -> bleClient.disconnect(keepRegistered = true)
      ACTION_ALERT -> {
        val packageName = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
        sendAlert(packageName, title, text)
      }
      ACTION_NAV -> handleNavIntent(intent)
      ACTION_NAV_STOP -> stopNavigation()
      ACTION_MEDIA_SESSION -> handleMediaSessionIntent(intent)
      ACTION_MEDIA_REFRESH -> mediaBridge.refresh(forceLog = true)
      ACTION_STATUS -> {
        val state = if (!bleClient.isConnected && !bleClient.isBluetoothEnabled) {
          "BLUETOOTH OFF"
        } else {
          bleClient.currentState
        }
        broadcastState(state)
        broadcastMusic(mediaBridge.music)
      }
    }
    return START_STICKY
  }

  override fun onDestroy() {
    mainHandler.removeCallbacks(statusLoop)
    mainHandler.removeCallbacks(controlLoop)
    mainHandler.removeCallbacks(mediaLoop)
    callMonitor.stop()
    try {
      unregisterReceiver(headsetReceiver)
    } catch (_: Exception) {
    }
    try {
      unregisterReceiver(bluetoothStateReceiver)
    } catch (_: Exception) {
    }
    mediaBridge.stop()
    bleClient.disconnect(keepRegistered = false)
    wakeLock?.takeIf { it.isHeld }?.release()
    wakeLock = null
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  private fun handleNavIntent(intent: Intent) {
    val maneuver = intent.getIntExtra(EXTRA_MANEUVER, Packets.TURN_STRAIGHT)
    val roundaboutExit = intent.getIntExtra(EXTRA_ROUNDABOUT_EXIT, 0)
    val instruction = intent.getStringExtra(EXTRA_TEXT) ?: "Google Maps"
    val nextDistanceMeters = intent.getIntExtra(EXTRA_NEXT_DISTANCE_METERS, 200)
    val routeDistanceMeters = intent.getIntExtra(EXTRA_ROUTE_DISTANCE_METERS, 3200)
    val etaHour12 = intent.getIntExtra(EXTRA_ETA_HOUR, -1)
    val etaMinutes = intent.getIntExtra(EXTRA_ETA_MINUTE, -1)
    val etaIsPm = if (intent.hasExtra(EXTRA_ETA_IS_PM)) {
      intent.getBooleanExtra(EXTRA_ETA_IS_PM, false)
    } else {
      null
    }
    sendNavigation(
      maneuver = maneuver,
      roundaboutExit = roundaboutExit,
      instruction = instruction,
      nextDistanceMeters = nextDistanceMeters,
      routeDistanceMeters = routeDistanceMeters,
      etaHour12 = etaHour12,
      etaMinutes = etaMinutes,
      etaIsPm = etaIsPm,
    )
  }

  private fun handleMediaSessionIntent(intent: Intent) {
    val token = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      intent.getParcelableExtra(EXTRA_MEDIA_TOKEN, MediaSession.Token::class.java)
    } else {
      @Suppress("DEPRECATION")
      intent.getParcelableExtra(EXTRA_MEDIA_TOKEN)
    }
    val shouldWriteNow = mediaBridge.updateFromNotification(
      token = token,
      title = intent.getStringExtra(EXTRA_TITLE).orEmpty(),
      text = intent.getStringExtra(EXTRA_TEXT).orEmpty(),
    )
    if (shouldWriteNow) {
      writeMusic()
    }
  }

  private fun registerBike(address: String, name: String) {
    if (address.isBlank()) {
      log("REGISTER BIKE ADDRESS MISSING")
      return
    }
    prefs.edit()
      .putString(PREF_REGISTERED_ADDRESS, address)
      .putString(PREF_REGISTERED_NAME, name.ifBlank { address })
      .apply()
    log("REGISTERED BIKE ${name.ifBlank { address }}")
    bleClient.connect(address)
  }

  private fun forgetRegisteredBike() {
    prefs.edit()
      .remove(PREF_REGISTERED_ADDRESS)
      .remove(PREF_REGISTERED_NAME)
      .apply()
    log("FORGOT REGISTERED BIKE")
    bleClient.disconnect(keepRegistered = false)
  }

  private fun writePhoneStatus() {
    bleClient.writePhoneStatus(
      Packets.phoneStatus(
        callState = callMonitor.callState,
        signalStrength = callMonitor.signalLevel,
        batteryLevel = batteryLevel,
        currentVolume = mediaBridge.currentVolumeLevel(),
        headsetConnected = headsetConnected,
        callerName = callMonitor.callerName,
        heartbeat = heartbeat,
      ),
    )
  }

  private fun writeMusic() {
    val current = mediaBridge.music
    lastSentMusic = current
    lastMusicSentAt = SystemClock.elapsedRealtime()
    bleClient.writeMusic(
      Packets.musicInfo(
        title = current.title,
        album = current.album,
        artist = current.artist,
        currentSeconds = current.currentSeconds,
        totalSeconds = current.totalSeconds,
        playStatus = current.playStatus,
      ),
    )
    broadcastMusic(current)
  }

  private fun sendNavigation(
    maneuver: Int,
    roundaboutExit: Int,
    instruction: String,
    nextDistanceMeters: Int,
    routeDistanceMeters: Int,
    etaHour12: Int,
    etaMinutes: Int,
    etaIsPm: Boolean?,
  ) {
    val cleanInstruction = instruction.clean().ifBlank { "Google Maps" }.take(32)
    val key = "$maneuver|$roundaboutExit|$cleanInstruction|$nextDistanceMeters|$routeDistanceMeters"
    val now = SystemClock.elapsedRealtime()
    if (key == lastNavKey && now - lastNavAt < 1500L) return
    lastNavKey = key
    lastNavAt = now
    val packet = Packets.nav(
      maneuver = maneuver,
      instruction = cleanInstruction,
      nextDistanceMeters = nextDistanceMeters.coerceIn(1, 999999),
      routeDistanceMeters = routeDistanceMeters.coerceIn(1, 999999),
      etaHour12 = etaHour12,
      etaMinutes = etaMinutes,
      etaIsPm = etaIsPm,
      roundaboutExit = roundaboutExit,
    )
    activeNavPacket = packet
    bleClient.writeNavigation(packet)
    log("GOOGLE NAV [$maneuver ${nextDistanceMeters}m] ${cleanInstruction.take(22)}")
  }

  private fun stopNavigation() {
    lastNavKey = ""
    lastNavAt = 0L
    activeNavPacket = null
    bleClient.writeNavigation(Packets.navStop())
    log("GOOGLE NAV STOP")
  }

  private fun sendAlert(packageName: String, title: String, text: String) {
    val cleanTitle = title.clean()
    val cleanText = text.clean()
    val display = when {
      cleanTitle.isNotBlank() && cleanText.isNotBlank() && cleanTitle != cleanText -> "$cleanTitle: $cleanText"
      cleanText.isNotBlank() -> cleanText
      cleanTitle.isNotBlank() -> cleanTitle
      else -> packageName
    }
    val type = if (packageName.contains("messaging") || packageName.contains("mms")) {
      Packets.ALERT_SMS
    } else {
      Packets.ALERT_APP
    }
    log("ALERT ${display.take(32)}")
    bleClient.writeAlert(Packets.alert(type, display))
  }

  private fun processControl(bytes: ByteArray) {
    if (bytes.size < 20) return
    val previous = lastControl
    if (previous == null) {
      lastControl = bytes.copyOf()
      return
    }
    if (previous[1] != bytes[1]) callMonitor.answerCall()
    if (previous[2] != bytes[2]) callMonitor.rejectCall()
    if (previous[3] != bytes[3]) callMonitor.rejectCall()
    mediaBridge.handleControlButtons(previous, bytes)
    lastControl = bytes.copyOf()
  }

  private fun updateBatteryLevel() {
    val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 0)
    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
    val percent = if (scale == 0) 0 else (level * 100) / scale
    batteryLevel = when {
      percent < 20 -> 0
      percent < 40 -> 1
      percent < 60 -> 2
      percent < 80 -> 3
      else -> 4
    }
  }

  private fun registerHeadsetReceiver() {
    val filter = IntentFilter().apply {
      addAction(Intent.ACTION_HEADSET_PLUG)
      addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
      addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
      addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
    }
    registerReceiver(headsetReceiver, filter)
  }

  private fun detectHeadsetConnected(): Boolean =
    mediaBridge.isWiredHeadsetConnected() || bleClient.isHeadsetProfileConnected()

  private fun acquireWakeLock() {
    if (wakeLock?.isHeld == true) return
    wakeLock = getSystemService(PowerManager::class.java)
      .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Casper:Bridge")
      .apply {
        setReferenceCounted(false)
        acquire()
      }
  }

  private fun createChannel() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    getSystemService(NotificationManager::class.java).createNotificationChannel(
      NotificationChannel(CHANNEL_ID, "Speedo bridge", NotificationManager.IMPORTANCE_LOW),
    )
  }

  private fun startBridgeForeground() {
    val notification = Notification.Builder(this, CHANNEL_ID)
      .setContentTitle("Casper active")
      .setContentText("Keeping the speedo bridge connected")
      .setSmallIcon(applicationInfo.icon)
      .setOngoing(true)
      .build()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
  }

  private fun broadcastState(state: String) {
    sendBroadcast(
      Intent(BridgeEvents.ACTION_STATE)
        .setPackage(packageName)
        .putExtra(BridgeEvents.EXTRA_TEXT, state),
    )
  }

  private fun broadcastDevice(id: String, name: String) {
    sendBroadcast(
      Intent(BridgeEvents.ACTION_DEVICE)
        .setPackage(packageName)
        .putExtra(BridgeEvents.EXTRA_ID, id)
        .putExtra(BridgeEvents.EXTRA_NAME, name),
    )
  }

  private fun broadcastMusic(music: MusicState) {
    val subtitle = listOf(
      music.artist,
      music.album,
      "${music.currentSeconds}/${music.totalSeconds}s",
    )
      .filter { it.isNotBlank() && it != "0/0s" }
      .joinToString(" / ")

    sendBroadcast(
      Intent(BridgeEvents.ACTION_MUSIC)
        .setPackage(packageName)
        .putExtra(BridgeEvents.EXTRA_TITLE, music.title)
        .putExtra(BridgeEvents.EXTRA_SUBTITLE, subtitle),
    )
  }

  private fun log(message: String) {
    if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
      Log.d(LOG_TAG, message)
    }
    sendBroadcast(
      Intent(BridgeEvents.ACTION_LOG)
        .setPackage(packageName)
        .putExtra(BridgeEvents.EXTRA_TEXT, message),
    )
  }

  private fun String.clean(): String = replace(Regex("\\s+"), " ").trim()

  companion object {
    const val ACTION_SCAN = "com.bikehack.nativebridge.SCAN"
    const val ACTION_CONNECT = "com.bikehack.nativebridge.CONNECT"
    const val ACTION_DISCONNECT = "com.bikehack.nativebridge.DISCONNECT"
    const val ACTION_DISCONNECT_BIKE = "com.bikehack.nativebridge.DISCONNECT_BIKE"
    const val ACTION_ALERT = "com.bikehack.nativebridge.ALERT"
    const val ACTION_NAV = "com.bikehack.nativebridge.NAV"
    const val ACTION_NAV_STOP = "com.bikehack.nativebridge.NAV_STOP"
    const val ACTION_MEDIA_SESSION = "com.bikehack.nativebridge.MEDIA_SESSION"
    const val ACTION_MEDIA_REFRESH = "com.bikehack.nativebridge.MEDIA_REFRESH"
    const val ACTION_STATUS = "com.bikehack.nativebridge.STATUS"
    const val ACTION_REGISTER = "com.bikehack.nativebridge.REGISTER"
    const val ACTION_FORGET_REGISTERED = "com.bikehack.nativebridge.FORGET_REGISTERED"
    const val EXTRA_ADDRESS = "address"
    const val EXTRA_NAME = "name"
    const val EXTRA_PACKAGE = "packageName"
    const val EXTRA_TITLE = "title"
    const val EXTRA_TEXT = "text"
    const val EXTRA_MEDIA_TOKEN = "mediaToken"
    const val EXTRA_MANEUVER = "maneuver"
    const val EXTRA_ROUNDABOUT_EXIT = "roundaboutExit"
    const val EXTRA_NEXT_DISTANCE_METERS = "nextDistanceMeters"
    const val EXTRA_ROUTE_DISTANCE_METERS = "routeDistanceMeters"
    const val EXTRA_ETA_HOUR = "etaHour"
    const val EXTRA_ETA_MINUTE = "etaMinute"
    const val EXTRA_ETA_IS_PM = "etaIsPm"
    private const val CHANNEL_ID = "bikehack_native_bridge"
    private const val LOG_TAG = "CasperBridge"
    private const val PREFS_NAME = "casper_bridge"
    private const val PREF_REGISTERED_ADDRESS = "registered_address"
    private const val PREF_REGISTERED_NAME = "registered_name"
    private const val NOTIFICATION_ID = 5318
    private const val CONTROL_POLL_MS = 250L
  }
}
