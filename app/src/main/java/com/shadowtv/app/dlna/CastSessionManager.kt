package com.shadowtv.app.dlna

import com.shadowtv.app.model.TvDevice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object CastSessionManager {
    private val _discoveredDevices = MutableStateFlow<List<TvDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<TvDevice>> = _discoveredDevices.asStateFlow()

    private val _connectedDevice = MutableStateFlow<TvDevice?>(null)
    val connectedDevice: StateFlow<TvDevice?> = _connectedDevice.asStateFlow()

    private val _isCasting = MutableStateFlow(false)
    val isCasting: StateFlow<Boolean> = _isCasting.asStateFlow()

    private val _castStatusMessage = MutableStateFlow("جاهز لعرض شاشة الهاتف كاملة")
    val castStatusMessage: StateFlow<String> = _castStatusMessage.asStateFlow()

    private val _streamWebUrl = MutableStateFlow<String?>(null)
    val streamWebUrl: StateFlow<String?> = _streamWebUrl.asStateFlow()

    @Volatile
    var pendingPackageToLaunch: String? = null

    fun addOrUpdateDevice(device: TvDevice) {
        val current = _discoveredDevices.value.toMutableList()
        val existingIdx = current.indexOfFirst {
            it.ipAddress == device.ipAddress && (it.name == device.name || it.isManual || device.isManual)
        }
        if (existingIdx >= 0) {
            val existing = current[existingIdx]
            // Prefer discovered AVTransport URL over manual placeholder
            val merged = if (device.avTransportControlUrl != null || existing.avTransportControlUrl == null) {
                device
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
