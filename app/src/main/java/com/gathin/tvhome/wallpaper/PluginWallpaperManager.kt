package com.gathin.tvhome.wallpaper

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import com.gathin.tvhome.AuraLog
import com.gathin.tvhome.core.AppExecutors
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/** Universal Plugin Manager for tv.projectivy.plugin.WALLPAPER_PROVIDER AIDL plugins. */
class PluginWallpaperManager(context: Context) {
    class ProviderInfo(val packageName: String, val serviceName: String, val label: String) {
        fun toComponentName() = ComponentName(packageName, serviceName)
        override fun toString() = "$label ($packageName)"
    }

    class WallpaperItem(uri: String?, val type: Int, val displayMode: Int, title: String?, author: String?) {
        val uri = uri.orEmpty()
        val title = title.orEmpty()
        val author = author.orEmpty()
    }

    interface Callback { fun onWallpapersReceived(items: List<WallpaperItem>); fun onError(e: Exception) }

    private val appContext = context.applicationContext
    private val mainHandler = AppExecutors.main()
    private val cancellations = HashSet<Runnable>()
    @Volatile private var closed = false

    fun fetchWallpapers(targetComponent: ComponentName?, callback: Callback?) {
        if (closed) return
        if (targetComponent != null) {
            cachedItemsFor(targetComponent)?.let { items ->
                notify(callback) { it.onWallpapersReceived(items) }
                return
            }
            mainHandler.post { bindAndQuery(targetComponent, callback) }; return
        }
        try {
            AppExecutors.network().execute {
                if (closed) return@execute
                val discovered = discoverProviders(appContext)
                val selected = selectDefaultProvider(discovered)
                if (selected == null) notify(callback) { it.onError(Exception("No explicit or unambiguous wallpaper plugin configured")) }
                else {
                    val comp = selected.toComponentName()
                    val cached = cachedItemsFor(comp)
                    if (cached != null) notify(callback) { it.onWallpapersReceived(cached) }
                    else mainHandler.post { bindAndQuery(comp, callback) }
                }
            }
        } catch (e: RejectedExecutionException) { notify(callback) { it.onError(e) } }
    }

    private fun bindAndQuery(target: ComponentName, callback: Callback?) {
        if (closed) return
        val intent = Intent(ACTION_WALLPAPER_PROVIDER).setComponent(target)
        val finished = AtomicBoolean(); val bound = AtomicBoolean()
        lateinit var conn: ServiceConnection; lateinit var cancel: Runnable
        val unbind = { if (bound.compareAndSet(true, false)) runCatching { appContext.unbindService(conn) } }
        val timeout = Runnable {
            if (finished.compareAndSet(false, true)) {
                unbind(); synchronized(cancellations) { cancellations.remove(cancel) }
                notify(callback) { it.onError(Exception("Plugin connection timed out")) }
            }
        }
        cancel = Runnable { finished.set(true); mainHandler.removeCallbacks(timeout); unbind() }
        conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                try {
                    AppExecutors.network().execute {
                        if (finished.get() || closed) return@execute
                        try {
                            val items = queryWallpapers(service)
                            if (items.isNotEmpty()) putCachedItems(target, items)
                            mainHandler.removeCallbacks(timeout)
                            if (finished.compareAndSet(false, true)) notify(callback) { it.onWallpapersReceived(items) }
                        } catch (e: Exception) {
                            AuraLog.e(TAG, "Plugin query error", e)
                            mainHandler.removeCallbacks(timeout)
                            if (finished.compareAndSet(false, true)) notify(callback) { it.onError(e) }
                        } finally {
                            mainHandler.post { cancel.run(); synchronized(cancellations) { cancellations.remove(cancel) } }
                        }
                    }
                } catch (e: RejectedExecutionException) {
                    if (finished.compareAndSet(false, true)) {
                        mainHandler.removeCallbacks(timeout); cancel.run()
                        synchronized(cancellations) { cancellations.remove(cancel) }
                        notify(callback) { it.onError(e) }
                    }
                }
            }
            override fun onServiceDisconnected(name: ComponentName) {
                if (finished.compareAndSet(false, true)) {
                    mainHandler.removeCallbacks(timeout); unbind()
                    synchronized(cancellations) { cancellations.remove(cancel) }
                    notify(callback) { it.onError(Exception("Plugin disconnected")) }
                }
            }
        }
        try {
            if (!appContext.bindService(intent, conn, Context.BIND_AUTO_CREATE)) {
                finished.set(true); notify(callback) { it.onError(Exception("Failed to bind to provider plugin")) }
            } else {
                bound.set(true)
                synchronized(cancellations) { cancellations.add(cancel) }
                mainHandler.postDelayed(timeout, TIMEOUT_MS)
            }
        } catch (e: Exception) {
            AuraLog.e(TAG, "bindService exception", e); finished.set(true); notify(callback) { it.onError(e) }
        }
    }

    fun close() {
        closed = true
        val pending = synchronized(cancellations) { cancellations.toList().also { cancellations.clear() } }
        pending.forEach(Runnable::run)
    }

    private fun queryWallpapers(binder: IBinder): List<WallpaperItem> {
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR); data.writeInt(1); data.writeInt(1)
            if (!binder.transact(1, data, reply, 0)) throw IOException("Plugin Binder transaction failed")
            reply.readException()
            if (reply.dataAvail() < 4) throw IOException("Empty plugin reply payload")
            val size = reply.readInt()
            if (size !in 0..512) throw IOException("Invalid plugin wallpaper count: $size")
            return ArrayList<WallpaperItem>().apply {
                for (i in 0 until size) {
                    if (reply.dataAvail() < 4) break
                    val present = reply.readInt()
                    if (present == 0) continue
                    if (present != 1 || reply.dataAvail() <= 0) break
                    val uri = reply.readString()?.trim().orEmpty()
                    if (uri.length > MAX_URI_LEN) break
                    val type = if (reply.dataAvail() >= 4) reply.readInt() else 0
                    val displayMode = if (reply.dataAvail() >= 4) reply.readInt() else 0
                    val title = if (reply.dataAvail() > 0) reply.readString().orEmpty().take(MAX_META_LEN) else ""
                    val author = if (reply.dataAvail() > 0) reply.readString().orEmpty().take(MAX_META_LEN) else ""
                    if (reply.dataAvail() > 0) reply.readString()
                    if (reply.dataAvail() > 0) reply.readString()
                    if (isAllowedPluginUri(uri)) add(WallpaperItem(uri, type, displayMode, title, author))
                }
            }
        } finally { data.recycle(); reply.recycle() }
    }

    private inline fun notify(callback: Callback?, crossinline block: (Callback) -> Unit) {
        if (callback != null && !closed) mainHandler.post { if (!closed) block(callback) }
    }

    companion object {
        private const val TAG = "PluginManager"
        const val ACTION_WALLPAPER_PROVIDER = "tv.projectivy.plugin.WALLPAPER_PROVIDER"
        private const val DESCRIPTOR = "tv.projectivy.plugin.wallpaperprovider.api.IWallpaperProviderService"
        private const val TIMEOUT_MS = 6000L
        private const val MAX_URI_LEN = 2048
        private const val MAX_META_LEN = 256
        private const val KNOWN_AERIAL_PKG = "com.neilturner.aerialviews"
        private const val PLUGIN_CACHE_TTL_MS = 10 * 60_000L

        private data class CachedPluginList(val fetchedAtMs: Long, val items: List<WallpaperItem>)
        private val pluginCache = ConcurrentHashMap<String, CachedPluginList>()

        private fun cachedItemsFor(component: ComponentName): List<WallpaperItem>? {
            val entry = pluginCache[component.flattenToString()] ?: return null
            val age = SystemClock.elapsedRealtime() - entry.fetchedAtMs
            return if (age in 0..PLUGIN_CACHE_TTL_MS && entry.items.isNotEmpty()) entry.items else null
        }

        private fun putCachedItems(component: ComponentName, items: List<WallpaperItem>) {
            pluginCache[component.flattenToString()] = CachedPluginList(SystemClock.elapsedRealtime(), items)
        }

        /** Avoids blindly binding an arbitrary third-party plugin when multiple unchosen providers exist. */
        fun selectDefaultProvider(discovered: List<ProviderInfo>): ProviderInfo? = when {
            discovered.isEmpty() -> null
            discovered.size == 1 -> discovered[0]
            else -> discovered.firstOrNull { it.packageName == KNOWN_AERIAL_PKG }
        }

        fun isAllowedPluginUri(uri: String): Boolean {
            if (uri.isEmpty() || uri.length > MAX_URI_LEN) return false
            return uri.startsWith("https://") || uri.startsWith("http://")
                || uri.startsWith("content://") || uri.startsWith("file://") || uri.startsWith("/")
        }

        fun discoverProviders(context: Context?): List<ProviderInfo> {
            context ?: return emptyList()
            val pm = context.packageManager
            return pm.queryIntentServices(Intent(ACTION_WALLPAPER_PROVIDER), 0)
                .mapNotNull { ri -> ri.serviceInfo?.let { ProviderInfo(it.packageName, it.name, ri.loadLabel(pm).toString()) } }
        }
    }
}
