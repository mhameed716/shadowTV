package com.shadowtv.app.streaming

import android.content.Context
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Embedded HTTP Live Stream & Browser Studio Server for shadowTV.
 * - `/live.ts` : Continuous MPEG-TS H.264 stream with DLNA headers for TUBIO / DLNA TVs
 * - `/live.m3u8` + `/seg_<n>.ts` : Rolling HLS segments for Web / Smart TV browsers
 * - `/` : Full-featured Arabic Browser Interface with Video Recording + Photo Capture + Media Studio
 * - `/api/record/start`, `/api/record/stop`, `/api/record/download`, `/api/status` : Hardware MP4 video recording
 * - `/api/photo/save` : Saves captured browser screenshots to the phone's Pictures/shadowTV gallery
 */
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

    fun pushTsPacketChunk(tsBytes: ByteArray, presentationTimeUs: Long, isKeyFrame: Boolean) {
        if (!running || tsBytes.isEmpty()) return

        if (isKeyFrame) {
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
            if (currentSegmentStartUs < 0L) {
                currentSegmentStartUs = presentationTimeUs
            }
            currentSegmentBuffer.write(tsBytes)
        }

        for (queue in liveClients) {
            if (queue.size > 90) {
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
                            sendJsonResponse(out, 200, """{"ok":true,"recording":$rec,"elapsedSec":$sec}""")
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

    private fun readHttpHeaders(input: BufferedInputStream): List<String> {
        val headerBuf = ByteArrayOutputStream(1024)
        var state = 0 // 0, 1=\r, 2=\r\n, 3=\r\n\r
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
        val queue = LinkedBlockingQueue<ByteArray>(120)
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
<title>shadowTV — واجهة المتصفح للبث والتسجيل والتقاط الصور</title>
<style>
  *{box-sizing:border-box;margin:0;padding:0;font-family:system-ui,-apple-system,"Segoe UI",Tahoma,sans-serif}
  body{background:#090910;color:#fff;height:100vh;width:100vw;display:flex;flex-direction:column;overflow:hidden;position:relative}
  .stage{flex:1;position:relative;display:flex;align-items:center;justify-content:center;background:#000;overflow:hidden}
  video#v{width:100%;height:100%;object-fit:contain;background:#000}

  /* الشريط العلوي */
  .top-hud{position:fixed;top:14px;right:14px;left:14px;display:flex;justify-content:space-between;align-items:center;z-index:20;pointer-events:none}
  .badge{background:rgba(20,18,36,.82);border:1px solid rgba(255,255,255,.14);backdrop-filter:blur(10px);padding:8px 15px;border-radius:999px;font-size:13.5px;font-weight:700;display:inline-flex;align-items:center;gap:8px;pointer-events:auto}
  .dot-live{width:9px;height:9px;border-radius:50%;background:#22c55e;box-shadow:0 0 8px #22c55e}
  .rec-pill{background:rgba(229,57,53,.92);color:#fff;padding:8px 16px;border-radius:999px;font-size:13.5px;font-weight:800;display:none;align-items:center;gap:8px;box-shadow:0 4px 18px rgba(229,57,53,.45)}
  .rec-pill.active{display:inline-flex}
  .rec-blink{width:10px;height:10px;border-radius:50%;background:#fff;animation:blink 1s infinite}
  @keyframes blink{0%,100%{opacity:1}50%{opacity:.2}}

  /* شريط أدوات التحكم السفلي (التسجيل + التقاط الصور + الاستوديو) */
  .controls-bar{position:fixed;bottom:18px;left:50%;transform:translateX(-50%);background:rgba(22,20,38,.88);border:1px solid rgba(255,255,255,.15);backdrop-filter:blur(14px);padding:10px 14px;border-radius:22px;display:flex;flex-wrap:wrap;justify-content:center;gap:10px;z-index:25;box-shadow:0 12px 34px rgba(0,0,0,.5);max-width:95vw}
  .ctrl-btn{border:1px solid rgba(255,255,255,.14);background:rgba(255,255,255,.08);color:#fff;padding:10px 16px;border-radius:14px;font-size:13.5px;font-weight:700;cursor:pointer;display:inline-flex;align-items:center;gap:8px;transition:.18s}
  .ctrl-btn:hover{background:rgba(255,255,255,.18);transform:translateY(-1px)}
  .ctrl-btn.photo{background:#5C4DB1;border-color:#7868D6}
  .ctrl-btn.photo:hover{background:#4B3CA0}
  .ctrl-btn.record{background:rgba(229,57,53,.22);border-color:#E53935;color:#FF8A80}
  .ctrl-btn.record.recording{background:#E53935;color:#fff;animation:pulseRec 1.4s infinite}
  @keyframes pulseRec{0%,100%{box-shadow:0 0 0 0 rgba(229,57,53,.55)}50%{box-shadow:0 0 0 8px rgba(229,57,53,0)}}

  /* فلاش التقاط الصورة */
  #flashOverlay{position:fixed;inset:0;background:#fff;opacity:0;pointer-events:none;z-index:40;transition:opacity .25s ease-out}

  /* إشعار منبثق سريع */
  #toastBox{position:fixed;top:68px;left:50%;transform:translateX(-50%);background:rgba(28,25,48,.95);border:1px solid #7868D6;color:#fff;padding:10px 18px;border-radius:14px;font-size:13px;font-weight:700;z-index:45;display:none;box-shadow:0 10px 25px rgba(0,0,0,.4);text-align:center}

  /* نافذة استوديو الصور والفيديوهات الملتقطة */
  #galleryDrawer{position:fixed;inset:0;background:rgba(8,8,16,.78);backdrop-filter:blur(6px);z-index:50;display:none;align-items:center;justify-content:center;padding:18px}
  #galleryDrawer.open{display:flex}
  .gallery-card{background:#161624;border:1px solid rgba(255,255,255,.14);border-radius:22px;width:100%;max-width:760px;max-height:86vh;display:flex;flex-direction:column;overflow:hidden}
  .gallery-head{padding:16px 20px;border-bottom:1px solid rgba(255,255,255,.1);display:flex;justify-content:space-between;align-items:center}
  .gallery-body{padding:16px;overflow-y:auto;display:grid;grid-template-columns:repeat(auto-fill,minmax(210px,1fr));gap:14px}
  .media-item{background:#202033;border:1px solid rgba(255,255,255,.1);border-radius:14px;overflow:hidden;display:flex;flex-direction:column}
  .media-item img,.media-item video{width:100%;height:135px;object-fit:cover;background:#000}
  .media-meta{padding:10px;display:flex;flex-direction:column;gap:8px;font-size:12px}
  .dl-link{display:block;text-align:center;background:#5C4DB1;color:#fff;text-decoration:none;padding:7px 10px;border-radius:9px;font-weight:700}
</style>
</head>
<body>
  <div id="flashOverlay"></div>
  <div id="toastBox"></div>

  <div class="top-hud">
    <div class="badge">
      <span class="dot-live"></span>
      <span>shadowTV • بث شاشة الهاتف المباشر</span>
    </div>
    <div id="recIndicator" class="rec-pill">
      <span class="rec-blink"></span>
      <span>جاري تسجيل الفيديو</span>
      <span id="recTimer">00:00</span>
    </div>
  </div>

  <div class="stage">
    <video id="v" autoplay muted playsinline controls crossorigin="anonymous"></video>
  </div>

  <div class="controls-bar">
    <button class="ctrl-btn photo" onclick="captureScreenshot()">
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

  <div id="galleryDrawer">
    <div class="gallery-card">
      <div class="gallery-head">
        <h3>🖼️ الصور والفيديوهات الملتقطة</h3>
        <button class="ctrl-btn" style="padding:6px 14px" onclick="toggleGallery(false)">إغلاق ✕</button>
      </div>
      <div id="galleryList" class="gallery-body">
        <p id="emptyGalleryMsg" style="color:#9a9ab0;grid-column:1/-1;text-align:center;padding:30px 0">
          لم يتم التقاط صور أو فيديوهات بعد. استخدم أزرار «التقاط صورة» أو «تسجيل فيديو» بالأسفل.
        </p>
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
    let localMediaRecorder = null;
    let localChunks = [];
    const capturedItems = [];

    // تشغيل البث المباشر HLS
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

    function showToast(msg) {
      const box = document.getElementById('toastBox');
      box.textContent = msg;
      box.style.display = 'block';
      clearTimeout(window.__toastT);
      window.__toastT = setTimeout(() => { box.style.display = 'none'; }, 3500);
    }

    function formatTime(sec) {
      const m = String(Math.floor(sec / 60)).padStart(2, '0');
      const s = String(sec % 60).padStart(2, '0');
      return m + ':' + s;
    }

    // 1. خاصية التقاط الصور من البث المباشر
    async function captureScreenshot() {
      const width = v.videoWidth || 720;
      const height = v.videoHeight || 1280;
      if (!v.videoWidth) {
        showToast('انتظر لحظة حتى يظهر إطار البث المباشر ثم التقط الصورة');
        return;
      }

      // تأثير الفلاش
      const flash = document.getElementById('flashOverlay');
      flash.style.opacity = '0.85';
      setTimeout(() => { flash.style.opacity = '0'; }, 140);

      const canvas = document.getElementById('snapCanvas');
      canvas.width = width;
      canvas.height = height;
      const ctx = canvas.getContext('2d');
      ctx.drawImage(v, 0, 0, width, height);

      const dataUrl = canvas.toDataURL('image/png');
      const stamp = new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19);
      const fileName = 'shadowTV_IMG_' + stamp + '.png';

      // تنزيل فوري على جهاز المتصفح
      triggerDownload(dataUrl, fileName);

      // إضافة إلى الاستوديو داخل المتصفح
      addMediaItem({ type: 'photo', url: dataUrl, name: fileName, label: '📸 صورة ملتقطة' });

      // حفظ نسخة تلقائية في معرض الهاتف أيضاً
      try {
        const res = await fetch('/api/photo/save', { method: 'POST', body: dataUrl });
        const json = await res.json();
        if (json.ok) {
          showToast('✅ تم التقاط الصورة وتنزيلها وحفظها في معرض الهاتف!');
          return;
        }
      } catch (_) {}
      showToast('✅ تم التقاط الصورة وتنزيلها بنجاح!');
    }

    // 2. خاصية تسجيل الفيديو من واجهة المتصفح
    async function toggleRecording() {
      if (!isRecording) {
        await startVideoRecording();
      } else {
        await stopVideoRecording();
      }
    }

    async function startVideoRecording() {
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

      // بدء التسجيل العتادي بصيغة MP4 على الهاتف
      let serverStarted = false;
      try {
        const r = await fetch('/api/record/start', { method: 'POST' });
        const j = await r.json();
        serverStarted = !!j.ok;
      } catch (_) {}

      // تشغيل MediaRecorder المحلي في المتصفح كنسخة احتياطية إضافية
      localChunks = [];
      try {
        const stream = v.captureStream ? v.captureStream() : (v.mozCaptureStream ? v.mozCaptureStream() : null);
        if (stream && window.MediaRecorder) {
          localMediaRecorder = new MediaRecorder(stream);
          localMediaRecorder.ondataavailable = (e) => {
            if (e.data && e.data.size > 0) localChunks.push(e.data);
          };
          localMediaRecorder.start(500);
        }
      } catch (_) {
        localMediaRecorder = null;
      }

      showToast('🔴 بدأ تسجيل الفيديو المباشر… اضغط «إيقاف وحفظ الفيديو» عند الانتهاء');
    }

    async function stopVideoRecording() {
      isRecording = false;
      clearInterval(recInterval);
      document.getElementById('recIndicator').classList.remove('active');
      const btn = document.getElementById('btnRecord');
      btn.classList.remove('recording');
      btn.innerHTML = '🔴 تسجيل فيديو';

      let localBlobUrl = null;
      if (localMediaRecorder && localMediaRecorder.state !== 'inactive') {
        await new Promise((resolve) => {
          localMediaRecorder.onstop = resolve;
          try { localMediaRecorder.stop(); } catch (_) { resolve(); }
        });
        if (localChunks.length > 0) {
          const blob = new Blob(localChunks, { type: 'video/webm' });
          localBlobUrl = URL.createObjectURL(blob);
        }
      }
      localMediaRecorder = null;

      // إيقاف التسجيل العتادي MP4 واستلام رابط التحميل المباشر
      try {
        const r = await fetch('/api/record/stop', { method: 'POST' });
        const j = await r.json();
        if (j && j.ok && j.downloadUrl) {
          const previewUrl = j.downloadUrl + '&inline=1';
          addMediaItem({
            type: 'video',
            url: previewUrl,
            downloadUrl: j.downloadUrl,
            name: j.fileName || 'shadowTV_video.mp4',
            label: '🎬 فيديو مسجل (' + (j.durationSec || recSeconds) + ' ثانية • MP4)'
          });
          triggerDownload(j.downloadUrl, j.fileName || 'shadowTV_video.mp4');
          showToast('✅ تم حفظ الفيديو بصيغة MP4 في المتصفح وفي معرض الهاتف!');
          return;
        }
      } catch (_) {}

      if (localBlobUrl) {
        const fallbackName = 'shadowTV_VID_' + Date.now() + '.webm';
        addMediaItem({
          type: 'video',
          url: localBlobUrl,
          downloadUrl: localBlobUrl,
          name: fallbackName,
          label: '🎬 فيديو مسجل (' + recSeconds + ' ثانية)'
        });
        triggerDownload(localBlobUrl, fallbackName);
        showToast('✅ تم حفظ وتنزيل الفيديو المسجل بنجاح!');
      } else {
        showToast('⚠️ يرجى التسجيل لمدة ثانيتين على الأقل أثناء عمل البث');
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
      if (item.type === 'photo') {
        card.innerHTML =
          '<img src="' + item.url + '" alt="screenshot"/>' +
          '<div class="media-meta">' +
            '<span>' + item.label + '</span>' +
            '<a class="dl-link" href="' + dlHref + '" download="' + item.name + '">⬇️ تحميل الصورة</a>' +
          '</div>';
      } else {
        card.innerHTML =
          '<video src="' + item.url + '" controls playsinline></video>' +
          '<div class="media-meta">' +
            '<span>' + item.label + '</span>' +
            '<a class="dl-link" href="' + dlHref + '" download="' + item.name + '">⬇️ تحميل الفيديو</a>' +
          '</div>';
      }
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

    function toggleGallery(open) {
      document.getElementById('galleryDrawer').classList.toggle('open', open);
    }

    function toggleFullscreen() {
      if (!document.fullscreenElement) {
        document.documentElement.requestFullscreen().catch(() => {});
      } else {
        document.exitFullscreen().catch(() => {});
      }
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
