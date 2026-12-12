package com.tytalk.sdk

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

data class AudioLevelsSnapshot(
    val localMicLevel: Double = 0.0,
    val remoteSlotLevels: Map<Int, Double> = emptyMap()
)

interface TytalkPeerConnection {
    var onConnectionStateChange: ((ConnectionState) -> Unit)?
    var onDataChannelOpen: (() -> Unit)?
    var onDataChannelMessage: ((String) -> Unit)?

    fun createListenOffer(slotCount: Int): String
    fun createPublishOffer(stereoMusic: Boolean): String
    fun setRemoteAnswer(sdp: String)
    fun setAudioSendBitrate(maxBitrateBps: Int)
    fun setLocalMicEnabled(enabled: Boolean)
    fun setRemoteAudioEnabled(enabled: Boolean)
    fun sendDataChannelText(text: String): Boolean
    fun fetchAudioLevels(): AudioLevelsSnapshot
    fun close()
}

interface TytalkWebRTCFactory {
    fun createPeerConnection(iceServers: List<IceServer>): TytalkPeerConnection

    /** Creates an isolated peer connection for background music publishing fed by [pcmProvider]. */
    fun createMusicPeerConnection(
        iceServers: List<IceServer>,
        pcmProvider: MusicPcmProvider
    ): TytalkPeerConnection = createPeerConnection(iceServers)

    fun dispose() {}
}

/**
 * Resolves a safe audio sample rate (`48000` or `44100`), preventing Android 15 emulator
 * `libwebrtc` fallback to 8kHz which deadlocks `virtio-snd` full-duplex capture/playback.
 */
internal fun resolvePreferredSampleRate(context: Context): Int {
    val reported = runCatching {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        am?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()
    }.getOrNull()
    return when (reported) {
        44_100, 48_000 -> reported
        else -> 48_000
    }
}

/**
 * Ensures the Opus `a=fmtp` line in a local music publish offer advertises stereo (`stereo=1;sprop-stereo=1`)
 * so Android libwebrtc encodes 2-channel 48kHz stereo music into the tytalk media node.
 */
internal fun ensureOpusStereoInSdp(sdp: String): String {
    val lineSep = if (sdp.contains("\r\n")) "\r\n" else "\n"
    val lines = sdp.split(lineSep)
    val rtpmapRegex = Regex("^a=rtpmap:(\\d+)\\s+opus/48000/2", RegexOption.IGNORE_CASE)
    val opusPts = HashSet<String>()
    for (line in lines) {
        val m = rtpmapRegex.find(line)
        if (m != null) opusPts.add(m.groupValues[1])
    }
    if (opusPts.isEmpty()) return sdp

    var modified = false
    val out = ArrayList<String>(lines.size)
    for (line in lines) {
        var replaced = line
        if (line.startsWith("a=fmtp:")) {
            val spaceIdx = line.indexOf(' ')
            if (spaceIdx > 7) {
                val pt = line.substring(7, spaceIdx)
                if (opusPts.contains(pt)) {
                    val params = line.substring(spaceIdx + 1)
                    val sb = StringBuilder(params)
                    if (!params.contains("stereo=")) {
                        if (sb.isNotEmpty() && !sb.endsWith(";")) sb.append(';')
                        sb.append("stereo=1")
                        modified = true
                    }
                    if (!params.contains("sprop-stereo=")) {
                        if (sb.isNotEmpty() && !sb.endsWith(";")) sb.append(';')
                        sb.append("sprop-stereo=1")
                        modified = true
                    }
                    replaced = "a=fmtp:$pt $sb"
                }
            }
        }
        out.add(replaced)
    }
    return if (modified) out.joinToString(lineSep) else sdp
}

/**
 * Hijacks the isolated music `JavaAudioDeviceModule`'s `WebRtcAudioRecord` inside `onWebRtcAudioRecordStart()`:
 * - Immediately stops & releases the dummy hardware `AudioRecord` BEFORE a single mic frame is read,
 *   guaranteeing zero hardware microphone conflict with `publishPC` (mic push-to-talk / free-mic).
 * - Feeds 10ms drift-compensated 48kHz stereo (or mono fallback) PCM frames from [pcmProvider]
 *   directly into `WebRtcAudioRecord`'s cached native `byteBuffer` via `nativeDataIsRecorded(...)`.
 */
internal class MusicAudioInjector {
    companion object {
        private const val TAG = "TytalkMusicInjector"
    }

    @Volatile var pcmProvider: MusicPcmProvider? = null
    private val feederRunning = AtomicBoolean(false)
    @Volatile private var feederThread: Thread? = null
    private val lock = Any()

    fun onWebRtcAudioRecordStart(webRtcAudioRecord: Any?) {
        if (webRtcAudioRecord == null) return
        try {
            val cls = webRtcAudioRecord.javaClass

            // 1. Tell AudioRecordThread to exit immediately before entering its read() loop
            val threadField = cls.getDeclaredField("audioThread").apply { isAccessible = true }
            val audioThreadObj = threadField.get(webRtcAudioRecord)
            if (audioThreadObj != null) {
                val stopMethod = audioThreadObj.javaClass.getDeclaredMethod("stopThread").apply { isAccessible = true }
                stopMethod.invoke(audioThreadObj)
            }

            // 2. Cancel the 500ms recording-config log task so it never touches the released AudioRecord
            runCatching {
                val futureField = cls.getDeclaredField("future").apply { isAccessible = true }
                val futureObj = futureField.get(webRtcAudioRecord) as? ScheduledFuture<*>
                futureObj?.cancel(false)
            }

            // 3. Release hardware AudioRecord immediately and null the field so AudioRecordThread
            //    exit & WebRtcAudioRecord.stopRecording() both skip hardware AudioRecord cleanup cleanly
            val audioRecordField = cls.getDeclaredField("audioRecord").apply { isAccessible = true }
            val hwRecord = audioRecordField.get(webRtcAudioRecord) as? AudioRecord
            audioRecordField.set(webRtcAudioRecord, null)
            if (hwRecord != null) {
                runCatching { hwRecord.stop() }
                runCatching { hwRecord.release() }
            }

            // 4. Obtain cached native pointer, DirectByteBuffer, and nativeDataIsRecorded callback
            val nativePtrField = cls.getDeclaredField("nativeAudioRecord").apply { isAccessible = true }
            val nativePtr = nativePtrField.getLong(webRtcAudioRecord)
            val byteBufField = cls.getDeclaredField("byteBuffer").apply { isAccessible = true }
            val directBuf = byteBufField.get(webRtcAudioRecord) as? ByteBuffer
                ?: throw IllegalStateException("WebRtcAudioRecord.byteBuffer is null")
            val nativeDataMethod = cls.getDeclaredMethod(
                "nativeDataIsRecorded",
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType
            ).apply { isAccessible = true }

            val frameBytes = directBuf.capacity()
            val channels = if (frameBytes >= 1920) 2 else 1
            Log.i(TAG, "hijacked music WebRtcAudioRecord: frameBytes=$frameBytes ch=$channels (hardware mic released)")

            startFeeder(webRtcAudioRecord, nativePtr, directBuf, nativeDataMethod, frameBytes, channels)
        } catch (e: Throwable) {
            Log.e(TAG, "failed to hijack WebRtcAudioRecord for music PCM injection: ${e.message}", e)
        }
    }

    private fun startFeeder(
        target: Any,
        nativePtr: Long,
        directBuf: ByteBuffer,
        nativeDataMethod: java.lang.reflect.Method,
        frameBytes: Int,
        channels: Int
    ) {
        synchronized(lock) {
            stopFeederLocked()
            feederRunning.set(true)
            val t = Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                val pcmBytes = ByteArray(frameBytes)
                var nextTickNs = System.nanoTime()
                val intervalNs = 10_000_000L // 10ms
                while (feederRunning.get()) {
                    val now = System.nanoTime()
                    val sleepNs = nextTickNs - now
                    if (sleepNs > 500_000L) {
                        LockSupport.parkNanos(sleepNs)
                        if (!feederRunning.get() || Thread.interrupted()) break
                    } else if (sleepNs < -100_000_000L) {
                        nextTickNs = now
                    }
                    nextTickNs += intervalNs

                    val provider = pcmProvider
                    if (provider != null) {
                        provider.readPcmFrame(pcmBytes, frameBytes, channels)
                    } else {
                        pcmBytes.fill(0)
                    }
                    try {
                        directBuf.clear()
                        directBuf.put(pcmBytes, 0, frameBytes)
                        nativeDataMethod.invoke(target, nativePtr, frameBytes, System.nanoTime())
                    } catch (e: Throwable) {
                        if (feederRunning.get()) {
                            Log.e(TAG, "nativeDataIsRecorded failed: ${e.message}")
                        }
                        break
                    }
                }
            }, "tytalk-music-webrtc-feeder").apply { isDaemon = true }
            feederThread = t
            t.start()
        }
    }

    fun stopFeeder() {
        synchronized(lock) {
            stopFeederLocked()
        }
    }

    private fun stopFeederLocked() {
        feederRunning.set(false)
        val t = feederThread
        feederThread = null
        if (t != null) {
            t.interrupt()
            if (t !== Thread.currentThread()) {
                runCatching { t.join(500) }
            }
        }
    }
}

/**
 * Production Android libwebrtc (`io.github.webrtc-sdk:android`) factory:
 * - Main [pcFactory] handles `listenPC` and `publishPC` (mic) with hardware AEC/NS and safe 48kHz sample rate.
 * - Isolated lazy [musicPcFactory] handles `musicPC` (`source_kind="music"`) with direct 48kHz stereo PCM
 *   injection and zero conflict with mic capture or push-to-talk.
 */
class LibWebRTCFactory(context: Context) : TytalkWebRTCFactory {
    companion object {
        private const val TAG = "LibWebRTCFactory"

        private fun probeStereoAudioRecordSupported(sampleRate: Int): Boolean {
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return false
            var rec: AudioRecord? = null
            return try {
                rec = AudioRecord(
                    MediaRecorder.AudioSource.DEFAULT,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                rec.state == AudioRecord.STATE_INITIALIZED
            } catch (_: Throwable) {
                false
            } finally {
                runCatching { rec?.release() }
            }
        }
    }

    private val appContext = context.applicationContext
    private val pcFactory: PeerConnectionFactory

    private val musicLock = Any()
    @Volatile private var musicPcFactory: PeerConnectionFactory? = null
    @Volatile private var musicStereoInput: Boolean = false
    private val musicInjector = MusicAudioInjector()

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )
        val sampleRate = resolvePreferredSampleRate(appContext)
        Log.i(TAG, "init main JavaAudioDeviceModule sampleRate=$sampleRate")
        val adm = JavaAudioDeviceModule.builder(appContext)
            .setSampleRate(sampleRate)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        pcFactory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .createPeerConnectionFactory()
        adm.release()
    }

    override fun createPeerConnection(iceServers: List<IceServer>): TytalkPeerConnection {
        return LibWebRTCPeerConnection(pcFactory, iceServers)
    }

    override fun createMusicPeerConnection(
        iceServers: List<IceServer>,
        pcmProvider: MusicPcmProvider
    ): TytalkPeerConnection {
        val factory = ensureMusicFactory()
        musicInjector.pcmProvider = pcmProvider
        return LibWebRTCPeerConnection(
            factory = factory,
            iceServers = iceServers,
            stereoOpusOffer = musicStereoInput,
            onBeforeClose = { musicInjector.stopFeeder() }
        )
    }

    private fun ensureMusicFactory(): PeerConnectionFactory {
        musicPcFactory?.let { return it }
        synchronized(musicLock) {
            musicPcFactory?.let { return it }
            val stereoSupported = probeStereoAudioRecordSupported(MusicPcmMath.OUTPUT_SAMPLE_RATE)
            musicStereoInput = stereoSupported
            Log.i(TAG, "init isolated music JavaAudioDeviceModule sampleRate=48000 stereoInput=$stereoSupported")

            var audioInputRef: Any? = null
            val musicAdm = JavaAudioDeviceModule.builder(appContext)
                .setInputSampleRate(MusicPcmMath.OUTPUT_SAMPLE_RATE)
                .setOutputSampleRate(MusicPcmMath.OUTPUT_SAMPLE_RATE)
                .setUseStereoInput(stereoSupported)
                .setUseStereoOutput(true)
                .setUseHardwareAcousticEchoCanceler(false)
                .setUseHardwareNoiseSuppressor(false)
                .setAudioSource(MediaRecorder.AudioSource.DEFAULT)
                .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                    override fun onWebRtcAudioRecordInitError(errorMessage: String?) {
                        Log.e(TAG, "music AudioRecord init error: $errorMessage")
                    }
                    override fun onWebRtcAudioRecordStartError(
                        errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode?,
                        errorMessage: String?
                    ) {
                        Log.e(TAG, "music AudioRecord start error ($errorCode): $errorMessage")
                    }
                    override fun onWebRtcAudioRecordError(errorMessage: String?) {
                        Log.e(TAG, "music AudioRecord error: $errorMessage")
                    }
                })
                .setAudioRecordStateCallback(object : JavaAudioDeviceModule.AudioRecordStateCallback {
                    override fun onWebRtcAudioRecordStart() {
                        musicInjector.onWebRtcAudioRecordStart(audioInputRef)
                    }
                    override fun onWebRtcAudioRecordStop() {
                        musicInjector.stopFeeder()
                    }
                })
                .createAudioDeviceModule()
            audioInputRef = runCatching {
                JavaAudioDeviceModule::class.java.getDeclaredField("audioInput")
                    .apply { isAccessible = true }
                    .get(musicAdm)
            }.getOrNull()

            val created = PeerConnectionFactory.builder()
                .setAudioDeviceModule(musicAdm)
                .createPeerConnectionFactory()
            musicAdm.release()
            musicPcFactory = created
            return created
        }
    }

    override fun dispose() {
        musicInjector.stopFeeder()
        musicInjector.pcmProvider = null
        synchronized(musicLock) {
            runCatching { musicPcFactory?.dispose() }
            musicPcFactory = null
        }
        runCatching { pcFactory.dispose() }
    }
}

internal class LibWebRTCPeerConnection(
    private val factory: PeerConnectionFactory,
    iceServers: List<IceServer>,
    private val stereoOpusOffer: Boolean = false,
    private val onBeforeClose: (() -> Unit)? = null
) : TytalkPeerConnection {
    override var onConnectionStateChange: ((ConnectionState) -> Unit)? = null
    override var onDataChannelOpen: (() -> Unit)? = null
    override var onDataChannelMessage: ((String) -> Unit)? = null

    private val pc: PeerConnection
    private var eventsDC: DataChannel? = null
    private var audioSource: AudioSource? = null
    private var localTrack: AudioTrack? = null
    private var localSender: RtpSender? = null
    private val remoteTracks = ConcurrentHashMap<Int, AudioTrack>()
    @Volatile private var remoteMuted = false
    private val iceGatherLatch = CountDownLatch(1)

    init {
        val rtcIce = iceServers.map { s ->
            PeerConnection.IceServer.builder(s.urls).apply {
                if (!s.username.isNullOrEmpty()) setUsername(s.username)
                if (!s.credential.isNullOrEmpty()) setPassword(s.credential)
            }.createIceServer()
        }
        val rtcConfig = PeerConnection.RTCConfiguration(rtcIce).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(p0: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) {
                    iceGatherLatch.countDown()
                }
            }
            override fun onIceCandidate(p0: IceCandidate?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddStream(p0: MediaStream?) {}
            override fun onRemoveStream(p0: MediaStream?) {}
            override fun onDataChannel(p0: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                val track = receiver?.track() as? AudioTrack ?: return
                track.setEnabled(!remoteMuted)
                val id = track.id() ?: ""
                val slot = if (id.startsWith("slot_")) id.removePrefix("slot_").toIntOrNull() ?: remoteTracks.size else remoteTracks.size
                remoteTracks[slot] = track
            }
            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                val mapped = when (newState) {
                    PeerConnection.PeerConnectionState.NEW,
                    PeerConnection.PeerConnectionState.CONNECTING -> ConnectionState.CONNECTING
                    PeerConnection.PeerConnectionState.CONNECTED -> ConnectionState.CONNECTED
                    PeerConnection.PeerConnectionState.DISCONNECTED -> ConnectionState.DISCONNECTED
                    PeerConnection.PeerConnectionState.FAILED -> ConnectionState.FAILED
                    else -> ConnectionState.IDLE
                }
                onConnectionStateChange?.invoke(mapped)
            }
        }) ?: throw TytalkException(0, "Failed to create Android PeerConnection")
    }

    override fun createListenOffer(slotCount: Int): String {
        val dc = pc.createDataChannel("events", DataChannel.Init().apply { ordered = true })
        eventsDC = dc
        dc?.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(p0: Long) {}
            override fun onStateChange() {
                if (dc.state() == DataChannel.State.OPEN) {
                    onDataChannelOpen?.invoke()
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                onDataChannelMessage?.invoke(String(bytes, StandardCharsets.UTF_8))
            }
        })
        val init = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        for (i in 0 until slotCount) {
            pc.addTransceiver(org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, init)
        }
        return createAndGatherOffer(enforceStereoOpus = false)
    }

    override fun createPublishOffer(stereoMusic: Boolean): String {
        val mc = MediaConstraints().apply {
            val flag = if (stereoMusic) "false" else "true"
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", flag))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", flag))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", flag))
            if (stereoMusic) {
                mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "false"))
            }
        }
        val src = factory.createAudioSource(mc)
        val track = factory.createAudioTrack(if (stereoMusic) "music" else "mic", src)
        audioSource = src
        localTrack = track
        localSender = pc.addTrack(track, listOf("tytalk_pub"))
        return createAndGatherOffer(enforceStereoOpus = stereoMusic && stereoOpusOffer)
    }

    private fun createAndGatherOffer(enforceStereoOpus: Boolean): String {
        val offerRef = AtomicReference<SessionDescription?>()
        val errRef = AtomicReference<String?>()
        val latch = CountDownLatch(1)
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {
                offerRef.set(sdp)
                latch.countDown()
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(err: String?) {
                errRef.set(err ?: "createOffer failed")
                latch.countDown()
            }
            override fun onSetFailure(err: String?) {}
        }, MediaConstraints())
        latch.await(5, TimeUnit.SECONDS)
        val rawOffer = offerRef.get() ?: throw TytalkException(0, errRef.get() ?: "createOffer timeout")
        val offer = if (enforceStereoOpus) {
            SessionDescription(rawOffer.type, ensureOpusStereoInSdp(rawOffer.description))
        } else {
            rawOffer
        }

        val setLatch = CountDownLatch(1)
        pc.setLocalDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onSetSuccess() { setLatch.countDown() }
            override fun onCreateFailure(p0: String?) {}
            override fun onSetFailure(err: String?) {
                errRef.set(err ?: "setLocalDescription failed")
                setLatch.countDown()
            }
        }, offer)
        setLatch.await(5, TimeUnit.SECONDS)
        if (errRef.get() != null) throw TytalkException(0, errRef.get()!!)

        iceGatherLatch.await(1800, TimeUnit.MILLISECONDS)
        return pc.localDescription?.description ?: offer.description
    }

    override fun setRemoteAnswer(sdp: String) {
        val latch = CountDownLatch(1)
        val errRef = AtomicReference<String?>()
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onSetSuccess() { latch.countDown() }
            override fun onCreateFailure(p0: String?) {}
            override fun onSetFailure(err: String?) {
                errRef.set(err ?: "setRemoteDescription failed")
                latch.countDown()
            }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
        latch.await(5, TimeUnit.SECONDS)
        if (errRef.get() != null) throw TytalkException(0, errRef.get()!!)
    }

    override fun setAudioSendBitrate(maxBitrateBps: Int) {
        val sender = localSender ?: return
        if (maxBitrateBps <= 0) return
        val params = sender.parameters ?: return
        if (params.encodings.isNotEmpty()) {
            params.encodings[0].maxBitrateBps = maxBitrateBps
            sender.parameters = params
        }
    }

    override fun setLocalMicEnabled(enabled: Boolean) {
        localTrack?.setEnabled(enabled)
    }

    override fun setRemoteAudioEnabled(enabled: Boolean) {
        remoteMuted = !enabled
        for (track in remoteTracks.values) {
            track.setEnabled(enabled)
        }
    }

    override fun sendDataChannelText(text: String): Boolean {
        val dc = eventsDC ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        val buf = ByteBuffer.wrap(text.toByteArray(StandardCharsets.UTF_8))
        return dc.send(DataChannel.Buffer(buf, false))
    }

    override fun fetchAudioLevels(): AudioLevelsSnapshot {
        val latch = CountDownLatch(1)
        val ref = AtomicReference(AudioLevelsSnapshot())
        pc.getStats { report ->
            var localLevel = 0.0
            val remoteLevels = HashMap<Int, Double>()
            for (stat in report.statsMap.values) {
                val members = stat.members
                val kind = members["kind"] as? String
                if (kind != "audio") continue
                val lvl = (members["audioLevel"] as? Number)?.toDouble() ?: continue
                when (stat.type) {
                    "media-source" -> if (lvl > localLevel) localLevel = lvl
                    "inbound-rtp" -> {
                        val tid = (members["trackIdentifier"] as? String) ?: ""
                        if (tid.startsWith("slot_")) {
                            tid.removePrefix("slot_").toIntOrNull()?.let { remoteLevels[it] = lvl }
                        }
                    }
                }
            }
            ref.set(AudioLevelsSnapshot(localLevel, remoteLevels))
            latch.countDown()
        }
        latch.await(400, TimeUnit.MILLISECONDS)
        return ref.get()
    }

    override fun close() {
        iceGatherLatch.countDown()
        runCatching { onBeforeClose?.invoke() }
        runCatching { eventsDC?.close() }
        eventsDC = null
        remoteTracks.clear()
        runCatching { localTrack?.dispose() }
        localTrack = null
        runCatching { audioSource?.dispose() }
        audioSource = null
        localSender = null
        runCatching { pc.close() }
        runCatching { pc.dispose() }
    }
}
