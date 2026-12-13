package com.tytalk.sdk

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Official native Android room client for tytalk with full GME/Agora voice feature parity:
 * - `sound_type` switching ([SoundType.COMMUNICATION] vs [SoundType.MEDIA])
 * - Speaker / Earpiece / Bluetooth / Wired Headset route switching (API 21–35)
 * - Automatic phone-call / AudioFocus interruption pause & mic/route restoration
 * - Real-time `onUserVolumes` callback (400ms, 0..100 mapped to participant UID)
 * - Glitch-free `switchRoom(newRoomToken)` (Werewolf main room <-> night wolf sub-room)
 * - Private L-node `setMutedPeers(uids)` (zero broadcast) & `setSpeakerMuted(muted)`
 * - Global region RTT probing (`probeBestRegion`) and automatic S/L failover reconnection
 *
 * Fully Java-compatible (`@JvmOverloads`, standard listener interface) for direct drop-in
 * integration into Java/Kotlin apps like `werewolf_android`.
 */
class TytalkRoom @JvmOverloads constructor(
    config: TytalkRoomConfig,
    private val webrtcFactory: TytalkWebRTCFactory,
    private val audioController: TytalkAudioController,
    private val signaling: TytalkSignalingClient = TytalkSignalingClient(),
    private val musicController: TytalkMusicController = AndroidTytalkMusicPlayer(),
    private val ownsWebrtcFactory: Boolean = false
) {
    /** Convenience Android constructor wired directly to [LibWebRTCFactory], [AndroidTytalkAudioManager], and [AndroidTytalkMusicPlayer]. */
    constructor(context: Context, config: TytalkRoomConfig) : this(
        config = config,
        webrtcFactory = LibWebRTCFactory(context),
        audioController = AndroidTytalkAudioManager(context),
        signaling = TytalkSignalingClient(),
        musicController = AndroidTytalkMusicPlayer(),
        ownsWebrtcFactory = true
    )

    @Volatile var config: TytalkRoomConfig = config
        private set
    @Volatile var listener: TytalkRoomListener? = null
    @Volatile var isJoined: Boolean = false
        private set
    @Volatile var isSpeaking: Boolean = false
        private set
    @Volatile var isMicMuted: Boolean = false
        private set
    @Volatile var isSpeakerMuted: Boolean = false
        private set
    @Volatile var listenNodeId: String = ""
        private set
    @Volatile var publishNodeId: String = ""
        private set
    @Volatile var listenRegion: String = ""
        private set
    @Volatile var publishRegion: String = ""
        private set
    @Volatile var homeRegion: String = ""
        private set
    @Volatile var mySlot: Int = -1
        private set
    @Volatile var publishBitrateBps: Int = 32_000
        private set
    @Volatile var roomEpoch: Long = 0L
        private set
    @Volatile var grants: List<SlotGrant> = emptyList()
        private set
    @Volatile var mutedPeers: List<String> = emptyList()
        private set
    @Volatile var hands: List<HandRaise> = emptyList()
        private set

    val soundType: SoundType get() = audioController.soundType
    val activeAudioRoute: AudioRoute get() = audioController.activeRoute
    val musicState: MusicPlaybackState get() = musicController.state
    val isMusicPlaying: Boolean get() = musicController.isPlaying
    val isMusicPaused: Boolean get() = musicController.isPaused
    @Volatile var musicVolume: Int = 100
        private set

    @Volatile private var listenPC: TytalkPeerConnection? = null
    private var publishPC: TytalkPeerConnection? = null
    private var musicPC: TytalkPeerConnection? = null
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tytalk-room-worker").apply { isDaemon = true }
    }
    private var volumeFuture: ScheduledFuture<*>? = null
    private val leaving = AtomicBoolean(false)
    @Volatile private var ended = AtomicBoolean(false)
    private val reconnectingListen = AtomicBoolean(false)
    private val reconnectingPublish = AtomicBoolean(false)
    private val reconnectingMusic = AtomicBoolean(false)
    private val musicPcActive = AtomicBoolean(false)

    @Volatile private var interruptedWhileSpeaking = false
    @Volatile private var preInterruptionMicMuted = false
    @Volatile private var interruptedWhilePlayingMusic = false

    companion object {
        @JvmStatic
        @JvmOverloads
        fun probeBestRegion(
            endpoints: Map<String, String>,
            timeoutMs: Int = 1500,
            transport: TytalkHttpTransport = DefaultHttpTransport()
        ): RegionProbeResult {
            return TytalkSignalingClient(transport).probeBestRegion(endpoints, timeoutMs)
        }
    }

    init {
        bindAudioCallbacks()
        bindMusicCallbacks()
    }

    @Synchronized
    fun join(): ListenResponse {
        if (isJoined) throw TytalkException(0, "TytalkRoom already joined")
        leaving.set(false)
        ended = AtomicBoolean(false)
        audioController.activate(config.soundType, config.audioRoute)
        val resp = connectListen()
        isJoined = true
        startVolumeMonitor()
        listener?.onJoined(listenNodeId, listenRegion, homeRegion)
        listener?.onSlotsUpdated(grants, roomEpoch)
        return resp
    }

    /**
     * Seamlessly switches to another room (e.g. Werewolf main room <-> night wolf sub-room)
     * without releasing Android AudioFocus / AudioManager hardware session (zero pop/click).
     */
    @Synchronized
    @JvmOverloads
    fun switchRoom(newRoomToken: String, slotCount: Int? = null): ListenResponse {
        val keepSpeakerMuted = isSpeakerMuted
        teardownMediaSessionsOnly()
        config = config.copy(
            roomToken = newRoomToken,
            slotCount = slotCount?.coerceIn(1, 20) ?: config.slotCount
        )
        leaving.set(false)
        ended = AtomicBoolean(false)
        if (!audioController.isActive) {
            audioController.activate(config.soundType, config.audioRoute)
        }
        val resp = connectListen()
        isJoined = true
        if (keepSpeakerMuted) setSpeakerMuted(true)
        startVolumeMonitor()
        listener?.onJoined(listenNodeId, listenRegion, homeRegion)
        listener?.onSlotsUpdated(grants, roomEpoch)
        return resp
    }

    @Synchronized
    fun leave() {
        leaving.set(true)
        teardownMediaSessionsOnly()
        audioController.deactivate()
        listener?.onConnectionStateChanged("listen", ConnectionState.DISCONNECTED)
    }

    @Synchronized
    fun startSpeaking(): PublishResponse {
        if (!isJoined) throw TytalkException(0, "Join room before speaking")
        val resp = connectPublish(sourceKind = "mic", force = false)
        isSpeaking = true
        isMicMuted = false
        return resp
    }

    @Synchronized
    fun stopSpeaking() {
        publishPC?.close()
        publishPC = null
        isSpeaking = false
        mySlot = -1
        publishNodeId = ""
        publishRegion = ""
        runCatching { signaling.unpublish(config.baseUrl, config.roomToken, "mic") }
    }

    fun setMicMuted(muted: Boolean) {
        isMicMuted = muted
        publishPC?.setLocalMicEnabled(!muted)
    }

    /** Mute or unmute all remote audio playback (matches GME `EnableSpeaker(false/true)`). */
    fun setSpeakerMuted(muted: Boolean) {
        isSpeakerMuted = muted
        listenPC?.setRemoteAudioEnabled(!muted)
        musicController.setLocalMonitorMuted(muted)
    }

    /** Privately mute specific remote publisher UIDs on L-node (zero broadcast, zero wasted downlink). */
    fun setMutedPeers(uids: List<String>): List<String> {
        val clean = uids.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(64)
        mutedPeers = clean
        sendMutedPeersOverDC()
        return clean
    }

    @Synchronized
    @JvmOverloads
    fun startMusic(force: Boolean = false): PublishResponse {
        if (!isJoined) throw TytalkException(0, "Join room before starting music")
        return connectPublish(sourceKind = "music", force = force)
    }

    /**
     * Decodes a local audio file (MP3/AAC/M4A/WAV/OGG/FLAC), plays local host monitor audio,
     * and publishes 48kHz stereo background music (`source_kind="music"`) into the room.
     * Reuses an already-active music WebRTC uplink across consecutive songs for seamless transitions.
     */
    @Synchronized
    @JvmOverloads
    fun playMusicFile(filePath: String, force: Boolean = true, volume: Int = musicVolume): Boolean {
        if (!isJoined) throw TytalkException(0, "Join room before playing music")
        val clampedVol = volume.coerceIn(0, MusicPcmMath.MAX_VOLUME)
        musicVolume = clampedVol
        val started = musicController.play(
            filePath = filePath,
            volume = clampedVol,
            soundType = config.soundType,
            localMonitorMuted = isSpeakerMuted
        )
        if (!started) return false
        if (musicPC == null || !musicPcActive.get()) {
            try {
                connectPublish(sourceKind = "music", force = force)
            } catch (e: Throwable) {
                musicController.stop()
                throw e
            }
        }
        return true
    }

    fun pauseMusic(): Boolean = musicController.pause()

    @Synchronized
    fun resumeMusic(): Boolean {
        val resumed = musicController.resume()
        if (resumed && isJoined && (musicPC == null || !musicPcActive.get())) {
            runCatching { connectPublish(sourceKind = "music", force = true) }
                .onFailure { listener?.onMusicError(it) }
        }
        return resumed
    }

    fun seekMusic(positionMs: Long): Boolean = musicController.seekTo(positionMs)

    /** Sets accompaniment volume (`0..200`, where `100` is 1.0x nominal unity gain). */
    fun setMusicVolume(volume: Int) {
        val clamped = volume.coerceIn(0, MusicPcmMath.MAX_VOLUME)
        musicVolume = clamped
        musicController.volume = clamped
    }

    fun getMusicPositionMs(): Long = musicController.currentPositionMs

    fun getMusicDurationMs(): Long = musicController.durationMs

    @Synchronized
    fun stopMusic() {
        musicController.stop()
        val hadMusicPc = musicPC != null
        musicPcActive.set(false)
        musicPC?.close()
        musicPC = null
        if (hadMusicPc) {
            runCatching { signaling.unpublish(config.baseUrl, config.roomToken, "music") }
        }
    }

    fun setSoundType(soundType: SoundType) {
        config = config.copy(soundType = soundType)
        audioController.setSoundType(soundType)
        musicController.setSoundType(soundType)
        listener?.onSoundTypeChanged(soundType)
    }

    fun setAudioRoute(route: AudioRoute) {
        config = config.copy(audioRoute = route)
        audioController.setAudioRoute(route)
    }

    fun sendChat(text: String): ChatMessage = signaling.sendChat(config.baseUrl, config.roomToken, text)

    fun setHandRaised(raised: Boolean): List<HandRaise> {
        val updated = signaling.setHandRaised(config.baseUrl, config.roomToken, raised)
        hands = updated
        listener?.onHandsUpdated(updated)
        return updated
    }

    fun release() {
        leave()
        musicController.release()
        if (ownsWebrtcFactory) {
            runCatching { webrtcFactory.dispose() }
        }
        scheduler.shutdownNow()
    }

    // --- Internal Plumbing ---

    private fun connectListen(): ListenResponse {
        listenPC?.close()
        val pc = webrtcFactory.createPeerConnection(config.iceServers)
        listenPC = pc
        pc.setRemoteAudioEnabled(!isSpeakerMuted)

        val generation = ended
        pc.onDataChannelOpen = { if (listenPC === pc) sendMutedPeersOverDC() }
        pc.onDataChannelMessage = { text ->
            if (listenPC === pc && !leaving.get() && !ended.get()) handleDataChannelMessage(pc, generation, text)
        }
        pc.onConnectionStateChange = { state ->
            if (listenPC === pc) {
                listener?.onConnectionStateChanged("listen", state)
                if (state == ConnectionState.FAILED && config.autoReconnect && !leaving.get() && !ended.get()) {
                    scheduler.execute { reconnectListen(generation) }
                }
            }
        }

        val offer = pc.createListenOffer(config.slotCount)
        val resp = signaling.negotiateListen(config.baseUrl, config.roomToken, offer, config.preferredRegion)
        if (resp.iceServers.isNotEmpty()) {
            config = config.copy(iceServers = resp.iceServers)
        }
        listenNodeId = resp.nodeId
        listenRegion = resp.nodeRegion
        homeRegion = resp.homeRegion
        roomEpoch = resp.roomEpoch
        grants = resp.grants
        pc.setRemoteAnswer(resp.answerSdp)
        return resp
    }

    private fun connectPublish(sourceKind: String, force: Boolean): PublishResponse {
        val generation = ended
        val isMusic = sourceKind == "music"
        val pc = if (isMusic) {
            webrtcFactory.createMusicPeerConnection(config.iceServers, musicController)
        } else {
            webrtcFactory.createPeerConnection(config.iceServers)
        }
        if (isMusic) {
            musicPcActive.set(false)
            musicPC?.close()
            musicPC = pc
            pc.onConnectionStateChange = { state ->
                if (musicPC === pc) {
                    if (state == ConnectionState.CONNECTED) {
                        musicPcActive.set(true)
                    } else if (state == ConnectionState.FAILED || state == ConnectionState.DISCONNECTED) {
                        musicPcActive.set(false)
                    }
                    listener?.onConnectionStateChanged("music", state)
                    if (state == ConnectionState.FAILED &&
                        (musicController.isPlaying || musicController.isPaused) &&
                        config.autoReconnect && !leaving.get() && !ended.get()
                    ) {
                        scheduler.execute { reconnectMusic(generation) }
                    }
                }
            }
        } else {
            publishPC?.close()
            publishPC = pc
            pc.onConnectionStateChange = { state ->
                if (publishPC === pc) {
                    listener?.onConnectionStateChanged("publish", state)
                    if (state == ConnectionState.FAILED && isSpeaking && config.autoReconnect && !leaving.get() && !ended.get()) {
                        scheduler.execute { reconnectPublish(generation) }
                    }
                }
            }
        }

        val offer = pc.createPublishOffer(stereoMusic = isMusic)
        val resp = signaling.negotiatePublish(config.baseUrl, config.roomToken, offer, sourceKind, force, config.preferredRegion)
        pc.setRemoteAnswer(resp.answerSdp)
        pc.setAudioSendBitrate(resp.bitrateBps)
        if (isMusic) {
            musicPcActive.set(true)
        } else {
            publishBitrateBps = resp.bitrateBps
            publishNodeId = resp.nodeId
            publishRegion = resp.nodeRegion
            mySlot = resp.slot
            if (isMicMuted) pc.setLocalMicEnabled(false)
        }
        if (resp.grants.isNotEmpty()) {
            grants = resp.grants
            listener?.onSlotsUpdated(grants, roomEpoch)
        }
        return resp
    }

    private fun reconnectListen(generation: AtomicBoolean) {
        if (generation !== ended) return
        if (!reconnectingListen.compareAndSet(false, true)) return
        try {
            listener?.onConnectionStateChanged("listen", ConnectionState.RECONNECTING)
            for (delayMs in longArrayOf(200, 500, 1000, 2000)) {
                if (leaving.get() || ended.get()) return
                val ok = runCatching { synchronized(this) {
                    if (generation !== ended || leaving.get() || ended.get()) return
                    connectListen()
                } }.isSuccess
                if (ok) {
                    listener?.onConnectionStateChanged("listen", ConnectionState.CONNECTED)
                    return
                }
                Thread.sleep(delayMs)
            }
        } catch (_: InterruptedException) {
        } finally {
            reconnectingListen.set(false)
        }
    }

    private fun isAuthDenied(err: Throwable?): Boolean {
        val code = (err as? TytalkException)?.statusCode ?: return false
        return code == 401 || code == 403
    }

    private fun stopPublishLocallyOnRevoke(err: Throwable?) {
        synchronized(this) {
            isSpeaking = false
            mySlot = -1
            publishNodeId = ""
            publishRegion = ""
            publishPC?.close()
            publishPC = null
        }
        if (err != null) listener?.onError(err)
        listener?.onConnectionStateChanged("publish", ConnectionState.DISCONNECTED)
    }

    private fun stopMusicLocallyOnRevoke(err: Throwable?) {
        synchronized(this) {
            musicPcActive.set(false)
            musicPC?.close()
            musicPC = null
            if (musicController.isPlaying || musicController.isPaused) {
                musicController.stop()
            }
        }
        if (err != null) listener?.onError(err)
        listener?.onConnectionStateChanged("music", ConnectionState.DISCONNECTED)
    }

    private fun reconnectPublish(generation: AtomicBoolean) {
        if (generation !== ended) return
        if (!reconnectingPublish.compareAndSet(false, true)) return
        try {
            listener?.onConnectionStateChanged("publish", ConnectionState.RECONNECTING)
            for (delayMs in longArrayOf(200, 600, 1200, 2000)) {
                if (!isSpeaking || leaving.get() || ended.get()) return
                val res = runCatching { synchronized(this) {
                    if (generation !== ended || leaving.get() || ended.get()) return
                    connectPublish("mic", false)
                } }
                if (res.isSuccess) {
                    listener?.onConnectionStateChanged("publish", ConnectionState.CONNECTED)
                    return
                }
                val err = res.exceptionOrNull()
                if (isAuthDenied(err)) {
                    stopPublishLocallyOnRevoke(err)
                    return
                }
                Thread.sleep(delayMs)
            }
        } catch (_: InterruptedException) {
        } finally {
            reconnectingPublish.set(false)
        }
    }

    private fun reconnectMusic(generation: AtomicBoolean) {
        if (generation !== ended) return
        if (!reconnectingMusic.compareAndSet(false, true)) return
        try {
            listener?.onConnectionStateChanged("music", ConnectionState.RECONNECTING)
            for (delayMs in longArrayOf(200, 600, 1200, 2000)) {
                if ((!musicController.isPlaying && !musicController.isPaused) || leaving.get() || ended.get()) return
                val res = runCatching { synchronized(this) {
                    if (generation !== ended || leaving.get() || ended.get()) return
                    connectPublish("music", true)
                } }
                if (res.isSuccess) {
                    listener?.onConnectionStateChanged("music", ConnectionState.CONNECTED)
                    return
                }
                val err = res.exceptionOrNull()
                if (isAuthDenied(err)) {
                    stopMusicLocallyOnRevoke(err)
                    return
                }
                Thread.sleep(delayMs)
            }
        } catch (_: InterruptedException) {
        } finally {
            reconnectingMusic.set(false)
        }
    }

    private fun sendMutedPeersOverDC() {
        val pc = listenPC ?: return
        val payload = JSONObject()
            .put("type", "mute_peers")
            .put("uids", JSONArray(mutedPeers))
        pc.sendDataChannelText(payload.toString())
    }

    private fun handleDataChannelMessage(source: TytalkPeerConnection, generation: AtomicBoolean, text: String) {
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (obj.optString("type")) {
            "slots" -> {
                grants = signaling.parseGrants(obj.optJSONArray("grants"))
                val ep = obj.optLong("room_epoch", 0L)
                if (ep > 0L) roomEpoch = ep
                listener?.onSlotsUpdated(grants, roomEpoch)
            }
            "chat" -> {
                val c = obj.optJSONObject("chat") ?: return
                listener?.onChatMessage(
                    ChatMessage(
                        id = c.optString("id"),
                        roomId = c.optString("room_id", ""),
                        uid = c.optString("uid"),
                        role = c.optString("role", ""),
                        text = c.optString("text"),
                        sentAt = c.optLong("sent_at", 0L)
                    )
                )
            }
            "hands" -> {
                hands = signaling.parseHands(obj.optJSONArray("hands"))
                listener?.onHandsUpdated(hands)
            }
            "publish_grant_revoked" -> {
                val targetUid = obj.optString("target_uid", "")
                if (targetUid.isNotEmpty() && targetUid == config.uid) {
                    if (isSpeaking) stopPublishLocallyOnRevoke(null)
                    if (musicController.isPlaying || musicController.isPaused || musicPcActive.get()) {
                        stopMusicLocallyOnRevoke(null)
                    }
                }
            }
            "republish" -> {
                if (isSpeaking && config.autoReconnect && !leaving.get() && !ended.get()) {
                    scheduler.execute { reconnectPublish(generation) }
                }
            }
            "ended" -> {
                // Never dispose a native PC on its own WebRTC callback thread. A delayed
                // end event must not tear down a room entered in the meantime.
                if (listenPC !== source || !generation.compareAndSet(false, true)) return
                scheduler.execute {
                    synchronized(this) {
                        if (generation !== ended || leaving.get()) return@execute
                        leave()
                        listener?.onRoomEnded(obj.optString("reason", "ended"))
                    }
                }
            }
        }
    }

    private fun bindMusicCallbacks() {
        musicController.onStateChanged = { st ->
            listener?.onMusicStateChanged(st)
        }
        musicController.onCompleted = {
            listener?.onMusicCompleted()
        }
        musicController.onError = { err ->
            listener?.onMusicError(err)
        }
    }

    private fun bindAudioCallbacks() {
        audioController.onRouteChanged = { route ->
            listener?.onAudioRouteChanged(route)
        }
        audioController.onInterruption = { phase, shouldResume ->
            when (phase) {
                InterruptionPhase.BEGAN -> {
                    interruptedWhileSpeaking = isSpeaking
                    preInterruptionMicMuted = isMicMuted
                    interruptedWhilePlayingMusic = musicController.isPlaying
                    if (isSpeaking) publishPC?.setLocalMicEnabled(false)
                    if (interruptedWhilePlayingMusic) musicController.pause()
                    listener?.onAudioInterruption(InterruptionPhase.BEGAN, false)
                }
                InterruptionPhase.ENDED -> {
                    if (isJoined) {
                        audioController.setSoundType(config.soundType)
                        audioController.setAudioRoute(config.audioRoute)
                        listenPC?.setRemoteAudioEnabled(!isSpeakerMuted)
                        if (interruptedWhileSpeaking && isSpeaking && !preInterruptionMicMuted) {
                            publishPC?.setLocalMicEnabled(true)
                        }
                        if (interruptedWhilePlayingMusic && shouldResume) {
                            musicController.resume()
                        }
                    }
                    interruptedWhileSpeaking = false
                    interruptedWhilePlayingMusic = false
                    listener?.onAudioInterruption(InterruptionPhase.ENDED, shouldResume)
                }
            }
        }
    }

    private fun startVolumeMonitor() {
        volumeFuture?.cancel(false)
        val interval = config.volumeIntervalMs.coerceAtLeast(100L)
        val generation = ended
        volumeFuture = scheduler.scheduleAtFixedRate({
            if (!isJoined) return@scheduleAtFixedRate
            runCatching {
                val vols = pollUserVolumesOnce()
                if (!generation.get() && vols.isNotEmpty()) listener?.onUserVolumes(vols)
            }
        }, interval, interval, TimeUnit.MILLISECONDS)
    }

    /** Polls local & remote WebRTC audio levels and correlates each active slot to its publisher UID. */
    fun pollUserVolumesOnce(): List<UserVolume> {
        val out = ArrayList<UserVolume>()
        val threshold = config.speakingThreshold

        if (isSpeaking && !isMicMuted) {
            publishPC?.let { pub ->
                val snap = pub.fetchAudioLevels()
                val vol = (snap.localMicLevel.coerceIn(0.0, 1.0) * 100.0).roundToInt()
                if (config.uid.isNotEmpty()) {
                    out.add(UserVolume(config.uid, mySlot, vol, isLocal = true, isSpeaking = vol >= threshold))
                }
            }
        }
        if (!isSpeakerMuted) {
            listenPC?.let { lis ->
                val snap = lis.fetchAudioLevels()
                val uidBySlot = HashMap<Int, String>()
                for (g in grants) {
                    if (g.sourceKind == "mic" || g.sourceKind == "music") {
                        uidBySlot[g.slot] = g.uid
                    }
                }
                for ((slot, lvl) in snap.remoteSlotLevels.toSortedMap()) {
                    val uid = uidBySlot[slot] ?: continue
                    if (uid == config.uid) continue
                    val vol = (lvl.coerceIn(0.0, 1.0) * 100.0).roundToInt()
                    out.add(UserVolume(uid, slot, vol, isLocal = false, isSpeaking = vol >= threshold))
                }
            }
        }
        return out
    }

    private fun teardownMediaSessionsOnly() {
        ended.set(true)
        volumeFuture?.cancel(false)
        volumeFuture = null
        interruptedWhileSpeaking = false
        interruptedWhilePlayingMusic = false
        roomEpoch = 0L
        val oldListen = listenPC
        listenPC = null
        isJoined = false
        musicController.stop()
        musicPcActive.set(false)
        publishPC?.close()
        publishPC = null
        musicPC?.close()
        musicPC = null
        oldListen?.close()
        isSpeaking = false
        isMicMuted = false
        mySlot = -1
        listenNodeId = ""
        publishNodeId = ""
        listenRegion = ""
        publishRegion = ""
        homeRegion = ""
        grants = emptyList()
        hands = emptyList()
    }
}
