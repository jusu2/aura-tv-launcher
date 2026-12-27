@file:JvmName("WallpaperPlayback")

package com.gathin.tvhome.wallpaper

import com.gathin.tvhome.AuraLog
import com.gathin.tvhome.LatestTaskExecutor
import com.gathin.tvhome.core.DesktopBridge
import com.gathin.tvhome.glass.UiFont
import com.gathin.tvhome.Config
import com.gathin.tvhome.glass.DesktopToneEngine
import com.gathin.tvhome.glass.GlassSurface
import com.gathin.tvhome.glass.applyTextShadow
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.MotionTransitions
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.PorterDuff
import android.graphics.drawable.BitmapDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.LauncherPrefs
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import kotlin.math.roundToInt

/** Video wallpaper SurfaceView; all MediaPlayer lifecycle calls run serially on one HandlerThread. */
class VideoWallpaperSurface(context: Context) : SurfaceView(context), SurfaceHolder.Callback,
    MediaPlayer.OnPreparedListener, MediaPlayer.OnCompletionListener, MediaPlayer.OnErrorListener,
    MediaPlayer.OnInfoListener, MediaPlayer.OnSeekCompleteListener {

    fun interface OnFrameRenderedListener { fun onFirstFrameRendered() }
    fun interface OnVideoCompletedListener { fun onVideoCompleted() }

    private val main = AppExecutors.main()
    private val playerThread = HandlerThread("video-wallpaper").apply { start() }
    private val worker = Handler(playerThread.looper)
    private val preparation = VideoPrepareState()
    private val resumePoint = VideoResumePoint()
    private var player: MediaPlayer? = null
    private var playerSource: String? = null
    private var playerRequest = 0
    private var playerPrepared = false
    private var playerSeeking = false
    private var seekOnPrepare = 0L
    @Volatile private var renderedFirstFrame = false
    @Volatile private var looping = false
    @Volatile private var currentSource: String? = null
    @Volatile private var surfaceAvailable = false
    @Volatile private var resumed = false
    @Volatile private var destroyed = false
    @Volatile private var frameListener: OnFrameRenderedListener? = null
    @Volatile private var completionListener: OnVideoCompletedListener? = null
    @Volatile private var errorListener: Runnable? = null
    @Volatile private var suspendedListener: Runnable? = null

    private val finishResumeSeek = Runnable {
        val p = player; if (playerSeeking && p != null) onSeekComplete(p)
    }

    init {
        holder.addCallback(this)
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setLoopingEnabled(enabled: Boolean) {
        if (looping == enabled) return
        looping = enabled
        if (!destroyed) worker.post { if (!destroyed) runCatching { player?.isLooping = enabled } }
    }

    fun setOnFrameRenderedListener(l: OnFrameRenderedListener?) { frameListener = l }
    fun setOnVideoCompletedListener(l: OnVideoCompletedListener?) { completionListener = l }
    fun setOnPlaybackErrorListener(l: Runnable?) { errorListener = l }
    internal fun setOnPlaybackSuspendedListener(l: Runnable?) { suspendedListener = l }
    internal fun hasSource(source: String?) = source != null && source == currentSource

    fun setVideoUri(uriOrPath: String?) {
        if (destroyed) return
        val source = uriOrPath?.trim().orEmpty()
        if (source.isEmpty()) { stop(); return }
        if (source == currentSource) { resume(); return }
        currentSource = source; resumed = true; preparePlayer(source, false)
    }

    private fun preparePlayer(source: String, restoring: Boolean) {
        if (destroyed) return
        val req = preparation.begin()
        worker.removeCallbacksAndMessages(null)
        worker.post {
            if (destroyed || !preparation.current(req)) return@post
            releasePlayer()
            seekOnPrepare = if (restoring) resumePoint.take(source) else 0L
            if (!restoring) resumePoint.clear()
            try {
                val next = MediaPlayer().apply {
                    player = this; playerSource = source; playerRequest = req
                    setOnPreparedListener(this@VideoWallpaperSurface)
                    setOnCompletionListener(this@VideoWallpaperSurface)
                    setOnErrorListener(this@VideoWallpaperSurface)
                    setOnInfoListener(this@VideoWallpaperSurface)
                    setOnSeekCompleteListener(this@VideoWallpaperSurface)
                    setVolume(0f, 0f)
                    isLooping = looping || completionListener == null
                    when {
                        source.startsWith("http://") || source.startsWith("https://") -> setDataSource(source)
                        source.startsWith("content://") -> setDataSource(context.applicationContext, Uri.parse(source))
                        else -> {
                            val path = (if (source.startsWith("file://")) Uri.parse(source).path else source) ?: throw IOException("Invalid video path")
                            val f = File(path).takeIf { it.isFile && it.canRead() } ?: throw IOException("Unreadable video: $source")
                            FileInputStream(f).use { setDataSource(it.fd) }
                        }
                    }
                }
                if (destroyed || !preparation.finish(req)) { releasePlayer(); return@post }
                if (surfaceAvailable && holder.surface.isValid) next.setDisplay(holder)
                next.prepareAsync()
            } catch (e: Exception) {
                releasePlayer()
                if (preparation.finish(req) || preparation.current(req)) reportError(req, e)
            }
        }
    }

    override fun onPrepared(mp: MediaPlayer) {
        val req = playerRequest
        if (mp !== player || destroyed || !preparation.current(req)) return
        playerPrepared = true
        runCatching { mp.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING) }
        if (seekOnPrepare > 0) {
            try { playerSeeking = true; mp.seekTo(seekOnPrepare, MediaPlayer.SEEK_CLOSEST); worker.postDelayed(finishResumeSeek, 2000L); return }
            catch (_: RuntimeException) { playerSeeking = false; seekOnPrepare = 0 }
        }
        startPrepared(mp, req)
    }

    override fun onSeekComplete(mp: MediaPlayer) {
        if (mp !== player || destroyed || !preparation.current(playerRequest)) return
        worker.removeCallbacks(finishResumeSeek); playerSeeking = false; seekOnPrepare = 0
        startPrepared(mp, playerRequest)
    }

    private fun startPrepared(mp: MediaPlayer, req: Int) {
        try {
            if (surfaceAvailable && holder.surface.isValid) { mp.setDisplay(holder); if (resumed) mp.start() }
        } catch (e: RuntimeException) { playbackError(mp, req, e) }
    }

    override fun onInfo(mp: MediaPlayer, what: Int, extra: Int): Boolean {
        if (mp !== player || destroyed || !preparation.current(playerRequest)) return false
        if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
            renderedFirstFrame = true
            val req = playerRequest
            main.post { notifyFrame(req) }
            return true
        }
        return false
    }

    private fun notifyFrame(req: Int) {
        if (!destroyed && resumed && surfaceAvailable && preparation.current(req)) frameListener?.onFirstFrameRendered()
    }

    override fun onCompletion(mp: MediaPlayer) {
        val req = playerRequest
        if (mp !== player || destroyed || !resumed || !preparation.current(req)) return
        if (completionListener != null) {
            main.post { if (!destroyed && resumed && preparation.current(req)) completionListener?.onVideoCompleted() }
        } else {
            try { mp.seekTo(0); mp.start() } catch (e: RuntimeException) { playbackError(mp, req, e) }
        }
    }

    override fun onError(mp: MediaPlayer, what: Int, extra: Int): Boolean {
        if (mp === player && !destroyed && preparation.current(playerRequest)) {
            playbackError(mp, playerRequest, IOException("MediaPlayer error $what/$extra"))
        }
        return true
    }

    private fun playbackError(mp: MediaPlayer, req: Int, e: Exception) { if (mp === player) releasePlayer(); reportError(req, e) }

    private fun reportError(req: Int, e: Exception) {
        AuraLog.e(TAG, "Video playback failed", e)
        main.post { if (!destroyed && resumed && preparation.current(req)) errorListener?.run() }
    }

    fun pause() {
        resumed = false
        worker.post { player?.takeIf { playerPrepared }?.let { runCatching { if (it.isPlaying) it.pause() } } }
    }

    fun resume() {
        if (destroyed) return
        resumed = true
        worker.post {
            if (destroyed || !resumed) return@post
            val p = player
            if (p != null && playerPrepared && !playerSeeking && surfaceAvailable && holder.surface.isValid) {
                try {
                    if (!p.isPlaying) p.start()
                    if (renderedFirstFrame) { val req = playerRequest; main.post { notifyFrame(req) } }
                } catch (e: RuntimeException) { playbackError(p, playerRequest, e) }
            } else if (p == null && !preparation.pending() && currentSource != null) {
                val src = currentSource!!
                main.post { if (!destroyed && resumed && src == currentSource && !preparation.pending()) preparePlayer(src, true) }
            }
        }
    }

    internal fun suspendPlayback() {
        if (destroyed || resumed) return
        worker.post {
            val p = player
            if (destroyed || resumed || p == null || !preparation.current(playerRequest)) return@post
            val pos = if (playerPrepared && !playerSeeking) runCatching { p.currentPosition.toLong() }.getOrDefault(0L) else seekOnPrepare
            if (resumed || !preparation.cancelIfCurrent(playerRequest)) return@post
            val nextReq = playerRequest + 1
            resumePoint.remember(playerSource, pos)
            releasePlayer()
            main.post { if (!destroyed && preparation.current(nextReq)) suspendedListener?.run() }
        }
    }

    fun stop() {
        resumed = false; currentSource = null; preparation.cancel()
        worker.removeCallbacksAndMessages(null); worker.post(::releasePlayer); visibility = GONE
    }

    private fun releasePlayer() {
        worker.removeCallbacks(finishResumeSeek)
        val prev = player; player = null; playerSource = null; playerPrepared = false
        playerSeeking = false; renderedFirstFrame = false; seekOnPrepare = 0L
        prev?.let { runCatching { it.release() } }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceAvailable = true
        worker.post {
            val p = player ?: return@post
            if (!surfaceAvailable || !holder.surface.isValid) return@post
            try {
                p.setDisplay(holder)
                if (playerPrepared && !playerSeeking && resumed) {
                    if (!p.isPlaying) p.start()
                    if (renderedFirstFrame) { val req = playerRequest; main.post { notifyFrame(req) } }
                }
            } catch (e: RuntimeException) { playbackError(p, playerRequest, e) }
        }
    }

    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceAvailable = false
        worker.post { if (!surfaceAvailable) runCatching { player?.setDisplay(null) } }
    }

    fun destroy() {
        frameListener = null; completionListener = null; errorListener = null; suspendedListener = null
        stop(); destroyed = true; playerThread.quitSafely()
    }

    companion object { private const val TAG = "VideoWallpaper" }
}

/**
 * Universal Dynamic Wallpaper Player: two-stage zero-copy 4K HARDWARE decode, GPU ColorFilter dim,
 * live preview behind the floating Settings drawer, and memory-pressure lifecycle management.
 */
internal class WallpaperPlayer(
    private val context: Context,
    private val root: FrameLayout,
    config: Config,
    retained: Retained?
) {
    fun interface BackdropListener { fun onBackdrop(bitmap: Bitmap?) }
    fun interface SurfaceStateListener { fun onSurfaceMediaChanged(activeMedia: Boolean) }
    fun interface WallpaperToneListener { fun onWallpaperTone(tone: com.gathin.tvhome.glass.WallpaperTone) }
    class Retained(val image: Bitmap?, val backdrop: Bitmap?, val tone: com.gathin.tvhome.glass.WallpaperTone)
    private class DecodedImage(val bitmap: Bitmap, val tone: com.gathin.tvhome.glass.WallpaperTone, val backdrop: Bitmap?)

    private val backgroundColor = config.backgroundColor
    private val bitmapConfig = if (config.wallpaperTrueColor) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
    private val showCaptions = config.wallpaperCaptions
    private val clockWallpaper = config.clockWallpaper
    private val preferences = LauncherPrefs.wallpaperRotation(context)
    private val decoder = LatestTaskExecutor.on(AppExecutors.wallpaper())
    private val videoColors = LatestTaskExecutor.on(AppExecutors.wallpaper())
    private val mainHandler = AppExecutors.main()
    private val width = context.resources.displayMetrics.widthPixels
    private val height = context.resources.displayMetrics.heightPixels

    private var frostedSurfaces = config.wallpaperEnabled
    private var dimPercent = config.wallpaperDim.coerceIn(0, 100)
    private var dimColor = if (dimPercent > 0) (dimPercent * 255 / 100) shl 24 else 0
    private var dockBackdrop = if (retained != null && frostedSurfaces) retained.backdrop else null
    private var lastTone = if (retained != null && config.wallpaperEnabled) retained.tone else com.gathin.tvhome.glass.WallpaperTone.NEUTRAL_DARK
    private var current: Bitmap? = null
    private var outgoingBitmap: Bitmap? = null
    private var videoSurface: VideoWallpaperSurface? = null
    private var engine: UniversalWallpaperEngine
    private var active = false
    @Volatile private var closed = false
    private var retainedForRecreation = false
    private var restoreNeeded = false
    private var currentMediaVideo = false
    @Volatile private var mediaGeneration = 0
    private var videoFrameVisible = false
    private var colorCopyPending = false
    private var copiedColorGeneration = -1
    private var restoreAllowed = true
    private var desiredVideoSource: String? = null
    private var currentMediaTitle: String? = null
    private var pendingPlayback: Runnable? = null
    private val session = WallpaperSessionTracker()
    private var switchWatchdog: Runnable? = null
    private var toneListener: WallpaperToneListener? = null
    private var backdropListener: BackdropListener? = null
    private var surfaceStateListener: SurfaceStateListener? = null
    private var lastReportedMediaActive: Boolean? = null
    private var pendingRecycleTask: Runnable? = null
    private var pendingRecycleBitmap: Bitmap? = null
    private var pendingBackdropTask: Runnable? = null
    private var pendingBackdropBitmap: Bitmap? = null

    private val outgoingImage = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
    }
    private val image = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val caption = makeCaption(context, root)
    private val wallpaperReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { if (!closed) rotateNextNow(userInitiated = false) }
    }

    init {
        GlassSurface.updateBackdrop(dockBackdrop)
        applyImageDimFilter()
        val retainedImg = retained?.image
        if (retainedImg != null && !retainedImg.isRecycled) {
            if (config.wallpaperEnabled) { ensureImageView(); show(retainedImg) } else retainedImg.recycle()
        }
        engine = createEngine(config)
        val filter = IntentFilter(UniversalWallpaperEngine.ACTION_WALLPAPER_ROTATED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) context.registerReceiver(wallpaperReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerLegacyReceiver(context, filter)
        root.setBackgroundColor(backgroundColor)
        notifyMediaActive(retainedImg != null && !retainedImg.isRecycled && config.wallpaperEnabled)
        if (config.wallpaperEnabled && config.wallpaperSource != UniversalWallpaperEngine.SOURCE_NONE) {
            if (current == null && config.wallpaperSource != UniversalWallpaperEngine.SOURCE_CAROUSEL) restoreLastImage()
            rotateNextNow(userInitiated = false)
        } else {
            clearWallpaper()
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerLegacyReceiver(c: Context, f: IntentFilter) {
        c.registerReceiver(wallpaperReceiver, f, "${c.packageName}.permission.INTERNAL", null)
    }

    fun setBackdropListener(l: BackdropListener?) { backdropListener = l; l?.onBackdrop(dockBackdrop) }
    fun setSurfaceStateListener(l: SurfaceStateListener?) { surfaceStateListener = l; lastReportedMediaActive?.let { l?.onSurfaceMediaChanged(it) } }
    fun setToneListener(l: WallpaperToneListener?) {
        toneListener = l
        applyCaptionTone(lastTone)
        if (lastTone.accent != 0 || lastTone.topLuminance > 0f) l?.onWallpaperTone(lastTone)
    }
    internal fun currentTone(): com.gathin.tvhome.glass.WallpaperTone = lastTone

    private fun isPlaybackVisible(): Boolean = !closed && (active || DesktopBridge.isOverlayOpen())

    fun rotateNextNow(userInitiated: Boolean = false) {
        if (closed) return
        val source = engine.getCurrentSource()
        if (source == UniversalWallpaperEngine.SOURCE_NONE) {
            clearWallpaper()
            return
        }
        val switching = session.beginSwitch(source, userInitiated)
        DesktopBridge.publishWallpaperState(switching)
        armSwitchWatchdog(switching.requestId, SWITCH_WATCHDOG_MS)
        engine.rotateNext()
    }

    private fun armSwitchWatchdog(reqId: Int, delayMs: Long) {
        cancelSwitchWatchdog()
        val task = Runnable {
            if (closed || !session.isPending(reqId)) return@Runnable
            if (session.tryBeginFallback(reqId)) {
                AuraLog.w(TAG, "Wallpaper switch #$reqId timed out after ${delayMs}ms; falling back")
                if (currentMediaVideo && !videoFrameVisible) {
                    currentMediaVideo = false; desiredVideoSource = null
                    videoSurface?.stop()
                }
                armSwitchWatchdog(reqId, FALLBACK_WATCHDOG_MS)
                engine.fallbackFromVideoError()
            } else {
                completeSwitchFailed(WallpaperState.Failed.Reason.TIMEOUT)
            }
        }
        switchWatchdog = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun cancelSwitchWatchdog() {
        switchWatchdog?.let { mainHandler.removeCallbacks(it); switchWatchdog = null }
    }

    private fun completeSwitchReady(title: String?, isVideo: Boolean) {
        cancelSwitchWatchdog()
        val reqId = session.currentRequestId()
        val source = engine.getCurrentSource()
        val ready = session.markReady(reqId, source, title, isVideo)
            ?: WallpaperState.Ready(reqId, source, title, isVideo)
        DesktopBridge.publishWallpaperState(ready)
    }

    private fun completeSwitchFailed(reason: WallpaperState.Failed.Reason) {
        cancelSwitchWatchdog()
        val reqId = session.currentRequestId()
        val source = engine.getCurrentSource()
        session.markFailed(reqId, source, reason)?.let(DesktopBridge::publishWallpaperState)
    }

    fun onOverlayStateChanged(open: Boolean) {
        if (closed) return
        if (open) {
            val p = pendingPlayback
            if (p != null) { pendingPlayback = null; p.run() }
            if (videoSurface?.visibility == View.VISIBLE) videoSurface?.resume()
        } else if (!active) {
            videoSurface?.pause()
        }
    }

    fun reloadConfig(config: Config, forceRotate: Boolean) {
        if (closed) return
        frostedSurfaces = config.wallpaperEnabled
        dimPercent = config.wallpaperDim.coerceIn(0, 100)
        dimColor = if (dimPercent > 0) (dimPercent * 255 / 100) shl 24 else 0
        applyImageDimFilter()
        val prev = engine
        engine = createEngine(config)
        prev.close()
        videoSurface?.setLoopingEnabled(engine.getRotationIntervalMinutes() > 0)
        if (!config.wallpaperEnabled || config.wallpaperSource == UniversalWallpaperEngine.SOURCE_NONE) clearWallpaper()
        else if (forceRotate) rotateNextNow(userInitiated = true)
    }

    private fun createEngine(cfg: Config) = UniversalWallpaperEngine(context, cfg).apply {
        setListener(object : UniversalWallpaperEngine.WallpaperListener {
            override fun onPlayVideo(uriOrPath: String, title: String?) = dispatchVideo(uriOrPath, title)
            override fun onPlayImage(file: File, title: String?) = dispatch(true) { playImage(file, title); showTitle(title) }
            override fun onClearWallpaper() = dispatch(true) { clearWallpaper() }
        })
    }

    private fun dispatchVideo(uriOrPath: String, title: String?) {
        val run = Runnable {
            if (closed) return@Runnable
            if (isPlaybackVisible()) {
                pendingPlayback = null; playVideo(uriOrPath, title); showTitle(title)
            } else {
                cancelSwitchWatchdog()
                pendingPlayback = Runnable { playVideo(uriOrPath, title); showTitle(title) }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else mainHandler.post(run)
    }

    private fun dispatch(allowLiveOverlay: Boolean, action: () -> Unit) {
        val run = Runnable {
            if (closed) return@Runnable
            if (active || (allowLiveOverlay && DesktopBridge.isOverlayOpen())) { pendingPlayback = null; action() }
            else { cancelSwitchWatchdog(); pendingPlayback = Runnable { action() } }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else mainHandler.post(run)
    }

    private fun applyImageDimFilter() {
        if (dimColor != 0) {
            image.setColorFilter(dimColor, PorterDuff.Mode.SRC_OVER)
            outgoingImage.setColorFilter(dimColor, PorterDuff.Mode.SRC_OVER)
        } else {
            image.clearColorFilter()
            outgoingImage.clearColorFilter()
        }
    }

    private fun notifyMediaActive(mediaActive: Boolean) {
        if (lastReportedMediaActive == mediaActive) return
        lastReportedMediaActive = mediaActive
        surfaceStateListener?.onSurfaceMediaChanged(mediaActive)
    }

    private fun publishBackdrop(bitmap: Bitmap?) {
        val old = dockBackdrop
        dockBackdrop = bitmap; GlassSurface.updateBackdrop(bitmap); backdropListener?.onBackdrop(bitmap)
        DesktopBridge.notifyBackdropChanged()
        if (old != null && old !== bitmap) scheduleBackdropRecycle(old)
    }

    fun playVideo(uriOrPath: String?, title: String? = null) {
        val source = uriOrPath?.trim().orEmpty()
        if (source.isEmpty()) {
            completeSwitchFailed(WallpaperState.Failed.Reason.UNAVAILABLE)
            return
        }
        currentMediaTitle = title
        val existing = videoSurface
        val shouldLoop = engine.getRotationIntervalMinutes() > 0
        if (currentMediaVideo && existing != null && existing.hasSource(source)) {
            if (source != desiredVideoSource) { mediaGeneration++; pendingPlayback = null; videoColors.cancelPending() }
            desiredVideoSource = source; existing.visibility = View.VISIBLE
            existing.setLoopingEnabled(shouldLoop)
            if (videoFrameVisible) { notifyMediaActive(true); hideTransitionImage(false, mediaGeneration) }
            if (isPlaybackVisible()) existing.resume()
            completeSwitchReady(title, isVideo = true)
            return
        }
        if (!currentMediaVideo && existing != null && existing.hasSource(source)) existing.stop()
        restoreAllowed = true; currentMediaVideo = true; desiredVideoSource = source; videoFrameVisible = false
        val req = ++mediaGeneration
        recordShown(uriOrPath!!)
        val surface = existing ?: VideoWallpaperSurface(context).also { s ->
            s.setOnPlaybackSuspendedListener {
                videoFrameVisible = false
                if (current == null || current!!.isRecycled) notifyMediaActive(false)
                showVideoFallback(mediaGeneration)
            }
            s.setOnFrameRenderedListener {
                videoFrameVisible = true; notifyMediaActive(true); s.postOnAnimation(::captureRemoteColors)
                if (currentMediaVideo && image.visibility == View.VISIBLE) hideTransitionImage(image.alpha > 0f, mediaGeneration)
                completeSwitchReady(currentMediaTitle, isVideo = true)
            }
            s.setOnVideoCompletedListener {
                if (isPlaybackVisible()) {
                    if (engine.getRotationIntervalMinutes() == 0) rotateNextNow(userInitiated = false) else s.resume()
                }
            }
            s.setOnPlaybackErrorListener {
                if (isPlaybackVisible() && currentMediaVideo) {
                    currentMediaVideo = false; desiredVideoSource = null; videoFrameVisible = false; s.stop()
                    val bmp = current
                    if (bmp != null && !bmp.isRecycled) {
                        notifyMediaActive(true); ensureImageView(); image.animate().setListener(null); image.animate().cancel()
                        image.setImageBitmap(bmp); image.alpha = 1f; image.visibility = View.VISIBLE; updateBackdropCoverage()
                    } else notifyMediaActive(false)
                    val switchReq = session.currentRequestId()
                    if (session.tryBeginFallback(switchReq)) {
                        armSwitchWatchdog(switchReq, FALLBACK_WATCHDOG_MS)
                        engine.fallbackFromVideoError()
                    } else {
                        completeSwitchFailed(WallpaperState.Failed.Reason.VIDEO_ERROR)
                    }
                }
            }
            videoSurface = s
            root.addView(s, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        surface.setLoopingEnabled(shouldLoop)
        surface.visibility = View.VISIBLE
        updateBackdropCoverage()
        if (!closed && currentMediaVideo && req == mediaGeneration) {
            if (isPlaybackVisible()) surface.setVideoUri(source)
            else pendingPlayback = Runnable { if (!closed && currentMediaVideo && req == mediaGeneration) surface.setVideoUri(source) }
        }
        if (isRemoteVideo(source)) return
        videoColors.executeLatest {
            if (closed || req != mediaGeneration) return@executeLatest
            val fw = if (clockWallpaper) width else 640; val fh = if (clockWallpaper) height else 360
            val frame = MediaDecoder.extractVideoFrame(context, source, fw, fh, fallbackZeroUs = true)
            if (frame != null) {
                if (closed || req != mediaGeneration) frame.recycle()
                else publishVideoColors(frame, req, clockWallpaper && !source.startsWith("/") && !source.startsWith("file://"))
            }
        }
    }

    private fun captureRemoteColors() {
        val surface = videoSurface ?: return
        if (!isPlaybackVisible() || !currentMediaVideo || !videoFrameVisible || !isRemoteVideo(desiredVideoSource) ||
            colorCopyPending || copiedColorGeneration == mediaGeneration) return
        val req = mediaGeneration
        val frame = try { Bitmap.createBitmap(if (clockWallpaper) width else 640, if (clockWallpaper) height else 360, Bitmap.Config.ARGB_8888) }
        catch (_: OutOfMemoryError) { return }
        colorCopyPending = true; copiedColorGeneration = req
        try {
            PixelCopy.request(surface, frame, { res ->
                colorCopyPending = false
                if (closed || req != mediaGeneration || !currentMediaVideo) { frame.recycle(); captureRemoteColors(); return@request }
                if (res != PixelCopy.SUCCESS) { frame.recycle(); return@request }
                videoColors.executeLatest { publishVideoColors(frame, req, clockWallpaper) }
            }, mainHandler)
        } catch (_: IllegalArgumentException) { colorCopyPending = false; frame.recycle() }
    }

    private fun publishVideoColors(frame: Bitmap, req: Int, saveClock: Boolean) {
        try {
            if (closed || req != mediaGeneration) return
            val tone = com.gathin.tvhome.glass.ColorEngine.analyzeWallpaperTone(frame, dimPercent)
            val frost = if (frostedSurfaces) DockBackdrop.create(frame, width, height) else null
            val saved = if (saveClock) saveClockFrame(frame) else null
            mainHandler.post {
                if (closed || req != mediaGeneration) { saved?.delete(); return@post }
                saved?.let { recordShown(it.absolutePath) }
                publishBackdrop(frost); publishTone(tone)
            }
        } catch (t: Throwable) { Log.w(TAG, "Video colour processing failed", t) }
        finally { frame.recycle() }
    }

    fun playImage(file: File?, title: String? = null) {
        if (file == null) {
            completeSwitchFailed(WallpaperState.Failed.Reason.UNAVAILABLE)
            return
        }
        currentMediaTitle = title
        restoreAllowed = true; currentMediaVideo = false; videoFrameVisible = false; desiredVideoSource = null
        val req = ++mediaGeneration
        videoColors.cancelPending(); ensureImageView()
        image.animate().setListener(null); image.animate().cancel()
        decoder.executeLatest {
            if (closed || req != mediaGeneration) return@executeLatest
            val decoded = decode(file, true)
            mainHandler.post {
                if (closed || req != mediaGeneration) { decoded?.bitmap?.recycle(); return@post }
                if (decoded == null) {
                    val switchReq = session.currentRequestId()
                    if (session.tryBeginFallback(switchReq)) {
                        armSwitchWatchdog(switchReq, FALLBACK_WATCHDOG_MS)
                        engine.fallbackFromVideoError()
                    } else {
                        completeSwitchFailed(WallpaperState.Failed.Reason.DECODE_ERROR)
                    }
                    return@post
                }
                crossfadeToBitmap(decoded.bitmap, req, animate = isPlaybackVisible())
                publishBackdrop(decoded.backdrop)
                recordShown(file.absolutePath)
                preferences.edit().putString(WallpaperPrefs.KEY_LAST_IMAGE, file.absolutePath).apply()
                publishTone(decoded.tone)
                videoSurface?.let { it.stop(); it.visibility = View.GONE }
                completeSwitchReady(title, isVideo = false)
            }
        }
    }

    private fun clearOutgoing(recycle: Boolean) {
        val stale = outgoingBitmap
        outgoingBitmap = null
        outgoingImage.setImageDrawable(null)
        outgoingImage.visibility = View.GONE
        if (recycle && stale != null && stale !== current && !stale.isRecycled) scheduleRecycle(stale)
    }

    private fun crossfadeToBitmap(nextBitmap: Bitmap, req: Int, animate: Boolean) {
        val prev = current
        image.animate().setListener(null); image.animate().cancel()
        if (animate && prev != null && !prev.isRecycled && prev !== nextBitmap && image.visibility == View.VISIBLE && image.alpha >= 0.9f) {
            clearOutgoing(recycle = true)
            outgoingBitmap = prev
            outgoingImage.setImageBitmap(prev)
            outgoingImage.alpha = 1f
            outgoingImage.visibility = View.VISIBLE
            current = nextBitmap
            image.setImageBitmap(nextBitmap)
            image.visibility = View.VISIBLE
            image.alpha = 0f
            notifyMediaActive(true)
            updateBackdropCoverage()
            MotionTransitions.fadeTo(image, 1f, Motion.WALLPAPER_CROSSFADE_MS, animate = true) {
                if (closed || req != mediaGeneration) return@fadeTo
                image.alpha = 1f
                clearOutgoing(recycle = true)
                updateBackdropCoverage()
            }
        } else {
            clearOutgoing(recycle = true)
            val fadeIn = image.visibility != View.VISIBLE || image.alpha < 0.05f
            image.visibility = View.VISIBLE
            show(nextBitmap)
            notifyMediaActive(true)
            if (fadeIn && animate) {
                image.alpha = 0f; updateBackdropCoverage()
                MotionTransitions.fadeTo(image, 1f, Motion.WALLPAPER_FADE_IN_MS, animate = true) {
                    if (!closed && req == mediaGeneration) { image.alpha = 1f; updateBackdropCoverage() }
                }
            } else {
                image.alpha = 1f; updateBackdropCoverage()
            }
        }
    }

    fun clearWallpaper() {
        mediaGeneration++; restoreAllowed = false; decoder.cancelPending(); videoColors.cancelPending()
        currentMediaVideo = false; videoFrameVisible = false; desiredVideoSource = null; currentMediaTitle = null
        recordShown(""); publishBackdrop(null); publishTone(com.gathin.tvhome.glass.WallpaperTone.NEUTRAL_DARK)
        videoSurface?.let { it.stop(); it.visibility = View.GONE }
        clearOutgoing(recycle = false)
        hideTransitionImage(false, mediaGeneration); cancelPendingRecycle(true); cancelPendingBackdropRecycle(true)
        current?.takeUnless { it.isRecycled }?.recycle(); current = null
        caption.animate().cancel(); caption.text = ""; caption.alpha = 0f
        updateBackdropCoverage(); notifyMediaActive(false)
        val reqId = session.currentRequestId()
        if (session.isPending(reqId) && engine.getCurrentSource() != UniversalWallpaperEngine.SOURCE_NONE) {
            completeSwitchFailed(WallpaperState.Failed.Reason.CLEARED)
        } else {
            cancelSwitchWatchdog()
            DesktopBridge.publishWallpaperState(session.resetToIdle())
        }
    }

    fun showTitle(title: String?) {
        caption.animate().cancel()
        if (!showCaptions || title.isNullOrEmpty()) { caption.alpha = 0f; return }
        caption.text = title; caption.contentDescription = title; caption.alpha = 1f
    }

    private fun ensureImageView() {
        val baseIdx = if (videoSurface?.parent === root) 1 else 0
        if (outgoingImage.parent == null) {
            root.addView(outgoingImage, baseIdx, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        if (image.parent == null) {
            root.addView(image, baseIdx + 1, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    private fun restoreLastImage() {
        val path = preferences.getString(WallpaperPrefs.KEY_LAST_IMAGE, "").orEmpty()
        if (path.isEmpty()) return
        val req = mediaGeneration
        decoder.execute {
            val decoded = decode(File(path), true) ?: return@execute
            mainHandler.post {
                if (closed || !restoreAllowed || current != null || videoFrameVisible || currentMediaVideo || req != mediaGeneration) {
                    decoded.bitmap.recycle(); decoded.backdrop?.takeUnless { it.isRecycled }?.recycle(); return@post
                }
                ensureImageView(); image.animate().setListener(null); image.animate().cancel()
                image.alpha = 1f; image.visibility = View.VISIBLE; show(decoded.bitmap)
                notifyMediaActive(true); publishBackdrop(decoded.backdrop)
                publishTone(decoded.tone)
            }
        }
    }

    private fun publishTone(tone: com.gathin.tvhome.glass.WallpaperTone) {
        lastTone = tone
        applyCaptionTone(tone)
        toneListener?.onWallpaperTone(tone)
    }

    private fun applyCaptionTone(tone: com.gathin.tvhome.glass.WallpaperTone) {
        val tokens = DesktopToneEngine.resolveCaption(tone)
        caption.setTextColor(tokens.color)
        caption.applyTextShadow(tokens.shadow, context.resources.displayMetrics.density)
    }

    private fun showVideoFallback(req: Int) {
        val bmp = current
        if (closed || !currentMediaVideo || req != mediaGeneration || bmp == null || bmp.isRecycled) return
        ensureImageView(); image.animate().setListener(null); image.animate().cancel()
        image.setImageBitmap(bmp); image.alpha = 1f; image.visibility = View.VISIBLE; updateBackdropCoverage()
    }

    private fun hideTransitionImage(animate: Boolean, gen: Int) {
        image.animate().setListener(null); image.animate().cancel()
        val finishHide = {
            image.alpha = 0f; image.visibility = View.GONE; image.setImageDrawable(null)
            // Release the 8.3 MB static wallpaper once video playback owns the screen.
            val stale = current
            if (currentMediaVideo && stale != null) { current = null; scheduleRecycle(stale) }
            updateBackdropCoverage()
        }
        if (!animate || !isPlaybackVisible()) { finishHide(); return }
        MotionTransitions.fadeTo(image, 0f, Motion.WALLPAPER_FADE_OUT_MS, animate = true) {
            if (!closed && gen == mediaGeneration && currentMediaVideo) finishHide()
        }
    }

    fun retainImageForRecreation(): Retained {
        retainedForRecreation = true
        image.animate().setListener(null); image.animate().cancel(); image.setImageDrawable(null)
        val staleOut = outgoingBitmap; outgoingBitmap = null
        outgoingImage.setImageDrawable(null); outgoingImage.visibility = View.GONE
        if (staleOut != null && staleOut !== current && !staleOut.isRecycled) staleOut.recycle()
        cancelPendingRecycle(true); cancelPendingBackdropRecycle(true)
        return Retained(current, dockBackdrop, lastTone).also { current = null }
    }

    private fun recordShown(path: String) {
        val old = preferences.getString(WallpaperPrefs.KEY_IMAGE, "").orEmpty()
        preferences.edit().putString(WallpaperPrefs.KEY_IMAGE, path).putLong(WallpaperPrefs.KEY_CHANGED, System.currentTimeMillis()).apply()
        val prev = File(old)
        if (old != path && prev.parentFile == context.cacheDir && prev.name.startsWith("clock_frame_")) prev.delete()
    }

    private fun saveClockFrame(frame: Bitmap): File? {
        var file: File? = null; var scaled: Bitmap? = null
        return try {
            val target = if (frame.width > 1920 || frame.height > 1080) {
                val r = minOf(1920f / frame.width, 1080f / frame.height)
                Bitmap.createScaledBitmap(frame, maxOf(1, (frame.width * r).roundToInt()), maxOf(1, (frame.height * r).roundToInt()), true).also { scaled = it }
            } else frame
            file = File.createTempFile("clock_frame_", ".jpg", context.cacheDir)
            FileOutputStream(file).use { if (!target.compress(Bitmap.CompressFormat.JPEG, 88, it)) throw IOException("Encode failed") }
            file
        } catch (e: IOException) { file?.delete(); Log.w(TAG, "Could not save clock frame", e); null }
        finally { scaled?.takeIf { it !== frame && !it.isRecycled }?.recycle() }
    }

    fun start() {
        active = true
        val p = pendingPlayback
        if (p != null) { pendingPlayback = null; restoreNeeded = false; p.run() }
        else if (restoreNeeded) { restoreNeeded = false; engine.rotateNext() }
        if (videoSurface?.visibility == View.VISIBLE) videoSurface?.resume()
        update()
    }

    fun stop() { active = false; videoSurface?.pause() }
    fun update() { if (active && !closed) engine.onTick() }

    fun releaseHiddenVideo() {
        if (!active && !closed && currentMediaVideo) videoSurface?.suspendPlayback()
    }

    fun releaseForMemoryPressure() {
        mediaGeneration++; restoreNeeded = true; notifyMediaActive(false); publishBackdrop(null)
        videoSurface?.let { it.destroy(); root.removeView(it); videoSurface = null }
        image.animate().setListener(null); image.animate().cancel(); image.setImageDrawable(null); image.visibility = View.GONE
        val staleOut = outgoingBitmap; outgoingBitmap = null
        outgoingImage.setImageDrawable(null); outgoingImage.visibility = View.GONE
        if (staleOut != null && staleOut !== current && !staleOut.isRecycled) staleOut.recycle()
        cancelPendingRecycle(true); cancelPendingBackdropRecycle(true)
        current?.takeUnless { it.isRecycled }?.recycle(); current = null
        updateBackdropCoverage()
    }

    fun close() {
        active = false; closed = true; backdropListener = null; surfaceStateListener = null
        cancelSwitchWatchdog()
        val oldBackdrop = dockBackdrop; dockBackdrop = null
        if (!retainedForRecreation) {
            GlassSurface.updateBackdrop(null)
            oldBackdrop?.takeUnless { it.isRecycled }?.recycle()
        }
        pendingPlayback = null; mediaGeneration++
        image.animate().setListener(null); image.animate().cancel(); image.setImageDrawable(null)
        val staleOut = outgoingBitmap; outgoingBitmap = null
        outgoingImage.setImageDrawable(null); outgoingImage.visibility = View.GONE
        if (staleOut != null && staleOut !== current && !staleOut.isRecycled) staleOut.recycle()
        cancelPendingRecycle(true); cancelPendingBackdropRecycle(true)
        if (!retainedForRecreation) { current?.takeUnless { it.isRecycled }?.recycle(); current = null }
        mainHandler.removeCallbacksAndMessages(null)
        engine.close(); runCatching { context.unregisterReceiver(wallpaperReceiver) }
        decoder.shutdownNow(); videoColors.shutdownNow(); videoSurface?.destroy()
    }

    private fun show(bitmap: Bitmap) {
        val old = current; current = bitmap; image.setImageBitmap(bitmap); updateBackdropCoverage()
        if (old != null && old !== bitmap) scheduleRecycle(old)
    }

    private fun scheduleRecycle(bitmap: Bitmap) {
        cancelPendingRecycle(true); pendingRecycleBitmap = bitmap
        pendingRecycleTask = Runnable {
            val t = pendingRecycleBitmap; pendingRecycleBitmap = null; pendingRecycleTask = null
            if (t != null && t !== current && !t.isRecycled && !isImageHolding(t)) t.recycle()
        }.also { mainHandler.postDelayed(it, 180) }
    }

    private fun cancelPendingRecycle(now: Boolean) {
        pendingRecycleTask?.let { mainHandler.removeCallbacks(it); pendingRecycleTask = null }
        val p = pendingRecycleBitmap; pendingRecycleBitmap = null
        if (now && p != null && p !== current && !p.isRecycled && !isImageHolding(p)) p.recycle()
    }

    private fun scheduleBackdropRecycle(bitmap: Bitmap) {
        cancelPendingBackdropRecycle(true); pendingBackdropBitmap = bitmap
        pendingBackdropTask = Runnable {
            val t = pendingBackdropBitmap; pendingBackdropBitmap = null; pendingBackdropTask = null
            if (t != null && t !== dockBackdrop && !t.isRecycled) t.recycle()
        }.also { mainHandler.postDelayed(it, 200) }
    }

    private fun cancelPendingBackdropRecycle(now: Boolean) {
        pendingBackdropTask?.let { mainHandler.removeCallbacks(it); pendingBackdropTask = null }
        val p = pendingBackdropBitmap; pendingBackdropBitmap = null
        if (now && p != null && p !== dockBackdrop && !p.isRecycled) p.recycle()
    }

    private fun isImageHolding(t: Bitmap) =
        (image.drawable as? BitmapDrawable)?.bitmap === t || (outgoingImage.drawable as? BitmapDrawable)?.bitmap === t

    private fun updateBackdropCoverage() {
        val opaque = !currentMediaVideo && current?.let { !it.isRecycled && !it.hasAlpha() } == true &&
            image.visibility == View.VISIBLE && image.alpha >= 0.999f
        if (opaque) root.background = null else root.setBackgroundColor(backgroundColor)
    }

    /** Single-pass decode: reads flash storage ONCE and derives 128x72 tone/backdrop in ~1.5 ms RAM downscale. */
    private fun decode(file: File, extractPalette: Boolean): DecodedImage? = try {
        val bounds = MediaDecoder.decodeBounds(file)
        if (bounds == null) null
        else {
            val sample = WallpaperSize.sampleSize(bounds[0], bounds[1], width, height)
            if (!WallpaperSize.accepted(bounds[0] / sample, bounds[1] / sample)) null
            else {
                val decoded = MediaDecoder.decodeCoverImage(file, width, height, bitmapConfig, preferHardware = true, preBounds = bounds)
                if (decoded == null) null
                else {
                    var tone = com.gathin.tvhome.glass.WallpaperTone.NEUTRAL_DARK
                    var frost: Bitmap? = null
                    if (extractPalette || frostedSurfaces) {
                        val thumb = if (decoded.config != Bitmap.Config.HARDWARE) {
                            Bitmap.createScaledBitmap(decoded, 128, 72, true)
                        } else {
                            MediaDecoder.decodeTinyThumb(file, bounds[0], bounds[1])
                        }
                        if (thumb != null) {
                            try {
                                if (extractPalette) tone = com.gathin.tvhome.glass.ColorEngine.analyzeWallpaperTone(thumb, dimPercent)
                                if (frostedSurfaces) frost = DockBackdrop.create(thumb, width, height)
                            } finally {
                                if (thumb !== decoded) thumb.recycle()
                            }
                        }
                    }
                    DecodedImage(decoded, tone, frost)
                }
            }
        }
    } catch (e: Throwable) { AuraLog.e(TAG, "decode failed for ${file.path}", e); null }

    companion object {
        private const val TAG = "WallpaperPlayer"
        private const val SWITCH_WATCHDOG_MS = 5_000L
        private const val FALLBACK_WATCHDOG_MS = 3_500L
        private fun isRemoteVideo(src: String?) = src != null && (src.startsWith("https://") || src.startsWith("http://"))

        private fun makeCaption(ctx: Context, root: FrameLayout): TextView {
            val dp = ctx.resources.displayMetrics.density
            return TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); setTextColor(0xA6FFFFFF.toInt())
                setShadowLayer(5 * dp, 0f, dp, 0xCC000000.toInt())
                isSingleLine = true; ellipsize = TextUtils.TruncateAt.END; maxWidth = (420 * dp).roundToInt()
                isFocusable = false; alpha = 0f
                runCatching { typeface = UiFont.get(ctx) }
                root.addView(this, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                    bottomMargin = (14 * dp).roundToInt(); marginEnd = (56 * dp).roundToInt()
                })
            }
        }
    }
}
