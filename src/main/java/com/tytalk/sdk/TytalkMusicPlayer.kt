package com.tytalk.sdk

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Process
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.math.min
import kotlin.math.roundToInt

/** Supplies 10ms 48kHz 16-bit LE PCM frames to the WebRTC stereo/mono music uplink injector. */
interface MusicPcmProvider {
    /**
     * Fills `dst[0 until length]` with 48kHz 16-bit signed LE PCM for [channels] (1 or 2).
     * Returns `true` if live audio was written, or `false` if silence (zeros) was written.
     */
    fun readPcmFrame(dst: ByteArray, length: Int, channels: Int): Boolean
}

/** Platform-agnostic background music controller (enables deterministic JVM tests for [TytalkRoom]). */
interface TytalkMusicController : MusicPcmProvider {
    val state: MusicPlaybackState
    val isPlaying: Boolean
    val isPaused: Boolean
    val currentPositionMs: Long
    val durationMs: Long
    var volume: Int

    var onStateChanged: ((MusicPlaybackState) -> Unit)?
    var onCompleted: (() -> Unit)?
    var onError: ((Throwable) -> Unit)?

    fun play(
        filePath: String,
        volume: Int = 100,
        soundType: SoundType = SoundType.COMMUNICATION,
        localMonitorMuted: Boolean = false
    ): Boolean

    fun pause(): Boolean
    fun resume(): Boolean
    fun stop()
    fun seekTo(positionMs: Long): Boolean
    fun setLocalMonitorMuted(muted: Boolean)
    fun setSoundType(soundType: SoundType)
    fun release()
}

/**
 * Pure-Kotlin PCM math & conversion helpers (zero Android dependencies for deterministic JVM tests).
 */
internal object MusicPcmMath {
    const val OUTPUT_SAMPLE_RATE = 48_000
    const val OUTPUT_CHANNELS = 2
    const val FRAME_MS = 10
    const val STEREO_FRAMES_PER_10MS = OUTPUT_SAMPLE_RATE * FRAME_MS / 1000 // 480
    const val STEREO_SHORTS_PER_10MS = STEREO_FRAMES_PER_10MS * OUTPUT_CHANNELS // 960
    const val MAX_VOLUME = 200

    /** Applies gain (`0..200`, where `100` = 1.0x unity gain) with clean 16-bit saturation. */
    fun applyGain(src: ShortArray, dst: ShortArray, count: Int, volume: Int) {
        val clampedVol = volume.coerceIn(0, MAX_VOLUME)
        if (clampedVol == 0) {
            for (i in 0 until count) dst[i] = 0
            return
        }
        if (clampedVol == 100) {
            if (src !== dst) System.arraycopy(src, 0, dst, 0, count)
            return
        }
        val gain = clampedVol / 100.0f
        for (i in 0 until count) {
            val scaled = (src[i].toFloat() * gain).roundToInt()
            dst[i] = when {
                scaled > Short.MAX_VALUE -> Short.MAX_VALUE
                scaled < Short.MIN_VALUE -> Short.MIN_VALUE
                else -> scaled.toShort()
            }
        }
    }

    /**
     * Packs interleaved 48kHz stereo [stereoShorts] (`frames * 2` shorts) into 16-bit little-endian PCM
     * bytes for either 2-channel stereo (`outChannels == 2`) or 1-channel downmixed mono (`outChannels == 1`).
     */
    fun stereoShortsToPcmBytes(stereoShorts: ShortArray, frames: Int, outBytes: ByteArray, outChannels: Int) {
        if (outChannels <= 1) {
            var byteIdx = 0
            for (f in 0 until frames) {
                val base = f * 2
                val mono = ((stereoShorts[base].toInt() + stereoShorts[base + 1].toInt()) / 2)
                outBytes[byteIdx++] = (mono and 0xFF).toByte()
                outBytes[byteIdx++] = ((mono ushr 8) and 0xFF).toByte()
            }
        } else {
            var byteIdx = 0
            val totalShorts = frames * 2
            for (i in 0 until totalShorts) {
                val s = stereoShorts[i].toInt()
                outBytes[byteIdx++] = (s and 0xFF).toByte()
                outBytes[byteIdx++] = ((s ushr 8) and 0xFF).toByte()
            }
        }
    }
}

/**
 * Streaming linear resampler & channel converter: converts arbitrary `(srcSampleRate, srcChannels)`
 * 16-bit signed interleaved PCM into 48kHz stereo 16-bit interleaved PCM without chunk-boundary clicks.
 */
internal class PcmResampler(
    srcSampleRate: Int,
    srcChannels: Int,
    private val dstSampleRate: Int = MusicPcmMath.OUTPUT_SAMPLE_RATE
) {
    private var srcRate: Int = srcSampleRate.coerceAtLeast(8_000)
    private var srcCh: Int = srcChannels.coerceAtLeast(1)
    private var step: Double = srcRate.toDouble() / dstSampleRate.toDouble()
    private var phase: Double = 0.0
    private var prevL: Short = 0
    private var prevR: Short = 0
    private var hasPrev: Boolean = false

    fun reconfigure(srcSampleRate: Int, srcChannels: Int) {
        val newRate = srcSampleRate.coerceAtLeast(8_000)
        val newCh = srcChannels.coerceAtLeast(1)
        if (newRate == srcRate && newCh == srcCh) return
        srcRate = newRate
        srcCh = newCh
        step = srcRate.toDouble() / dstSampleRate.toDouble()
        reset()
    }

    fun reset() {
        phase = 0.0
        prevL = 0
        prevR = 0
        hasPrev = false
    }

    /**
     * Converts `srcFrames` input frames from `src` (interleaved `srcCh` channels) into 48kHz stereo shorts.
     */
    fun process(src: ShortArray, srcFrames: Int): ShortArray {
        if (srcFrames <= 0) return ShortArray(0)

        // Fast path: 48kHz input -> direct stereo copy or mono expansion
        if (srcRate == dstSampleRate) {
            val out = ShortArray(srcFrames * 2)
            when (srcCh) {
                1 -> {
                    for (i in 0 until srcFrames) {
                        val s = src[i]
                        out[i * 2] = s
                        out[i * 2 + 1] = s
                    }
                }
                2 -> System.arraycopy(src, 0, out, 0, srcFrames * 2)
                else -> {
                    for (i in 0 until srcFrames) {
                        val base = i * srcCh
                        out[i * 2] = src[base]
                        out[i * 2 + 1] = src[base + 1]
                    }
                }
            }
            val lastBase = (srcFrames - 1) * srcCh
            prevL = src[lastBase]
            prevR = if (srcCh >= 2) src[lastBase + 1] else src[lastBase]
            hasPrev = true
            return out
        }

        // Linear interpolation across chunk boundaries
        val maxOutFrames = ((srcFrames.toDouble() / step).toInt() + 4).coerceAtLeast(1)
        val out = ShortArray(maxOutFrames * 2)
        var outFrames = 0
        var pos = phase

        while (pos < srcFrames.toDouble()) {
            val idx0 = kotlin.math.floor(pos).toInt()
            val frac = pos - idx0.toDouble()
            val idx1 = idx0 + 1

            val l0: Double
            val r0: Double
            if (idx0 < 0) {
                l0 = if (hasPrev) prevL.toDouble() else readChannel(src, 0, 0).toDouble()
                r0 = if (hasPrev) prevR.toDouble() else readChannel(src, 0, 1).toDouble()
            } else {
                l0 = readChannel(src, idx0, 0).toDouble()
                r0 = readChannel(src, idx0, 1).toDouble()
            }

            val l1: Double
            val r1: Double
            if (idx1 < srcFrames) {
                l1 = readChannel(src, idx1, 0).toDouble()
                r1 = readChannel(src, idx1, 1).toDouble()
            } else {
                // Boundary sample: defer interpolation to next chunk when next frame arrives
                break
            }

            if (outFrames >= maxOutFrames) break
            val sampleL = (l0 + (l1 - l0) * frac).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            val sampleR = (r0 + (r1 - r0) * frac).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[outFrames * 2] = sampleL.toShort()
            out[outFrames * 2 + 1] = sampleR.toShort()
            outFrames++
            pos += step
        }

        val lastBase = (srcFrames - 1) * srcCh
        prevL = src[lastBase]
        prevR = if (srcCh >= 2) src[lastBase + 1] else src[lastBase]
        hasPrev = true
        phase = pos - srcFrames.toDouble()

        return if (outFrames == maxOutFrames) out else out.copyOf(outFrames * 2)
    }

    private fun readChannel(src: ShortArray, frameIndex: Int, channel: Int): Short {
        val base = frameIndex * srcCh
        return if (srcCh == 1) src[base] else src[base + channel]
    }
}

/**
 * Thread-safe bounded circular buffer for 16-bit PCM shorts.
 * Supports both backpressured decoder writes ([writeBlocking]) and real-time drop-oldest writes ([writeDropOldest]).
 */
internal class PcmShortRingBuffer(private val capacity: Int) {
    private val buf = ShortArray(capacity)
    private val lock = Object()
    private var readPos = 0
    private var writePos = 0
    private var count = 0
    private var eof = false

    fun clear() = synchronized(lock) {
        readPos = 0
        writePos = 0
        count = 0
        eof = false
        lock.notifyAll()
    }

    fun markEof() = synchronized(lock) {
        eof = true
        lock.notifyAll()
    }

    fun wakeAll() = synchronized(lock) {
        lock.notifyAll()
    }

    fun available(): Int = synchronized(lock) { count }

    fun isEofAndEmpty(): Boolean = synchronized(lock) { eof && count == 0 }

    fun writeBlocking(src: ShortArray, offset: Int, length: Int, shouldAbort: () -> Boolean): Boolean {
        var off = offset
        var remaining = length
        synchronized(lock) {
            while (remaining > 0) {
                if (shouldAbort()) return false
                val free = capacity - count
                if (free == 0) {
                    try {
                        lock.wait(20L)
                    } catch (_: InterruptedException) {
                        return false
                    }
                    continue
                }
                val chunk = min(remaining, free)
                val firstPart = min(chunk, capacity - writePos)
                System.arraycopy(src, off, buf, writePos, firstPart)
                val secondPart = chunk - firstPart
                if (secondPart > 0) {
                    System.arraycopy(src, off + firstPart, buf, 0, secondPart)
                }
                writePos = (writePos + chunk) % capacity
                count += chunk
                off += chunk
                remaining -= chunk
                lock.notifyAll()
            }
            return true
        }
    }

    /** Non-blocking write that drops oldest samples on overflow to guarantee bounded real-time latency. */
    fun writeDropOldest(src: ShortArray, offset: Int, length: Int) {
        if (length <= 0) return
        synchronized(lock) {
            var srcOff = offset
            var len = length
            if (len >= capacity) {
                srcOff += (len - capacity)
                len = capacity
                readPos = 0
                writePos = 0
                count = 0
            } else {
                val overflow = (count + len) - capacity
                if (overflow > 0) {
                    readPos = (readPos + overflow) % capacity
                    count -= overflow
                }
            }
            val firstPart = min(len, capacity - writePos)
            System.arraycopy(src, srcOff, buf, writePos, firstPart)
            val secondPart = len - firstPart
            if (secondPart > 0) {
                System.arraycopy(src, srcOff + firstPart, buf, 0, secondPart)
            }
            writePos = (writePos + len) % capacity
            count += len
        }
    }

    /** Non-blocking read; returns actual shorts read (`0..length`). */
    fun read(dst: ShortArray, offset: Int, length: Int): Int = synchronized(lock) {
        val toRead = min(length, count)
        if (toRead == 0) return 0
        val firstPart = min(toRead, capacity - readPos)
        System.arraycopy(buf, readPos, dst, offset, firstPart)
        val secondPart = toRead - firstPart
        if (secondPart > 0) {
            System.arraycopy(buf, 0, dst, offset + firstPart, secondPart)
        }
        readPos = (readPos + toRead) % capacity
        count -= toRead
        lock.notifyAll()
        return toRead
    }
}

/** Per-output seek envelope. The monitor and uplink may have consumed different frames. */
internal class SeekEnvelope {
    private var left = 0
    private var right = 0
    private var remaining = 0

    fun begin() { remaining = MusicPcmMath.STEREO_FRAMES_PER_10MS }

    fun apply(samples: ShortArray, frames: Int, hasAudio: Boolean = true) {
        if (frames <= 0) return
        val length = MusicPcmMath.STEREO_FRAMES_PER_10MS
        val half = length / 2
        for (i in 0 until min(frames, remaining)) {
            // Glide from the last delivered sample to zero, then fade in the new timeline.
            // Decoder starvation may drain the tail but must not consume the fade-in.
            if (!hasAudio && remaining <= half) break
            val tail = (remaining - half).coerceAtLeast(0)
            val gain = (half - remaining).coerceAtLeast(0)
            samples[2 * i] = ((left * tail + samples[2 * i] * gain) / half).toShort()
            samples[2 * i + 1] = ((right * tail + samples[2 * i + 1] * gain) / half).toShort()
            remaining--
        }
        if (remaining <= half) {
            left = samples[frames * 2 - 2].toInt()
            right = samples[frames * 2 - 1].toInt()
        }
    }
}

/**
 * Native Android local audio file player (`MediaExtractor` + `MediaCodec` + local `AudioTrack` monitor
 * + 48kHz stereo WebRTC PCM uplink feeder). Supports MP3, AAC/M4A, WAV, OGG, FLAC.
 */
class AndroidTytalkMusicPlayer : TytalkMusicController {
    companion object {
        private const val TAG = "TytalkMusicPlayer"
        // ~400ms stereo decode buffer (48kHz * 2ch * 0.4s)
        private const val DECODE_RING_SHORTS = 48_000 * 2 * 400 / 1000
        // ~80ms low-latency WebRTC handoff ring (8 frames of 10ms)
        private const val WEBRTC_RING_SHORTS = MusicPcmMath.STEREO_SHORTS_PER_10MS * 8
    }

    @Volatile override var state: MusicPlaybackState = MusicPlaybackState.IDLE
        private set
    override val isPlaying: Boolean get() = state == MusicPlaybackState.PLAYING
    override val isPaused: Boolean get() = state == MusicPlaybackState.PAUSED

    private val positionMsAtomic = AtomicLong(0L)
    private val durationMsAtomic = AtomicLong(0L)
    override val currentPositionMs: Long get() = positionMsAtomic.get()
    override val durationMs: Long get() = durationMsAtomic.get()

    private val volumeAtomic = AtomicInteger(100)
    override var volume: Int
        get() = volumeAtomic.get()
        set(value) {
            volumeAtomic.set(value.coerceIn(0, MusicPcmMath.MAX_VOLUME))
        }

    override var onStateChanged: ((MusicPlaybackState) -> Unit)? = null
    override var onCompleted: (() -> Unit)? = null
    override var onError: ((Throwable) -> Unit)? = null

    private val sessionCounter = AtomicLong(0L)
    private val pausedFlag = AtomicBoolean(false)
    private val localMonitorMutedFlag = AtomicBoolean(false)
    @Volatile private var currentSoundType: SoundType = SoundType.COMMUNICATION
    @Volatile private var soundTypeDirty = false

    private val pendingSeekMs = AtomicLong(-1L)
    private val seekLock = Any()
    private var clockSeekMs = -1L
    private var uplinkEnvelope = SeekEnvelope()

    private val decodeRing = PcmShortRingBuffer(DECODE_RING_SHORTS)
    private val webrtcRing = PcmShortRingBuffer(WEBRTC_RING_SHORTS)

    private var decoderThread: Thread? = null
    private var clockThread: Thread? = null
    private val lifecycleLock = Any()

    // Scratch buffer exclusively owned by readPcmFrame (single WebRTC feeder thread)
    private var feederStereoScratch = ShortArray(MusicPcmMath.STEREO_SHORTS_PER_10MS)

    override fun play(
        filePath: String,
        volume: Int,
        soundType: SoundType,
        localMonitorMuted: Boolean
    ): Boolean {
        val normalizedPath = normalizeFilePath(filePath)
        val isRemoteUrl = normalizedPath.startsWith("http://", ignoreCase = true) ||
            normalizedPath.startsWith("https://", ignoreCase = true)
        if (!isRemoteUrl) {
            val file = File(normalizedPath)
            if (!file.exists() || !file.isFile || !file.canRead()) {
                val err = IllegalArgumentException("Music file not readable: $normalizedPath")
                Log.e(TAG, err.message ?: "Music file not readable")
                transitionState(MusicPlaybackState.ERROR)
                onError?.invoke(err)
                return false
            }
        }

        synchronized(lifecycleLock) {
            stopInternal(emitStoppedState = false)

            this.volume = volume
            this.currentSoundType = soundType
            this.localMonitorMutedFlag.set(localMonitorMuted)
            this.soundTypeDirty = false
            this.pausedFlag.set(false)
            this.pendingSeekMs.set(-1L)
            synchronized(seekLock) {
                clockSeekMs = -1L
                uplinkEnvelope = SeekEnvelope()
            }
            this.positionMsAtomic.set(0L)
            this.durationMsAtomic.set(0L)
            this.decodeRing.clear()
            this.webrtcRing.clear()

            val sid = sessionCounter.incrementAndGet()
            transitionState(MusicPlaybackState.PLAYING)

            val dec = Thread({ runDecoderLoop(sid, normalizedPath) }, "tytalk-music-dec-$sid").apply {
                isDaemon = true
            }
            val clk = Thread({ runPlaybackClockLoop(sid) }, "tytalk-music-clk-$sid").apply {
                isDaemon = true
            }
            decoderThread = dec
            clockThread = clk
            dec.start()
            clk.start()
            Log.i(TAG, "play started sid=$sid path=$normalizedPath vol=${this.volume} soundType=$soundType")
            return true
        }
    }

    override fun pause(): Boolean {
        if (state != MusicPlaybackState.PLAYING) return false
        pausedFlag.set(true)
        webrtcRing.clear()
        transitionState(MusicPlaybackState.PAUSED)
        Log.i(TAG, "pause at posMs=${currentPositionMs}")
        return true
    }

    override fun resume(): Boolean {
        if (state != MusicPlaybackState.PAUSED) return false
        pausedFlag.set(false)
        transitionState(MusicPlaybackState.PLAYING)
        Log.i(TAG, "resume at posMs=${currentPositionMs}")
        return true
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            stopInternal(emitStoppedState = true)
        }
    }

    override fun seekTo(positionMs: Long): Boolean = synchronized(seekLock) {
        if (state != MusicPlaybackState.PLAYING && state != MusicPlaybackState.PAUSED) return false
        val dur = durationMsAtomic.get()
        val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        pendingSeekMs.set(clamped)
        clockSeekMs = clamped
        if (pausedFlag.get()) uplinkEnvelope = SeekEnvelope()
        uplinkEnvelope.begin()
        positionMsAtomic.set(clamped)
        decodeRing.clear()
        webrtcRing.clear()
        decodeRing.wakeAll()
        Log.i(TAG, "seekTo posMs=$clamped")
        return true
    }

    override fun setLocalMonitorMuted(muted: Boolean) {
        localMonitorMutedFlag.set(muted)
    }

    override fun setSoundType(soundType: SoundType) {
        if (currentSoundType != soundType) {
            currentSoundType = soundType
            soundTypeDirty = true
        }
    }

    override fun release() {
        synchronized(lifecycleLock) {
            stopInternal(emitStoppedState = false)
            transitionState(MusicPlaybackState.IDLE)
        }
    }

    override fun readPcmFrame(dst: ByteArray, length: Int, channels: Int): Boolean = synchronized(seekLock) {
        val ch = if (channels <= 1) 1 else 2
        val bytesPerFrame = ch * 2
        val frames = length / bytesPerFrame
        if (frames <= 0 || state != MusicPlaybackState.PLAYING || pausedFlag.get()) {
            dst.fill(0, 0, length)
            return false
        }
        val neededStereoShorts = frames * 2
        if (feederStereoScratch.size < neededStereoShorts) {
            feederStereoScratch = ShortArray(neededStereoShorts)
        }
        val got = webrtcRing.read(feederStereoScratch, 0, neededStereoShorts)
        if (got < neededStereoShorts) {
            feederStereoScratch.fill(0, got, neededStereoShorts)
        }
        uplinkEnvelope.apply(feederStereoScratch, frames, got > 0)
        if (got == 0 && feederStereoScratch[0].toInt() == 0 && feederStereoScratch[1].toInt() == 0) {
            dst.fill(0, 0, length)
            return false
        }
        MusicPcmMath.stereoShortsToPcmBytes(feederStereoScratch, frames, dst, ch)
        return true
    }

    private fun stopInternal(emitStoppedState: Boolean) {
        val hadActive = state == MusicPlaybackState.PLAYING || state == MusicPlaybackState.PAUSED
        sessionCounter.incrementAndGet()
        pausedFlag.set(false)
        pendingSeekMs.set(-1L)
        decodeRing.clear()
        webrtcRing.clear()
        decodeRing.wakeAll()

        val dec = decoderThread
        val clk = clockThread
        decoderThread = null
        clockThread = null

        dec?.interrupt()
        clk?.interrupt()
        val cur = Thread.currentThread()
        if (dec != null && dec !== cur) runCatching { dec.join(600) }
        if (clk != null && clk !== cur) runCatching { clk.join(600) }

        positionMsAtomic.set(0L)
        if (emitStoppedState && hadActive) {
            transitionState(MusicPlaybackState.STOPPED)
        }
    }

    private fun isSessionActive(sid: Long): Boolean = sessionCounter.get() == sid

    private fun transitionState(newState: MusicPlaybackState) {
        if (state == newState) return
        state = newState
        runCatching { onStateChanged?.invoke(newState) }
    }

    private fun normalizeFilePath(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("file://")) trimmed.removePrefix("file://") else trimmed
    }

    // The decoder can reach EOF 400ms before playback, or while paused. Keep it
    // available for a backwards seek until the clock actually commits completion.
    private fun awaitSeekAtEof(sid: Long): Boolean {
        synchronized(seekLock) {
            if (!isSessionActive(sid)) return false
            if (pendingSeekMs.get() < 0) decodeRing.markEof()
        }
        while (isSessionActive(sid) && (isPlaying || isPaused)) {
            if (pendingSeekMs.get() >= 0) return true
            Thread.sleep(10)
        }
        return false
    }

    private fun runDecoderLoop(sid: Long, filePath: String) {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        try {
            extractor = MediaExtractor().apply { setDataSource(filePath) }
            var audioTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || trackFormat == null) {
                throw IllegalStateException("No audio track found in $filePath")
            }

            extractor.selectTrack(audioTrackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: "audio/mpeg"
            val initialRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                MusicPcmMath.OUTPUT_SAMPLE_RATE
            }
            val initialChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                2
            }
            if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                durationMsAtomic.set(trackFormat.getLong(MediaFormat.KEY_DURATION) / 1000L)
            }

            Log.i(TAG, "decoder ready sid=$sid mime=$mime rate=$initialRate ch=$initialChannels durMs=${durationMsAtomic.get()}")
            val resampler = PcmResampler(initialRate, initialChannels, MusicPcmMath.OUTPUT_SAMPLE_RATE)

            if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                val maxInput = if (trackFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    trackFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                } else {
                    0
                }
                decodeRawPcmStream(sid, extractor, resampler, initialChannels, maxInput)
                return
            }

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            val bufInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var pcmScratch = ShortArray(4096)

            while (isSessionActive(sid)) {
                // Handle seek cleanly on decoder thread
                val seekTargetMs = synchronized(seekLock) { pendingSeekMs.getAndSet(-1L) }
                if (seekTargetMs >= 0L) {
                    extractor.seekTo(seekTargetMs * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    codec.flush()
                    resampler.reset()
                    decodeRing.clear()
                    inputDone = false
                }

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                                codec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufInfo, 10_000L)
                when {
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        val size = bufInfo.size
                        if (outBuf != null && size > 0) {
                            outBuf.position(bufInfo.offset)
                            outBuf.limit(bufInfo.offset + size)
                            val shortCount = size / 2
                            if (pcmScratch.size < shortCount) {
                                pcmScratch = ShortArray(shortCount)
                            }
                            outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcmScratch, 0, shortCount)
                            val currentCh = runCatching {
                                codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            }.getOrDefault(initialChannels).coerceAtLeast(1)
                            val srcFrames = shortCount / currentCh
                            if (srcFrames > 0) {
                                val stereo48k = resampler.process(pcmScratch, srcFrames)
                                if (stereo48k.isNotEmpty()) {
                                    val written = decodeRing.writeBlocking(stereo48k, 0, stereo48k.size) {
                                        !isSessionActive(sid) || pendingSeekMs.get() >= 0L
                                    }
                                    if (!written && !isSessionActive(sid)) {
                                        codec.releaseOutputBuffer(outIdx, false)
                                        return
                                    }
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            if (!awaitSeekAtEof(sid)) return
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        val newRate = if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        } else {
                            initialRate
                        }
                        val newCh = if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        } else {
                            initialChannels
                        }
                        Log.i(TAG, "decoder output format changed sid=$sid rate=$newRate ch=$newCh")
                        resampler.reconfigure(newRate, newCh)
                    }
                }
            }

        } catch (e: Throwable) {
            if (isSessionActive(sid)) {
                Log.e(TAG, "decoder failed sid=$sid: ${e.message}", e)
                decodeRing.markEof()
                transitionState(MusicPlaybackState.ERROR)
                runCatching { onError?.invoke(e) }
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor?.release() }
        }
    }

    private fun decodeRawPcmStream(
        sid: Long,
        extractor: MediaExtractor,
        resampler: PcmResampler,
        channels: Int,
        reportedMaxInputSize: Int = 0
    ) {
        val bufCap = maxOf(reportedMaxInputSize, 262_144)
        val byteBuf = ByteBuffer.allocateDirect(bufCap).order(ByteOrder.LITTLE_ENDIAN)
        val shortScratch = ShortArray(bufCap / 2)
        while (isSessionActive(sid)) {
            val seekTargetMs = synchronized(seekLock) { pendingSeekMs.getAndSet(-1L) }
            if (seekTargetMs >= 0L) {
                extractor.seekTo(seekTargetMs * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                resampler.reset()
                decodeRing.clear()
            }
            byteBuf.clear()
            val n = extractor.readSampleData(byteBuf, 0)
            if (n < 0) {
                if (awaitSeekAtEof(sid)) continue
                return
            }
            if (n >= 2) {
                byteBuf.limit(n)
                val shortCount = n / 2
                byteBuf.asShortBuffer().get(shortScratch, 0, shortCount)
                val frames = shortCount / channels.coerceAtLeast(1)
                if (frames > 0) {
                    val stereo48k = resampler.process(shortScratch, frames)
                    if (stereo48k.isNotEmpty()) {
                        val written = decodeRing.writeBlocking(stereo48k, 0, stereo48k.size) {
                            !isSessionActive(sid) || pendingSeekMs.get() >= 0L
                        }
                        if (!written && !isSessionActive(sid)) return
                    }
                }
            }
            extractor.advance()
        }
    }

    private fun runPlaybackClockLoop(sid: Long) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }

        val rawFrame = ShortArray(MusicPcmMath.STEREO_SHORTS_PER_10MS)
        val scaledFrame = ShortArray(MusicPcmMath.STEREO_SHORTS_PER_10MS)
        var audioTrack: AudioTrack? = createLocalAudioTrack(currentSoundType)
        var trackPlaying = false

        var monitorEnvelope = SeekEnvelope()
        var seekBaseMs = 0L
        var framesSinceBase = 0L
        var nextTickNs = System.nanoTime()
        val tickIntervalNs = 10_000_000L // 10ms

        try {
            while (isSessionActive(sid)) {
                if (state == MusicPlaybackState.ERROR) break

                // Recreate local AudioTrack cleanly if soundType changed mid-playback
                if (soundTypeDirty) {
                    soundTypeDirty = false
                    releaseAudioTrack(audioTrack)
                    audioTrack = createLocalAudioTrack(currentSoundType)
                    trackPlaying = false
                }

                // Handle seek flush on clock side
                val target = synchronized(seekLock) { clockSeekMs.also { clockSeekMs = -1L } }
                if (target >= 0L) {
                    seekBaseMs = target
                    framesSinceBase = 0L
                    if (!trackPlaying) monitorEnvelope = SeekEnvelope()
                    monitorEnvelope.begin()
                    if (trackPlaying) runCatching { audioTrack?.pause() }
                    // Paused AudioTracks also retain queued pre-seek audio.
                    runCatching { audioTrack?.flush() }
                    trackPlaying = false
                    nextTickNs = System.nanoTime()
                }

                if (pausedFlag.get()) {
                    if (trackPlaying) {
                        runCatching { audioTrack?.pause() }
                        trackPlaying = false
                    }
                    try {
                        Thread.sleep(15L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    nextTickNs = System.nanoTime()
                    continue
                }

                // Drift-compensated 10ms pacing
                val now = System.nanoTime()
                val sleepNs = nextTickNs - now
                if (sleepNs > 500_000L) {
                    LockSupport.parkNanos(sleepNs)
                    if (!isSessionActive(sid) || Thread.interrupted()) break
                } else if (sleepNs < -100_000_000L) {
                    nextTickNs = now
                }
                nextTickNs += tickIntervalNs

                if (pausedFlag.get() || !isSessionActive(sid)) continue

                val readShorts = synchronized(seekLock) {
                    if (clockSeekMs >= 0L) -1 else decodeRing.read(rawFrame, 0, rawFrame.size)
                }
                if (readShorts < 0) continue
                if (readShorts == 0) {
                    val completed = synchronized(seekLock) {
                        if (clockSeekMs < 0 && isSessionActive(sid) && isPlaying && decodeRing.isEofAndEmpty()) {
                            state = MusicPlaybackState.COMPLETED
                            true
                        } else false
                    }
                    if (completed) {
                        Log.i(TAG, "playback completed sid=$sid posMs=${positionMsAtomic.get()} durMs=${durationMsAtomic.get()}")
                        webrtcRing.clear()
                        if (trackPlaying) {
                            runCatching {
                                audioTrack?.pause()
                                audioTrack?.flush()
                            }
                            trackPlaying = false
                        }
                        if (isSessionActive(sid)) {
                            runCatching { onStateChanged?.invoke(MusicPlaybackState.COMPLETED) }
                            runCatching { onCompleted?.invoke() }
                        }
                        break
                    }
                    // Decoder pre-filling; wait for next 10ms tick without advancing position
                    continue
                }

                if (readShorts < rawFrame.size) {
                    rawFrame.fill(0, readShorts, rawFrame.size)
                }

                MusicPcmMath.applyGain(rawFrame, scaledFrame, rawFrame.size, volumeAtomic.get())

                framesSinceBase += (readShorts / 2)
                val computedMs = seekBaseMs + (framesSinceBase * 1000L) / MusicPcmMath.OUTPUT_SAMPLE_RATE
                val dur = durationMsAtomic.get()
                val committed = synchronized(seekLock) {
                    if (clockSeekMs >= 0L || !isSessionActive(sid)) false else {
                        positionMsAtomic.set(if (dur > 0L) computedMs.coerceAtMost(dur) else computedMs)
                        webrtcRing.writeDropOldest(scaledFrame, 0, scaledFrame.size)
                        true
                    }
                }
                if (!committed) continue

                // Local host monitor playback (L-node strictly self-filters publisher's own music slot)
                if (!localMonitorMutedFlag.get()) {
                    val track = audioTrack
                    if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
                        runCatching {
                            if (!trackPlaying) {
                                track.play()
                                trackPlaying = true
                            }
                            monitorEnvelope.apply(scaledFrame, scaledFrame.size / 2)
                            track.write(scaledFrame, 0, scaledFrame.size, AudioTrack.WRITE_NON_BLOCKING)
                        }
                    }
                } else if (trackPlaying) {
                    runCatching {
                        audioTrack?.pause()
                        audioTrack?.flush()
                    }
                    trackPlaying = false
                }
            }
        } finally {
            releaseAudioTrack(audioTrack)
        }
    }

    private fun createLocalAudioTrack(soundType: SoundType): AudioTrack? {
        return try {
            val minBuf = AudioTrack.getMinBufferSize(
                MusicPcmMath.OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return null
            val bufBytes = maxOf(minBuf * 2, MusicPcmMath.STEREO_SHORTS_PER_10MS * 2 * 6)
            val usage = if (soundType == SoundType.MEDIA) {
                AudioAttributes.USAGE_MEDIA
            } else {
                AudioAttributes.USAGE_VOICE_COMMUNICATION
            }
            val attrs = AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val fmt = AudioFormat.Builder()
                .setSampleRate(MusicPcmMath.OUTPUT_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
            val track = AudioTrack(
                attrs,
                fmt,
                bufBytes,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE
            )
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                track
            } else {
                runCatching { track.release() }
                null
            }
        } catch (e: Throwable) {
            Log.w(TAG, "createLocalAudioTrack unavailable (continuing WebRTC-only): ${e.message}")
            null
        }
    }

    private fun releaseAudioTrack(track: AudioTrack?) {
        if (track == null) return
        runCatching {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.pause()
                track.flush()
            }
            track.stop()
        }
        runCatching { track.release() }
    }
}
