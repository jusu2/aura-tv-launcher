package com.gathin.tvhome.home

import android.app.Activity
import android.view.KeyEvent
import android.view.View
import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.Config
import com.gathin.tvhome.DockSlots
import com.gathin.tvhome.Order
import com.gathin.tvhome.R
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.postIfAlive
import com.gathin.tvhome.glass.GlassHud

/** Owns tile reorder mode and dock-slot editing state machines with async Order persistence. */
internal class ReorderController(
    private val activity: Activity,
    private val adapter: AppAdapter,
    private val host: Host,
    cfg: Config,
    private val rtlAppGrid: Boolean
) {
    interface Host {
        fun focusedTilePosition(): Int
        fun currentFocus(): View?
        fun isGridFocused(): Boolean
        fun lastFocused(): Int
        fun focusTile(position: Int)
        fun refocusAfterLayout(position: Int)
        fun keepScroll(change: Runnable)
        fun dimOthers()
        fun onLibraryRequested()
        fun setReorderVisuals(active: Boolean)
    }

    private val columns = cfg.columns
    private val singleRow = cfg.singleRow
    private val dockApps = cfg.dockApps
    private val fillDockLeavesSlots = !cfg.fillDock

    private var reordering = false
    private var movingKey: String? = null
    private var orderAtStart: List<String>? = null
    private var dockInSession: MutableSet<String>? = null
    private var dockedAtStart = 0
    private var dockEditing = false
    private var dockEditSlot = -1
    private var dockEditAppKey: String? = null

    fun isReordering(): Boolean = reordering

    fun tileAlpha(pos: Int): Float = when {
        movingKey != null -> if (pos >= 0 && movingKey == adapter.keyAt(pos)) 1f else 0.45f
        dockEditSlot >= 0 && pos in 0 until columns && pos != dockEditSlot -> 0.45f
        else -> 1f
    }

    fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!reordering) return false
        if (dockEditing) return dispatchDockEdit(event)
        val down = event.action == KeyEvent.ACTION_DOWN
        val code = event.keyCode
        val ok = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER
        val back = code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE
        if (movingKey != null) {
            return when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (down) moveBy(code); true
                }
                else -> if (ok || back) { if (!down) drop(); true } else false
            }
        }
        if (back) { if (!down) endReorder(); return true }
        val focus = host.currentFocus()
        if (ok && focus != null && focus.id == R.id.btnLibrary) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) { endReorder(); host.onLibraryRequested() }
            return true
        }
        val pos = host.focusedTilePosition()
        if (ok && host.isGridFocused()) { if (!down && pos >= 0) pickUp(pos); return true }
        return false
    }

    fun toggleReorder() {
        if (reordering) { endReorder(); return }
        if (!beginReorder()) return
        host.focusTile(host.lastFocused().coerceIn(0, adapter.movableCount() - 1))
        GlassHud.show(activity, R.string.reorder_hint, long = true)
    }

    fun beginReorder(): Boolean {
        if (adapter.movableCount() < 2) return false
        val session = HashSet<String>()
        dockedAtStart = adapter.dockFilled()
        for (i in 0 until minOf(dockedAtStart, adapter.movableCount())) adapter.keyAt(i)?.let(session::add)
        dockInSession = session
        adapter.setReordering(true)
        if (adapter.hasEmptySlots()) adapter.rebuildLayout()
        reordering = true
        orderAtStart = adapter.movableKeys()
        host.setReorderVisuals(true)
        return true
    }

    fun startDockEdit() {
        if (reordering) endReorder()
        if (!beginReorder()) return
        dockEditing = true; dockEditSlot = -1; host.focusTile(0)
        GlassHud.show(activity, R.string.dock_edit_hint, long = true)
    }

    fun startDockEditFor(key: String, inDock: Boolean) {
        if (reordering) endReorder()
        if (!beginReorder()) return
        dockEditing = true
        val pos = adapter.positionOf(key); val n = adapter.movableCount()
        when {
            pos < 0 -> endReorder()
            inDock -> {
                dockEditSlot = pos; host.dimOthers(); host.focusTile(minOf(columns, n - 1))
                GlassHud.show(activity, R.string.dock_edit_pick_app, long = true)
            }
            else -> {
                dockEditAppKey = key; host.focusTile(0)
                GlassHud.show(activity, R.string.dock_edit_pick_place, long = true)
            }
        }
    }

    fun pickUp(pos: Int) { if (pos < adapter.movableCount()) { movingKey = adapter.keyAt(pos); host.dimOthers() } }
    fun drop() { movingKey = null; host.dimOthers() }

    fun endReorder() {
        if (!reordering) return
        dockEditing = false; dockEditSlot = -1; dockEditAppKey = null
        drop(); reordering = false
        adapter.setReordering(false); host.setReorderVisuals(false)
        var keys = adapter.movableKeys()
        val before = orderAtStart; orderAtStart = null
        val session = dockInSession; dockInSession = null
        var docked = -1
        if (fillDockLeavesSlots) {
            docked = DockSlots.dockCount(keys, columns, session)
            keys = DockSlots.dockFirst(keys, columns, session)
        }
        if (keys != before || (fillDockLeavesSlots && docked != dockedAtStart)) {
            val order = Order(Order.dockKey(dockApps), keys, docked)
            adapter.setSavedOrder(Order.ranks(order, dockApps), Order.docked(order, dockApps))
            val file = Order.file(activity.applicationContext)
            AppExecutors.diskWrite().execute {
                if (!Order.save(file, order)) activity.postIfAlive {
                    GlassHud.show(activity, R.string.reorder_not_saved)
                }
            }
        }
        if (fillDockLeavesSlots) adapter.rebuildLayout()
    }

    private fun dispatchDockEdit(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        val code = event.keyCode
        val ok = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER
        val back = code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE
        if (back) {
            if (!down) {
                if (dockEditAppKey != null || dockEditSlot < 0) endReorder()
                else { val slot = dockEditSlot; dockEditSlot = -1; host.dimOthers(); host.focusTile(slot) }
            }
            return true
        }
        val pos = host.focusedTilePosition()
        if (ok && pos >= 0) {
            if (!down) {
                val n = adapter.movableCount()
                when {
                    dockEditAppKey != null -> if (pos < minOf(columns, n)) {
                        val from = adapter.positionOf(dockEditAppKey)
                        if (from >= 0) swapIntoDock(pos, from) else endReorder()
                    }
                    dockEditSlot < 0 -> if (pos < minOf(columns, n)) {
                        dockEditSlot = pos; host.dimOthers(); host.focusTile(minOf(columns, n - 1))
                        GlassHud.show(activity, R.string.dock_edit_pick_app, long = true)
                    }
                    pos < n -> swapIntoDock(dockEditSlot, pos)
                }
            }
            return true
        }
        return false
    }

    private fun swapIntoDock(slot: Int, pos: Int) {
        val slotKey = adapter.keyAt(slot)
        if (pos != slot) {
            host.keepScroll { adapter.move(pos, slot); adapter.move(adapter.positionOf(slotKey), pos) }
            adapter.keyAt(slot)?.let { dockInSession?.add(it) }
            if (pos >= columns && slotKey != null) dockInSession?.remove(slotKey)
        }
        endReorder(); host.refocusAfterLayout(slot)
    }

    private fun moveBy(keyCode: Int) {
        val key = movingKey ?: return
        val from = adapter.positionOf(key); val n = adapter.movableCount()
        if (from !in 0 until n) { drop(); return }
        if (singleRow && (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN)) return
        val to = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (rtlAppGrid) from + 1 else from - 1
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (rtlAppGrid) from - 1 else from + 1
            KeyEvent.KEYCODE_DPAD_UP -> from - columns
            else -> if (from + columns < n) from + columns else if (from / columns < (n - 1) / columns) n - 1 else from
        }
        if (to !in 0 until n || to == from) return
        host.keepScroll { adapter.move(from, to) }
        if (to < columns) dockInSession?.add(key) else dockInSession?.remove(key)
        host.refocusAfterLayout(to)
    }

    companion object { const val REORDER_ACCENT = 0xFF6EC1FF.toInt() }
}
