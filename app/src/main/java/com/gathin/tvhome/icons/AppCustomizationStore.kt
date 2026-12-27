package com.gathin.tvhome.icons

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.Log
import android.util.LruCache
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.AtomicFiles
import com.gathin.tvhome.library.AppOrganization
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Collections

/**
 * Per-app customization store (custom label, image/banner, accent color, hide state, group, PIN lock).
 * O(1) in-memory lookups; AtomicFile writes serialized on diskWrite().
 */
class AppCustomizationManager private constructor(private val ctx: Context) {

    class Customization {
        var label: String? = null
        var imagePath: String? = null
        var customAccent: Int = 0
        var hidden: Boolean = false
        var group: String? = null
        var locked: Boolean = false

        internal fun isEmpty(): Boolean =
            label == null && imagePath == null && customAccent == 0
                && !hidden && group == null && !locked
    }

    private val lock = Any()
    private val data = HashMap<String, Customization>()
    private val drawableCache = object : LruCache<String, Drawable>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Drawable): Int =
            (value as? BitmapDrawable)?.bitmap?.byteCount ?: 1024
    }
    private var loaded = false
    private var drawableGeneration = 0
    private var persistGeneration = 0L

    private fun ensureLoaded() {
        synchronized(lock) {
            if (loaded) return
            loaded = true
            data.clear()
            val file = File(ctx.filesDir, FILE_NAME)
            try {
                val raw = AtomicFiles.readText(file) ?: return
                data.putAll(parseJson(raw))
            } catch (e: Exception) { Log.e(TAG, "Could not read customizations", e) }
        }
    }

    private inline fun <T> query(block: () -> T): T { ensureLoaded(); return synchronized(lock, block) }

    private inline fun mutate(pkg: String, block: (Customization) -> Unit): Boolean {
        ensureLoaded()
        return synchronized(lock) {
            val c = data.getOrPut(pkg) { Customization() }
            block(c)
            if (c.isEmpty()) data.remove(pkg)
            enqueueSaveLocked()
        }
    }

    fun get(pkg: String): Customization? = query { data[pkg] }
    fun getLabel(pkg: String, defaultLabel: String?): String? =
        query { data[pkg]?.label?.trim()?.takeIf { it.isNotEmpty() } ?: defaultLabel }
    fun setLabel(pkg: String, label: String?): Boolean =
        mutate(pkg) { it.label = label?.trim()?.takeIf { s -> s.isNotEmpty() } }
    fun getCustomAccent(pkg: String): Int = query { data[pkg]?.customAccent ?: 0 }
    fun setCustomAccent(pkg: String, accent: Int): Boolean = mutate(pkg) { it.customAccent = accent }
    fun isHidden(pkg: String): Boolean = query { data[pkg]?.hidden == true }
    fun setHidden(pkg: String, hidden: Boolean): Boolean = mutate(pkg) { it.hidden = hidden }
    fun getGroup(pkg: String): String? = query { data[pkg]?.group?.trim()?.takeIf { it.isNotEmpty() } }
    fun setGroup(pkg: String, group: String?): Boolean =
        mutate(pkg) { it.group = group?.trim()?.take(24)?.takeIf { s -> s.isNotEmpty() } }
    fun isLocked(pkg: String): Boolean = query { data[pkg]?.locked == true }
    fun setLocked(pkg: String, locked: Boolean): Boolean = mutate(pkg) { it.locked = locked }
    fun lockedCount(): Int = query { data.values.count { it.locked } }
    fun clearAllLocks(): Boolean {
        ensureLoaded()
        return synchronized(lock) {
            var changed = false
            val it = data.entries.iterator()
            while (it.hasNext()) {
                val c = it.next().value
                if (c.locked) { c.locked = false; changed = true }
                if (c.isEmpty()) it.remove()
            }
            if (changed) enqueueSaveLocked() else true
        }
    }
    fun customGroups(): List<String> = query {
        data.values.mapNotNull { it.group?.trim()?.takeIf { g -> g.isNotEmpty() && g !in AppOrganization.BUILTIN_GROUPS } }
            .distinct().sorted()
    }

    val hiddenPackages: Set<String>
        get() = query { Collections.unmodifiableSet(data.filterValues { it.hidden }.keys.toHashSet()) }

    fun reset(pkg: String): Boolean {
        ensureLoaded()
        return synchronized(lock) {
            data.remove(pkg); drawableGeneration++; drawableCache.remove(pkg); enqueueSaveLocked()
        }
    }

    fun clearImageCache() = synchronized(lock) { drawableGeneration++; drawableCache.evictAll() }

    fun getCustomDrawable(pkg: String, targetW: Int, targetH: Int): Drawable? {
        ensureLoaded()
        val (path, gen) = synchronized(lock) { data[pkg]?.imagePath to drawableGeneration }
        if (path == null) return null
        drawableCache.get(pkg)?.let { return it }
        val f = File(path)
        if (!f.isFile || !f.canRead() || f.length() == 0L) return null
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var sample = 1
            val reqW = if (targetW > 0) targetW else 320
            val reqH = if (targetH > 0) targetH else 180
            while ((opts.outWidth / sample > reqW * 1.5f && opts.outHeight / sample > reqH * 1.5f)
                || opts.outWidth / sample > 4096 || opts.outHeight / sample > 4096
                || (opts.outWidth / sample).toLong() * (opts.outHeight / sample) > 8_000_000L
            ) sample *= 2
            opts.inJustDecodeBounds = false; opts.inSampleSize = sample; opts.inPreferredConfig = Bitmap.Config.ARGB_8888
            val bmp = BitmapFactory.decodeFile(path, opts) ?: return null
            BitmapDrawable(ctx.resources, bmp).also { d ->
                synchronized(lock) {
                    if (gen == drawableGeneration && data[pkg]?.imagePath == path) drawableCache.put(pkg, d)
                }
            }
        } catch (_: Throwable) { null }
    }

    private fun enqueueSaveLocked(): Boolean {
        val payload = try { serializeJson(data).toByteArray(StandardCharsets.UTF_8) }
        catch (e: Exception) { Log.e(TAG, "Could not encode customizations", e); return false }
        val gen = ++persistGeneration
        val target = File(ctx.filesDir, FILE_NAME)
        AppExecutors.diskWrite().execute {
            synchronized(lock) { if (gen != persistGeneration) return@execute }
            if (!AtomicFiles.writeBytes(target, payload)) Log.e(TAG, "Could not persist customizations")
        }
        return true
    }

    companion object {
        private const val TAG = "AppCustomization"
        private const val FILE_NAME = "app_customizations.json"

        @android.annotation.SuppressLint("StaticFieldLeak") // Always stores applicationContext
        @Volatile private var instance: AppCustomizationManager? = null

        fun getInstance(context: Context): AppCustomizationManager =
            instance ?: synchronized(this) {
                instance ?: AppCustomizationManager(context.applicationContext).also { instance = it }
            }

        fun preloadAsync(context: Context) {
            val app = context.applicationContext
            AppExecutors.io().execute { getInstance(app).ensureLoaded() }
        }

        @Throws(JSONException::class)
        fun serializeJson(entries: Map<String, Customization>): String {
            val root = JSONObject()
            for ((pkg, c) in entries) {
                if (c.isEmpty()) continue
                root.put(pkg, JSONObject().apply {
                    if (!c.label.isNullOrEmpty()) put("label", c.label)
                    if (!c.imagePath.isNullOrEmpty()) put("imagePath", c.imagePath)
                    if (c.customAccent != 0) put("customAccent", c.customAccent)
                    if (c.hidden) put("hidden", true)
                    if (!c.group.isNullOrEmpty()) put("group", c.group)
                    if (c.locked) put("locked", true)
                })
            }
            return root.toString()
        }

        @Throws(JSONException::class)
        fun parseJson(raw: String?): Map<String, Customization> {
            val out = HashMap<String, Customization>()
            if (raw.isNullOrBlank()) return out
            val root = JSONObject(raw)
            val keys = root.keys()
            while (keys.hasNext()) {
                val pkg = keys.next()
                val obj = root.optJSONObject(pkg) ?: continue
                val c = Customization().apply {
                    label = if (obj.has("label") && !obj.isNull("label")) obj.optString("label").takeUnless { it.isEmpty() || it == "null" } else null
                    imagePath = if (obj.has("imagePath") && !obj.isNull("imagePath")) obj.optString("imagePath").takeUnless { it.isEmpty() || it == "null" } else null
                    customAccent = obj.optInt("customAccent", 0)
                    hidden = obj.optBoolean("hidden", false)
                    group = if (obj.has("group") && !obj.isNull("group")) obj.optString("group").takeUnless { it.isEmpty() || it == "null" } else null
                    locked = obj.optBoolean("locked", false)
                }
                if (!c.isEmpty()) out[pkg] = c
            }
            return out
        }
    }
}
