package com.gathin.tvhome.transfer

import com.gathin.tvhome.wallpaper.MediaLimits
import com.gathin.tvhome.wallpaper.MediaUrl
import com.gathin.tvhome.wallpaper.LocalVideoWallpaperManager
import android.content.Context
import android.util.AtomicFile
import android.util.Log
import com.gathin.tvhome.Config
import com.gathin.tvhome.core.AppExecutors
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.Locale

/**
 * Ephemeral, zero-dependency LAN HTTP/1.1 transfer server for uploading 4K wallpapers/videos
 * and editing `config.json` from a phone browser via QR code.
 *
 * - 0 permanent memory: starts strictly when the QR dialog opens, tears down immediately on dismiss.
 * - Authenticated per session with a 6-hex-character cryptographic token (`?t=<token>`).
 * - Streams uploads directly to atomic `.tmp` files in constant 32 KB buffers (zero OOM risk).
 */
internal class LanTransferServer(
    private val context: Context,
    private val listener: Listener
) : AutoCloseable {

    interface Listener {
        fun onWallpaperUploaded(file: File, isVideo: Boolean)
        fun onConfigUploaded(file: File)
        fun onStatusError(message: String)
    }

    private val appContext = context.applicationContext
    val token: String = generateToken()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var closed = false
    private var acceptThread: Thread? = null
    var port: Int = 0
        private set

    fun start(): String? {
        val ip = findLanIpv4Address() ?: return null
        val ss = try {
            ServerSocket(DEFAULT_PORT)
        } catch (_: IOException) {
            runCatching { ServerSocket(0) }.getOrNull() ?: return null
        }
        serverSocket = ss
        port = ss.localPort
        acceptThread = Thread({ acceptLoop(ss) }, "aura-lan-transfer").apply {
            isDaemon = true
            start()
        }
        return "http://$ip:$port/?t=$token"
    }

    override fun close() {
        closed = true
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!closed && !ss.isClosed) {
            val client = try { ss.accept() } catch (_: IOException) { break }
            // Dispatch each socket off the accept loop so speculative browser pre-connects never block active uploads.
            AppExecutors.network().execute {
                try {
                    client.soTimeout = SOCKET_TIMEOUT_MS
                    handleClient(client)
                } catch (e: Throwable) {
                    if (!closed) Log.w(TAG, "Client handling error: ${e.message}")
                } finally {
                    runCatching { client.close() }
                }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
        val output = socket.getOutputStream()
        val requestLine = readAsciiLine(input, 2048) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) { writeResponse(output, 400, "text/plain", "Bad Request"); return }
        val method = parts[0].uppercase(Locale.ROOT)
        val rawTarget = parts[1]

        val headers = HashMap<String, String>(12)
        var headerCount = 0
        while (headerCount < 48) {
            val line = readAsciiLine(input, 4096) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] =
                    line.substring(colon + 1).trim()
            }
            headerCount++
        }

        val path = rawTarget.substringBefore('?')
        val query = rawTarget.substringAfter('?', "")
        val suppliedToken = extractQueryParam(query, "t") ?: headers["x-aura-token"]
        if (suppliedToken != token) {
            writeResponse(output, 403, "text/plain; charset=utf-8", "Forbidden: invalid session token")
            return
        }

        val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
        when {
            method == "GET" && path == "/" -> {
                writeResponse(output, 200, "text/html; charset=utf-8", WEB_UI_HTML)
            }
            method == "GET" && path == "/config" -> {
                val cfgFile = Config.dir(appContext)?.let { File(it, Config.FILE_NAME) }
                val body = if (cfgFile != null && cfgFile.isFile && cfgFile.length() <= MAX_CONFIG_BYTES) {
                    runCatching { cfgFile.readText(StandardCharsets.UTF_8) }.getOrDefault("{}")
                } else "{}"
                writeResponse(output, 200, "application/json; charset=utf-8", body)
            }
            method == "POST" && path == "/upload/wallpaper" -> {
                handleWallpaperUpload(input, output, query, contentLength)
            }
            method == "POST" && path == "/upload/config" -> {
                handleConfigUpload(input, output, contentLength)
            }
            else -> writeResponse(output, 404, "text/plain", "Not Found")
        }
    }

    private fun handleWallpaperUpload(input: InputStream, output: OutputStream, query: String, contentLength: Long) {
        val rawName = extractQueryParam(query, "name").orEmpty()
        val safeName = sanitizeFilename(rawName)
        if (safeName == null) {
            writeResponse(output, 400, "text/plain; charset=utf-8", "Unsupported file type (allowed: jpg/png/webp/mp4/mov/webm/mkv)")
            return
        }
        val isVideo = !MediaUrl.isImageName(safeName)
        val maxBytes = if (isVideo) LocalVideoWallpaperManager.MAX_SINGLE_VIDEO_BYTES else MediaLimits.MAX_IMAGE_BYTES
        if (contentLength <= 0L || contentLength > maxBytes) {
            writeResponse(output, 413, "text/plain; charset=utf-8", "File size must be between 1 B and ${maxBytes / (1024 * 1024)} MB")
            return
        }
        val dir = LocalVideoWallpaperManager.directory(appContext)
        if (!dir.isDirectory && !dir.mkdirs()) {
            writeResponse(output, 500, "text/plain; charset=utf-8", "Cannot create wallpaper directory")
            return
        }
        val usable = dir.usableSpace
        if (usable - contentLength < LocalVideoWallpaperManager.MIN_FREE_RESERVE_BYTES / 2) {
            writeResponse(output, 507, "text/plain; charset=utf-8", "Insufficient TV storage space")
            return
        }
        val target = File(dir, safeName)
        val tmp = File.createTempFile("lan_", ".tmp", dir)
        try {
            FileOutputStream(tmp).use { fos ->
                val buf = ByteArray(32 * 1024)
                var remaining = contentLength
                while (remaining > 0L) {
                    val want = minOf(buf.size.toLong(), remaining).toInt()
                    val n = input.read(buf, 0, want)
                    if (n <= 0) throw IOException("Unexpected EOF during upload")
                    fos.write(buf, 0, n)
                    remaining -= n
                }
                fos.flush()
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            target.setLastModified(System.currentTimeMillis())
            writeResponse(output, 200, "application/json; charset=utf-8", """{"ok":true,"name":"$safeName"}""")
            listener.onWallpaperUploaded(target, isVideo)
        } catch (e: Exception) {
            tmp.delete()
            listener.onStatusError(e.message ?: "Upload failed")
            writeResponse(output, 500, "text/plain; charset=utf-8", "Upload failed: ${e.message}")
        }
    }

    private fun handleConfigUpload(input: InputStream, output: OutputStream, contentLength: Long) {
        if (contentLength <= 0L || contentLength > MAX_CONFIG_BYTES) {
            writeResponse(output, 413, "text/plain; charset=utf-8", "Config must be 1 B .. 256 KB")
            return
        }
        val bytes = ByteArray(contentLength.toInt())
        var offset = 0
        while (offset < bytes.size) {
            val n = input.read(bytes, offset, bytes.size - offset)
            if (n <= 0) {
                writeResponse(output, 400, "text/plain; charset=utf-8", "Truncated body")
                return
            }
            offset += n
        }
        val text = String(bytes, StandardCharsets.UTF_8)
        val validationError = validateConfigJson(text)
        if (validationError != null) {
            writeResponse(output, 400, "text/plain; charset=utf-8", "Invalid JSON: $validationError")
            return
        }
        val dir = Config.dir(appContext)
        if (dir == null || (!dir.isDirectory && !dir.mkdirs())) {
            writeResponse(output, 500, "text/plain; charset=utf-8", "Storage unavailable")
            return
        }
        val target = File(dir, Config.FILE_NAME)
        val af = AtomicFile(target)
        var fos: FileOutputStream? = null
        try {
            fos = af.startWrite()
            fos.write(bytes)
            af.finishWrite(fos)
            Config.invalidateCache()
            writeResponse(output, 200, "application/json; charset=utf-8", """{"ok":true}""")
            listener.onConfigUploaded(target)
        } catch (e: Exception) {
            fos?.let(af::failWrite)
            listener.onStatusError(e.message ?: "Config save failed")
            writeResponse(output, 500, "text/plain; charset=utf-8", "Save failed: ${e.message}")
        }
    }

    private fun readAsciiLine(input: InputStream, maxLen: Int): String? {
        val out = ByteArrayOutputStream(64)
        var b: Int
        while (true) {
            b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString(StandardCharsets.ISO_8859_1.name())
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (out.size() >= maxLen) return null
                out.write(b)
            }
        }
        return out.toString(StandardCharsets.ISO_8859_1.name())
    }

    private fun writeResponse(output: OutputStream, status: Int, contentType: String, body: String) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            413 -> "Payload Too Large"
            507 -> "Insufficient Storage"
            else -> "Internal Server Error"
        }
        val payload = body.toByteArray(StandardCharsets.UTF_8)
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${payload.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(StandardCharsets.US_ASCII))
        output.write(payload)
        output.flush()
    }

    companion object {
        private const val TAG = "Aura.LanTransfer"
        private const val DEFAULT_PORT = 18492
        private const val SOCKET_TIMEOUT_MS = 15_000
        const val MAX_CONFIG_BYTES = 256L * 1024

        fun generateToken(): String {
            val bytes = ByteArray(3)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
        }

        fun extractQueryParam(query: String, key: String): String? {
            if (query.isEmpty()) return null
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                if (pair.substring(0, eq) == key) {
                    return runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrNull()
                }
            }
            return null
        }

        /** Sanitizes uploaded filename against traversal and enforces allowed image/video extensions via [MediaUrl]. */
        fun sanitizeFilename(raw: String?): String? {
            val base = raw?.trim()?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
            if (base.isEmpty() || base.startsWith(".")) return null
            val dot = base.lastIndexOf('.')
            if (dot <= 0 || dot >= base.lastIndex) return null
            val ext = base.substring(dot).lowercase(Locale.ROOT)
            val allowed = MediaUrl.isImageName("a$ext") || MediaUrl.isVideo("https://x/a$ext")
            if (!allowed) return null
            val stem = base.substring(0, dot)
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .trim('_')
                .take(48)
                .ifEmpty { "aura_upload" }
            return "$stem$ext"
        }

        /** Pure RFC 8259 JSON object validator (zero Android/org.json dependency, safe on JVM & Android). */
        fun validateConfigJson(raw: String): String? {
            var i = 0
            val n = raw.length
            fun ws() { while (i < n && raw[i] <= ' ') i++ }
            fun parseString(): String? {
                if (i >= n || raw[i] != '"') return "Expected '\"'"
                i++
                while (i < n) {
                    val c = raw[i++]
                    if (c == '"') return null
                    if (c == '\\') {
                        if (i >= n) return "Unterminated escape"
                        val esc = raw[i++]
                        if (esc == 'u') {
                            if (i + 4 > n) return "Invalid unicode escape"
                            for (k in 0 until 4) {
                                val h = raw[i++]
                                if (h !in '0'..'9' && h !in 'a'..'f' && h !in 'A'..'F') return "Invalid hex in \\u"
                            }
                        } else if (esc !in "\"\\/bfnrt") return "Invalid escape \\$esc"
                    } else if (c.code < 0x20) return "Unescaped control char"
                }
                return "Unterminated string"
            }
            fun parseValue(depth: Int): String? {
                if (depth > 32) return "Nesting too deep"
                ws()
                if (i >= n) return "Unexpected end of JSON"
                when (raw[i]) {
                    '{' -> {
                        i++; ws()
                        if (i < n && raw[i] == '}') { i++; return null }
                        while (true) {
                            ws()
                            parseString()?.let { return it }
                            ws()
                            if (i >= n || raw[i] != ':') return "Expected ':'"
                            i++
                            parseValue(depth + 1)?.let { return it }
                            ws()
                            if (i >= n) return "Unterminated object"
                            if (raw[i] == '}') { i++; return null }
                            if (raw[i] != ',') return "Expected ',' or '}'"
                            i++
                        }
                    }
                    '[' -> {
                        i++; ws()
                        if (i < n && raw[i] == ']') { i++; return null }
                        while (true) {
                            parseValue(depth + 1)?.let { return it }
                            ws()
                            if (i >= n) return "Unterminated array"
                            if (raw[i] == ']') { i++; return null }
                            if (raw[i] != ',') return "Expected ',' or ']'"
                            i++
                        }
                    }
                    '"' -> return parseString()
                    't' -> return if (raw.startsWith("true", i)) { i += 4; null } else "Invalid token"
                    'f' -> return if (raw.startsWith("false", i)) { i += 5; null } else "Invalid token"
                    'n' -> return if (raw.startsWith("null", i)) { i += 4; null } else "Invalid token"
                    '-', in '0'..'9' -> {
                        if (raw[i] == '-') i++
                        val dStart = i
                        while (i < n && raw[i] in '0'..'9') i++
                        if (i == dStart) return "Invalid number"
                        if (i < n && raw[i] == '.') {
                            i++; val fStart = i
                            while (i < n && raw[i] in '0'..'9') i++
                            if (i == fStart) return "Invalid fraction"
                        }
                        if (i < n && (raw[i] == 'e' || raw[i] == 'E')) {
                            i++; if (i < n && (raw[i] == '+' || raw[i] == '-')) i++
                            val eStart = i
                            while (i < n && raw[i] in '0'..'9') i++
                            if (i == eStart) return "Invalid exponent"
                        }
                        return null
                    }
                    else -> return "Unexpected char '${raw[i]}'"
                }
            }
            ws()
            if (i >= n || raw[i] != '{') return "Root must be a JSON object"
            parseValue(0)?.let { return it }
            ws()
            return if (i == n) null else "Trailing characters at index $i"
        }

        fun findLanIpv4Address(): String? {
            val ifaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull() ?: return null
            var fallback: String? = null
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                val preferred = ni.name.startsWith("wlan") || ni.name.startsWith("eth")
                for (addr in ni.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        if (preferred && addr.isSiteLocalAddress) return host
                        if (fallback == null) fallback = host
                    }
                }
            }
            return fallback
        }

        private const val WEB_UI_HTML = """<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Aura TV 局域网快传</title>
<style>
*{box-sizing:border-box}body{margin:0;padding:20px;font-family:-apple-system,BlinkMacSystemFont,sans-serif;background:#090d16;color:#f1f5f9}
.card{max-width:520px;margin:0 auto 16px;padding:18px;border-radius:18px;background:rgba(255,255,255,.06);border:1px solid rgba(255,255,255,.14)}
h1{font-size:20px;margin:0 0 6px}h2{font-size:15px;margin:0 0 10px;color:#7dd3fc}p{margin:0 0 12px;color:#94a3b8;font-size:13px}
input[type=file]{width:100%;padding:12px;border-radius:12px;background:rgba(255,255,255,.08);color:#fff;margin-bottom:10px}
textarea{width:100%;min-height:140px;padding:10px;border-radius:12px;background:#0f172a;color:#e2e8f0;border:1px solid rgba(255,255,255,.16);font-family:monospace;font-size:12px}
button{width:100%;padding:12px;border:0;border-radius:12px;background:#38bdf8;color:#082f49;font-weight:700;font-size:15px;cursor:pointer;margin-top:8px}
button:disabled{opacity:.5}#st{margin-top:10px;font-size:13px;color:#4ade80;word-break:break-all}
</style></head><body>
<div class="card"><h1>Aura TV 局域网快传</h1><p>同一 Wi-Fi 下直传 4K 壁纸/动态视频或主题配置到电视，零外网中转。</p></div>
<div class="card"><h2>1. 上传壁纸 / 动态视频</h2>
<p>支持 JPG / PNG / WebP（≤20 MB）及 MP4 / MOV / WebM（≤120 MB）</p>
<input id="f" type="file" accept="image/*,video/mp4,video/quicktime,video/webm,.mkv">
<button id="b1" onclick="upWp()">上传并立即设为桌面壁纸</button>
<div id="st"></div></div>
<div class="card"><h2>2. 主题配置 (config.json)</h2>
<textarea id="cfg" placeholder="加载中..."></textarea>
<button id="b2" onclick="upCfg()">保存 config.json 到电视</button>
<div id="st2" style="margin-top:10px;font-size:13px;color:#4ade80"></div></div>
<script>
const tk=new URLSearchParams(location.search).get('t')||'';
fetch('/config?t='+encodeURIComponent(tk)).then(r=>r.text()).then(t=>document.getElementById('cfg').value=t);
async function upWp(){
  const file=document.getElementById('f').files[0],st=document.getElementById('st'),btn=document.getElementById('b1');
  if(!file){st.textContent='请先选择一个图片或视频文件';return;}
  btn.disabled=true;st.textContent='上传中 '+file.name+' ('+(file.size/1048576).toFixed(1)+' MB)...';
  try{
    const r=await fetch('/upload/wallpaper?t='+encodeURIComponent(tk)+'&name='+encodeURIComponent(file.name),{method:'POST',body:file});
    const txt=await r.text();st.style.color=r.ok?'#4ade80':'#f87171';
    st.textContent=r.ok?'已发送至电视并立即生效 ✓':'失败: '+txt;
  }catch(e){st.style.color='#f87171';st.textContent='网络异常: '+e;}finally{btn.disabled=false;}
}
async function upCfg(){
  const val=document.getElementById('cfg').value,st=document.getElementById('st2'),btn=document.getElementById('b2');
  btn.disabled=true;st.textContent='校验并保存中...';
  try{
    const r=await fetch('/upload/config?t='+encodeURIComponent(tk),{method:'POST',body:val});
    const txt=await r.text();st.style.color=r.ok?'#4ade80':'#f87171';
    st.textContent=r.ok?'config.json 已原子写入电视 ✓':'失败: '+txt;
  }catch(e){st.style.color='#f87171';st.textContent='网络异常: '+e;}finally{btn.disabled=false;}
}
</script></body></html>"""
    }
}
