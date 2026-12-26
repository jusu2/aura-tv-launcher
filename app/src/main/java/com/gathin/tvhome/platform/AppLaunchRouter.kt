package com.gathin.tvhome.platform

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.Config
import com.gathin.tvhome.LastOpened
import com.gathin.tvhome.LaunchActions
import com.gathin.tvhome.R
import com.gathin.tvhome.glass.GlassHud
import com.gathin.tvhome.library.AppCatalog
import com.gathin.tvhome.library.AppPinLock
import com.gathin.tvhome.motion.LaunchMotion

/**
 * Global Single-Source-of-Truth application & external-intent launch gateway.
 *
 * Unifies:
 * 1. Post-modal anti-bleed cooldown check (for desktop tiles)
 * 2. [AppPinLock] 4-arrow PIN enforcement (for all Activity-hosted launches)
 * 3. Configured [LaunchActions] per-package action override resolution
 * 4. Shared [LaunchMotion] zoom/fade transition options
 * 5. [LastOpened] timestamp recording across tiles, App Library, top bar, remote hotkeys, and deep links
 * 6. Unified [GlassHud] failure feedback
 */
internal object AppLaunchRouter {

    /** Resolves a package launch Intent, honoring configured [LaunchActions] when resolvable. */
    fun resolvePackageIntent(
        context: Context,
        pkg: String,
        explicitComponent: ComponentName? = null,
        isLeanback: Boolean = false,
        launchActions: Map<String, String>? = null
    ): Intent? {
        val pm = context.packageManager
        val base: Intent = if (explicitComponent != null) {
            Intent(Intent.ACTION_MAIN)
                .setComponent(explicitComponent)
                .apply {
                    if (isLeanback) addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                }
        } else {
            (pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg))
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ?: return null
        }
        val effectiveActions = launchActions ?: Config.cached(context)?.launchActions.orEmpty()
        return LaunchActions.select(pkg, effectiveActions, base) { targetPkg, action ->
            Intent(action)
                .setPackage(targetPkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .takeIf { pm.resolveActivity(it, 0) != null }
        }
    }

    /** Launches a package through the unified PIN -> LaunchActions -> LaunchMotion -> LastOpened pipeline. */
    fun openPackage(
        context: Context,
        pkg: String,
        label: String? = null,
        explicitComponent: ComponentName? = null,
        isLeanback: Boolean = false,
        anchor: View? = null,
        launchActions: Map<String, String>? = null,
        animations: Boolean = true,
        reducedMotion: Boolean = false,
        recordLastOpened: Boolean = true,
        enforcePinLock: Boolean = true,
        checkModalCooldown: Boolean = false,
        onBeforeLaunch: (() -> Unit)? = null,
        onPinCancelled: (() -> Unit)? = null
    ): Boolean {
        if (checkModalCooldown && AppAdapter.isInModalCooldown()) return false
        val displayName = label?.takeIf { it.isNotEmpty() } ?: AppCatalog.displayLabel(context, pkg)
        val targetIntent = resolvePackageIntent(context, pkg, explicitComponent, isLeanback, launchActions)
        if (targetIntent == null) {
            GlassHud.show(context, context.getString(R.string.cant_open, displayName))
            onPinCancelled?.invoke()
            return false
        }

        val execute = {
            onBeforeLaunch?.invoke()
            val opts: Bundle? = if (context is Activity) {
                if (anchor != null) LaunchMotion.options(anchor, context, animations, reducedMotion)
                else LaunchMotion.options(context, animations, reducedMotion)
            } else null
            try {
                if (opts != null) context.startActivity(targetIntent, opts) else context.startActivity(targetIntent)
                if (recordLastOpened) LastOpened.record(context, pkg)
            } catch (_: Exception) {
                GlassHud.show(context, context.getString(R.string.cant_open, displayName))
            }
        }

        val activity = context as? Activity
        if (enforcePinLock && activity != null) {
            AppPinLock.guardLaunch(activity, pkg, displayName, execute, onPinCancelled)
        } else {
            execute()
        }
        return true
    }

    /** Launches an arbitrary external/system Intent safely with unified [GlassHud] error reporting. */
    fun openIntent(
        context: Context,
        intent: Intent,
        unavailableRes: Int = R.string.not_available,
        options: Bundle? = null,
        addNewTask: Boolean = true,
        longError: Boolean = false
    ): Boolean {
        if (addNewTask) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            if (options != null) context.startActivity(intent, options) else context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            if (unavailableRes != 0) GlassHud.show(context, unavailableRes, longError)
            false
        } catch (_: SecurityException) {
            if (unavailableRes != 0) GlassHud.show(context, unavailableRes, longError)
            false
        }
    }
}
