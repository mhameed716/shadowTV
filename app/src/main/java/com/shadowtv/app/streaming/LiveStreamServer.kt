package com.shadowtv.app.streaming

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Embedded HTTP Live Stream Server for shadowTV.
 * - Serves `/live.ts` (continuous MPEG-TS H.264 stream with DLNA headers + HEAD support for TUBIO/DLNA TVs)
 * - Serves `/live.m3u8` + `/seg_<n>.ts` (rolling HLS segments for Smart TV / Web browsers)
 * - Serves `/` (full-screen Arabic TV web player fallback)
 */
class LiveStreamServer(val port: Int = 8765) {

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
            // Drop stale packets if a slow TV socket falls behind so stream stays real-time!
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
                    sock.soTimeout = 15_000
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                    val requestLine = reader.readLine() ?: return@use
                    // Drain HTTP headers
                    while (true) {
                        val line = reader.readLine()
                        if (line.isNullOrEmpty()) break
                    }

                    val parts = requestLine.split(' ')
                    val method = parts.getOrNull(0)?.uppercase() ?: "GET"
                    val rawPath = parts.getOrNull(1)?.substringBefore('?') ?: "/"

                    val out = sock.getOutputStream()
                    when {
                        rawPath == "/live.ts" || rawPath == "/stream.ts" ->
                            serveLiveTs(sock, out, headOnly = (method == "HEAD"))

                        rawPath == "/live.m3u8" ->
                            serveHlsPlaylist(out)

                        rawPath.startsWith("/seg_") && rawPath.endsWith(".ts") -> {
                            val seq = rawPath.removePrefix("/seg_").removeSuffix(".ts").toLongOrNull()
                            serveHlsSegment(out, seq)
                        }

                        else -> serveWebPlayer(out)
                    }
                } catch (_: Exception) {
                }
            }
        }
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

        // Streaming socket: allow unbounded write lifetime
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
<title>shadowTV — البث المباشر للشاشة</title>
<style>
  *{box-sizing:border-box;margin:0;padding:0}
  body{background:#09090f;color:#fff;font-family:system-ui,sans-serif;height:100vh;display:flex;flex-direction:column;align-items:center;justify-content:center;overflow:hidden}
  video{width:100vw;height:100vh;object-fit:contain;background:#000}
  .badge{position:fixed;top:16px;right:16px;background:rgba(92,77,177,.88);padding:8px 16px;border-radius:999px;font-size:14px;z-index:10}
</style>
</head>
<body>
  <div class="badge">shadowTV • بث شاشة الهاتف المباشر</div>
  <video id="v" autoplay muted playsinline controls src="/live.m3u8"></video>
  <script src="https://cdn.jsdelivr.net/npm/hls.js@1"></script>
  <script>
    const v = document.getElementById('v');
    if (window.Hls && Hls.isSupported()) {
      const hls = new Hls({lowLatencyMode:true, liveSyncDurationCount:1});
      hls.loadSource('/live.m3u8');
      hls.attachMedia(v);
      hls.on(Hls.Events.MANIFEST_PARSED, () => v.play().catch(()=>{}));
    } else {
      v.src = '/live.m3u8';
      v.play().catch(()=>{});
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
