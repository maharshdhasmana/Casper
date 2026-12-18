package com.bikehack.nativebridge

data class MusicState(
  val title: String = "",
  val album: String = "",
  val artist: String = "",
  val currentSeconds: Int = 0,
  val totalSeconds: Int = 0,
  val playStatus: Int = Packets.PLAY_NONE,
)
