package com.shadowtv.app.streaming

import android.content.Context
import com.shadowtv.app.dlna.AudioSourceMode
import com.shadowtv.app.dlna.CastSessionManager
import com.shadowtv.app.dlna.DlnaController
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class LiveStreamServer(
    val port: Int = 8765,
    private val appContext: Context? = null,
    private val mp4Recorder: Mp4StreamRecorder? = null
) {

    data class HlsSegment(
        val sequence: Long,
        val durationSec: Double,
        val bytes: ByteArray
    )

    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    private val liveClients = CopyOnWriteArrayList<LinkedBlockingQueue<ByteArray>>()

    @Volatile
    private var latestKeyframeBootstrap: ByteArray? = null

    private val segmentLock = Any()
    private val hlsSegments = ArrayDeque<HlsSegment>()
    private var currentSegmentBuffer = ByteArrayOutputStream(256 * 1024)
    private var currentSegmentStartUs: Long = -1L
    private var nextSegmentSeq: Long = 1L

    fun start(): Boolean {
        if (running) return true
        return try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress("0.0.0.0", port))
            serverSocket = socket
            running = true

            thread(name = "shadowTV-http-accept", isDaemon = true) {
                while (running) {
                    try {
                        val client = socket.accept()
                        handleClientAsync(client)
                    } catch (_: Exception) {
                        if (!running) break
                    }
                }
            }
            true
        } catch (_: Exception) {
            running = false
            false
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        liveClients.clear()
        synchronized(segmentLock) {
            hlsSegments.clear()
            currentSegmentBuffer.reset()
        }
    }

    fun pushTsPacketChunk(tsBytes: ByteArray, presentationTimeUs: Long, isVideoKeyFrame: Boolean) {
        if (!running || tsBytes.isEmpty()) return

        if (isVideoKeyFrame) {
            latestKeyframeBootstrap = tsBytes
            synchronized(segmentLock) {
                if (currentSegmentBuffer.size() > 0 && currentSegmentStartUs >= 0L) {
                    val dur = ((presentationTimeUs - currentSegmentStartUs) / 1_000_000.0)
                        .coerceIn(0.4, 3.0)
                    hlsSegments.addLast(
                        HlsSegment(
                            sequence = nextSegmentSeq++,
                            durationSec = dur,
                            bytes = currentSegmentBuffer.toByteArray()
                        )
                    )
                    while (hlsSegments.size > 5) {
                        hlsSegments.removeFirst()
                    }
                    currentSegmentBuffer = ByteArrayOutputStream(256 * 1024)
                }
                currentSegmentStartUs = presentationTimeUs
            }
        }

        synchronized(segmentLock) {
            if (currentSegmentStartUs < 0L && presentationTimeUs >= 0L) {
                currentSegmentStartUs = presentationTimeUs
            }
            currentSegmentBuffer.write(tsBytes)
        }

        for (queue in liveClients) {
            if (queue.size > 140) {
                queue.clear()
            }
            queue.offer(tsBytes)
        }
    }

    private fun handleClientAsync(client: Socket) {
        thread(name = "shadowTV-client", isDaemon = true) {
            client.use { sock ->
                try {
                    sock.tcpNoDelay = true
                    sock.soTimeout = 20_000
                    val input = BufferedInputStream(sock.getInputStream())
                    val headerLines = readHttpHeaders(input)
                    if (headerLines.isEmpty()) return@use

                    val requestLine = headerLines.first()
                    val parts = requestLine.split(' ')
                    val method = parts.getOrNull(0)?.uppercase() ?: "GET"
                    val fullTarget = parts.getOrNull(1) ?: "/"
                    val rawPath = fullTarget.substringBefore('?')
                    val query = fullTarget.substringAfter('?', "")

                    var contentLength = 0
                    for (i in 1 until headerLines.size) {
                        val line = headerLines[i]
                        val idx = line.indexOf(':')
                        if (idx > 0 && line.substring(0, idx).trim().equals("Content-Length", ignoreCase = true)) {
                            contentLength = line.substring(idx + 1).trim().toIntOrNull() ?: 0
                        }
                    }

                    val bodyBytes = if (contentLength in 1..(8 * 1024 * 1024)) {
                        readExactBytes(input, contentLength)
                    } else {
                        ByteArray(0)
                    }

                    val out = sock.getOutputStream()
                    when {
                        method == "OPTIONS" -> {
                            sendJsonResponse(out, 200, """{"ok":true}""")
                        }

                        rawPath == "/live.ts" || rawPath == "/stream.ts" ->
                            serveLiveTs(sock, out, headOnly = (method == "HEAD"))

                        rawPath == "/live.m3u8" ->
                            serveHlsPlaylist(out)

                        rawPath.startsWith("/seg_") && rawPath.endsWith(".ts") -> {
                            val seq = rawPath.removePrefix("/seg_").removeSuffix(".ts").toLongOrNull()
                            serveHlsSegment(out, seq)
                        }

                        rawPath == "/api/status" -> {
                            val rec = mp4Recorder?.isRecording() == true
                            val sec = mp4Recorder?.getRecordingElapsedSeconds() ?: 0L
                            val mode = CastSessionManager.audioSourceMode.value.id
                            val gain = CastSessionManager.audioGainPercent.value
                            val tvVol = CastSessionManager.tvVolume.value
                            sendJsonResponse(
                                out,
                                200,
                                """{"ok":true,"recording":$rec,"elapsedSec":$sec,"audioMode":"$mode","audioGain":$gain,"tvVolume":$tvVol}"""
                            )
                        }

                        rawPath == "/api/audio/config" && method == "POST" -> {
                            val params = parseQueryParams(query)
                            params["mode"]?.let { m ->
                                CastSessionManager.setAudioSourceMode(AudioSourceMode.fromId(m))
                            }
                            params["gain"]?.toIntOrNull()?.let { g ->
                                CastSessionManager.setAudioGainPercent(g)
                            }
                            params["tvVol"]?.toIntOrNull()?.let { v ->
                                val dev = CastSessionManager.connectedDevice.value
                                runBlocking { DlnaController.setTvVolume(dev, v) }
                                CastSessionManager.updateTvVolumeState(v)
                            }
                            val mode = CastSessionManager.audioSourceMode.value.id
                            val gain = CastSessionManager.audioGainPercent.value
                            val tvVol = CastSessionManager.tvVolume.value
                            sendJsonResponse(
                                out,
                                200,
                                """{"ok":true,"audioMode":"$mode","audioGain":$gain,"tvVolume":$tvVol}"""
                            )
                        }

                        rawPath == "/api/record/start" && method == "POST" -> {
                            val started = mp4Recorder?.startRecording() == true
                            sendJsonResponse(out, 200, """{"ok":$started,"recording":$started}""")
                        }

                        rawPath == "/api/record/stop" && method == "POST" -> {
                            val res = mp4Recorder?.stopRecording()
                            if (res != null && res.success) {
                                val ts = System.currentTimeMillis()
                                val safeName = res.fileName.replace("\"", "")
                                sendJsonResponse(
                                    out,
                                    200,
                                    """{"ok":true,"fileName":"$safeName","durationSec":${res.durationSec},"savedToPhone":${res.savedInPhoneGallery},"downloadUrl":"/api/record/download?t=$ts"}"""
                                )
                            } else {
                                sendJsonResponse(
                                    out,
                                    200,
                                    """{"ok":false,"message":"لم يتم التقاط إطارات كافية بعد، حاول التسجيل لثانيتين على الأقل"}"""
                                )
                            }
                        }

                        rawPath == "/api/record/download" -> {
                            val inlineMode = query.contains("inline=1")
                            serveLatestRecordedMp4(out, inlineMode)
                        }

                        rawPath == "/api/photo/save" && method == "POST" -> {
                            val ctx = appContext
                            val bodyStr = String(bodyBytes, Charsets.UTF_8)
                            val savedName = if (ctx != null && bodyStr.isNotBlank()) {
                                MediaGalleryHelper.saveBase64PngToGallery(ctx, bodyStr)
                            } else {
                                null
                            }
                            if (savedName != null) {
                                sendJsonResponse(out, 200, """{"ok":true,"fileName":"$savedName"}""")
                            } else {
                                sendJsonResponse(out, 200, """{"ok":false}""")
                            }
                        }

                        else -> serveWebPlayer(out)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun readHttpHeaders(input: BufferedInputStream): List<String> {
        val headerBuf = ByteArrayOutputStream(1024)
        var state = 0
        while (headerBuf.size() < 16_384) {
            val b = input.read()
            if (b == -1) break
            headerBuf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) break
        }
        val raw = String(headerBuf.toByteArray(), Charsets.UTF_8)
        return raw.split("\r\n").filter { it.isNotEmpty() }
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int): ByteArray {
        val out = ByteArray(length)
        var readTotal = 0
        while (readTotal < length) {
            val n = input.read(out, readTotal, length - readTotal)
            if (n <= 0) break
            readTotal += n
        }
        return if (readTotal == length) out else out.copyOf(readTotal)
    }

    private fun sendJsonResponse(out: OutputStream, statusCode: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val statusText = if (statusCode == 200) "200 OK" else "$statusCode Error"
        val headers = buildString {
            append("HTTP/1.1 $statusText\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Cache-Control: no-cache, no-store\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun serveLatestRecordedMp4(out: OutputStream, inline: Boolean) {
        val file = mp4Recorder?.latestCompletedFile
        val fileName = mp4Recorder?.latestCompletedName ?: "shadowTV_recording.mp4"
        if (file == null || !file.exists() || file.length() <= 0L) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            return
        }
        val disposition = if (inline) "inline" else "attachment; filename=\"$fileName\""
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: video/mp4\r\n")
            append("Content-Length: ${file.length()}\r\n")
            append("Content-Disposition: $disposition\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        FileInputStream(file).use { fis ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        }
        out.flush()
    }

    private fun serveLiveTs(sock: Socket, out: OutputStream, headOnly: Boolean) {
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: video/mp2t\r\n")
            append("Cache-Control: no-cache, no-store, must-revalidate\r\n")
            append("Pragma: no-cache\r\n")
            append("Accept-Ranges: none\r\n")
            append("transferMode.dlna.org: Streaming\r\n")
            append("contentFeatures.dlna.org: DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.flush()

        if (headOnly) return

        sock.soTimeout = 0
        val queue = LinkedBlockingQueue<ByteArray>(160)
        latestKeyframeBootstrap?.let { queue.offer(it) }
        liveClients.add(queue)

        try {
            while (running && !sock.isClosed) {
                val chunk = queue.poll(3, TimeUnit.SECONDS) ?: continue
                out.write(chunk)
                out.flush()
            }
        } finally {
            liveClients.remove(queue)
        }
    }

    private fun serveHlsPlaylist(out: OutputStream) {
        val snapshot: List<HlsSegment> = synchronized(segmentLock) {
            hlsSegments.toList()
        }
        val mediaSeq = snapshot.firstOrNull()?.sequence ?: 0L
        val body = buildString {
            append("#EXTM3U\n")
            append("#EXT-X-VERSION:3\n")
            append("#EXT-X-TARGETDURATION:2\n")
            append("#EXT-X-MEDIA-SEQUENCE:$mediaSeq\n")
            for (seg in snapshot.takeLast(4)) {
                append("#EXTINF:${String.format("%.3f", seg.durationSec)},\n")
                append("/seg_${seg.sequence}.ts\n")
            }
        }
        val bytes = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/vnd.apple.mpegurl\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Cache-Control: no-cache, no-store\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun serveHlsSegment(out: OutputStream, sequence: Long?) {
        val seg = synchronized(segmentLock) {
            hlsSegments.firstOrNull { it.sequence == sequence }
        }
        if (seg == null) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            return
        }
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: video/mp2t\r\n")
            append("Content-Length: ${seg.bytes.size}\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(seg.bytes)
        out.flush()
    }

    private fun serveWebPlayer(out: OutputStream) {
        val html = """<!DOCTYPE html>
<html lang="ar" dir="rtl">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>shadowTV — استوديو المتصفح للصوت والصورة والتسجيل</title>
<style>
  *{box-sizing:border-box;margin:0;padding:0;font-family:system-ui,-apple-system,"Segoe UI",Tahoma,sans-serif}
  body{background:radial-gradient(circle at top,#1d1642 0%,#080810 65%);color:#fff;height:100vh;width:100vw;display:flex;flex-direction:column;overflow:hidden;position:relative}
  .stage{flex:1;position:relative;display:flex;align-items:center;justify-content:center;overflow:hidden}
  video#v{width:100%;height:100%;object-fit:contain;background:#000}

  .top-hud{position:fixed;top:16px;right:16px;left:16px;display:flex;justify-content:space-between;align-items:center;z-index:20;pointer-events:none}
  .badge{background:rgba(24,20,48,.82);border:1px solid rgba(167,139,250,.28);backdrop-filter:blur(12px);padding:8px 16px;border-radius:999px;font-size:13.5px;font-weight:700;display:inline-flex;align-items:center;gap:9px;pointer-events:auto;box-shadow:0 8px 24px rgba(0,0,0,.35)}
  .dot-live{width:9px;height:9px;border-radius:50%;background:#10b981;box-shadow:0 0 10px #10b981}
  .rec-pill{background:linear-gradient(135deg,#ef4444,#dc2626);color:#fff;padding:8px 16px;border-radius:999px;font-size:13.5px;font-weight:800;display:none;align-items:center;gap:8px;box-shadow:0 6px 20px rgba(239,68,68,.5)}
  .rec-pill.active{display:inline-flex}
  .rec-blink{width:10px;height:10px;border-radius:50%;background:#fff;animation:blink 1s infinite}
  @keyframes blink{0%,100%{opacity:1}50%{opacity:.2}}

  .controls-bar{position:fixed;bottom:18px;left:50%;transform:translateX(-50%);background:rgba(20,17,40,.9);border:1px solid rgba(167,139,250,.25);backdrop-filter:blur(16px);padding:11px 16px;border-radius:24px;display:flex;flex-wrap:wrap;justify-content:center;gap:10px;z-index:25;box-shadow:0 16px 40px rgba(0,0,0,.55);max-width:96vw}
  .ctrl-btn{border:1px solid rgba(255,255,255,.14);background:rgba(255,255,255,.07);color:#fff;padding:10px 16px;border-radius:15px;font-size:13.5px;font-weight:700;cursor:pointer;display:inline-flex;align-items:center;gap:8px;transition:.2s}
  .ctrl-btn:hover{background:rgba(255,255,255,.16);transform:translateY(-2px)}
  .ctrl-btn.primary{background:linear-gradient(135deg,#6366f1,#7c3aed);border-color:#8b5cf6;box-shadow:0 6px 18px rgba(124,58,237,.38)}
  .ctrl-btn.audio-on{background:linear-gradient(135deg,#059669,#10b981);border-color:#34d399}
  .ctrl-btn.record{background:rgba(239,68,68,.2);border-color:#ef4444;color:#fca5a5}
  .ctrl-btn.record.recording{background:#ef4444;color:#fff;animation:pulseRec 1.4s infinite}
  @keyframes pulseRec{0%,100%{box-shadow:0 0 0 0 rgba(239,68,68,.55)}50%{box-shadow:0 0 0 9px rgba(239,68,68,0)}}

  #flashOverlay{position:fixed;inset:0;background:#fff;opacity:0;pointer-events:none;z-index:40;transition:opacity .25s ease-out}
  #toastBox{position:fixed;top:70px;left:50%;transform:translateX(-50%);background:rgba(28,24,56,.96);border:1px solid #8b5cf6;color:#fff;padding:10px 20px;border-radius:14px;font-size:13px;font-weight:700;z-index:45;display:none;box-shadow:0 12px 30px rgba(0,0,0,.45);text-align:center}

  .modal-wrap{position:fixed;inset:0;background:rgba(6,6,14,.78);backdrop-filter:blur(8px);z-index:50;display:none;align-items:center;justify-content:center;padding:18px}
  .modal-wrap.open{display:flex}
  .modal-card{background:#151329;border:1px solid rgba(167,139,250,.24);border-radius:24px;width:100%;max-width:740px;max-height:86vh;display:flex;flex-direction:column;overflow:hidden;box-shadow:0 24px 60px rgba(0,0,0,.6)}
  .modal-head{padding:16px 20px;border-bottom:1px solid rgba(255,255,255,.09);display:flex;justify-content:space-between;align-items:center}
  .modal-body{padding:18px;overflow-y:auto}
  .gallery-grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(210px,1fr));gap:14px}
  .media-item{background:#1f1c38;border:1px solid rgba(255,255,255,.1);border-radius:16px;overflow:hidden;display:flex;flex-direction:column}
  .media-item img,.media-item video{width:100%;height:135px;object-fit:cover;background:#000}
  .media-meta{padding:10px;display:flex;flex-direction:column;gap:8px;font-size:12px}
  .dl-link{display:block;text-align:center;background:linear-gradient(135deg,#6366f1,#7c3aed);color:#fff;text-decoration:none;padding:8px 10px;border-radius:10px;font-weight:700}

  .seg-row{display:flex;gap:8px;flex-wrap:wrap;margin-top:10px}
  .seg-pill{flex:1;min-width:110px;border:1px solid rgba(255,255,255,.15);background:rgba(255,255,255,.05);color:#fff;padding:11px;border-radius:14px;font-weight:700;cursor:pointer;text-align:center}
  .seg-pill.active{background:linear-gradient(135deg,#6366f1,#7c3aed);border-color:#a78bfa}
</style>
</head>
<body>
  <div id="flashOverlay"></div>
  <div id="toastBox"></div>

  <div class="top-hud">
    <div class="badge">
      <span class="dot-live"></span>
      <span>shadowTV • بث الشاشة والصوت المباشر</span>
    </div>
    <div id="recIndicator" class="rec-pill">
      <span class="rec-blink"></span>
      <span>تسجيل فيديو + صوت</span>
      <span id="recTimer">00:00</span>
    </div>
  </div>

  <div class="stage">
    <video id="v" autoplay muted playsinline controls crossorigin="anonymous"></video>
  </div>

  <div class="controls-bar">
    <button id="btnUnmute" class="ctrl-btn" onclick="toggleBrowserSound()">
      🔇 تفعيل الصوت
    </button>
    <button class="ctrl-btn" onclick="toggleAudioStudio(true)">
      🎛️ استوديو الصوت
    </button>
    <button class="ctrl-btn primary" onclick="captureScreenshot()">
      📸 التقاط صورة
    </button>
    <button id="btnRecord" class="ctrl-btn record" onclick="toggleRecording()">
      🔴 تسجيل فيديو
    </button>
    <button class="ctrl-btn" onclick="toggleGallery(true)">
      🖼️ الاستوديو (<span id="mediaCount">0</span>)
    </button>
    <button class="ctrl-btn" onclick="toggleFullscreen()">
      ⛶ ملء الشاشة
    </button>
  </div>

  <!-- نافذة استوديو الصوت والتحكم بالتلفزيون -->
  <div id="audioModal" class="modal-wrap">
    <div class="modal-card" style="max-width:500px">
      <div class="modal-head">
        <h3>🎛️ استوديو الصوت والتحكم بالتلفزيون</h3>
        <button class="ctrl-btn" style="padding:6px 14px" onclick="toggleAudioStudio(false)">إغلاق ✕</button>
      </div>
      <div class="modal-body" style="display:flex;flex-direction:column;gap:18px">
        <div>
          <div style="font-size:13.5px;font-weight:700;color:#c4b5fd">1. مصدر الصوت الملتقط من الهاتف:</div>
          <div class="seg-row">
            <button id="mode_internal" class="seg-pill active" onclick="setRemoteAudioMode('internal')">🔊 صوت الهاتف</button>
            <button id="mode_mic" class="seg-pill" onclick="setRemoteAudioMode('mic')">🎙️ الميكروفون</button>
            <button id="mode_mute" class="seg-pill" onclick="setRemoteAudioMode('mute')">🔇 كتم</button>
          </div>
        </div>
        <div>
          <div style="font-size:13.5px;font-weight:700;color:#c4b5fd">2. تضخيم وتقوية صوت البث (Audio Boost):</div>
          <div class="seg-row">
            <button id="gain_100" class="seg-pill active" onclick="setRemoteGain(100)">100% طبيعي</button>
            <button id="gain_150" class="seg-pill" onclick="setRemoteGain(150)">150% عالي</button>
            <button id="gain_200" class="seg-pill" onclick="setRemoteGain(200)">200% مضاعف 🔥</button>
          </div>
        </div>
        <div>
          <div style="font-size:13.5px;font-weight:700;color:#c4b5fd;margin-bottom:8px">3. مستوى صوت شاشة التلفزيون (DLNA): <span id="tvVolVal">60%</span></div>
          <input type="range" min="0" max="100" value="60" style="width:100%;accent-color:#7c3aed" onchange="setRemoteTvVol(this.value)" oninput="document.getElementById('tvVolVal').textContent=this.value+'%'"/>
        </div>
      </div>
    </div>
  </div>

  <!-- نافذة استوديو الصور والفيديوهات -->
  <div id="galleryDrawer" class="modal-wrap">
    <div class="modal-card">
      <div class="modal-head">
        <h3>🖼️ الصور والفيديوهات المسجلة</h3>
        <button class="ctrl-btn" style="padding:6px 14px" onclick="toggleGallery(false)">إغلاق ✕</button>
      </div>
      <div class="modal-body">
        <div id="galleryList" class="gallery-grid">
          <p id="emptyGalleryMsg" style="color:#9a9ab0;grid-column:1/-1;text-align:center;padding:30px 0">
            لم يتم التقاط صور أو فيديوهات بعد.
          </p>
        </div>
      </div>
    </div>
  </div>

  <canvas id="snapCanvas" style="display:none"></canvas>

  <script src="https://cdn.jsdelivr.net/npm/hls.js@1"></script>
  <script>
    const v = document.getElementById('v');
    let isRecording = false;
    let recSeconds = 0;
    let recInterval = null;
    let audioCtx = null;
    let gainNode = null;
    const capturedItems = [];

    function initLiveStream() {
      if (window.Hls && Hls.isSupported()) {
        const hls = new Hls({ lowLatencyMode: true, liveSyncDurationCount: 1 });
        hls.loadSource('/live.m3u8');
        hls.attachMedia(v);
        hls.on(Hls.Events.MANIFEST_PARSED, () => v.play().catch(() => {}));
      } else {
        v.src = '/live.m3u8';
        v.play().catch(() => {});
      }
    }
    initLiveStream();

    function toggleBrowserSound() {
      const btn = document.getElementById('btnUnmute');
      if (v.muted) {
        v.muted = false;
        v.volume = 1.0;
        if (!audioCtx && (window.AudioContext || window.webkitAudioContext)) {
          try {
            const Ctx = window.AudioContext || window.webkitAudioContext;
            audioCtx = new Ctx();
            const src = audioCtx.createMediaElementSource(v);
            gainNode = audioCtx.createGain();
            gainNode.gain.value = 1.2;
            src.connect(gainNode);
            gainNode.connect(audioCtx.destination);
          } catch (_) {}
        }
        if (audioCtx && audioCtx.state === 'suspended') audioCtx.resume();
        btn.classList.add('audio-on');
        btn.textContent = '🔊 الصوت مفعل';
        showToast('🔊 تم تفعيل صوت البث المباشر في المتصفح!');
      } else {
        v.muted = true;
        btn.classList.remove('audio-on');
        btn.textContent = '🔇 تفعيل الصوت';
      }
    }

    async function setRemoteAudioMode(mode) {
      ['internal', 'mic', 'mute'].forEach(m => {
        document.getElementById('mode_' + m).classList.toggle('active', m === mode);
      });
      await fetch('/api/audio/config?mode=' + mode, { method: 'POST' }).catch(() => {});
      showToast('✅ تم تغيير مصدر الصوت بنجاح');
    }

    async function setRemoteGain(g) {
      [100, 150, 200].forEach(val => {
        document.getElementById('gain_' + val).classList.toggle('active', val === g);
      });
      if (gainNode) gainNode.gain.value = g / 100.0;
      await fetch('/api/audio/config?gain=' + g, { method: 'POST' }).catch(() => {});
      showToast('🔊 تم ضبط تضخيم الصوت على ' + g + '%');
    }

    async function setRemoteTvVol(val) {
      await fetch('/api/audio/config?tvVol=' + val, { method: 'POST' }).catch(() => {});
      showToast('📺 تم ضبط صوت شاشة التلفزيون على ' + val + '%');
    }

    function showToast(msg) {
      const box = document.getElementById('toastBox');
      box.textContent = msg;
      box.style.display = 'block';
      clearTimeout(window.__toastT);
      window.__toastT = setTimeout(() => { box.style.display = 'none'; }, 3400);
    }

    function formatTime(sec) {
      const m = String(Math.floor(sec / 60)).padStart(2, '0');
      const s = String(sec % 60).padStart(2, '0');
      return m + ':' + s;
    }

    async function captureScreenshot() {
      const width = v.videoWidth || 720;
      const height = v.videoHeight || 1280;
      if (!v.videoWidth) {
        showToast('انتظر لحظة حتى يظهر البث المباشر ثم التقط الصورة');
        return;
      }
      const flash = document.getElementById('flashOverlay');
      flash.style.opacity = '0.85';
      setTimeout(() => { flash.style.opacity = '0'; }, 140);

      const canvas = document.getElementById('snapCanvas');
      canvas.width = width;
      canvas.height = height;
      canvas.getContext('2d').drawImage(v, 0, 0, width, height);

      const dataUrl = canvas.toDataURL('image/png');
      const stamp = new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19);
      const fileName = 'shadowTV_IMG_' + stamp + '.png';

      triggerDownload(dataUrl, fileName);
      addMediaItem({ type: 'photo', url: dataUrl, name: fileName, label: '📸 صورة ملتقطة' });
      fetch('/api/photo/save', { method: 'POST', body: dataUrl }).catch(() => {});
      showToast('✅ تم التقاط الصورة وحفظها في المتصفح والهاتف!');
    }

    async function toggleRecording() {
      if (!isRecording) {
        isRecording = true;
        recSeconds = 0;
        document.getElementById('recTimer').textContent = '00:00';
        document.getElementById('recIndicator').classList.add('active');
        const btn = document.getElementById('btnRecord');
        btn.classList.add('recording');
        btn.innerHTML = '⏹️ إيقاف وحفظ الفيديو';
        recInterval = setInterval(() => {
          recSeconds++;
          document.getElementById('recTimer').textContent = formatTime(recSeconds);
        }, 1000);
        await fetch('/api/record/start', { method: 'POST' }).catch(() => {});
        showToast('🔴 بدأ تسجيل الفيديو مع الصوت بصيغة MP4…');
      } else {
        isRecording = false;
        clearInterval(recInterval);
        document.getElementById('recIndicator').classList.remove('active');
        const btn = document.getElementById('btnRecord');
        btn.classList.remove('recording');
        btn.innerHTML = '🔴 تسجيل فيديو';

        try {
          const r = await fetch('/api/record/stop', { method: 'POST' });
          const j = await r.json();
          if (j && j.ok && j.downloadUrl) {
            addMediaItem({
              type: 'video',
              url: j.downloadUrl + '&inline=1',
              downloadUrl: j.downloadUrl,
              name: j.fileName || 'shadowTV_video.mp4',
              label: '🎬 فيديو + صوت (' + (j.durationSec || recSeconds) + ' ث • MP4)'
            });
            triggerDownload(j.downloadUrl, j.fileName || 'shadowTV_video.mp4');
            showToast('✅ تم حفظ الفيديو بالصوت والصورة MP4!');
            return;
          }
        } catch (_) {}
        showToast('⚠️ يرجى التسجيل لثانيتين على الأقل أثناء البث');
      }
    }

    function addMediaItem(item) {
      capturedItems.unshift(item);
      document.getElementById('mediaCount').textContent = String(capturedItems.length);
      const list = document.getElementById('galleryList');
      const emptyMsg = document.getElementById('emptyGalleryMsg');
      if (emptyMsg) emptyMsg.style.display = 'none';
      const card = document.createElement('div');
      card.className = 'media-item';
      const dlHref = item.downloadUrl || item.url;
      card.innerHTML = (item.type === 'photo'
        ? '<img src="' + item.url + '" alt="screenshot"/>'
        : '<video src="' + item.url + '" controls playsinline></video>') +
        '<div class="media-meta"><span>' + item.label + '</span>' +
        '<a class="dl-link" href="' + dlHref + '" download="' + item.name + '">⬇️ تحميل الملف</a></div>';
      list.prepend(card);
    }

    function triggerDownload(href, filename) {
      const a = document.createElement('a');
      a.href = href;
      a.download = filename;
      document.body.appendChild(a);
      a.click();
      a.remove();
    }

    function toggleAudioStudio(open) {
      document.getElementById('audioModal').classList.toggle('open', open);
    }
    function toggleGallery(open) {
      document.getElementById('galleryDrawer').classList.toggle('open', open);
    }
    function toggleFullscreen() {
      if (!document.fullscreenElement) document.documentElement.requestFullscreen().catch(() => {});
      else document.exitFullscreen().catch(() => {});
    }
  </script>
</body>
</html>"""
        val bytes = html.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }
}
