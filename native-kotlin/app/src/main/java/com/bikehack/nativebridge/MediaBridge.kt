package com.bikehack.nativebridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.SystemClock
import android.provider.Settings
import android.telecom.TelecomManager
import android.text.TextUtils
import android.view.KeyEvent
import java.util.Locale
import kotlin.math.roundToInt

class MediaBridge(
  private val context: Context,
  private val mainHandler: Handler,
  private val onLog: (String) -> Unit,
  private val onMusicUpdated: (MusicState) -> Unit,
  private val onVolumeAdjusted: () -> Unit,
) {
  private val audio: AudioManager by lazy {
    context.getSystemService(AudioManager::class.java)
  }
  private val telecom: TelecomManager by lazy {
    context.getSystemService(TelecomManager::class.java)
  }
  private val mediaSessions: MediaSessionManager by lazy {
    context.getSystemService(MediaSessionManager::class.java)
  }

  var music: MusicState = MusicState()
    private set

  private var mediaController: MediaController? = null
  private var mediaPermissionWarned = false

  private val mediaCallback = object : MediaController.Callback() {
    override fun onMetadataChanged(metadata: MediaMetadata?) {
      updateFromController()
    }

    override fun onPlaybackStateChanged(state: PlaybackState?) {
      updateFromController()
    }

    override fun onSessionDestroyed() {
      mediaController = null
      music = MusicState()
      refreshController()
    }
  }

  private val sessionsChanged =
    MediaSessionManager.OnActiveSessionsChangedListener {
      refreshController()
    }

  fun start() {
    if (isNotificationAccessEnabled()) {
      refreshController()
    } else {
      onLog("ENABLE NOTIFICATION ACCESS FOR MUSIC")
      mediaPermissionWarned = true
    }
    try {
      mediaSessions.addOnActiveSessionsChangedListener(
        sessionsChanged,
        ComponentName(context, BikeNotificationListenerService::class.java),
        mainHandler,
      )
    } catch (error: Exception) {
      onLog("MEDIA LISTENER ERROR ${error.message}")
    }
  }

  fun stop() {
    mediaController?.unregisterCallback(mediaCallback)
    mediaController = null
    try {
      mediaSessions.removeOnActiveSessionsChangedListener(sessionsChanged)
    } catch (_: Exception) {
    }
  }

  fun refresh(forceLog: Boolean = false) {
    if (isNotificationAccessEnabled()) {
      mediaPermissionWarned = false
      refreshController()
      if (forceLog) {
        onLog("MUSIC REFRESH ${music.title.ifBlank { "none" }}")
      }
    } else {
      music = MusicState()
      onMusicUpdated(music)
      if (!mediaPermissionWarned || forceLog) {
        onLog("ENABLE NOTIFICATION ACCESS FOR MUSIC")
        mediaPermissionWarned = true
      }
    }
  }

  fun updateFromNotification(token: MediaSession.Token?, title: String, text: String): Boolean {
    if (token != null) {
      setMediaController(MediaController(context, token))
      onLog("MEDIA SESSION FROM NOTIFICATION")
      return false
    }
    if (title.isNotBlank() || text.isNotBlank()) {
      music = MusicState(
        title = title.ifBlank { text },
        artist = text.takeIf { title.isNotBlank() }.orEmpty(),
        playStatus = Packets.PLAYING,
      )
      onMusicUpdated(music)
      onLog("MEDIA NOTIFICATION ${music.title.take(32)}")
      return true
    }
    return false
  }

  fun handleControlButtons(previous: ByteArray, current: ByteArray) {
    val volume = current[0].toInt() and 0x0f
    if ((previous[0].toInt() and 0x0f) != volume && volume > 0) {
      setVolumeLevel(volume)
      onLog("BIKE VOLUME $volume")
      onVolumeAdjusted()
    }
    if (changed(previous, current, BYTE_RESUME_SONG)) mediaCommand("play")
    if (changed(previous, current, BYTE_PAUSE_SONG)) mediaCommand("pause")
    if (changed(previous, current, BYTE_SKIP_NEXT)) mediaCommand("next")
    if (changed(previous, current, BYTE_SKIP_PREV)) mediaCommand("previous")
    if (changed(previous, current, BYTE_STOP_SONG)) mediaCommand("stop")
    if (changed(previous, current, BYTE_LAUNCH_MEDIA)) {
      if (mediaController == null || music.playStatus != Packets.PLAYING) {
        mediaCommand("play")
      }
    }
  }

  fun resetButtonState() {
    // Control bytes are edge-detected on change against lastControl in BikeBridgeService.
  }

  fun currentVolumeLevel(): Int {
    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
    return ((current / max.toFloat()) * 10f).roundToInt().coerceIn(0, 10)
  }

  @Suppress("DEPRECATION")
  fun isWiredHeadsetConnected(): Boolean = audio.isWiredHeadsetOn

  private fun refreshController() {
    try {
      val controller = mediaSessions
        .getActiveSessions(ComponentName(context, BikeNotificationListenerService::class.java))
        .firstOrNull()

      if (controller == null) {
        if (mediaController != null) {
          updateFromController()
        } else {
          music = MusicState()
          onMusicUpdated(music)
        }
        return
      }
      if (controller == mediaController) {
        updateFromController()
        return
      }
      setMediaController(controller)
    } catch (error: Exception) {
      onLog("MEDIA ERROR ${error.message}")
    }
  }

  private fun setMediaController(controller: MediaController) {
    if (controller == mediaController) {
      updateFromController()
      return
    }
    mediaController?.unregisterCallback(mediaCallback)
    mediaController = controller
    mediaController?.registerCallback(mediaCallback, mainHandler)
    updateFromController()
  }

  private fun updateFromController() {
    val controller = mediaController ?: run {
      music = MusicState()
      onMusicUpdated(music)
      return
    }
    val metadata = controller.metadata
    val state = controller.playbackState
    val playStatus = when (state?.state ?: PlaybackState.STATE_NONE) {
      PlaybackState.STATE_PLAYING -> Packets.PLAYING
      PlaybackState.STATE_NONE -> Packets.PLAY_NONE
      else -> Packets.PLAY_PAUSED
    }
    music = MusicState(
      title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "",
      album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: "",
      artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "",
      currentSeconds = (playbackPosition(state) / 1000L).toInt(),
      totalSeconds = ((metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L) / 1000L).toInt(),
      playStatus = playStatus,
    )
    onMusicUpdated(music)
  }

  private fun playbackPosition(state: PlaybackState?): Long {
    if (state == null) return 0L
    if (state.state != PlaybackState.STATE_PLAYING) return state.position
    val elapsed = SystemClock.elapsedRealtime() - state.lastPositionUpdateTime
    return state.position + (elapsed * state.playbackSpeed).toLong()
  }

  private fun mediaCommand(action: String) {
    refreshController()
    val controls = mediaController?.transportControls
    when (action) {
      "play" -> if (controls != null) controls.play() else mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
      "pause" -> if (controls != null) controls.pause() else mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
      "next" -> if (controls != null) controls.skipToNext() else mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
      "previous" -> {
        if (controls != null) {
          controls.skipToPrevious()
          if (music.currentSeconds >= 4) {
            controls.skipToPrevious()
          }
        } else {
          mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        }
      }
      "stop" -> if (controls != null) controls.stop() else mediaKey(KeyEvent.KEYCODE_MEDIA_STOP)
    }
    onLog("BIKE ${action.uppercase(Locale.US)}")
  }

  private fun mediaKey(keyCode: Int) {
    audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
    audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
  }

  @SuppressLint("MissingPermission")
  private fun setVolumeLevel(level: Int) {
    val cleanLevel = level.coerceIn(1, 10)
    val inCall = context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
      PackageManager.PERMISSION_GRANTED && telecom.isInCall
    val stream = if (inCall) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
    val max = audio.getStreamMaxVolume(stream)
    val target = (cleanLevel * (max / 10.0f)).roundToInt().coerceIn(0, max)
    audio.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
  }

  private fun isNotificationAccessEnabled(): Boolean {
    val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
    return !TextUtils.isEmpty(flat) && flat.contains(context.packageName)
  }

  private fun changed(previous: ByteArray, current: ByteArray, index: Int): Boolean =
    previous[index] != current[index]

  companion object {
    const val BYTE_RESUME_SONG = 6
    const val BYTE_PAUSE_SONG = 7
    const val BYTE_SKIP_NEXT = 8
    const val BYTE_SKIP_PREV = 9
    const val BYTE_STOP_SONG = 10
    const val BYTE_LAUNCH_MEDIA = 13
  }
}
