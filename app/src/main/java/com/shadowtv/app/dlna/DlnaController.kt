package com.shadowtv.app.dlna

import com.shadowtv.app.model.TvDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

object DlnaController {

    private const val AV_TRANSPORT_SERVICE = "urn:schemas-upnp-org:service:AVTransport:1"
    private const val RENDERING_CONTROL_SERVICE = "urn:schemas-upnp-org:service:RenderingControl:1"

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
            sendSoapAction(controlUrl, AV_TRANSPORT_SERVICE, "Stop", buildStopBody())
            delay(250)

            // 2. SetAVTransportURI with DLNA MPEG-TS (H.264 + AAC) live streaming metadata
            val didlMp2t = buildDidlLiteMetadata(
                streamTsUrl,
                "http-get:*:video/mp2t:DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000"
            )
            var setUriOk = sendSoapAction(
                controlUrl,
                AV_TRANSPORT_SERVICE,
                "SetAVTransportURI",
                buildSetUriBody(streamTsUrl, didlMp2t)
            )

            if (!setUriOk) {
                val didlMpeg = buildDidlLiteMetadata(streamTsUrl, "http-get:*:video/mpeg:*")
                setUriOk = sendSoapAction(
                    controlUrl,
                    AV_TRANSPORT_SERVICE,
                    "SetAVTransportURI",
                    buildSetUriBody(streamTsUrl, didlMpeg)
                )
            }

            if (!setUriOk) {
                setUriOk = sendSoapAction(
                    controlUrl,
                    AV_TRANSPORT_SERVICE,
                    "SetAVTransportURI",
                    buildSetUriBody(streamTsUrl, "")
                )
            }

            if (!setUriOk) {
                return@withContext DlnaResult(
                    success = false,
                    message = "تعذر إرسال البث عبر DLNA إلى ${device.name}، متاح عبر المتصفح أيضاً"
                )
            }

            delay(200)

            val playOk = sendSoapAction(controlUrl, AV_TRANSPORT_SERVICE, "Play", buildPlayBody())
            if (playOk) {
                DlnaResult(
                    success = true,
                    message = "جاري عرض الشاشة والصوت على ${device.name}"
                )
            } else {
                DlnaResult(
                    success = false,
                    message = "تم إرسال البث إلى ${device.name} وبانتظار التشغيل"
                )
            }
        }

    suspend fun stopStreamOnTv(device: TvDevice?) = withContext(Dispatchers.IO) {
        val controlUrl = device?.avTransportControlUrl ?: return@withContext
        sendSoapAction(controlUrl, AV_TRANSPORT_SERVICE, "Stop", buildStopBody())
    }

    /**
     * التحكم بمستوى صوت التلفزيون مباشرة عبر بروتوكول DLNA RenderingControl
     */
    suspend fun setTvVolume(device: TvDevice?, desiredVolume: Int): Boolean =
        withContext(Dispatchers.IO) {
            val rcUrl = device?.renderingControlUrl ?: return@withContext false
            val vol = desiredVolume.coerceIn(0, 100)
            val body = """<u:SetVolume xmlns:u="$RENDERING_CONTROL_SERVICE">
      <InstanceID>0</InstanceID>
      <Channel>Master</Channel>
      <DesiredVolume>$vol</DesiredVolume>
    </u:SetVolume>"""
            val ok = sendSoapAction(rcUrl, RENDERING_CONTROL_SERVICE, "SetVolume", body)
            if (ok) {
                CastSessionManager.updateTvVolumeState(vol, muted = (vol == 0))
            }
            ok
        }

    /**
     * كتم أو إلغاء كتم صوت شاشة التلفزيون عبر DLNA RenderingControl
     */
    suspend fun setTvMute(device: TvDevice?, mute: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val rcUrl = device?.renderingControlUrl ?: return@withContext false
            val muteVal = if (mute) 1 else 0
            val body = """<u:SetMute xmlns:u="$RENDERING_CONTROL_SERVICE">
      <InstanceID>0</InstanceID>
      <Channel>Master</Channel>
      <DesiredMute>$muteVal</DesiredMute>
    </u:SetMute>"""
            val ok = sendSoapAction(rcUrl, RENDERING_CONTROL_SERVICE, "SetMute", body)
            if (ok) {
                CastSessionManager.updateTvVolumeState(CastSessionManager.tvVolume.value, muted = mute)
            }
            ok
        }

    private fun sendSoapAction(
        controlUrl: String,
        serviceType: String,
        actionName: String,
        innerBodyXml: String
    ): Boolean {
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
                connectTimeout = 2800
                readTimeout = 3500
                doOutput = true
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPAction", "\"$serviceType#$actionName\"")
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
    <dc:title>shadowTV Live Screen + Audio</dc:title>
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
