package com.tytalk.sdk

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothHeadset
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

/** Platform-agnostic audio session contract (enables deterministic JVM unit tests without Robolectric). */
interface TytalkAudioController {
    val soundType: SoundType
    val preferredRoute: AudioRoute
    val activeRoute: AudioRoute
    val isActive: Boolean

    var onRouteChanged: ((AudioRoute) -> Unit)?
    var onInterruption: ((InterruptionPhase, Boolean) -> Unit)?

    fun activate(soundType: SoundType, route: AudioRoute)
    fun setSoundType(soundType: SoundType)
    fun setAudioRoute(route: AudioRoute)
    fun deactivate()
}

internal enum class Api31RouteActionType {
    SET_COMMUNICATION_DEVICE,
    CLEAR_COMMUNICATION_DEVICE
}

internal data class Api31RouteDecision(
    val action: Api31RouteActionType,
    val deviceType: Int? = null,
    val resolvedRoute: AudioRoute
)

/**
 * Pure-Kotlin Android 12+ (API 31+) audio route selection policy (unit-testable on JVM without Robolectric).
 *
 * Device type constants mirror `android.media.AudioDeviceInfo.TYPE_*`:
 * - TYPE_BUILTIN_EARPIECE = 1
 * - TYPE_BUILTIN_SPEAKER  = 2
 * - TYPE_WIRED_HEADSET    = 3
 * - TYPE_WIRED_HEADPHONES = 4
 * - TYPE_BLUETOOTH_SCO    = 7
 * - TYPE_BLUETOOTH_A2DP   = 8
 * - TYPE_USB_DEVICE       = 11
 * - TYPE_USB_HEADSET      = 22
 * - TYPE_BLE_HEADSET      = 26
 */
internal object AudioRouteSelector {
    const val TYPE_BUILTIN_EARPIECE = 1
    const val TYPE_BUILTIN_SPEAKER = 2
    const val TYPE_WIRED_HEADSET = 3
    const val TYPE_WIRED_HEADPHONES = 4
    const val TYPE_BLUETOOTH_SCO = 7
    const val TYPE_BLUETOOTH_A2DP = 8
    const val TYPE_USB_DEVICE = 11
    const val TYPE_USB_HEADSET = 22
    const val TYPE_BLE_HEADSET = 26

    private val WIRED_PRIORITY = intArrayOf(
        TYPE_WIRED_HEADSET,
        TYPE_USB_HEADSET,
        TYPE_WIRED_HEADPHONES,
        TYPE_USB_DEVICE
    )

    fun isExternalHotplugDeviceType(type: Int): Boolean {
        return type == TYPE_BLUETOOTH_SCO ||
            type == TYPE_BLUETOOTH_A2DP ||
            type == TYPE_BLE_HEADSET ||
            type == TYPE_WIRED_HEADSET ||
            type == TYPE_WIRED_HEADPHONES ||
            type == TYPE_USB_HEADSET ||
            type == TYPE_USB_DEVICE
    }

    fun isBluetoothDeviceType(type: Int): Boolean {
        return type == TYPE_BLUETOOTH_SCO ||
            type == TYPE_BLUETOOTH_A2DP ||
            type == TYPE_BLE_HEADSET
    }

    fun selectApi31Route(
        preferredRoute: AudioRoute,
        soundType: SoundType,
        availableCommTypes: List<Int>,
        connectedOutputTypes: List<Int>
    ): Api31RouteDecision {
        val hasBle = availableCommTypes.contains(TYPE_BLE_HEADSET)
        val hasSco = availableCommTypes.contains(TYPE_BLUETOOTH_SCO)
        val hasA2dp = connectedOutputTypes.contains(TYPE_BLUETOOTH_A2DP)
        val wiredComm = WIRED_PRIORITY.firstOrNull { availableCommTypes.contains(it) }
        val wiredOutput = WIRED_PRIORITY.firstOrNull { connectedOutputTypes.contains(it) }

        return when (preferredRoute) {
            AudioRoute.SPEAKER -> {
                if (availableCommTypes.contains(TYPE_BUILTIN_SPEAKER)) {
                    Api31RouteDecision(Api31RouteActionType.SET_COMMUNICATION_DEVICE, TYPE_BUILTIN_SPEAKER, AudioRoute.SPEAKER)
                } else {
                    Api31RouteDecision(Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE, null, AudioRoute.SPEAKER)
                }
            }

            AudioRoute.EARPIECE -> {
                if (availableCommTypes.contains(TYPE_BUILTIN_EARPIECE)) {
                    Api31RouteDecision(Api31RouteActionType.SET_COMMUNICATION_DEVICE, TYPE_BUILTIN_EARPIECE, AudioRoute.EARPIECE)
                } else {
                    Api31RouteDecision(Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE, null, AudioRoute.EARPIECE)
                }
            }

            AudioRoute.WIRED_HEADSET -> {
                when {
                    wiredComm != null -> Api31RouteDecision(Api31RouteActionType.SET_COMMUNICATION_DEVICE, wiredComm, AudioRoute.WIRED_HEADSET)
                    wiredOutput != null -> Api31RouteDecision(Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE, null, AudioRoute.WIRED_HEADSET)
                    availableCommTypes.contains(TYPE_BUILTIN_SPEAKER) -> Api31RouteDecision(Api31RouteActionType.SET_COMMUNICATION_DEVICE, TYPE_BUILTIN_SPEAKER, AudioRoute.SPEAKER)
                    else -> Api31RouteDecision(Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE, null, AudioRoute.SPEAKER)
                }
            }

            AudioRoute.BLUETOOTH -> {
                when {
                    soundType == SoundType.MEDIA && hasBle -> Api31RouteDecision(Api31RouteActionType.SET_COMMUNICATION_DEVICE, TYPE_BLE_HEADSET, AudioRoute.BLUETOOTH)
                    soundType == SoundType.MEDIA && hasA2dp -> Api31RouteDecision(Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE, null, AudioRoute.BLUETOOTH)
                    hasBle -> Api31RouteDecision(Api31RouteActionType.SET_COMMUNICATION_DEVICE, TYPE_BLE_HEADSET, AudioRoute.BLUETOOTH)
                    hasSco -> Api31RouteDecision(Api31RouteActionType.SET_COMMUNICATION_DEVICE, TYPE_BLUETOOTH_SCO, AudioRoute.BLUETOOTH)
                    hasA2dp -> Api31RouteDecision(Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE, null, AudioRoute.BLUETOOTH)
                    else -> Api31RouteDecision(Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE, null, AudioRoute.BLUETOOTH)
                }
            }

            AudioRoute.AUTO -> {
                // Priority 1: Bluetooth (stereo A2DP in MEDIA mode; full-duplex BLE/SCO in COMMUNICATION mode;
                // never force SPEAKER when A2DP is already connected while HFP/SCO is negotiating or disabled).
                if (soundType == SoundType.MEDIA) {
                    when {
                        hasBle -> Api31RouteDecision(Api31RouteActionType.SET_COMMUNICATION_DEVICE, TYPE_BLE_HEADSET, AudioRoute.BLUETOOTH)
                        hasA2dp -> Api31RouteDecision(Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE, null, AudioRoute.BLUETOOTH)
                        hasSco -> Api31RouteDecision(Api31RouteActionType.SET_COMMUNICATION_DEVICE, TYPE_BLUETOOTH_SCO, AudioRoute.BLUETOOTH)
                        wiredComm != null -> Api31RouteDecision(Api31RouteActionType.SET_COMMUNICATION_DEVICE, wiredComm, AudioRoute.WIRED_HEADSET)
                        wiredOutput != null -> Api31RouteDecision(Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE, null, AudioRoute.WIRED_HEADSET)
                        availableCommTypes.contains(TYPE_BUILTIN_SPEAKER) -> Api31RouteDecision(Api31RouteActionType.SET_COMMUNICATION_DEVICE, TYPE_BUILTIN_SPEAKER, AudioRoute.SPEAKER)
                        else -> Api31RouteDecision(Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE, null, AudioRoute.SPEAKER)
                    }
                } else {
                    when {
                        hasBle -> Api31RouteDecision(Api31RouteActionType.SET_COMMUNICATION_DEVICE, TYPE_BLE_HEADSET, AudioRoute.BLUETOOTH)
                        hasSco -> Api31RouteDecision(Api31RouteActionType.SET_COMMUNICATION_DEVICE, TYPE_BLUETOOTH_SCO, AudioRoute.BLUETOOTH)
                        hasA2dp -> Api31RouteDecision(Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE, null, AudioRoute.BLUETOOTH)
                        wiredComm != null -> Api31RouteDecision(Api31RouteActionType.SET_COMMUNICATION_DEVICE, wiredComm, AudioRoute.WIRED_HEADSET)
                        wiredOutput != null -> Api31RouteDecision(Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE, null, AudioRoute.WIRED_HEADSET)
                        availableCommTypes.contains(TYPE_BUILTIN_SPEAKER) -> Api31RouteDecision(Api31RouteActionType.SET_COMMUNICATION_DEVICE, TYPE_BUILTIN_SPEAKER, AudioRoute.SPEAKER)
                        else -> Api31RouteDecision(Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE, null, AudioRoute.SPEAKER)
                    }
                }
            }
        }
    }
}

/**
 * Production Android AudioManager controller supporting Android 5.0 (API 21) through Android 15 (API 35):
 * - `sound_type = 0` ([SoundType.COMMUNICATION]): MODE_IN_COMMUNICATION + hardware AEC
 * - `sound_type = 1` ([SoundType.MEDIA]): MODE_NORMAL + STREAM_MUSIC media volume (preserves stereo A2DP)
 * - Dual-API route switching: API 31+ `setCommunicationDevice`/`clearCommunicationDevice` AND API 21–30 `startBluetoothSco`/`isSpeakerphoneOn`
 * - Primary hot-plug via API 23+ `AudioManager.registerAudioDeviceCallback` (OEM/Android 13+ reliable, permission-free)
 *   + fallback system `BroadcastReceiver` (`RECEIVER_EXPORTED` on API 33+ for cross-process Bluetooth intents)
 * - Staggered Bluetooth HFP/SCO retry when A2DP connects before SCO becomes available in `availableCommunicationDevices`
 * - Cellular / VoIP phone call interruption pause & automatic route/focus recovery via AudioFocus
 */
class AndroidTytalkAudioManager(context: Context) : TytalkAudioController {
    companion object {
        private const val TAG = "TytalkAudioManager"
        private val BT_RETRY_DELAYS_MS = longArrayOf(350L, 900L, 1800L)
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val routeLock = Any()

    @Volatile override var soundType: SoundType = SoundType.COMMUNICATION
        private set
    @Volatile override var preferredRoute: AudioRoute = AudioRoute.AUTO
        private set
    @Volatile override var activeRoute: AudioRoute = AudioRoute.SPEAKER
        private set
    @Volatile override var isActive: Boolean = false
        private set

    override var onRouteChanged: ((AudioRoute) -> Unit)? = null
    override var onInterruption: ((InterruptionPhase, Boolean) -> Unit)? = null

    private var savedAudioMode: Int = AudioManager.MODE_NORMAL
    private var savedSpeakerphoneOn: Boolean = false
    private var focusRequest: AudioFocusRequest? = null
    private var receiverRegistered: Boolean = false
    private var commDeviceListener: Any? = null
    private var audioDeviceCallback: Any? = null
    private val pendingRetries = ArrayList<Runnable>()

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                onInterruption?.invoke(InterruptionPhase.BEGAN, false)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                synchronized(routeLock) {
                    if (isActive) {
                        applyAudioModeAndRouteLocked("audiofocus_gain")
                    }
                }
                onInterruption?.invoke(InterruptionPhase.ENDED, true)
            }
        }
    }

    private val routeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!isActive || intent == null) return
            val action = intent.action ?: return
            when (action) {
                Intent.ACTION_HEADSET_PLUG,
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> {
                    synchronized(routeLock) {
                        if (!isActive) return
                        if (preferredRoute == AudioRoute.AUTO || preferredRoute == AudioRoute.BLUETOOTH) {
                            applyAudioModeAndRouteLocked("broadcast:$action")
                            if (action == BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED ||
                                action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED
                            ) {
                                scheduleBluetoothReapplyLocked("broadcast_retry:$action")
                            }
                        } else {
                            notifyDetectedRouteLocked()
                        }
                    }
                }
            }
        }
    }

    override fun activate(soundType: SoundType, route: AudioRoute) {
        synchronized(routeLock) {
            this.soundType = soundType
            this.preferredRoute = route
            if (!isActive) {
                savedAudioMode = audioManager.mode
                @Suppress("DEPRECATION")
                savedSpeakerphoneOn = audioManager.isSpeakerphoneOn
            }
            isActive = true
            requestFocusLocked()
            registerRouteReceiversLocked()
            applyAudioModeAndRouteLocked("activate")
            // OEM AudioService (ColorOS/MIUI) processes setNewModeOwner asynchronously (~100-200ms);
            // schedule a single short verification reapply so Bluetooth / Speaker routing never gets reset.
            scheduleSingleReapplyLocked(350L, "activate_settle")
        }
    }

    override fun setSoundType(soundType: SoundType) {
        synchronized(routeLock) {
            this.soundType = soundType
            if (!isActive) return
            abandonFocusLocked()
            requestFocusLocked()
            applyAudioModeAndRouteLocked("setSoundType:$soundType")
            scheduleSingleReapplyLocked(300L, "soundType_settle")
        }
    }

    override fun setAudioRoute(route: AudioRoute) {
        synchronized(routeLock) {
            this.preferredRoute = route
            if (!isActive) return
            cancelPendingRetriesLocked()
            applyAudioModeAndRouteLocked("setAudioRoute:$route")
        }
    }

    override fun deactivate() {
        synchronized(routeLock) {
            if (!isActive) return
            isActive = false
            cancelPendingRetriesLocked()
            unregisterRouteReceiversLocked()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { audioManager.clearCommunicationDevice() }
            } else {
                @Suppress("DEPRECATION")
                runCatching {
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                    audioManager.isSpeakerphoneOn = savedSpeakerphoneOn
                }
            }
            runCatching { audioManager.mode = savedAudioMode }
            abandonFocusLocked()
        }
    }

    private fun cancelPendingRetriesLocked() {
        for (r in pendingRetries) {
            mainHandler.removeCallbacks(r)
        }
        pendingRetries.clear()
    }

    private fun scheduleSingleReapplyLocked(delayMs: Long, reason: String) {
        val task = Runnable {
            synchronized(routeLock) {
                if (!isActive) return@Runnable
                applyAudioModeAndRouteLocked(reason)
            }
        }
        pendingRetries.add(task)
        mainHandler.postDelayed(task, delayMs)
    }

    private fun scheduleBluetoothReapplyLocked(reason: String) {
        cancelPendingRetriesLocked()
        for (delayMs in BT_RETRY_DELAYS_MS) {
            scheduleSingleReapplyLocked(delayMs, "${reason}_${delayMs}ms")
        }
    }

    private fun requestFocusLocked() {
        val usage = if (soundType == SoundType.COMMUNICATION) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else {
            AudioAttributes.USAGE_MEDIA
        }
        val contentType = if (soundType == SoundType.COMMUNICATION) {
            AudioAttributes.CONTENT_TYPE_SPEECH
        } else {
            AudioAttributes.CONTENT_TYPE_MUSIC
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(contentType)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()
            focusRequest = req
            audioManager.requestAudioFocus(req)
        } else {
            val stream = if (soundType == SoundType.COMMUNICATION) {
                AudioManager.STREAM_VOICE_CALL
            } else {
                AudioManager.STREAM_MUSIC
            }
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(focusChangeListener, stream, AudioManager.AUDIOFOCUS_GAIN)
        }
    }

    private fun abandonFocusLocked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(focusChangeListener)
        }
    }

    private fun applyAudioModeAndRouteLocked(reason: String) {
        val targetMode = if (soundType == SoundType.COMMUNICATION) {
            AudioManager.MODE_IN_COMMUNICATION
        } else {
            AudioManager.MODE_NORMAL
        }
        if (audioManager.mode != targetMode) {
            audioManager.mode = targetMode
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            applyRouteApi31Locked(reason)
        } else {
            applyRouteLegacyLocked(reason)
        }
        notifyDetectedRouteLocked()
    }

    private fun applyRouteApi31Locked(reason: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val commDevices = runCatching { audioManager.availableCommunicationDevices }.getOrDefault(emptyList())
        val outputDevices = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }.getOrDefault(emptyList())

        val decision = AudioRouteSelector.selectApi31Route(
            preferredRoute = preferredRoute,
            soundType = soundType,
            availableCommTypes = commDevices.map { it.type },
            connectedOutputTypes = outputDevices.map { it.type }
        )

        val currentComm = runCatching { audioManager.communicationDevice }.getOrNull()
        when (decision.action) {
            Api31RouteActionType.SET_COMMUNICATION_DEVICE -> {
                val targetType = decision.deviceType
                val pick = commDevices.firstOrNull { it.type == targetType }
                if (pick != null) {
                    if (currentComm?.id != pick.id || currentComm.type != pick.type) {
                        val ok = runCatching { audioManager.setCommunicationDevice(pick) }.getOrDefault(false)
                        Log.i(
                            TAG,
                            "route[$reason] mode=${audioManager.mode} pref=$preferredRoute -> setCommunicationDevice(type=${pick.type}, name=${pick.productName}) ok=$ok"
                        )
                    }
                }
            }
            Api31RouteActionType.CLEAR_COMMUNICATION_DEVICE -> {
                if (currentComm != null) {
                    runCatching { audioManager.clearCommunicationDevice() }
                    Log.i(
                        TAG,
                        "route[$reason] mode=${audioManager.mode} pref=$preferredRoute -> clearCommunicationDevice() resolved=${decision.resolvedRoute}"
                    )
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun applyRouteLegacyLocked(reason: String) {
        val btScoAvail = audioManager.isBluetoothScoAvailableOffCall && hasLegacyBluetoothScoDevice()
        val btA2dpAvail = hasLegacyBluetoothA2dpDevice()
        val wiredConnected = hasLegacyWiredHeadset()
        val target = when (preferredRoute) {
            AudioRoute.AUTO -> when {
                btScoAvail || btA2dpAvail -> AudioRoute.BLUETOOTH
                wiredConnected -> AudioRoute.WIRED_HEADSET
                else -> AudioRoute.SPEAKER
            }
            else -> preferredRoute
        }
        when (target) {
            AudioRoute.BLUETOOTH -> {
                audioManager.isSpeakerphoneOn = false
                if (soundType == SoundType.COMMUNICATION && btScoAvail) {
                    if (!audioManager.isBluetoothScoOn) {
                        runCatching { audioManager.startBluetoothSco() }
                        audioManager.isBluetoothScoOn = true
                    }
                } else if (audioManager.isBluetoothScoOn) {
                    runCatching { audioManager.stopBluetoothSco() }
                    audioManager.isBluetoothScoOn = false
                }
            }
            AudioRoute.WIRED_HEADSET, AudioRoute.EARPIECE -> {
                if (audioManager.isBluetoothScoOn) {
                    runCatching { audioManager.stopBluetoothSco() }
                    audioManager.isBluetoothScoOn = false
                }
                audioManager.isSpeakerphoneOn = false
            }
            AudioRoute.SPEAKER, AudioRoute.AUTO -> {
                if (audioManager.isBluetoothScoOn) {
                    runCatching { audioManager.stopBluetoothSco() }
                    audioManager.isBluetoothScoOn = false
                }
                audioManager.isSpeakerphoneOn = true
            }
        }
        Log.i(
            TAG,
            "routeLegacy[$reason] mode=${audioManager.mode} pref=$preferredRoute target=$target sco=${audioManager.isBluetoothScoOn} spk=${audioManager.isSpeakerphoneOn}"
        )
    }

    private fun hasLegacyBluetoothScoDevice(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
    }

    private fun hasLegacyBluetoothA2dpDevice(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }
    }

    private fun hasLegacyWiredHeadset(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            @Suppress("DEPRECATION")
            return audioManager.isWiredHeadsetOn
        }
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE
        }
    }

    private fun detectActiveRouteLocked(): AudioRoute {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val dev = runCatching { audioManager.communicationDevice }.getOrNull()
            return when (dev?.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET -> AudioRoute.BLUETOOTH
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE -> AudioRoute.WIRED_HEADSET
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> AudioRoute.EARPIECE
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioRoute.SPEAKER
                else -> when {
                    hasLegacyBluetoothA2dpDevice() || hasLegacyBluetoothScoDevice() -> AudioRoute.BLUETOOTH
                    hasLegacyWiredHeadset() -> AudioRoute.WIRED_HEADSET
                    else -> if (preferredRoute == AudioRoute.AUTO) AudioRoute.SPEAKER else preferredRoute
                }
            }
        }
        @Suppress("DEPRECATION")
        return when {
            audioManager.isBluetoothScoOn -> AudioRoute.BLUETOOTH
            !audioManager.isSpeakerphoneOn && hasLegacyBluetoothA2dpDevice() -> AudioRoute.BLUETOOTH
            hasLegacyWiredHeadset() -> AudioRoute.WIRED_HEADSET
            audioManager.isSpeakerphoneOn -> AudioRoute.SPEAKER
            else -> AudioRoute.EARPIECE
        }
    }

    private fun notifyDetectedRouteLocked() {
        val detected = detectActiveRouteLocked()
        if (detected != activeRoute) {
            activeRoute = detected
            Log.i(TAG, "activeRoute changed -> $detected")
            onRouteChanged?.invoke(detected)
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerRouteReceiversLocked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && audioDeviceCallback == null) {
            val cb = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    if (addedDevices.isNullOrEmpty()) return
                    val hasExternal = addedDevices.any { AudioRouteSelector.isExternalHotplugDeviceType(it.type) }
                    if (!hasExternal) return
                    val hasBt = addedDevices.any { AudioRouteSelector.isBluetoothDeviceType(it.type) }
                    synchronized(routeLock) {
                        if (!isActive) return
                        Log.i(
                            TAG,
                            "onAudioDevicesAdded types=${addedDevices.map { "${it.type}:${it.productName}" }}"
                        )
                        if (preferredRoute == AudioRoute.AUTO ||
                            (preferredRoute == AudioRoute.BLUETOOTH && hasBt) ||
                            (preferredRoute == AudioRoute.WIRED_HEADSET && !hasBt)
                        ) {
                            applyAudioModeAndRouteLocked("device_added")
                            if (hasBt) {
                                scheduleBluetoothReapplyLocked("bt_added")
                            }
                        } else {
                            notifyDetectedRouteLocked()
                        }
                    }
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    if (removedDevices.isNullOrEmpty()) return
                    val hasExternal = removedDevices.any { AudioRouteSelector.isExternalHotplugDeviceType(it.type) }
                    if (!hasExternal) return
                    synchronized(routeLock) {
                        if (!isActive) return
                        Log.i(
                            TAG,
                            "onAudioDevicesRemoved types=${removedDevices.map { "${it.type}:${it.productName}" }}"
                        )
                        if (preferredRoute == AudioRoute.AUTO || preferredRoute == AudioRoute.BLUETOOTH || preferredRoute == AudioRoute.WIRED_HEADSET) {
                            applyAudioModeAndRouteLocked("device_removed")
                        } else {
                            notifyDetectedRouteLocked()
                        }
                    }
                }
            }
            audioDeviceCallback = cb
            runCatching { audioManager.registerAudioDeviceCallback(cb, mainHandler) }
        }

        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_HEADSET_PLUG)
                addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // System Bluetooth broadcasts originate from com.android.bluetooth (cross-process UID 1002);
                // RECEIVER_EXPORTED is required on Android 13+ or broadcasts are silently dropped.
                appContext.registerReceiver(routeReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(routeReceiver, filter)
            }
            receiverRegistered = true
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && commDeviceListener == null) {
            val listener = AudioManager.OnCommunicationDeviceChangedListener { dev ->
                synchronized(routeLock) {
                    if (!isActive) return@synchronized
                    Log.i(TAG, "onCommunicationDeviceChanged -> type=${dev?.type} name=${dev?.productName}")
                    notifyDetectedRouteLocked()
                }
            }
            commDeviceListener = listener
            runCatching { audioManager.addOnCommunicationDeviceChangedListener(appContext.mainExecutor, listener) }
        }
    }

    private fun unregisterRouteReceiversLocked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            (audioDeviceCallback as? AudioDeviceCallback)?.let {
                runCatching { audioManager.unregisterAudioDeviceCallback(it) }
            }
            audioDeviceCallback = null
        }
        if (receiverRegistered) {
            runCatching { appContext.unregisterReceiver(routeReceiver) }
            receiverRegistered = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (commDeviceListener as? AudioManager.OnCommunicationDeviceChangedListener)?.let {
                runCatching { audioManager.removeOnCommunicationDeviceChangedListener(it) }
            }
            commDeviceListener = null
        }
    }
}
