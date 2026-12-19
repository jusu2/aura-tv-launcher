@file:JvmName("CoreInfra")

package com.gathin.tvhome.core

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.Process
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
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
    private val decodePool = boundedPool("aura-decode", 2)
    private val networkPool = boundedPool("aura-net", 2)
    private val downloadPool = boundedPool("aura-dl", 1)
    private val diskWritePool = boundedPool("aura-persist", 1)

    @Volatile private var mainHandler: Handler? = null

    fun io(): ExecutorService = ioPool
    fun decode(): ExecutorService = decodePool
    fun network(): ExecutorService = networkPool
    fun download(): ExecutorService = downloadPool
    fun diskWrite(): ExecutorService = diskWritePool
    fun background(pool: ExecutorService): Executor = pool

    fun main(): Handler =
        mainHandler ?: Handler(Looper.getMainLooper()).also { mainHandler = it }

    private fun boundedPool(prefix: String, maxThreads: Int): ThreadPoolExecutor {
        val id = AtomicInteger(1)
        return ThreadPoolExecutor(
            maxThreads, maxThreads, 30L, TimeUnit.SECONDS, LinkedBlockingQueue()
        ) { task ->
            Thread({
                try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                catch (_: RuntimeException) { } catch (_: UnsatisfiedLinkError) { }
                task.run()
            }, "$prefix-${id.getAndIncrement()}").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    }
}

inline fun Activity.postIfAlive(crossinline block: () -> Unit) {
    runOnUiThread { if (!isFinishing && !isDestroyed) block() }
}

/** Validates remote URLs and blocks HTTPS->HTTP redirect downgrades and non-HTTP schemes. */
object UrlSafety {
    const val USER_AGENT = "AuraTVLauncher/3.1 (AndroidTV)"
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

    @Throws(IOException::class)
    fun openSafeConnection(
        rawUrl: String?, method: String, connectTimeoutMs: Int, readTimeoutMs: Int, maxRedirects: Int
    ): HttpURLConnection {
        if (!isSupportedRemoteUrl(rawUrl)) throw IOException("Unsupported or malformed remote URL")
        var current = URL(rawUrl!!.trim())
        val limit = maxOf(0, maxRedirects)
        for (hop in 0..limit) {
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
