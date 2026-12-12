# tytalk Native Android SDK (`com.tytalk:sdk`)

Official native Android (Kotlin 2.1 + Java 17 interop, `minSdk 21` – `compileSdk 34`) WebRTC voice & audio SDK for **tytalk**, built as a direct drop-in replacement for Tencent GME (`GmeEngineManager` / `ITMGContext`) in apps like `werewolf_android`.

## Core Mobile Capabilities
- **`sound_type` Volume Mode**: `SoundType.COMMUNICATION` (`0`, `MODE_IN_COMMUNICATION` + `STREAM_VOICE_CALL` + hardware AEC) ↔ `SoundType.MEDIA` (`1`, `MODE_NORMAL` + `STREAM_MUSIC`).
- **Dual-API Bluetooth / Speaker / Earpiece Routing**: Uses `AudioManager.setCommunicationDevice` on Android 12+ (API 31+) and `startBluetoothSco` / `isSpeakerphoneOn` on Android 5–11 (API 21–30), with `RECEIVER_NOT_EXPORTED` hot-plug listeners.
- **Phone Call / VoIP Interruption Recovery**: Managed via `AudioFocusRequest` (API 26+) / `requestAudioFocus` (API 21–25) — automatically pauses mic during incoming phone/WeChat calls and re-applies `soundType`, audio route, and mic state when `AUDIOFOCUS_GAIN` returns.
- **Speaking Volume Callbacks (`400ms`, `0..100`)**: Polls `libwebrtc` `getStats()` `audioLevel` and correlates virtual `slot_N` tracks to participant `uid` (`UserVolume`), matching GME `ITMG_MAIN_EVENT_TYPE_USER_VOLUMES`.
- **Glitch-Free Sub-Room Switching**: `room.switchRoom(newRoomToken)` switches between Werewolf main room and night wolf sub-room while keeping Android `AudioFocus` and hardware audio routing active.

## 1-to-1 Tencent GME → tytalk Mapping (`werewolf_android`)

| Tencent GME (`GmeEngineManager` / `GmeITMGContext`) | tytalk Android SDK (`TytalkRoom`) |
| :--- | :--- |
| `SetAdvanceParams("SetForceUseMediaVol", "0" / "1")` | `room.setSoundType(SoundType.COMMUNICATION / MEDIA)` |
| `EnterRoom(roomId, roomType, userSig)` | `room.join()` (with server-minted Ed25519 `roomToken`) |
| `SwitchRoom(wolfRoomId, wolfToken)` | `room.switchRoom(wolfRoomToken)` |
| `EnableMic(true / false)` | `room.startSpeaking()` / `room.setMicMuted(true/false)` / `room.stopSpeaking()` |
| `EnableSpeaker(true / false)` | `room.setSpeakerMuted(false / true)` |
| `SetAudioRoute(...)` / BT SCO | `room.setAudioRoute(AudioRoute.SPEAKER / EARPIECE / BLUETOOTH / AUTO)` |
| `ITMG_MAIN_EVENT_TYPE_USER_VOLUMES` | `TytalkRoomListener.onUserVolumes(List<UserVolume>)` |
| Blacklist / mute single user locally | `room.setMutedPeers(listOf(targetUid))` (private on L-node, 0 broadcast) |

## Quick Gradle Integration

Include `sdk/android` as a Gradle module in `settings.gradle`:

```groovy
include ':tytalk-sdk'
project(':tytalk-sdk').projectDir = new File('../tytalk/sdk/android')
```

And in your app/module `build.gradle`:

```groovy
dependencies {
    implementation project(':tytalk-sdk')
}
```

### Usage Example (Kotlin or Java)

```kotlin
val probe = TytalkRoom.probeBestRegion(mapOf(
    "ap-guangzhou" to "https://api.tytalk.cc",
    "ap-hongkong" to "https://hk.tytalk.cc",
    "ap-singapore" to "https://api.tytalk.cc"
))

val room = TytalkRoom(
    context = applicationContext,
    config = TytalkRoomConfig(
        baseUrl = "https://api.tytalk.cc",
        roomToken = roomToken,
        uid = myUid,
        slotCount = 12,
        preferredRegion = probe.bestRegion,
        soundType = SoundType.fromValue(olive.soundType), // 0 or 1
        audioRoute = AudioRoute.AUTO
    )
)
room.listener = object : TytalkRoomListener {
    override fun onUserVolumes(volumes: List<UserVolume>) { /* update mic ripple UI */ }
    override fun onAudioRouteChanged(route: AudioRoute) { /* update speaker/BT icon */ }
    override fun onAudioInterruption(phase: InterruptionPhase, shouldResume: Boolean) { /* phone call UI */ }
}

// Run networking on background thread / coroutine Dispatchers.IO:
room.join()
room.startSpeaking()
room.setSoundType(SoundType.MEDIA)
room.setAudioRoute(AudioRoute.BLUETOOTH)

// Night wolf sub-room (zero-leak separate room)
room.switchRoom(wolfRoomToken)
```

---

## Public JitPack Installation (v1.2.0)

Add JitPack to your root `settings.gradle.kts` (or `build.gradle`):

```kotlin
repositories {
    google()
    mavenCentral()
    maven { url = uri("https://jitpack.io") }
}
```

Then add the dependency in your app `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.github.tytalk:tytalk-android-sdk:v1.2.0")
}
```
