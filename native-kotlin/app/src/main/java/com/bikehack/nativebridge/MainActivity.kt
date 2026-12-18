package com.bikehack.nativebridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
  private lateinit var statusPillDot: View
  private lateinit var statusPillText: TextView
  private lateinit var statusSubText: TextView
  private lateinit var statusCard: LinearLayout
  private lateinit var setupList: LinearLayout
  private lateinit var scanButton: TextView
  private lateinit var registeredBikePanel: LinearLayout
  private lateinit var musicTitleText: TextView
  private lateinit var musicSubText: TextView
  private lateinit var deviceCountText: TextView
  private lateinit var deviceList: LinearLayout
  private lateinit var logList: LinearLayout

  private val devices = linkedMapOf<String, String>()
  private val logLines = ArrayList<String>()
  private val prefs by lazy {
    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  }
  private val uiHandler = Handler(Looper.getMainLooper())
  private var receiverRegistered = false
  private var bridgeStarted = false
  private var currentState = "SERVICE RUNNING"
  private var setupExpanded = false
  private var splashDismissed = false

  private val receiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      when (intent.action) {
        BridgeEvents.ACTION_STATE -> {
          val state = intent.getStringExtra(BridgeEvents.EXTRA_TEXT) ?: "UNKNOWN"
          currentState = state
          bridgeStarted = state != "UNKNOWN"
          updateStatusUi()
          refreshSetup()
          renderRegisteredBike()
        }
        BridgeEvents.ACTION_DEVICE -> {
          val id = intent.getStringExtra(BridgeEvents.EXTRA_ID) ?: return
          val name = intent.getStringExtra(BridgeEvents.EXTRA_NAME) ?: "Unnamed"
          if (!devices.containsKey(id)) {
            devices[id] = name
            renderDevices()
          }
        }
        BridgeEvents.ACTION_LOG -> {
          addLog(intent.getStringExtra(BridgeEvents.EXTRA_TEXT) ?: "")
        }
        BridgeEvents.ACTION_MUSIC -> {
          val title = intent.getStringExtra(BridgeEvents.EXTRA_TITLE).orEmpty()
          val subtitle = intent.getStringExtra(BridgeEvents.EXTRA_SUBTITLE).orEmpty()
          updateMusicUi(title, subtitle)
        }
      }
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (savedInstanceState != null) {
      finishSplash()
    } else {
      showAnimatedSplash()
    }
  }

  @Suppress("DEPRECATION")
  private fun configureSystemBars() {
    window.statusBarColor = BG_TOP
    window.navigationBarColor = BG_BOTTOM
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      window.decorView.windowInsetsController?.setSystemBarsAppearance(
        0,
        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
          WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
      )
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      window.decorView.systemUiVisibility = 0
    }
  }

  private fun hasRequiredPermissions(): Boolean {
    val permissions = mutableListOf(
      Manifest.permission.ANSWER_PHONE_CALLS,
      Manifest.permission.READ_CALL_LOG,
      Manifest.permission.READ_CONTACTS,
      Manifest.permission.READ_PHONE_STATE,
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      permissions += Manifest.permission.BLUETOOTH_SCAN
      permissions += Manifest.permission.BLUETOOTH_CONNECT
    } else {
      permissions += Manifest.permission.ACCESS_FINE_LOCATION
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      permissions += Manifest.permission.POST_NOTIFICATIONS
    }
    return permissions.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
  }

  override fun onRequestPermissionsResult(
    requestCode: Int,
    permissions: Array<out String>,
    grantResults: IntArray,
  ) {
    if (requestCode == 100 && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
      startBridgeService()
    }
    refreshSetup()
  }

  override fun onResume() {
    super.onResume()
    if (!::statusPillText.isInitialized) return
    registerBridgeReceiver()
    refreshSetup()
    if (hasRequiredPermissions()) {
      serviceAction(BikeBridgeService.ACTION_STATUS)
    }
  }

  override fun onPause() {
    unregisterBridgeReceiver()
    super.onPause()
  }

  override fun onDestroy() {
    uiHandler.removeCallbacksAndMessages(null)
    unregisterBridgeReceiver()
    super.onDestroy()
  }

  private fun finishSplash() {
    if (splashDismissed) return
    splashDismissed = true
    buildUi()
    registerBridgeReceiver()
    if (hasRequiredPermissions()) {
      startBridgeService()
      serviceAction(BikeBridgeService.ACTION_STATUS)
    }
    refreshSetup()
    updateStatusUi()
  }

  private fun registerBridgeReceiver() {
    if (receiverRegistered) return
    val filter = IntentFilter().apply {
      addAction(BridgeEvents.ACTION_STATE)
      addAction(BridgeEvents.ACTION_DEVICE)
      addAction(BridgeEvents.ACTION_LOG)
      addAction(BridgeEvents.ACTION_MUSIC)
    }
    registerInternalReceiver(filter)
    receiverRegistered = true
  }

  private fun unregisterBridgeReceiver() {
    if (!receiverRegistered) return
    try {
      unregisterReceiver(receiver)
    } catch (_: Exception) {
    }
    receiverRegistered = false
  }

  private fun buildUi() {
    val scroll = ScrollView(this).apply {
      isFillViewport = true
      isVerticalScrollBarEnabled = false
      background = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(BG_TOP, BG_MID, BG_BOTTOM),
      )
    }

    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(16), statusBarPadding() + dp(12), dp(16), dp(28))
      layoutParams = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.WRAP_CONTENT,
      )
    }
    scroll.addView(root)

    root.addView(buildHeaderRow(), fullWidth().apply { setMargins(0, 0, 0, dp(14)) })

    statusCard = buildStatusCard()
    root.addView(statusCard, fullWidth().apply { setMargins(0, 0, 0, dp(14)) })

    setupList = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
    }
    root.addView(setupList, fullWidth().apply { setMargins(0, 0, 0, dp(8)) })

    root.addView(sectionHeader("Bike Connection"), fullWidth().apply { setMargins(0, dp(8), 0, dp(6)) })
    registeredBikePanel = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
    }
    root.addView(registeredBikePanel, fullWidth().apply { setMargins(0, 0, 0, dp(10)) })

    val actionRow = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
    }
    scanButton = actionButton("Scan for bike", style = ButtonStyle.PRIMARY) {
      if (!readyToScan()) {
        addLog("Complete setup before scanning")
        setupExpanded = true
        refreshSetup()
        return@actionButton
      }
      devices.clear()
      renderDevices()
      serviceAction(BikeBridgeService.ACTION_SCAN)
    }
    val mapsButton = actionButton("Google Maps", style = ButtonStyle.SECONDARY) {
      openGoogleMaps()
    }
    actionRow.addView(
      scanButton,
      LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
        setMargins(0, 0, dp(6), 0)
      },
    )
    actionRow.addView(
      mapsButton,
      LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
        setMargins(dp(6), 0, 0, 0)
      },
    )
    root.addView(actionRow, fullWidth().apply { setMargins(0, 0, 0, dp(12)) })

    root.addView(buildMusicSection(), fullWidth().apply { setMargins(0, dp(4), 0, dp(12)) })

    val devicesHeader = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      addView(sectionHeader("Nearby Devices"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
      deviceCountText = TextView(this@MainActivity).apply {
        text = "0 found"
        textSize = 12f
        setTextColor(TEXT_MUTED)
      }
      addView(deviceCountText)
    }
    root.addView(devicesHeader, fullWidth().apply { setMargins(0, dp(4), 0, dp(6)) })

    deviceList = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
    }
    root.addView(deviceList, fullWidth().apply { setMargins(0, 0, 0, dp(12)) })

    val logHeader = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      addView(sectionHeader("Activity Log"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
      addView(
        chipButton("Clear") {
          logLines.clear()
          renderLogs()
        },
      )
    }
    root.addView(logHeader, fullWidth().apply { setMargins(0, dp(4), 0, dp(6)) })

    logList = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(14), dp(12), dp(14), dp(12))
      background = cardDrawable(SURFACE_INSET, dp(16), BORDER_SUBTLE)
      minimumHeight = dp(110)
    }
    root.addView(logList, fullWidth().apply { setMargins(0, 0, 0, dp(8)) })

    renderRegisteredBike()
    renderDevices()
    renderLogs()
    refreshSetup()
    setContentView(scroll)
    configureSystemBars()
  }

  private fun buildHeaderRow(): LinearLayout {
    return LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(2), dp(4), dp(2), dp(2))

      val titleCol = LinearLayout(this@MainActivity).apply {
        orientation = LinearLayout.VERTICAL
        addView(
          TextView(this@MainActivity).apply {
            text = "Casper"
            textSize = 28f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(TEXT_PRIMARY)
            includeFontPadding = false
          },
        )
        addView(
          TextView(this@MainActivity).apply {
            text = "Pulsar Speedo Bridge"
            textSize = 13f
            setTextColor(TEXT_MUTED)
            setPadding(0, dp(2), 0, 0)
          },
        )
      }
      addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

      val statusPill = LinearLayout(this@MainActivity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(6), dp(12), dp(6))
        background = cardDrawable(SURFACE_CARD, dp(20), BORDER_DEFAULT)

        statusPillDot = View(this@MainActivity).apply {
          background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ACCENT_GREEN)
          }
        }
        addView(statusPillDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply {
          setMargins(0, 0, dp(7), 0)
        })

        statusPillText = TextView(this@MainActivity).apply {
          text = "STANDBY"
          textSize = 11f
          typeface = Typeface.DEFAULT_BOLD
          setTextColor(TEXT_PRIMARY)
          letterSpacing = 0.04f
        }
        addView(statusPillText)
      }
      addView(statusPill)
    }
  }

  private fun buildStatusCard(): LinearLayout {
    return LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(16), dp(14), dp(16), dp(14))
      background = cardDrawable(SURFACE_CARD, dp(18), BORDER_DEFAULT)

      statusSubText = TextView(this@MainActivity).apply {
        text = "Initializing speedo bridge..."
        textSize = 13f
        setTextColor(TEXT_SECONDARY)
        setLineSpacing(dp(2).toFloat(), 1f)
      }
      addView(statusSubText)
    }
  }

  private fun buildMusicSection(): LinearLayout {
    return LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(16), dp(14), dp(16), dp(14))
      background = cardDrawable(SURFACE_CARD, dp(18), BORDER_DEFAULT)

      val topRow = LinearLayout(this@MainActivity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
          TextView(this@MainActivity).apply {
            text = "NOW PLAYING"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            setTextColor(TEXT_MUTED)
          },
          LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        addView(
          chipButton("Refresh") {
            serviceAction(BikeBridgeService.ACTION_MEDIA_REFRESH)
          },
        )
      }
      addView(topRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        setMargins(0, 0, 0, dp(10))
      })

      val bodyRow = LinearLayout(this@MainActivity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL

        val badge = TextView(this@MainActivity).apply {
          text = "♫"
          textSize = 18f
          gravity = Gravity.CENTER
          setTextColor(TEXT_PRIMARY)
          background = cardDrawable(Color.rgb(34, 42, 60), dp(12), BORDER_DEFAULT)
        }
        addView(badge, LinearLayout.LayoutParams(dp(42), dp(42)).apply {
          setMargins(0, 0, dp(12), 0)
        })

        val textCol = LinearLayout(this@MainActivity).apply {
          orientation = LinearLayout.VERTICAL
          musicTitleText = TextView(this@MainActivity).apply {
            text = "No active music"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(TEXT_PRIMARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
          }
          musicSubText = TextView(this@MainActivity).apply {
            text = "Play Spotify, YT Music, or any player to sync with speedo"
            textSize = 12f
            setTextColor(TEXT_MUTED)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
          }
          addView(musicTitleText)
          addView(musicSubText)
        }
        addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
      }
      addView(bodyRow)
    }
  }

  private fun updateStatusUi() {
    if (!::statusPillText.isInitialized) return
    val bikeName = registeredBikeName().ifBlank { "your bike" }
    val (label, dotColor, borderColor, detail) = when (currentState) {
      "CONNECTED" -> Quad(
        "CONNECTED",
        ACCENT_GREEN,
        Color.argb(120, 34, 197, 94),
        "Live BLE link active with $bikeName. Alerts, music & Maps TBT are streaming.",
      )
      "CONNECTING" -> Quad(
        "CONNECTING",
        ACCENT_AMBER,
        Color.argb(110, 245, 158, 11),
        "Auto-connect armed for $bikeName. Waiting for speedo to wake up.",
      )
      "SCANNING" -> Quad(
        "SCANNING",
        ACCENT_AMBER,
        Color.argb(110, 245, 158, 11),
        "Scanning nearby BLE devices for your Pulsar speedo...",
      )
      "BLUETOOTH OFF" -> Quad(
        "BT OFF",
        ACCENT_RED,
        Color.argb(130, 225, 29, 46),
        "Bluetooth is off. Turn on Bluetooth to auto-connect to $bikeName.",
      )
      "DISCONNECTED" -> Quad(
        "DISCONNECTED",
        TEXT_MUTED,
        BORDER_DEFAULT,
        if (registeredBikeAddress().isNotBlank()) {
          "Disconnected from $bikeName. Tap Connect below or wait for reconnect."
        } else {
          "No bike connected. Scan to register your Pulsar speedo."
        },
      )
      else -> Quad(
        "STANDBY",
        ACCENT_GREEN,
        BORDER_DEFAULT,
        if (registeredBikeAddress().isNotBlank()) {
          "Bridge active. Ready to link with $bikeName."
        } else {
          "Bridge active. Scan nearby devices to register your bike."
        },
      )
    }

    statusPillText.text = label
    (statusPillDot.background as? GradientDrawable)?.setColor(dotColor)
    statusCard.background = cardDrawable(SURFACE_CARD, dp(18), borderColor)
    statusSubText.text = detail
  }

  private fun updateMusicUi(title: String, subtitle: String) {
    if (!::musicTitleText.isInitialized) return
    if (title.isBlank()) {
      musicTitleText.text = "No active music"
      musicSubText.text = "Play Spotify, YT Music, or any player to sync with speedo"
    } else {
      musicTitleText.text = title
      musicSubText.text = subtitle.ifBlank { "Synced with speedo" }
    }
  }

  private fun showAnimatedSplash() {
    val root = FrameLayout(this).apply {
      setBackgroundColor(Color.BLACK)
      setOnClickListener {
        uiHandler.removeCallbacksAndMessages(null)
        finishSplash()
      }
    }

    root.addView(
      ImageView(this).apply {
        setImageResource(R.drawable.casper_splash)
        scaleType = ImageView.ScaleType.CENTER_CROP
        alpha = 0f
        scaleX = 1.04f
        scaleY = 1.04f
        animate()
          .alpha(1f)
          .scaleX(1f)
          .scaleY(1f)
          .setDuration(550)
          .start()
      },
      FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT,
      ),
    )

    root.addView(
      View(this).apply {
        background = GradientDrawable(
          GradientDrawable.Orientation.TOP_BOTTOM,
          intArrayOf(
            Color.argb(30, 0, 0, 0),
            Color.argb(15, 0, 0, 0),
            Color.argb(230, 0, 0, 0),
          ),
        )
      },
      FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT,
      ),
    )

    val titleWrap = FrameLayout(this).apply {
      clipChildren = true
      clipToPadding = true
      alpha = 0f
      translationY = dp(20).toFloat()
    }
    val titleStack = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER
    }
    titleStack.addView(
      TextView(this).apply {
        text = "CASPER"
        textSize = 40f
        typeface = Typeface.DEFAULT_BOLD
        includeFontPadding = false
        letterSpacing = 0.08f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
      },
    )
    val subtitle = TextView(this).apply {
      text = "speedo bridge"
      textSize = 13f
      typeface = Typeface.DEFAULT_BOLD
      setTextColor(Color.rgb(225, 229, 238))
      gravity = Gravity.CENTER
      alpha = 0f
      translationY = dp(8).toFloat()
    }
    titleStack.addView(subtitle)
    val reveal = View(this).apply {
      setBackgroundColor(ACCENT_RED)
    }
    titleWrap.addView(
      titleStack,
      FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.WRAP_CONTENT,
      ),
    )
    titleWrap.addView(
      reveal,
      FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        dp(4),
        Gravity.BOTTOM,
      ),
    )

    root.addView(
      titleWrap,
      FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.WRAP_CONTENT,
        Gravity.BOTTOM,
      ).apply {
        setMargins(dp(28), 0, dp(28), dp(72))
      },
    )
    setContentView(root)
    configureSystemBars()

    titleWrap.animate()
      .alpha(1f)
      .translationY(0f)
      .setDuration(420)
      .setInterpolator(OvershootInterpolator(0.9f))
      .withEndAction {
        reveal.animate()
          .translationX(resources.displayMetrics.widthPixels.toFloat())
          .setDuration(420)
          .withEndAction {
            subtitle.animate()
              .alpha(1f)
              .translationY(0f)
              .setDuration(200)
              .start()
          }
          .start()
      }
      .start()

    uiHandler.postDelayed({
      root.animate()
        .alpha(0f)
        .setDuration(200)
        .withEndAction { finishSplash() }
        .start()
    }, 1150)
  }

  private fun renderDevices() {
    if (!::deviceList.isInitialized) return
    deviceList.removeAllViews()
    if (::deviceCountText.isInitialized) {
      deviceCountText.text = if (devices.isEmpty()) "0 found" else "${devices.size} found"
    }
    if (devices.isEmpty()) {
      deviceList.addView(emptyCard("Tap Scan for bike while your Pulsar ignition is on"))
      return
    }
    devices.forEach { (address, name) ->
      val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(12), dp(12), dp(12))
        background = rippleCard(SURFACE_CARD, dp(16), BORDER_DEFAULT)
        isClickable = true
        isFocusable = true
        setOnClickListener { registerBike(address, name) }

        val infoCol = LinearLayout(this@MainActivity).apply {
          orientation = LinearLayout.VERTICAL
          addView(
            TextView(this@MainActivity).apply {
              text = name
              textSize = 15f
              typeface = Typeface.DEFAULT_BOLD
              setTextColor(TEXT_PRIMARY)
              maxLines = 1
              ellipsize = TextUtils.TruncateAt.END
            },
          )
          addView(
            TextView(this@MainActivity).apply {
              text = address
              textSize = 12f
              typeface = Typeface.MONOSPACE
              setTextColor(TEXT_MUTED)
              setPadding(0, dp(2), 0, 0)
            },
          )
        }
        addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        addView(
          TextView(this@MainActivity).apply {
            text = "Pair"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = cardDrawable(ACCENT_RED, dp(14), null)
          },
        )
      }
      deviceList.addView(
        row,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
          setMargins(0, 0, 0, dp(8))
        },
      )
    }
  }

  private fun renderRegisteredBike() {
    if (!::registeredBikePanel.isInitialized) return
    registeredBikePanel.removeAllViews()
    val address = registeredBikeAddress()
    val name = registeredBikeName()
    if (address.isBlank()) {
      registeredBikePanel.addView(emptyCard("No bike registered yet. Scan below to pair your Pulsar."))
      return
    }

    val isConnected = currentState == "CONNECTED"
    val cardBorder = if (isConnected) Color.argb(120, 34, 197, 94) else BORDER_DEFAULT

    val hero = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(16), dp(15), dp(16), dp(15))
      background = cardDrawable(SURFACE_CARD_ELEVATED, dp(18), cardBorder)

      val topRow = LinearLayout(this@MainActivity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL

        val badge = TextView(this@MainActivity).apply {
          text = "BLE"
          textSize = 11f
          typeface = Typeface.DEFAULT_BOLD
          gravity = Gravity.CENTER
          setTextColor(if (isConnected) Color.rgb(134, 239, 172) else TEXT_SECONDARY)
          background = cardDrawable(
            if (isConnected) Color.argb(35, 34, 197, 94) else Color.rgb(28, 36, 52),
            dp(12),
            if (isConnected) Color.argb(110, 34, 197, 94) else BORDER_DEFAULT,
          )
        }
        addView(badge, LinearLayout.LayoutParams(dp(42), dp(42)).apply {
          setMargins(0, 0, dp(12), 0)
        })

        val metaCol = LinearLayout(this@MainActivity).apply {
          orientation = LinearLayout.VERTICAL
          addView(
            TextView(this@MainActivity).apply {
              text = name.ifBlank { "Casper bike" }
              textSize = 17f
              typeface = Typeface.DEFAULT_BOLD
              setTextColor(TEXT_PRIMARY)
            },
          )
          addView(
            TextView(this@MainActivity).apply {
              text = address
              textSize = 12f
              typeface = Typeface.MONOSPACE
              setTextColor(TEXT_MUTED)
              setPadding(0, dp(2), 0, 0)
            },
          )
        }
        addView(metaCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
      }
      addView(topRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        setMargins(0, 0, 0, dp(14))
      })

      val buttonsRow = LinearLayout(this@MainActivity).apply {
        orientation = LinearLayout.HORIZONTAL

        val primaryLabel = if (isConnected) "Disconnect" else "Connect Now"
        val primaryStyle = if (isConnected) ButtonStyle.SECONDARY else ButtonStyle.PRIMARY
        val primaryBtn = actionButton(primaryLabel, style = primaryStyle, compact = true) {
          if (isConnected) {
            serviceAction(BikeBridgeService.ACTION_DISCONNECT_BIKE)
          } else {
            serviceAction(BikeBridgeService.ACTION_CONNECT) {
              putExtra(BikeBridgeService.EXTRA_ADDRESS, address)
            }
          }
        }
        addView(
          primaryBtn,
          LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.5f).apply {
            setMargins(0, 0, dp(8), 0)
          },
        )

        val forgetBtn = actionButton("Forget", style = ButtonStyle.DANGER_SUBTLE, compact = true) {
          prefs.edit()
            .remove(PREF_REGISTERED_ADDRESS)
            .remove(PREF_REGISTERED_NAME)
            .apply()
          serviceAction(BikeBridgeService.ACTION_FORGET_REGISTERED)
          renderRegisteredBike()
          updateStatusUi()
        }
        addView(
          forgetBtn,
          LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
      }
      addView(buttonsRow)
    }

    registeredBikePanel.addView(hero)
  }

  private fun registerBike(address: String, name: String) {
    prefs.edit()
      .putString(PREF_REGISTERED_ADDRESS, address)
      .putString(PREF_REGISTERED_NAME, name.ifBlank { address })
      .apply()
    renderRegisteredBike()
    updateStatusUi()
    serviceAction(BikeBridgeService.ACTION_REGISTER) {
      putExtra(BikeBridgeService.EXTRA_ADDRESS, address)
      putExtra(BikeBridgeService.EXTRA_NAME, name)
    }
  }

  private fun registeredBikeAddress(): String =
    prefs.getString(PREF_REGISTERED_ADDRESS, "").orEmpty()

  private fun registeredBikeName(): String =
    prefs.getString(PREF_REGISTERED_NAME, "").orEmpty()

  private fun refreshSetup() {
    if (!::setupList.isInitialized) return
    setupList.removeAllViews()

    val runtimeReady = hasRequiredPermissions()
    val notificationReady = hasNotificationAccess()
    val allReady = runtimeReady && notificationReady && bridgeStarted

    if (allReady && !setupExpanded) {
      val summary = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(11), dp(12), dp(11))
        background = rippleCard(Color.argb(26, 34, 197, 94), dp(16), Color.argb(90, 34, 197, 94))
        isClickable = true
        isFocusable = true
        setOnClickListener {
          setupExpanded = true
          refreshSetup()
        }

        addView(
          TextView(this@MainActivity).apply {
            text = "✓"
            gravity = Gravity.CENTER
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(134, 239, 172))
            background = cardDrawable(Color.argb(40, 34, 197, 94), dp(12), Color.argb(120, 34, 197, 94))
          },
          LinearLayout.LayoutParams(dp(26), dp(26)).apply { setMargins(0, 0, dp(10), 0) },
        )

        addView(
          TextView(this@MainActivity).apply {
            text = "Permissions, notifications & bridge ready"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(209, 250, 229))
          },
          LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )

        addView(
          TextView(this@MainActivity).apply {
            text = "Details"
            textSize = 12f
            setTextColor(Color.rgb(134, 239, 172))
            setPadding(dp(8), dp(4), dp(4), dp(4))
          },
        )
      }
      setupList.addView(summary)
    } else {
      val header = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(sectionHeader("Setup"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (allReady) {
          addView(
            chipButton("Hide") {
              setupExpanded = false
              refreshSetup()
            },
          )
        }
      }
      setupList.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        setMargins(0, 0, 0, dp(6))
      })

      setupList.addView(
        setupStep(
          number = "1",
          title = "Phone permissions",
          detail = if (runtimeReady) "Bluetooth, contacts, calls & status granted." else "Required for BLE scan, caller ID & call controls.",
          done = runtimeReady,
          actionLabel = if (runtimeReady) "Ready" else "Allow",
        ) {
          requestRuntimePermissions()
        },
      )
      setupList.addView(
        setupStep(
          number = "2",
          title = "Notification access",
          detail = if (notificationReady) "Google Maps, music & alerts enabled." else "Needed for Maps turn-by-turn, music & messages.",
          done = notificationReady,
          actionLabel = if (notificationReady) "Ready" else "Open",
        ) {
          startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        },
      )
      setupList.addView(
        setupStep(
          number = "3",
          title = "Bridge service",
          detail = if (bridgeStarted) "Foreground BLE service running." else "Starts the persistent speedo bridge service.",
          done = bridgeStarted,
          actionLabel = if (bridgeStarted) "Running" else "Start",
        ) {
          if (runtimeReady) {
            startBridgeService()
            serviceAction(BikeBridgeService.ACTION_STATUS)
          } else {
            requestRuntimePermissions()
          }
        },
      )
    }

    if (::scanButton.isInitialized) {
      val ready = readyToScan()
      scanButton.alpha = if (ready) 1f else 0.55f
      scanButton.text = if (ready) "Scan for bike" else "Finish setup"
    }
  }

  private fun readyToScan(): Boolean =
    hasRequiredPermissions() && bridgeStarted

  private fun hasNotificationAccess(): Boolean {
    val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
    return !flat.isNullOrBlank() && flat.contains(packageName)
  }

  private fun addLog(message: String) {
    if (message.isBlank() || !::logList.isInitialized) return
    logLines.add(0, message)
    while (logLines.size > 50) {
      logLines.removeAt(logLines.size - 1)
    }
    renderLogs()
  }

  private fun renderLogs() {
    if (!::logList.isInitialized) return
    logList.removeAllViews()
    if (logLines.isEmpty()) {
      logList.addView(
        TextView(this).apply {
          text = "No events yet"
          textSize = 12f
          typeface = Typeface.MONOSPACE
          setTextColor(TEXT_MUTED)
        },
      )
      return
    }
    logLines.forEach { entry ->
      val color = when {
        "CONNECTED" in entry || "READY" in entry || "BLUETOOTH ON" in entry -> Color.rgb(134, 239, 172)
        "ERROR" in entry || "FAILED" in entry || "OFF" in entry || "MISSING" in entry -> Color.rgb(252, 165, 165)
        else -> Color.rgb(176, 188, 206)
      }
      logList.addView(
        TextView(this).apply {
          text = entry
          textSize = 11.5f
          typeface = Typeface.MONOSPACE
          setTextColor(color)
          setPadding(0, dp(2), 0, dp(2))
        },
      )
    }
  }

  private enum class ButtonStyle {
    PRIMARY,
    SECONDARY,
    DANGER_SUBTLE,
  }

  private fun actionButton(
    label: String,
    style: ButtonStyle = ButtonStyle.PRIMARY,
    compact: Boolean = false,
    onClick: () -> Unit,
  ): TextView {
    val (bgColor, strokeColor, textColor) = when (style) {
      ButtonStyle.PRIMARY -> Triple(ACCENT_RED, null, Color.WHITE)
      ButtonStyle.SECONDARY -> Triple(SURFACE_BUTTON, BORDER_DEFAULT, TEXT_PRIMARY)
      ButtonStyle.DANGER_SUBTLE -> Triple(Color.rgb(34, 20, 24), Color.rgb(96, 40, 48), Color.rgb(252, 165, 165))
    }
    return TextView(this).apply {
      text = label
      gravity = Gravity.CENTER
      textSize = if (compact) 14f else 15f
      typeface = Typeface.DEFAULT_BOLD
      setTextColor(textColor)
      minHeight = dp(if (compact) 44 else 50)
      setPadding(dp(14), dp(10), dp(14), dp(10))
      background = rippleCard(bgColor, dp(16), strokeColor)
      isClickable = true
      isFocusable = true
      setOnClickListener { onClick() }
    }
  }

  private fun chipButton(
    label: String,
    onClick: () -> Unit,
  ): TextView =
    TextView(this).apply {
      text = label
      textSize = 11.5f
      typeface = Typeface.DEFAULT_BOLD
      setTextColor(TEXT_SECONDARY)
      setPadding(dp(11), dp(5), dp(11), dp(5))
      background = rippleCard(SURFACE_BUTTON, dp(12), BORDER_DEFAULT)
      isClickable = true
      isFocusable = true
      setOnClickListener { onClick() }
    }

  private fun setupStep(
    number: String,
    title: String,
    detail: String,
    done: Boolean,
    actionLabel: String,
    onClick: () -> Unit,
  ): LinearLayout =
    LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(12), dp(11), dp(12), dp(11))
      background = rippleCard(
        if (done) Color.argb(24, 34, 197, 94) else SURFACE_CARD,
        dp(16),
        if (done) Color.argb(95, 34, 197, 94) else BORDER_DEFAULT,
      )
      isClickable = true
      isFocusable = true
      setOnClickListener {
        onClick()
        uiHandler.postDelayed({ refreshSetup() }, 350)
      }
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
      ).apply {
        setMargins(0, 0, 0, dp(8))
      }

      addView(
        TextView(this@MainActivity).apply {
          text = if (done) "✓" else number
          gravity = Gravity.CENTER
          textSize = 13f
          typeface = Typeface.DEFAULT_BOLD
          setTextColor(if (done) Color.rgb(134, 239, 172) else TEXT_PRIMARY)
          background = cardDrawable(
            if (done) Color.argb(40, 34, 197, 94) else Color.rgb(30, 38, 54),
            dp(14),
            if (done) Color.argb(120, 34, 197, 94) else BORDER_DEFAULT,
          )
        },
        LinearLayout.LayoutParams(dp(30), dp(30)),
      )

      addView(
        LinearLayout(this@MainActivity).apply {
          orientation = LinearLayout.VERTICAL
          setPadding(dp(12), 0, dp(10), 0)
          addView(
            TextView(this@MainActivity).apply {
              text = title
              textSize = 14f
              typeface = Typeface.DEFAULT_BOLD
              setTextColor(TEXT_PRIMARY)
            },
          )
          addView(
            TextView(this@MainActivity).apply {
              text = detail
              textSize = 12f
              setTextColor(TEXT_MUTED)
              setPadding(0, dp(2), 0, 0)
            },
          )
        },
        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
      )

      addView(
        TextView(this@MainActivity).apply {
          text = actionLabel
          gravity = Gravity.CENTER
          textSize = 12f
          typeface = Typeface.DEFAULT_BOLD
          setTextColor(if (done) Color.rgb(134, 239, 172) else Color.WHITE)
          setPadding(dp(12), dp(7), dp(12), dp(7))
          background = cardDrawable(
            if (done) Color.TRANSPARENT else ACCENT_RED,
            dp(12),
            if (done) Color.argb(90, 34, 197, 94) else null,
          )
        },
      )
    }

  private fun emptyCard(label: String): TextView =
    TextView(this).apply {
      text = label
      textSize = 13f
      setTextColor(TEXT_MUTED)
      setPadding(dp(16), dp(14), dp(16), dp(14))
      background = cardDrawable(SURFACE_CARD, dp(16), BORDER_SUBTLE)
    }

  private fun sectionHeader(title: String): TextView =
    TextView(this).apply {
      text = title
      textSize = 14f
      typeface = Typeface.DEFAULT_BOLD
      setTextColor(TEXT_SECONDARY)
      setPadding(dp(2), 0, 0, 0)
    }

  private fun fullWidth(): LinearLayout.LayoutParams =
    LinearLayout.LayoutParams(
      LinearLayout.LayoutParams.MATCH_PARENT,
      LinearLayout.LayoutParams.WRAP_CONTENT,
    )

  private fun statusBarPadding(): Int {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      val inset = window.decorView.rootWindowInsets
        ?.getInsets(WindowInsets.Type.statusBars())
        ?.top ?: 0
      if (inset > 0) return inset
    }
    val id = resources.getIdentifier("status_bar_height", "dimen", "android")
    return if (id > 0) resources.getDimensionPixelSize(id) else 0
  }

  private fun dp(value: Int): Int =
    (value * resources.displayMetrics.density).toInt()

  private fun cardDrawable(
    color: Int,
    radius: Int,
    stroke: Int?,
  ): GradientDrawable =
    GradientDrawable().apply {
      setColor(color)
      cornerRadius = radius.toFloat()
      if (stroke != null) {
        setStroke(dp(1), stroke)
      }
    }

  private fun rippleCard(
    color: Int,
    radius: Int,
    stroke: Int?,
  ): Drawable {
    val content = cardDrawable(color, radius, stroke)
    val mask = GradientDrawable().apply {
      setColor(Color.WHITE)
      cornerRadius = radius.toFloat()
    }
    return RippleDrawable(
      ColorStateList.valueOf(Color.argb(46, 255, 255, 255)),
      content,
      mask,
    )
  }

  private fun startBridgeService() {
    startForegroundService(Intent(this, BikeBridgeService::class.java))
    bridgeStarted = true
    if (::statusPillText.isInitialized && statusPillText.text.isBlank()) {
      updateStatusUi()
    }
    refreshSetup()
  }

  private fun openGoogleMaps() {
    val launchIntent = packageManager.getLaunchIntentForPackage("com.google.android.apps.maps")
    if (launchIntent != null) {
      startActivity(launchIntent)
      return
    }
    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=")))
  }

  private fun serviceAction(
    action: String,
    configure: Intent.() -> Unit = {},
  ) {
    val intent = Intent(this, BikeBridgeService::class.java).setAction(action)
    intent.configure()
    startForegroundService(intent)
  }

  @SuppressLint("UnspecifiedRegisterReceiverFlag")
  private fun registerInternalReceiver(filter: IntentFilter) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
    } else {
      registerReceiver(receiver, filter)
    }
  }

  private fun requestRuntimePermissions() {
    val permissions = mutableListOf(
      Manifest.permission.ANSWER_PHONE_CALLS,
      Manifest.permission.READ_CALL_LOG,
      Manifest.permission.READ_CONTACTS,
      Manifest.permission.READ_PHONE_STATE,
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      permissions += Manifest.permission.BLUETOOTH_SCAN
      permissions += Manifest.permission.BLUETOOTH_CONNECT
    } else {
      permissions += Manifest.permission.ACCESS_FINE_LOCATION
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      permissions += Manifest.permission.POST_NOTIFICATIONS
    }

    val toRequest = permissions
      .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
      .toTypedArray()

    if (toRequest.isNotEmpty()) {
      requestPermissions(toRequest, 100)
    }
  }

  private data class Quad(
    val label: String,
    val dotColor: Int,
    val borderColor: Int,
    val detail: String,
  )

  companion object {
    private val BG_TOP = Color.rgb(7, 9, 14)
    private val BG_MID = Color.rgb(12, 16, 24)
    private val BG_BOTTOM = Color.rgb(7, 9, 14)
    private val SURFACE_CARD = Color.rgb(18, 23, 34)
    private val SURFACE_CARD_ELEVATED = Color.rgb(22, 29, 43)
    private val SURFACE_BUTTON = Color.rgb(27, 34, 48)
    private val SURFACE_INSET = Color.rgb(9, 12, 18)
    private val BORDER_DEFAULT = Color.rgb(34, 43, 59)
    private val BORDER_SUBTLE = Color.rgb(26, 33, 46)
    private val TEXT_PRIMARY = Color.rgb(248, 250, 252)
    private val TEXT_SECONDARY = Color.rgb(203, 213, 225)
    private val TEXT_MUTED = Color.rgb(142, 155, 176)
    private val ACCENT_RED = Color.rgb(225, 29, 46)
    private val ACCENT_GREEN = Color.rgb(34, 197, 94)
    private val ACCENT_AMBER = Color.rgb(245, 158, 11)
    private const val PREFS_NAME = "casper_bridge"
    private const val PREF_REGISTERED_ADDRESS = "registered_address"
    private const val PREF_REGISTERED_NAME = "registered_name"
  }
}
