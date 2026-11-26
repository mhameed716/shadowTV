package com.shadowtv.app.model

data class TvDevice(
    val id: String,
    val name: String,
    val ipAddress: String,
    val locationUrl: String? = null,
    val avTransportControlUrl: String? = null,
    val renderingControlUrl: String? = null,
    val manufacturer: String? = null,
    val modelName: String? = null,
    val isManual: Boolean = false
) {
    val displayTitle: String
        get() = "$name [$ipAddress]"
}
