package com.shadowtv.app.dlna

import com.shadowtv.app.model.TvDevice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AudioSourceMode(val id: String, val labelAr: String) {
    INTERNAL("internal", "صوت الهاتف الداخلي"),
    MIC("mic", "الميكروفون"),
    MUTE("mute", "كتم الصوت");

    companion object {
        fun fromId(id: String?): AudioSourceMode {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: INTERNAL
        }
    }
}

object CastSessionManager {
    private val _discoveredDevices = MutableStateFlow<List<TvDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<TvDevice>> = _discoveredDevices.asStateFlow()

    private val _connectedDevice = MutableStateFlow<TvDevice?>(null)
    val connectedDevice: StateFlow<TvDevice?> = _connectedDevice.asStateFlow()

    private val _isCasting = MutableStateFlow(false)
    val isCasting: StateFlow<Boolean> = _isCasting.asStateFlow()

    private val _castStatusMessage = MutableStateFlow("جاهز لعرض شاشة وصوت الهاتف")
    val castStatusMessage: StateFlow<String> = _castStatusMessage.asStateFlow()

    private val _streamWebUrl = MutableStateFlow<String?>(null)
    val streamWebUrl: StateFlow<String?> = _streamWebUrl.asStateFlow()

    // إعدادات الصوت الحية
    private val _audioSourceMode = MutableStateFlow(AudioSourceMode.INTERNAL)
    val audioSourceMode: StateFlow<AudioSourceMode> = _audioSourceMode.asStateFlow()

    private val _audioGainPercent = MutableStateFlow(100)
    val audioGainPercent: StateFlow<Int> = _audioGainPercent.asStateFlow()

    private val _tvVolume = MutableStateFlow(60)
    val tvVolume: StateFlow<Int> = _tvVolume.asStateFlow()

    private val _tvMuted = MutableStateFlow(false)
    val tvMuted: StateFlow<Boolean> = _tvMuted.asStateFlow()

    @Volatile
    var pendingPackageToLaunch: String? = null

    fun setAudioSourceMode(mode: AudioSourceMode) {
        _audioSourceMode.value = mode
    }

    fun setAudioGainPercent(percent: Int) {
        _audioGainPercent.value = percent.coerceIn(50, 250)
    }

    fun updateTvVolumeState(volume: Int, muted: Boolean = _tvMuted.value) {
        _tvVolume.value = volume.coerceIn(0, 100)
        _tvMuted.value = muted
    }

    fun addOrUpdateDevice(device: TvDevice) {
        val current = _discoveredDevices.value.toMutableList()
        val existingIdx = current.indexOfFirst {
            it.ipAddress == device.ipAddress && (it.name == device.name || it.isManual || device.isManual)
        }
        if (existingIdx >= 0) {
            val existing = current[existingIdx]
            val merged = if (device.avTransportControlUrl != null || existing.avTransportControlUrl == null) {
                device.copy(
                    renderingControlUrl = device.renderingControlUrl ?: existing.renderingControlUrl
                )
            } else {
                existing
            }
            current[existingIdx] = merged
            if (_connectedDevice.value?.ipAddress == merged.ipAddress) {
                _connectedDevice.value = merged
            }
        } else {
            current.add(device)
        }
        _discoveredDevices.value = current
    }

    fun clearDiscoveredKeepConnected() {
        val connected = _connectedDevice.value
        _discoveredDevices.value = if (connected != null) listOf(connected) else emptyList()
    }

    fun setConnectedDevice(device: TvDevice?) {
        _connectedDevice.value = device
        if (device != null) {
            addOrUpdateDevice(device)
        }
    }

    fun updateCastingState(casting: Boolean, message: String, webUrl: String? = _streamWebUrl.value) {
        _isCasting.value = casting
        _castStatusMessage.value = message
        _streamWebUrl.value = if (casting) webUrl else null
    }
}
