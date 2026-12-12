package com.tytalk.sdk

/**
 * Audio volume stream mode matching GME `sound_type` semantics:
 * - [COMMUNICATION] (0): MODE_IN_COMMUNICATION + STREAM_VOICE_CALL (aggressive hardware AEC)
 * - [MEDIA] (1): MODE_NORMAL + STREAM_MUSIC (hardware volume keys adjust media volume; crisp music)
 */
enum class SoundType(val value: Int) {
    COMMUNICATION(0),
    MEDIA(1);

    companion object {
        @JvmStatic
        fun fromValue(v: Int): SoundType = if (v == 1) MEDIA else COMMUNICATION
    }
}

/** Preferred or active mobile audio output route. */
enum class AudioRoute {
    AUTO,
    SPEAKER,
    EARPIECE,
    BLUETOOTH,
    WIRED_HEADSET
}

enum class ConnectionState {
    IDLE,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    DISCONNECTED,
    FAILED
}

enum class InterruptionPhase {
    BEGAN,
    ENDED
}

enum class MusicPlaybackState {
    IDLE,
    PLAYING,
    PAUSED,
    STOPPED,
    COMPLETED,
    ERROR
}

data class IceServer @JvmOverloads constructor(
    val urls: List<String>,
    val username: String? = null,
    val credential: String? = null
)

data class SlotGrant(
    val slot: Int,
    val uid: String,
    val sourceKind: String = "mic",
    val epoch: Long = 1L,
    val expiresAt: Long = 0L
)

data class ChatMessage(
    val id: String,
    val roomId: String? = null,
    val uid: String,
    val role: String? = null,
    val text: String,
    val sentAt: Long = 0L
)

data class HandRaise(
    val uid: String,
    val raisedAt: Long = 0L
)

/** Real-time speaking volume correlated to a room participant UID (0..100, matching GME USER_VOLUMES). */
data class UserVolume(
    val uid: String,
    val slot: Int,
    val volume: Int,
    val isLocal: Boolean,
    val isSpeaking: Boolean
)

data class RegionProbeItem(
    val region: String,
    val endpoint: String,
    val ok: Boolean,
    val rttMs: Int?,
    val error: String? = null
)

data class RegionProbeResult(
    val bestRegion: String,
    val rttMs: Int?,
    val results: List<RegionProbeItem>
)

data class ListenResponse(
    val sessionId: String,
    val nodeId: String,
    val nodeRegion: String,
    val homeRegion: String,
    val answerSdp: String,
    val slotCount: Int,
    val roomEpoch: Long,
    val expiresAt: Long,
    val grants: List<SlotGrant>,
    val iceServers: List<IceServer>
)

data class PublishResponse(
    val sessionId: String,
    val nodeId: String,
    val nodeRegion: String,
    val homeRegion: String,
    val slot: Int,
    val slotEpoch: Long,
    val bitrateBps: Int,
    val answerSdp: String,
    val roomEpoch: Long,
    val expiresAt: Long,
    val grants: List<SlotGrant>,
    val iceServers: List<IceServer>
)

data class TytalkRoomConfig @JvmOverloads constructor(
    val baseUrl: String,
    val roomToken: String,
    val uid: String = "",
    val slotCount: Int = 8,
    val preferredRegion: String? = null,
    val soundType: SoundType = SoundType.COMMUNICATION,
    val audioRoute: AudioRoute = AudioRoute.AUTO,
    val autoReconnect: Boolean = true,
    /** Speaking volume callback polling interval in ms (default 400ms, matching GME). */
    val volumeIntervalMs: Long = 400L,
    /** Normalized threshold (0..100) above which [UserVolume.isSpeaking] is true. */
    val speakingThreshold: Int = 6,
    val iceServers: List<IceServer> = emptyList()
)

class TytalkException(val statusCode: Int, message: String) : RuntimeException(message)

/** Java- and Kotlin-friendly listener interface for room events, audio routes, interruptions, and speaking volumes. */
interface TytalkRoomListener {
    fun onJoined(nodeId: String, region: String, homeRegion: String) {}
    fun onConnectionStateChanged(side: String, state: ConnectionState) {}
    fun onSlotsUpdated(grants: List<SlotGrant>, roomEpoch: Long) {}
    fun onUserVolumes(volumes: List<UserVolume>) {}
    fun onAudioRouteChanged(route: AudioRoute) {}
    fun onSoundTypeChanged(soundType: SoundType) {}
    fun onAudioInterruption(phase: InterruptionPhase, shouldResume: Boolean) {}
    fun onChatMessage(message: ChatMessage) {}
    fun onHandsUpdated(hands: List<HandRaise>) {}
    fun onMusicStateChanged(state: MusicPlaybackState) {}
    fun onMusicCompleted() {}
    fun onMusicError(error: Throwable) {}
    fun onRoomEnded(reason: String) {}
    fun onError(error: Throwable) {}
}
