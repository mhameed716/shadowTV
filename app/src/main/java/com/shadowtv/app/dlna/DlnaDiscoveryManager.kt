package com.shadowtv.app.dlna

import android.content.Context
import android.net.wifi.WifiManager
import com.shadowtv.app.model.TvDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL

class DlnaDiscoveryManager(private val context: Context) {

    companion object {
        private const val SSDP_ADDRESS = "239.255.255.250"
        private const val SSDP_PORT = 1900

        private val SEARCH_TARGETS = listOf(
            "urn:schemas-upnp-org:service:AVTransport:1",
            "urn:schemas-upnp-org:device:MediaRenderer:1",
            "ssdp:all"
        )
    }

    suspend fun discoverDevices(timeoutMs: Int = 3800): List<TvDevice> = withContext(Dispatchers.IO) {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = wifiManager?.createMulticastLock("shadowTV_ssdp_lock")?.apply {
            setReferenceCounted(false)
            try {
                acquire()
            } catch (_: Exception) {
            }
        }

        val discoveredLocations = linkedSetOf<String>()
        try {
            DatagramSocket(null).use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(0))
                socket.soTimeout = 450

                val group = InetAddress.getByName(SSDP_ADDRESS)
                for (st in SEARCH_TARGETS) {
                    val query = buildMSearchPayload(SSDP_ADDRESS, st)
                    val bytes = query.toByteArray(Charsets.UTF_8)
                    val packet = DatagramPacket(bytes, bytes.size, group, SSDP_PORT)
                    try {
                        socket.send(packet)
                    } catch (_: Exception) {
                    }
                }

                val buffer = ByteArray(4096)
                val endTime = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < endTime) {
                    try {
                        val responsePacket = DatagramPacket(buffer, buffer.size)
                        socket.receive(responsePacket)
                        val responseText = String(
                            responsePacket.data,
                            0,
                            responsePacket.length,
                            Charsets.UTF_8
                        )
                        extractHeader(responseText, "LOCATION")?.let { loc ->
                            if (loc.startsWith("http://", ignoreCase = true) ||
                                loc.startsWith("https://", ignoreCase = true)
                            ) {
                                discoveredLocations.add(loc)
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                        // Continue listening until total timeoutMs elapses
                    } catch (_: Exception) {
                        break
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                if (multicastLock?.isHeld == true) {
                    multicastLock.release()
                }
            } catch (_: Exception) {
            }
        }

        val results = mutableListOf<TvDevice>()
        for (location in discoveredLocations) {
            fetchAndParseDeviceDescription(location)?.let { device ->
                results.add(device)
                CastSessionManager.addOrUpdateDevice(device)
            }
        }
        results
    }

    suspend fun probeDeviceByIp(ipInput: String, fallbackName: String = "TUBIO"): TvDevice =
        withContext(Dispatchers.IO) {
            val cleanIp = ipInput.trim()
                .removePrefix("http://")
                .removePrefix("https://")
                .substringBefore("/")
                .substringBefore(":")
                .trim()

            // 1. Try direct unicast SSDP M-SEARCH to cleanIp:1900 (works even when multicast is blocked!)
            val locations = linkedSetOf<String>()
            try {
                DatagramSocket().use { socket ->
                    socket.soTimeout = 1200
                    val targetAddr = InetAddress.getByName(cleanIp)
                    for (st in SEARCH_TARGETS) {
                        val payload = buildMSearchPayload(cleanIp, st).toByteArray(Charsets.UTF_8)
                        socket.send(DatagramPacket(payload, payload.size, targetAddr, SSDP_PORT))
                    }
                    val buf = ByteArray(4096)
                    val deadline = System.currentTimeMillis() + 1800
                    while (System.currentTimeMillis() < deadline) {
                        try {
                            val pkt = DatagramPacket(buf, buf.size)
                            socket.receive(pkt)
                            val txt = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                            extractHeader(txt, "LOCATION")?.let { locations.add(it) }
                        } catch (_: SocketTimeoutException) {
                            break
                        }
                    }
                }
            } catch (_: Exception) {
            }

            for (loc in locations) {
                fetchAndParseDeviceDescription(loc)?.let { found ->
                    CastSessionManager.addOrUpdateDevice(found)
                    return@withContext found
                }
            }

            // 2. Probe common DLNA / Tubio / Android TV UPnP description endpoints
            val candidatePaths = listOf(
                "http://$cleanIp:49152/description.xml",
                "http://$cleanIp:49153/description.xml",
                "http://$cleanIp:7676/smp_2_",
                "http://$cleanIp:8008/ssdp/device-desc.xml",
                "http://$cleanIp:1400/xml/device_description.xml",
                "http://$cleanIp:8200/rootDesc.xml",
                "http://$cleanIp:52235/dmr/SamsungMRDesc.xml",
                "http://$cleanIp:9197/dmr"
            )
            for (url in candidatePaths) {
                fetchAndParseDeviceDescription(url)?.let { found ->
                    CastSessionManager.addOrUpdateDevice(found)
                    return@withContext found
                }
            }

            // 3. Fallback manual device entry (still works via Browser / Miracast & retries UPnP on cast)
            val manualDevice = TvDevice(
                id = "manual-$cleanIp",
                name = fallbackName.ifBlank { "Smart TV" },
                ipAddress = cleanIp,
                isManual = true
            )
            CastSessionManager.addOrUpdateDevice(manualDevice)
            manualDevice
        }

    private fun buildMSearchPayload(host: String, st: String): String {
        return buildString {
            append("M-SEARCH * HTTP/1.1\r\n")
            append("HOST: $host:$SSDP_PORT\r\n")
            append("MAN: \"ssdp:discover\"\r\n")
            append("MX: 2\r\n")
            append("ST: $st\r\n")
            append("USER-AGENT: Android/14 UPnP/1.1 shadowTV/1.0\r\n")
            append("\r\n")
        }
    }

    private fun extractHeader(httpText: String, headerName: String): String? {
        for (line in httpText.lines()) {
            val colonIdx = line.indexOf(':')
            if (colonIdx > 0) {
                val key = line.substring(0, colonIdx).trim()
                if (key.equals(headerName, ignoreCase = true)) {
                    return line.substring(colonIdx + 1).trim()
                }
            }
        }
        return null
    }

    private fun fetchAndParseDeviceDescription(locationUrl: String): TvDevice? {
        return try {
            val url = URL(locationUrl)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 1800
                readTimeout = 2000
                setRequestProperty("Accept", "text/xml, application/xml")
            }
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return null
            }
            val xml = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            conn.disconnect()
            parseUpnpDeviceXml(locationUrl, url.host, xml)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseUpnpDeviceXml(locationUrl: String, hostIp: String, xml: String): TvDevice? {
        val factory = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = false
        }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xml))

        var urlBase: String? = null
        var friendlyName: String? = null
        var manufacturer: String? = null
        var modelName: String? = null
        var udn: String? = null
        var deviceType: String? = null

        var insideService = false
        var currentServiceType: String? = null
        var currentControlUrl: String? = null
        var avTransportControlUrl: String? = null
        var renderingControlUrl: String? = null

        var currentTag: String? = null
        var eventType = parser.eventType

        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val rawName = parser.name ?: ""
                    val tag = rawName.substringAfter(':')
                    currentTag = tag
                    if (tag.equals("service", ignoreCase = true)) {
                        insideService = true
                        currentServiceType = null
                        currentControlUrl = null
                    }
                }

                XmlPullParser.TEXT -> {
                    val text = parser.text?.trim().orEmpty()
                    if (text.isNotEmpty() && currentTag != null) {
                        if (insideService) {
                            when {
                                currentTag.equals("serviceType", ignoreCase = true) ->
                                    currentServiceType = text
                                currentTag.equals("controlURL", ignoreCase = true) ->
                                    currentControlUrl = text
                            }
                        } else {
                            when {
                                currentTag.equals("URLBase", ignoreCase = true) && urlBase == null ->
                                    urlBase = text
                                currentTag.equals("friendlyName", ignoreCase = true) && friendlyName == null ->
                                    friendlyName = text
                                currentTag.equals("manufacturer", ignoreCase = true) && manufacturer == null ->
                                    manufacturer = text
                                currentTag.equals("modelName", ignoreCase = true) && modelName == null ->
                                    modelName = text
                                currentTag.equals("UDN", ignoreCase = true) && udn == null ->
                                    udn = text
                                currentTag.equals("deviceType", ignoreCase = true) && deviceType == null ->
                                    deviceType = text
                            }
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    val tag = (parser.name ?: "").substringAfter(':')
                    if (tag.equals("service", ignoreCase = true)) {
                        if (currentServiceType?.contains("AVTransport", ignoreCase = true) == true &&
                            !currentControlUrl.isNullOrBlank()
                        ) {
                            avTransportControlUrl = resolveControlUrl(
                                urlBase ?: locationUrl,
                                currentControlUrl!!
                            )
                        } else if (currentServiceType?.contains("RenderingControl", ignoreCase = true) == true &&
                            !currentControlUrl.isNullOrBlank()
                        ) {
                            renderingControlUrl = resolveControlUrl(
                                urlBase ?: locationUrl,
                                currentControlUrl!!
                            )
                        }
                        insideService = false
                    }
                    currentTag = null
                }
            }
            eventType = parser.next()
        }

        val isMediaRenderer = avTransportControlUrl != null ||
            deviceType?.contains("MediaRenderer", ignoreCase = true) == true

        // Filter out routers / InternetGatewayDevice that don't render video
        if (!isMediaRenderer) {
            return null
        }

        return TvDevice(
            id = udn ?: "$hostIp-$locationUrl",
            name = friendlyName ?: modelName ?: "Smart TV",
            ipAddress = hostIp,
            locationUrl = locationUrl,
            avTransportControlUrl = avTransportControlUrl,
            renderingControlUrl = renderingControlUrl,
            manufacturer = manufacturer,
            modelName = modelName,
            isManual = false
        )
    }

    private fun resolveControlUrl(base: String, controlPath: String): String {
        if (controlPath.startsWith("http://", ignoreCase = true) ||
            controlPath.startsWith("https://", ignoreCase = true)
        ) {
            return controlPath
        }
        return try {
            val baseUri = URI(base)
            if (controlPath.startsWith("/")) {
                URI(
                    baseUri.scheme,
                    null,
                    baseUri.host,
                    baseUri.port,
                    controlPath,
                    null,
                    null
                ).toString()
            } else {
                baseUri.resolve(controlPath).toString()
            }
        } catch (_: Exception) {
            base
        }
    }
}
