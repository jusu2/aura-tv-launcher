@file:JvmName("CoreInfra")

package com.gathin.tvhome.core

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Process-wide bounded daemon pools with 30s idle reclamation for 2 GB Android TV hardware. */
object AppExecutors {
    private val ioPool = boundedPool("aura-io", 2)
    // Serialize heavy tile/icon decodes on <=4-core 2 GB TV SoCs to halve peak native decode RAM.
    private val decodePool = boundedPool("aura-decode", if (Runtime.getRuntime().availableProcessors() <= 4) 1 else 2)
    // Dedicated interactive fast-lane for user-triggered wallpaper switching (never blocked by icon queue or background cgroup).
    private val wallpaperPool = boundedPool("aura-wallpaper", 1, Process.THREAD_PRIORITY_DEFAULT)
    private val networkPool = boundedPool("aura-net", 2)
    private val downloadPool = boundedPool("aura-dl", 1)
    private val diskWritePool = boundedPool("aura-persist", 1)

    @Volatile private var mainHandler: Handler? = null

    fun io(): ExecutorService = ioPool
    fun decode(): ExecutorService = decodePool
    fun wallpaper(): ExecutorService = wallpaperPool
    fun network(): ExecutorService = networkPool
    fun download(): ExecutorService = downloadPool
    fun diskWrite(): ExecutorService = diskWritePool
    fun background(pool: ExecutorService): Executor = pool

    fun main(): Handler =
        mainHandler ?: Handler(Looper.getMainLooper()).also { mainHandler = it }

    private fun boundedPool(
        prefix: String,
        maxThreads: Int,
        threadPriority: Int = Process.THREAD_PRIORITY_BACKGROUND
    ): ThreadPoolExecutor {
        val id = AtomicInteger(1)
        return ThreadPoolExecutor(
            maxThreads, maxThreads, 30L, TimeUnit.SECONDS, LinkedBlockingQueue()
        ) { task ->
            Thread({
                try { Process.setThreadPriority(threadPriority) }
                catch (_: RuntimeException) { } catch (_: UnsatisfiedLinkError) { }
                task.run()
            }, "$prefix-${id.getAndIncrement()}").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    }
}

inline fun Activity.postIfAlive(crossinline block: () -> Unit) {
    runOnUiThread { if (!isFinishing && !isDestroyed) block() }
}

/** Single-source-of-truth power-cut-safe bounded file I/O replacing duplicated AtomicFile boilerplate. */
object AtomicFiles {
    const val DEFAULT_MAX_BYTES = 512 * 1024

    fun exists(file: File): Boolean = file.exists() || File("${file.path}.bak").exists()

    /**
     * Reads UTF-8 text via [AtomicFile] with a hard byte ceiling.
     * Returns `null` when neither base nor `.bak` exists; throws [IOException] on corruption or overflow.
     */
    @Throws(IOException::class)
    fun readText(file: File, maxBytes: Int = DEFAULT_MAX_BYTES): String? {
        if (!exists(file)) return null
        val af = AtomicFile(file)
        af.openRead().use { input ->
            val out = ByteArrayOutputStream(minOf(4096, maxBytes))
            val buf = ByteArray(4096)
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                if (out.size() + n > maxBytes) throw IOException("${file.name} exceeds $maxBytes bytes")
                out.write(buf, 0, n)
            }
            return String(out.toByteArray(), StandardCharsets.UTF_8)
        }
    }

    /** Atomically writes raw bytes; rolls back `.new` cleanly on failure. */
    fun writeBytes(file: File, bytes: ByteArray): Boolean {
        val af = AtomicFile(file)
        var out: FileOutputStream? = null
        return try {
            out = af.startWrite()
            out.write(bytes)
            af.finishWrite(out)
            true
        } catch (_: IOException) {
            out?.let(af::failWrite)
            false
        }
    }

    /** Atomically writes UTF-8 text; rolls back cleanly on failure. */
    fun writeText(file: File, content: String): Boolean =
        writeBytes(file, content.toByteArray(StandardCharsets.UTF_8))
}

/** Validates remote URLs, blocks HTTPS->HTTP downgrades, and prevents loopback/link-local/cross-boundary SSRF. */
object UrlSafety {
    const val USER_AGENT = "AuraTVLauncher/7.3.0 (AndroidTV)"
    const val DEFAULT_MAX_REDIRECTS = 5

    fun isSupportedRemoteUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        return try {
            val uri = URI.create(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            (scheme == "http" || scheme == "https") && !uri.host.isNullOrEmpty()
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    fun isSafeRedirect(from: URL?, to: URL?): Boolean {
        if (from == null || to == null) return false
        val fromProto = from.protocol?.lowercase(Locale.ROOT).orEmpty()
        val toProto = to.protocol?.lowercase(Locale.ROOT).orEmpty()
        if (toProto != "http" && toProto != "https") return false
        if (fromProto == "https" && toProto == "http") return false
        return !to.host.isNullOrEmpty()
    }

    /**
     * Always blocks loopback, link-local (169.254/16, fe80::/10), unspecified (0.0.0.0), and multicast.
     * Private LAN ranges (RFC1918 / ULA fc00::/7) are blocked on public-origin redirects to prevent SSRF.
     */
    fun isBlockedAddress(addr: InetAddress, allowPrivateLan: Boolean): Boolean {
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress || addr.isMulticastAddress) {
            return true
        }
        val isPrivate = addr.isSiteLocalAddress || isUniqueLocalIpv6(addr)
        return isPrivate && !allowPrivateLan
    }

    private fun isUniqueLocalIpv6(addr: InetAddress): Boolean {
        val b = addr.address
        return b.size == 16 && (b[0].toInt() and 0xFE) == 0xFC
    }

    @Throws(IOException::class)
    private fun checkResolvedHost(host: String, allowPrivateLan: Boolean): Boolean {
        val addrs = InetAddress.getAllByName(host)
        if (addrs.isEmpty()) throw IOException("Unresolvable host: $host")
        var anyPrivate = false
        for (addr in addrs) {
            if (isBlockedAddress(addr, allowPrivateLan)) {
                throw IOException("Blocked unsafe address for host $host")
            }
            if (addr.isSiteLocalAddress || isUniqueLocalIpv6(addr)) anyPrivate = true
        }
        return anyPrivate
    }

    /** Cleartext HTTP is only allowed for verified private RFC1918/ULA LAN hosts; public hosts require HTTPS. */
    fun isCleartextPermitted(protocol: String?, isPrivateLan: Boolean): Boolean {
        val p = protocol?.lowercase(Locale.ROOT).orEmpty()
        return p == "https" || (p == "http" && isPrivateLan)
    }

    @Throws(IOException::class)
    fun openSafeConnection(
        rawUrl: String?, method: String, connectTimeoutMs: Int, readTimeoutMs: Int, maxRedirects: Int
    ): HttpURLConnection {
        if (!isSupportedRemoteUrl(rawUrl)) throw IOException("Unsupported or malformed remote URL")
        var current = URL(rawUrl!!.trim())
        // User-entered LAN URLs (e.g., local NAS feed) stay allowed, but public hosts may never use cleartext or redirect into LAN.
        var allowPrivateLan = true
        val limit = maxOf(0, maxRedirects)
        for (hop in 0..limit) {
            val resolvedPrivate = checkResolvedHost(current.host, allowPrivateLan)
            if (!isCleartextPermitted(current.protocol, resolvedPrivate)) {
                throw IOException("Blocked cleartext HTTP request to public host ${current.host}")
            }
            if (hop == 0 && !resolvedPrivate) allowPrivateLan = false
            val conn = (current.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = method
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val status = conn.responseCode
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                val loc = conn.getHeaderField("Location")?.trim()
                conn.disconnect()
                if (loc.isNullOrEmpty()) throw IOException("Redirect without Location header")
                val next = URL(current, loc)
                if (!isSafeRedirect(current, next)) {
                    throw IOException("Blocked unsafe redirect from ${current.protocol} to ${next.protocol}")
                }
                current = next
                continue
            }
            return conn
        }
        throw IOException("Too many redirects")
    }
}
