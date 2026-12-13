package com.tytalk.sdk

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class TytalkMusicInstrumentedTest {

    private fun writeStereoWav(file: File, sampleRate: Int, durationMs: Int) {
        val channels = 2
        val totalFrames = (sampleRate.toLong() * durationMs / 1000L).toInt()
        val dataBytes = totalFrames * channels * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + dataBytes)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1) // PCM
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(sampleRate * channels * 2)
            putShort((channels * 2).toShort())
            putShort(16)
            put("data".toByteArray())
            putInt(dataBytes)
        }
        val pcm = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (f in 0 until totalFrames) {
            val t = f.toDouble() / sampleRate.toDouble()
            val left = (sin(2.0 * PI * 440.0 * t) * 14000.0).toInt().toShort()
            val right = (sin(2.0 * PI * 660.0 * t) * 14000.0).toInt().toShort()
            pcm.putShort(left)
            pcm.putShort(right)
        }
        FileOutputStream(file).use { out ->
            out.write(header.array())
            out.write(pcm.array())
        }
    }

    @Test
    fun nativeMusicPlayerDecodesResamplesControlsAndCompletes() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val wavFile = File(ctx.cacheDir, "tytalk_test_44100_stereo.wav")
        writeStereoWav(wavFile, sampleRate = 44_100, durationMs = 1_400)

        val player = AndroidTytalkMusicPlayer()
        val completedLatch = CountDownLatch(1)
        player.onCompleted = { completedLatch.countDown() }

        try {
            assertTrue(player.play(wavFile.absolutePath, volume = 100, soundType = SoundType.MEDIA, localMonitorMuted = false))
            // Wait up to 1s for decoded non-zero 48kHz stereo PCM frame
            val frame = ByteArray(1920)
            var gotNonZero = false
            val deadline = System.currentTimeMillis() + 1200L
            while (System.currentTimeMillis() < deadline) {
                if (player.readPcmFrame(frame, frame.size, 2) && frame.any { it.toInt() != 0 }) {
                    gotNonZero = true
                    break
                }
                Thread.sleep(15)
            }
            assertTrue("Expected non-zero 48kHz stereo PCM from 44.1kHz WAV", gotNonZero)
            assertTrue("Expected durationMs >= 1000, got ${player.durationMs}", player.durationMs >= 1000L)

            // Pause produces silence
            assertTrue(player.pause())
            assertTrue(player.isPaused)
            assertFalse(player.readPcmFrame(frame, frame.size, 2))
            assertTrue(frame.all { it.toInt() == 0 })

            // Seek into the final decode buffer, then backwards after decoder EOF.
            assertTrue(player.seekTo(1300L))
            Thread.sleep(150)
            assertTrue(player.seekTo(200L))
            assertTrue(player.currentPositionMs == 200L)
            assertFalse(player.readPcmFrame(frame, frame.size, 2))
            // Resume & seek
            assertTrue(player.resume())
            assertTrue(player.isPlaying)
            assertTrue(player.seekTo(800L))

            // Natural completion fires onCompleted
            assertTrue("Expected onCompleted within 3s", completedLatch.await(3, TimeUnit.SECONDS))
        } finally {
            player.release()
            wavFile.delete()
        }
    }

    @Test
    fun nativeMp3CodecDecodeWhenTestMp3Present() {
        val args = InstrumentationRegistry.getArguments()
        val mp3Path = args.getString("mp3Path") ?: "/data/local/tmp/test_bgm.mp3"
        val mp3File = File(mp3Path)
        Assume.assumeTrue("Optional MP3 file $mp3Path not present", mp3File.exists() && mp3File.canRead())

        val player = AndroidTytalkMusicPlayer()
        try {
            assertTrue(player.play(mp3File.absolutePath, volume = 110, soundType = SoundType.MEDIA, localMonitorMuted = false))
            val frame = ByteArray(1920)
            var nonZeroFrames = 0
            val deadline = System.currentTimeMillis() + 2500L
            while (System.currentTimeMillis() < deadline && nonZeroFrames < 10) {
                if (player.readPcmFrame(frame, frame.size, 2) && frame.any { it.toInt() != 0 }) {
                    nonZeroFrames++
                }
                Thread.sleep(15)
            }
            assertTrue("Expected >=10 non-zero decoded MP3 PCM frames, got $nonZeroFrames", nonZeroFrames >= 10)
            assertTrue("Expected MP3 durationMs > 1000, got ${player.durationMs}", player.durationMs > 1000L)
            assertTrue("Expected advancing positionMs > 0, got ${player.currentPositionMs}", player.currentPositionMs > 0L)
        } finally {
            player.release()
        }
    }

    @Test
    fun liveWebRtcStereoMusicPublishAndConcurrentMic() {
        val args = InstrumentationRegistry.getArguments()
        val baseUrl = args.getString("tytalkBaseUrl").orEmpty()
        val roomToken = args.getString("tytalkRoomToken").orEmpty()
        val uid = args.getString("tytalkUid") ?: "android_bgm_test"
        val mp3Path = args.getString("mp3Path") ?: ""
        Assume.assumeTrue("Set tytalkBaseUrl & tytalkRoomToken args for live WebRTC test", baseUrl.isNotBlank() && roomToken.isNotBlank())

        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val audioFile = if (mp3Path.isNotBlank() && File(mp3Path).canRead()) {
            File(mp3Path)
        } else {
            File(ctx.cacheDir, "tytalk_live_bgm_44100.wav").also { writeStereoWav(it, 44_100, 10_000) }
        }

        val listenConnected = CountDownLatch(1)
        val musicConnected = CountDownLatch(1)
        val micConnected = CountDownLatch(1)

        val room = TytalkRoom(
            context = ctx,
            config = TytalkRoomConfig(
                baseUrl = baseUrl,
                roomToken = roomToken,
                uid = uid,
                slotCount = 8,
                soundType = SoundType.COMMUNICATION,
                audioRoute = AudioRoute.AUTO
            )
        )
        room.listener = object : TytalkRoomListener {
            override fun onConnectionStateChanged(side: String, state: ConnectionState) {
                if (state == ConnectionState.CONNECTED) {
                    when (side) {
                        "listen" -> listenConnected.countDown()
                        "music" -> musicConnected.countDown()
                        "publish" -> micConnected.countDown()
                    }
                }
            }
        }

        try {
            room.join()
            assertTrue("listenPC should connect within 8s", listenConnected.await(8, TimeUnit.SECONDS))

            // Start stereo BGM file publish
            assertTrue(room.playMusicFile(audioFile.absolutePath, force = true, volume = 120))
            assertTrue("musicPC should connect within 8s", musicConnected.await(8, TimeUnit.SECONDS))
            Thread.sleep(600)
            assertTrue(room.isMusicPlaying)
            assertTrue("Music position should advance", room.getMusicPositionMs() > 0L)

            // Concurrent hold-to-speak mic while BGM is actively publishing (zero hardware mic conflict!)
            room.startSpeaking()
            assertTrue("publishPC (mic) should connect alongside active musicPC", micConnected.await(8, TimeUnit.SECONDS))
            Thread.sleep(400)
            room.stopSpeaking()
            assertFalse(room.isSpeaking)
            assertTrue("Music should continue playing after mic release", room.isMusicPlaying)

            // Pause / resume / seek / volume / stop
            room.setMusicVolume(75)
            assertTrue(room.pauseMusic())
            assertTrue(room.isMusicPaused)
            Thread.sleep(200)
            assertTrue(room.resumeMusic())
            assertTrue(room.isMusicPlaying)
            assertTrue(room.seekMusic(1_000L))
            Thread.sleep(300)

            room.stopMusic()
            assertFalse(room.isMusicPlaying)
        } finally {
            room.release()
            if (audioFile.name == "tytalk_live_bgm_44100.wav") audioFile.delete()
        }
    }
}
