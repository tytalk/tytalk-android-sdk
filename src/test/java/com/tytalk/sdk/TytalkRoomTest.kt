package com.tytalk.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TytalkRoomTest {
    private class FakeAudioController : TytalkAudioController {
        override var soundType: SoundType = SoundType.COMMUNICATION
            private set
        override var preferredRoute: AudioRoute = AudioRoute.AUTO
            private set
        override var activeRoute: AudioRoute = AudioRoute.SPEAKER
            private set
        override var isActive: Boolean = false
            private set
        override var onRouteChanged: ((AudioRoute) -> Unit)? = null
        override var onInterruption: ((InterruptionPhase, Boolean) -> Unit)? = null

        override fun activate(soundType: SoundType, route: AudioRoute) {
            this.soundType = soundType
            this.preferredRoute = route
            this.isActive = true
            this.activeRoute = if (route == AudioRoute.AUTO) AudioRoute.SPEAKER else route
        }
        override fun setSoundType(soundType: SoundType) { this.soundType = soundType }
        override fun setAudioRoute(route: AudioRoute) {
            this.preferredRoute = route
            val next = if (route == AudioRoute.AUTO) AudioRoute.SPEAKER else route
            if (next != activeRoute) {
                activeRoute = next
                onRouteChanged?.invoke(next)
            }
        }
        override fun deactivate() { isActive = false }
    }

    private class FakePC : TytalkPeerConnection {
        override var onConnectionStateChange: ((ConnectionState) -> Unit)? = null
        override var onDataChannelOpen: (() -> Unit)? = null
        override var onDataChannelMessage: ((String) -> Unit)? = null
        var lastBitrateBps = 0
        var micEnabled = true
        var remoteEnabled = true
        val sentDC = ArrayList<String>()
        var levels = AudioLevelsSnapshot()

        override fun createListenOffer(slotCount: Int) = "v=0\r\na=fingerprint:sha-256 AA:BB\r\n"
        override fun createPublishOffer(stereoMusic: Boolean) = "v=0\r\na=fingerprint:sha-256 CC:DD\r\n"
        override fun setRemoteAnswer(sdp: String) {}
        override fun setAudioSendBitrate(maxBitrateBps: Int) { lastBitrateBps = maxBitrateBps }
        override fun setLocalMicEnabled(enabled: Boolean) { micEnabled = enabled }
        override fun setRemoteAudioEnabled(enabled: Boolean) { remoteEnabled = enabled }
        override fun sendDataChannelText(text: String): Boolean { sentDC.add(text); return true }
        override fun fetchAudioLevels() = levels
        var closed = false
        override fun close() { closed = true }
    }

    @Test
    fun probeBestRegionAndFullWerewolfVoiceLifecycle() {
        val probe = TytalkRoom.probeBestRegion(
            endpoints = mapOf("ap-hongkong" to "https://hk.tytalk.cn", "ap-singapore" to "https://sg.tytalk.cn"),
            transport = object : TytalkHttpTransport {
                override fun request(method: String, url: String, headers: Map<String, String>, body: String?, timeoutMs: Int): HttpResponseData {
                    return if (url.contains("hk.tytalk.cn")) {
                        Thread.sleep(10)
                        HttpResponseData(200, """{"ok":true,"region":"ap-hongkong"}""")
                    } else {
                        Thread.sleep(45)
                        HttpResponseData(200, """{"ok":true,"region":"ap-singapore"}""")
                    }
                }
            }
        )
        assertEquals("ap-hongkong", probe.bestRegion)
        assertNotNull(probe.rttMs)

        val pcs = ArrayList<FakePC>()
        val factory = object : TytalkWebRTCFactory {
            override fun createPeerConnection(iceServers: List<IceServer>): TytalkPeerConnection {
                val p = FakePC()
                pcs.add(p)
                return p
            }
        }
        val audio = FakeAudioController()
        val transport = object : TytalkHttpTransport {
            override fun request(method: String, url: String, headers: Map<String, String>, body: String?, timeoutMs: Int): HttpResponseData {
                return when {
                    url.endsWith("/api/v1/media/listen") -> HttpResponseData(
                        200,
                        """{"session_id":"ls-1","node_id":"hk-l1","node_region":"ap-hongkong","home_region":"ap-hongkong","answer_sdp":"v=0","slot_count":8,"room_epoch":1,"grants":[{"slot":1,"uid":"bob","source_kind":"mic","epoch":1}]}"""
                    )
                    url.endsWith("/api/v1/media/publish") -> HttpResponseData(
                        200,
                        """{"session_id":"pb-1","node_id":"hk-s1","node_region":"ap-hongkong","home_region":"ap-hongkong","slot":0,"slot_epoch":1,"bitrate_bps":24000,"answer_sdp":"v=0","room_epoch":1}"""
                    )
                    else -> HttpResponseData(200, """{"ok":true}""")
                }
            }
        }

        val routes = ArrayList<AudioRoute>()
        val interruptions = ArrayList<InterruptionPhase>()
        val room = TytalkRoom(
            config = TytalkRoomConfig(
                baseUrl = "https://hk.tytalk.cn",
                roomToken = "tok-main",
                uid = "alice",
                preferredRegion = probe.bestRegion,
                soundType = SoundType.COMMUNICATION,
                audioRoute = AudioRoute.SPEAKER,
                volumeIntervalMs = 5000L
            ),
            webrtcFactory = factory,
            audioController = audio,
            signaling = TytalkSignalingClient(transport)
        )
        room.listener = object : TytalkRoomListener {
            override fun onAudioRouteChanged(route: AudioRoute) { routes.add(route) }
            override fun onAudioInterruption(phase: InterruptionPhase, shouldResume: Boolean) { interruptions.add(phase) }
        }

        room.join()
        assertTrue(audio.isActive)
        assertEquals("hk-l1", room.listenNodeId)

        room.startSpeaking()
        val listenPC = pcs[0]
        val pubPC = pcs[1]
        assertEquals(24_000, pubPC.lastBitrateBps)

        // sound_type & route switching
        room.setSoundType(SoundType.MEDIA)
        assertEquals(SoundType.MEDIA, room.soundType)
        room.setAudioRoute(AudioRoute.BLUETOOTH)
        room.setAudioRoute(AudioRoute.EARPIECE)
        assertEquals(listOf(AudioRoute.BLUETOOTH, AudioRoute.EARPIECE), routes)

        // Phone call interruption & automatic mic recovery
        assertTrue(pubPC.micEnabled)
        audio.onInterruption?.invoke(InterruptionPhase.BEGAN, false)
        assertFalse(pubPC.micEnabled)
        audio.onInterruption?.invoke(InterruptionPhase.ENDED, true)
        assertTrue(pubPC.micEnabled)
        assertEquals(listOf(InterruptionPhase.BEGAN, InterruptionPhase.ENDED), interruptions)

        // Speaking volume correlation (local alice + slot_1 -> bob)
        pubPC.levels = AudioLevelsSnapshot(localMicLevel = 0.68)
        listenPC.levels = AudioLevelsSnapshot(remoteSlotLevels = mapOf(1 to 0.52))
        val vols = room.pollUserVolumesOnce()
        assertEquals(2, vols.size)
        assertEquals(UserVolume("alice", 0, 68, isLocal = true, isSpeaking = true), vols[0])
        assertEquals(UserVolume("bob", 1, 52, isLocal = false, isSpeaking = true), vols[1])

        // Private mute_peers & speaker mute
        room.setMutedPeers(listOf("bob", "bob"))
        assertEquals(listOf("bob"), room.mutedPeers)
        assertTrue(listenPC.sentDC[0].contains("mute_peers"))
        room.setSpeakerMuted(true)
        assertFalse(listenPC.remoteEnabled)

        // Werewolf sub-room switch keeps OS audio session alive
        room.switchRoom("tok-wolf")
        assertTrue(audio.isActive)
        assertEquals("tok-wolf", room.config.roomToken)

        room.release()
        assertFalse(audio.isActive)
    }

    private class FakeMusicController : TytalkMusicController {
        override var state: MusicPlaybackState = MusicPlaybackState.IDLE
        override val isPlaying: Boolean get() = state == MusicPlaybackState.PLAYING
        override val isPaused: Boolean get() = state == MusicPlaybackState.PAUSED
        override var currentPositionMs: Long = 0L
        override var durationMs: Long = 180_000L
        override var volume: Int = 100
        override var onStateChanged: ((MusicPlaybackState) -> Unit)? = null
        override var onCompleted: (() -> Unit)? = null
        override var onError: ((Throwable) -> Unit)? = null

        var lastPath: String = ""
        var monitorMuted: Boolean = false
        var lastSoundType: SoundType = SoundType.COMMUNICATION
        var playCalls = 0
        var stopCalls = 0
        var released = false

        override fun play(
            filePath: String,
            volume: Int,
            soundType: SoundType,
            localMonitorMuted: Boolean
        ): Boolean {
            if (filePath.isBlank()) return false
            playCalls++
            lastPath = filePath
            this.volume = volume
            lastSoundType = soundType
            this.monitorMuted = localMonitorMuted
            currentPositionMs = 0L
            state = MusicPlaybackState.PLAYING
            onStateChanged?.invoke(state)
            return true
        }

        override fun pause(): Boolean {
            if (state != MusicPlaybackState.PLAYING) return false
            state = MusicPlaybackState.PAUSED
            onStateChanged?.invoke(state)
            return true
        }

        override fun resume(): Boolean {
            if (state != MusicPlaybackState.PAUSED) return false
            state = MusicPlaybackState.PLAYING
            onStateChanged?.invoke(state)
            return true
        }

        override fun stop() {
            stopCalls++
            state = MusicPlaybackState.STOPPED
            onStateChanged?.invoke(state)
        }

        override fun seekTo(positionMs: Long): Boolean {
            currentPositionMs = positionMs.coerceIn(0L, durationMs)
            return true
        }

        override fun setLocalMonitorMuted(muted: Boolean) {
            monitorMuted = muted
        }

        override fun setSoundType(soundType: SoundType) {
            lastSoundType = soundType
        }

        override fun release() {
            released = true
        }

        override fun readPcmFrame(dst: ByteArray, length: Int, channels: Int): Boolean {
            dst.fill(0, 0, length)
            return state == MusicPlaybackState.PLAYING
        }

        fun simulateComplete() {
            state = MusicPlaybackState.COMPLETED
            onStateChanged?.invoke(state)
            onCompleted?.invoke()
        }
    }

    @Test
    fun seekEnvelopeBridgesOppositeFullScaleSamplesAndWaitsForNewAudio() {
        val envelope = SeekEnvelope()
        val frame = ShortArray(960) { if (it % 2 == 0) 32767 else -32768 }
        envelope.apply(frame, 480)
        envelope.begin()
        val tail = ShortArray(960)
        envelope.apply(tail, 480, hasAudio = false)
        assertEquals(32767, tail[0].toInt())
        assertEquals(-32768, tail[1].toInt())
        assertTrue(tail.drop(480).all { it.toInt() == 0 })
        frame.fill(-30000)
        envelope.apply(frame, 480)
        assertEquals(0, frame[0].toInt())
        assertEquals(-30000, frame.last().toInt())
        envelope.begin()
        frame.fill(30000)
        envelope.apply(frame, 480)
        assertEquals(-30000, frame[0].toInt())
        assertEquals(0, frame[480].toInt())
        assertTrue((2 until frame.size).all { kotlin.math.abs(frame[it] - frame[it - 2]) <= 126 })
    }

    @Test
    fun pcmResamplerGainAndSdpStereoHelpers() {
        // 1. 48kHz mono -> 48kHz stereo expansion
        val mono48 = PcmResampler(48_000, 1, 48_000)
        val outMono = mono48.process(shortArrayOf(1000, -2000, 3000), 3)
        assertEquals(6, outMono.size)
        assertEquals(1000.toShort(), outMono[0])
        assertEquals(1000.toShort(), outMono[1])
        assertEquals((-2000).toShort(), outMono[2])
        assertEquals((-2000).toShort(), outMono[3])

        // 2. 44.1kHz stereo -> 48kHz stereo across two consecutive chunks
        val resampler = PcmResampler(44_100, 2, 48_000)
        val chunk = ShortArray(441 * 2) { i -> ((i / 2) * 10).toShort() }
        val out1 = resampler.process(chunk, 441)
        val out2 = resampler.process(chunk, 441)
        val totalFrames = (out1.size + out2.size) / 2
        // 882 frames @ 44.1kHz ~= 960 frames @ 48kHz
        assertTrue("Expected ~960 resampled frames, got $totalFrames", totalFrames in 956..962)

        // 3. Volume scaling (0..200 with 16-bit saturation)
        val src = shortArrayOf(10_000, -10_000, 25_000, -25_000)
        val dst = ShortArray(4)
        MusicPcmMath.applyGain(src, dst, 4, 0)
        assertTrue(dst.all { it == 0.toShort() })
        MusicPcmMath.applyGain(src, dst, 4, 50)
        assertEquals(5_000.toShort(), dst[0])
        assertEquals((-5_000).toShort(), dst[1])
        MusicPcmMath.applyGain(src, dst, 4, 200)
        assertEquals(20_000.toShort(), dst[0])
        assertEquals(Short.MAX_VALUE, dst[2])
        assertEquals(Short.MIN_VALUE, dst[3])

        // 4. Stereo shorts -> stereo/mono LE PCM bytes
        val stereoShorts = shortArrayOf(0x1234.toShort(), 0x5678.toShort())
        val stereoBytes = ByteArray(4)
        MusicPcmMath.stereoShortsToPcmBytes(stereoShorts, 1, stereoBytes, 2)
        assertEquals(0x34.toByte(), stereoBytes[0])
        assertEquals(0x12.toByte(), stereoBytes[1])
        assertEquals(0x78.toByte(), stereoBytes[2])
        assertEquals(0x56.toByte(), stereoBytes[3])

        val monoPair = shortArrayOf(1000, 3000)
        val monoBytes = ByteArray(2)
        MusicPcmMath.stereoShortsToPcmBytes(monoPair, 1, monoBytes, 1)
        val monoSample = ((monoBytes[1].toInt() shl 8) or (monoBytes[0].toInt() and 0xFF)).toShort()
        assertEquals(2000.toShort(), monoSample)

        // 5. Ring buffer drop-oldest & EOF
        val ring = PcmShortRingBuffer(4)
        ring.writeDropOldest(shortArrayOf(1, 2, 3, 4, 5, 6), 0, 6)
        val outRing = ShortArray(4)
        assertEquals(4, ring.read(outRing, 0, 4))
        assertEquals(3.toShort(), outRing[0])
        assertEquals(6.toShort(), outRing[3])
        ring.markEof()
        assertTrue(ring.isEofAndEmpty())

        // 6. SDP Opus stereo fmtp injection (idempotent)
        val sampleSdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\na=fmtp:111 minptime=10;useinbandfec=1\r\n"
        val tuned = ensureOpusStereoInSdp(sampleSdp)
        assertTrue(tuned.contains("a=fmtp:111 minptime=10;useinbandfec=1;stereo=1;sprop-stereo=1"))
        assertEquals(tuned, ensureOpusStereoInSdp(tuned))
    }

    @Test
    fun musicLifecycleReuseInterruptionAndUnpublish() {
        var musicPcCount = 0
        val pcs = ArrayList<FakePC>()
        val factory = object : TytalkWebRTCFactory {
            override fun createPeerConnection(iceServers: List<IceServer>): TytalkPeerConnection {
                val p = FakePC()
                pcs.add(p)
                return p
            }

            override fun createMusicPeerConnection(
                iceServers: List<IceServer>,
                pcmProvider: MusicPcmProvider
            ): TytalkPeerConnection {
                musicPcCount++
                val p = FakePC()
                pcs.add(p)
                return p
            }
        }
        val audio = FakeAudioController()
        val music = FakeMusicController()
        val unpublishBodies = ArrayList<String>()
        val transport = object : TytalkHttpTransport {
            override fun request(method: String, url: String, headers: Map<String, String>, body: String?, timeoutMs: Int): HttpResponseData {
                return when {
                    url.endsWith("/api/v1/media/listen") -> HttpResponseData(
                        200,
                        """{"session_id":"ls-m1","node_id":"gz-l1","node_region":"ap-guangzhou","home_region":"ap-guangzhou","answer_sdp":"v=0","slot_count":8,"room_epoch":1,"grants":[]}"""
                    )
                    url.endsWith("/api/v1/media/publish") -> HttpResponseData(
                        200,
                        """{"session_id":"pb-m1","node_id":"gz-s1","node_region":"ap-guangzhou","home_region":"ap-guangzhou","slot":2,"slot_epoch":1,"bitrate_bps":96000,"answer_sdp":"v=0","room_epoch":1}"""
                    )
                    url.endsWith("/api/v1/media/unpublish") -> {
                        unpublishBodies.add(body ?: "")
                        HttpResponseData(200, """{"ok":true}""")
                    }
                    else -> HttpResponseData(200, """{"ok":true}""")
                }
            }
        }

        val states = ArrayList<MusicPlaybackState>()
        var completedCount = 0
        val room = TytalkRoom(
            config = TytalkRoomConfig(
                baseUrl = "https://app.tytalk.cn",
                roomToken = "tok-bgm",
                uid = "host1",
                volumeIntervalMs = 5000L
            ),
            webrtcFactory = factory,
            audioController = audio,
            signaling = TytalkSignalingClient(transport),
            musicController = music
        )
        room.listener = object : TytalkRoomListener {
            override fun onMusicStateChanged(state: MusicPlaybackState) { states.add(state) }
            override fun onMusicCompleted() { completedCount++ }
        }

        room.join()
        assertTrue(room.playMusicFile("/tmp/song1.mp3", force = true, volume = 120))
        assertEquals(1, musicPcCount)
        assertTrue(room.isMusicPlaying)
        assertEquals(120, room.musicVolume)
        assertEquals(96_000, pcs[1].lastBitrateBps)

        // Volume / seek / speaker mute / soundType propagation
        room.setMusicVolume(150)
        assertEquals(150, music.volume)
        assertTrue(room.seekMusic(42_000L))
        assertEquals(42_000L, room.getMusicPositionMs())
        assertEquals(180_000L, room.getMusicDurationMs())
        room.setSpeakerMuted(true)
        assertTrue(music.monitorMuted)
        room.setSoundType(SoundType.MEDIA)
        assertEquals(SoundType.MEDIA, music.lastSoundType)

        // Pause / resume & phone call interruption
        assertTrue(room.pauseMusic())
        assertTrue(room.isMusicPaused)
        assertTrue(room.resumeMusic())
        assertTrue(room.isMusicPlaying)

        audio.onInterruption?.invoke(InterruptionPhase.BEGAN, false)
        assertTrue(room.isMusicPaused)
        audio.onInterruption?.invoke(InterruptionPhase.ENDED, true)
        assertTrue(room.isMusicPlaying)

        // Track completion & seamless next-song reuse of existing musicPC
        music.simulateComplete()
        assertEquals(1, completedCount)
        assertTrue(room.playMusicFile("/tmp/song2.mp3", force = true, volume = 80))
        assertEquals(1, musicPcCount) // reused active musicPC!
        assertEquals("/tmp/song2.mp3", music.lastPath)
        assertEquals(80, room.musicVolume)

        // Stop releases musicPC & calls unpublish("music")
        room.stopMusic()
        assertFalse(room.isMusicPlaying)
        assertTrue(unpublishBodies.any { it.contains("\"music\"") })

        val ended = java.util.concurrent.CountDownLatch(1)
        room.listener = object : TytalkRoomListener {
            override fun onRoomEnded(reason: String) {
                if (!room.isJoined && !room.isSpeaking && !audio.isActive && !music.isPaused &&
                    pcs.all { it.closed } && reason == "closed") ended.countDown()
            }
        }
        val stale = pcs.first().onDataChannelMessage!!
        room.switchRoom("next")
        val current = pcs.last()
        room.startSpeaking()
        assertTrue(room.playMusicFile("/tmp/song3.mp3"))
        assertTrue(room.pauseMusic())
        stale("""{"type":"ended","reason":"stale"}""")
        current.onDataChannelMessage!!("""{"type":"ended","reason":"closed"}""")
        assertTrue(ended.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(0L, room.roomEpoch)
        room.release()
        assertTrue(music.released)
    }

    @Test
    fun publishAndMusicReconnectStopImmediatelyOnHttp403() {
        val pcs = ArrayList<FakePC>()
        val factory = object : TytalkWebRTCFactory {
            override fun createPeerConnection(iceServers: List<IceServer>): TytalkPeerConnection {
                val p = FakePC()
                pcs.add(p)
                return p
            }
        }
        val audio = FakeAudioController()
        val music = FakeMusicController()
        var publishCalls = 0
        var rejectPublish = false
        val transport = object : TytalkHttpTransport {
            override fun request(method: String, url: String, headers: Map<String, String>, body: String?, timeoutMs: Int): HttpResponseData {
                return when {
                    url.endsWith("/api/v1/media/listen") -> HttpResponseData(
                        200,
                        """{"session_id":"ls-1","node_id":"gz-l1","answer_sdp":"v=0","slot_count":8,"room_epoch":1}"""
                    )
                    url.endsWith("/api/v1/media/publish") -> {
                        publishCalls++
                        if (rejectPublish) {
                            HttpResponseData(403, """{"error":"publish authorization grant required"}""")
                        } else {
                            HttpResponseData(
                                200,
                                """{"session_id":"pb-$publishCalls","node_id":"gz-s1","slot":0,"slot_epoch":1,"bitrate_bps":32000,"answer_sdp":"v=0","room_epoch":1}"""
                            )
                        }
                    }
                    else -> HttpResponseData(200, """{"ok":true}""")
                }
            }
        }

        val errors = ArrayList<Throwable>()
        val states = ArrayList<Pair<String, ConnectionState>>()
        val room = TytalkRoom(
            config = TytalkRoomConfig(
                baseUrl = "https://app.tytalk.cn",
                roomToken = "tok-seat",
                uid = "player1",
                volumeIntervalMs = 5000L
            ),
            webrtcFactory = factory,
            audioController = audio,
            signaling = TytalkSignalingClient(transport),
            musicController = music
        )
        room.listener = object : TytalkRoomListener {
            override fun onError(error: Throwable) { synchronized(errors) { errors.add(error) } }
            override fun onConnectionStateChanged(side: String, state: ConnectionState) {
                synchronized(states) { states.add(side to state) }
            }
        }

        room.join()
        room.startSpeaking()
        assertTrue(room.isSpeaking)
        assertEquals(1, publishCalls)

        // Revoke seat server-side and simulate S-node ICE disconnect -> must attempt ONLY ONCE, stop retry, reset isSpeaking!
        rejectPublish = true
        val pubPC = pcs[1]
        pubPC.onConnectionStateChange?.invoke(ConnectionState.FAILED)

        val deadline = System.currentTimeMillis() + 2000L
        while (System.currentTimeMillis() < deadline && room.isSpeaking) {
            Thread.sleep(20)
        }
        Thread.sleep(350) // Ensure no second retry fires after the 200ms backoff!
        assertFalse(room.isSpeaking)
        assertEquals(2, publishCalls) // 1 initial + exactly 1 failed 403 reconnect attempt (no retry loop!)
        assertTrue(synchronized(errors) { errors.any { (it as? TytalkException)?.statusCode == 403 } })
        assertTrue(synchronized(states) { states.any { it.first == "publish" && it.second == ConnectionState.DISCONNECTED } })

        // Verify music reconnect also stops immediately on 403
        rejectPublish = false
        assertTrue(room.playMusicFile("/tmp/bgm.mp3", force = true))
        val musicPubCallsBefore = publishCalls
        rejectPublish = true
        val musicPC = pcs.last()
        musicPC.onConnectionStateChange?.invoke(ConnectionState.FAILED)
        val deadline2 = System.currentTimeMillis() + 2000L
        while (System.currentTimeMillis() < deadline2 && room.isMusicPlaying) {
            Thread.sleep(20)
        }
        Thread.sleep(350)
        assertFalse(room.isMusicPlaying)
        assertEquals(musicPubCallsBefore + 1, publishCalls)

        room.release()
    }

    @Test
    fun api31AudioRouteSelectorPrioritizesBluetoothAndNeverLocksSpeakerOverA2dp() {
        val earpiece = AudioRouteSelector.TYPE_BUILTIN_EARPIECE
        val speaker = AudioRouteSelector.TYPE_BUILTIN_SPEAKER
        val sco = AudioRouteSelector.TYPE_BLUETOOTH_SCO
        val a2dp = AudioRouteSelector.TYPE_BLUETOOTH_A2DP
        val ble = AudioRouteSelector.TYPE_BLE_HEADSET
        val wired = AudioRouteSelector.TYPE_WIRED_HEADSET

        // 1. COMMUNICATION + AUTO with BT SCO available -> select SCO
        val d1 = AudioRouteSelector.selectApi31Route(
            preferredRoute = AudioRoute.AUTO,
            soundType = SoundType.COMMUNICATION,
            availableCommTypes = listOf(earpiece, speaker, sco),
            connectedOutputTypes = listOf(earpiece, speaker, a2dp, sco)
        )
        assertEquals(Api31RouteActionType.SET_COMMUNICATION_DEVICE, d1.action)
        assertEquals(sco, d1.deviceType)
        assertEquals(AudioRoute.BLUETOOTH, d1.resolvedRoute)

        // 2. COMMUNICATION + AUTO with A2DP connected BEFORE SCO appears -> CLEAR (never force speaker!)
        val d2 = AudioRouteSelector.selectApi31Route(
            preferredRoute = AudioRoute.AUTO,
            soundType = SoundType.COMMUNICATION,
            availableCommTypes = listOf(earpiece, speaker),
            connectedOutputTypes = listOf(earpiece, speaker, a2dp)
        )
        assertEquals(Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE, d2.action)
        assertEquals(AudioRoute.BLUETOOTH, d2.resolvedRoute)

        // 3. MEDIA + AUTO with A2DP + SCO -> CLEAR to preserve stereo A2DP playback
        val d3 = AudioRouteSelector.selectApi31Route(
            preferredRoute = AudioRoute.AUTO,
            soundType = SoundType.MEDIA,
            availableCommTypes = listOf(earpiece, speaker, sco),
            connectedOutputTypes = listOf(earpiece, speaker, a2dp, sco)
        )
        assertEquals(Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE, d3.action)
        assertEquals(AudioRoute.BLUETOOTH, d3.resolvedRoute)

        // 4. COMMUNICATION + AUTO with BLE headset -> prefer BLE headset over SCO
        val d4 = AudioRouteSelector.selectApi31Route(
            preferredRoute = AudioRoute.AUTO,
            soundType = SoundType.COMMUNICATION,
            availableCommTypes = listOf(earpiece, speaker, sco, ble),
            connectedOutputTypes = listOf(earpiece, speaker, a2dp, sco, ble)
        )
        assertEquals(Api31RouteActionType.SET_COMMUNICATION_DEVICE, d4.action)
        assertEquals(ble, d4.deviceType)

        // 5. COMMUNICATION + AUTO with wired headset only -> select wired
        val d5 = AudioRouteSelector.selectApi31Route(
            preferredRoute = AudioRoute.AUTO,
            soundType = SoundType.COMMUNICATION,
            availableCommTypes = listOf(earpiece, speaker, wired),
            connectedOutputTypes = listOf(earpiece, speaker, wired)
        )
        assertEquals(Api31RouteActionType.SET_COMMUNICATION_DEVICE, d5.action)
        assertEquals(wired, d5.deviceType)
        assertEquals(AudioRoute.WIRED_HEADSET, d5.resolvedRoute)

        // 6. COMMUNICATION + AUTO with NO headset -> fallback to speaker (not earpiece)
        val d6 = AudioRouteSelector.selectApi31Route(
            preferredRoute = AudioRoute.AUTO,
            soundType = SoundType.COMMUNICATION,
            availableCommTypes = listOf(earpiece, speaker),
            connectedOutputTypes = listOf(earpiece, speaker)
        )
        assertEquals(Api31RouteActionType.SET_COMMUNICATION_DEVICE, d6.action)
        assertEquals(speaker, d6.deviceType)
        assertEquals(AudioRoute.SPEAKER, d6.resolvedRoute)

        // 7. Explicit SPEAKER overrides connected Bluetooth
        val d7 = AudioRouteSelector.selectApi31Route(
            preferredRoute = AudioRoute.SPEAKER,
            soundType = SoundType.COMMUNICATION,
            availableCommTypes = listOf(earpiece, speaker, sco),
            connectedOutputTypes = listOf(earpiece, speaker, a2dp, sco)
        )
        assertEquals(Api31RouteActionType.SET_COMMUNICATION_DEVICE, d7.action)
        assertEquals(speaker, d7.deviceType)
    }
}
