package com.shadowtv.app.dlna

import com.shadowtv.app.model.TvDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

object DlnaController {

    private const val AV_TRANSPORT_SERVICE = "urn:schemas-upnp-org:service:AVTransport:1"

    data class DlnaResult(
        val success: Boolean,
        val message: String
    )

    suspend fun startLiveStreamOnTv(device: TvDevice, streamTsUrl: String): DlnaResult =
        withContext(Dispatchers.IO) {
            val controlUrl = device.avTransportControlUrl
            if (controlUrl.isNullOrBlank()) {
                return@withContext DlnaResult(
                    success = false,
                    message = "البث يعمل! افتح الرابط $streamTsUrl أو أعد فحص جهاز ${device.name}"
                )
            }

            // 1. Stop any existing DLNA transport session cleanly
            sendSoapAction(controlUrl, "Stop", buildStopBody())
            delay(250)

            // 2. Try SetAVTransportURI with DLNA MPEG-TS live streaming DIDL-Lite metadata
            val didlMp2t = buildDidlLiteMetadata(
                streamTsUrl,
                "http-get:*:video/mp2t:DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000"
            )
            var setUriOk = sendSoapAction(
                controlUrl,
                "SetAVTransportURI",
                buildSetUriBody(streamTsUrl, didlMp2t)
            )

            // Fallback 1: video/mpeg MIME type for older DLNA TVs
            if (!setUriOk) {
                val didlMpeg = buildDidlLiteMetadata(streamTsUrl, "http-get:*:video/mpeg:*")
                setUriOk = sendSoapAction(
                    controlUrl,
                    "SetAVTransportURI",
                    buildSetUriBody(streamTsUrl, didlMpeg)
                )
            }

            // Fallback 2: Empty CurrentURIMetaData (some Tubio / Android renderers prefer empty metadata)
            if (!setUriOk) {
                setUriOk = sendSoapAction(
                    controlUrl,
                    "SetAVTransportURI",
                    buildSetUriBody(streamTsUrl, "")
                )
            }

            if (!setUriOk) {
                return@withContext DlnaResult(
                    success = false,
                    message = "تعذر إرسال رابط البث عبر DLNA إلى ${device.name}، يمكنك فتح البث عبر المتصفح أيضاً"
                )
            }

            delay(200)

            // 3. Send Play action
            val playOk = sendSoapAction(controlUrl, "Play", buildPlayBody())
            if (playOk) {
                DlnaResult(
                    success = true,
                    message = "جاري عرض شاشة الهاتف كاملة على ${device.name}"
                )
            } else {
                DlnaResult(
                    success = false,
                    message = "تم إرسال البث إلى ${device.name} وبانتظار التشغيل على الشاشة"
                )
            }
        }

    suspend fun stopStreamOnTv(device: TvDevice?) = withContext(Dispatchers.IO) {
        val controlUrl = device?.avTransportControlUrl ?: return@withContext
        sendSoapAction(controlUrl, "Stop", buildStopBody())
    }

    private fun sendSoapAction(controlUrl: String, actionName: String, innerBodyXml: String): Boolean {
        val envelope = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    $innerBodyXml
  </s:Body>
</s:Envelope>"""

        return try {
            val payload = envelope.toByteArray(Charsets.UTF_8)
            val conn = (URL(controlUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 3000
                readTimeout = 4000
                doOutput = true
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPAction", "\"$AV_TRANSPORT_SERVICE#$actionName\"")
                setRequestProperty("Connection", "close")
                setFixedLengthStreamingMode(payload.size)
            }
            conn.outputStream.use { out ->
                out.write(payload)
                out.flush()
            }
            val code = conn.responseCode
            conn.disconnect()
            code in 200..299
        } catch (_: Exception) {
            false
        }
    }

    private fun buildSetUriBody(uri: String, metadata: String): String {
        val escapedUri = xmlEscape(uri)
        val escapedMeta = xmlEscape(metadata)
        return """<u:SetAVTransportURI xmlns:u="$AV_TRANSPORT_SERVICE">
      <InstanceID>0</InstanceID>
      <CurrentURI>$escapedUri</CurrentURI>
      <CurrentURIMetaData>$escapedMeta</CurrentURIMetaData>
    </u:SetAVTransportURI>"""
    }

    private fun buildPlayBody(): String {
        return """<u:Play xmlns:u="$AV_TRANSPORT_SERVICE">
      <InstanceID>0</InstanceID>
      <Speed>1</Speed>
    </u:Play>"""
    }

    private fun buildStopBody(): String {
        return """<u:Stop xmlns:u="$AV_TRANSPORT_SERVICE">
      <InstanceID>0</InstanceID>
    </u:Stop>"""
    }

    private fun buildDidlLiteMetadata(streamUrl: String, protocolInfo: String): String {
        val escapedUrl = xmlEscape(streamUrl)
        return """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
  <item id="shadowtv-live" parentID="0" restricted="1">
    <dc:title>shadowTV Live Screen</dc:title>
    <upnp:class>object.item.videoItem</upnp:class>
    <res protocolInfo="$protocolInfo">$escapedUrl</res>
  </item>
</DIDL-Lite>"""
    }

    private fun xmlEscape(text: String): String {
        return buildString(text.length + 16) {
            for (ch in text) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(ch)
                }
            }
        }
    }
}
