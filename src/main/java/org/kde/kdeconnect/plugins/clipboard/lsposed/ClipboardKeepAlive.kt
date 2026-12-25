/* SPDX-License-Identifier: GPL-3.0-only */
package org.kde.kdeconnect.plugins.clipboard.lsposed

import android.content.Context
import android.content.SharedPreferences
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.getSystemService
import org.kde.kdeconnect.plugins.clipboard.screenshot.ScreenshotSettings

/**
 * Event-driven screen-off wake helper for LSPosed clipboard & screenshot sync.
 *
 * Instead of holding a permanent 24/7 CPU wake lock and WIFI_MODE_FULL_HIGH_PERF lock
 * while idle (which prevents Android Deep Sleep and drains battery), this helper acquires
 * a short, bounded PARTIAL_WAKE_LOCK only when an actual clipboard/screenshot sync event
 * needs to finish transmission while the display is off.
 */
class ClipboardKeepAlive(private val context: Context) : SharedPreferences.OnSharedPreferenceChangeListener {
    private val main = Handler(Looper.getMainLooper())
    private val networks = mutableSetOf<Network>()
    private var stopped = false

    init {
        LsposedClipboardSettings.preferences(context).registerOnSharedPreferenceChangeListener(this)
        LsposedClipboardSettings.refreshHook(context)
    }

    fun onNetworkChanged(network: Network, available: Boolean) {
        main.post {
            if (!stopped) {
                if (available) networks.add(network) else networks.remove(network)
                if (networks.isEmpty()) releasePulseLock()
            }
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (key == LsposedClipboardSettings.KEY_ENABLED || key == LsposedClipboardSettings.KEY_KEEP_ALIVE || key == ScreenshotSettings.ENABLED) {
            main.post {
                if (!stopped && !isPulseAllowed(context)) releasePulseLock()
            }
        }
    }

    fun close() {
        stopped = true
        LsposedClipboardSettings.preferences(context).unregisterOnSharedPreferenceChangeListener(this)
        main.removeCallbacksAndMessages(null)
        releasePulseLock()
    }

    companion object {
        const val WAKE_LOCK_TAG = "KDEConnect:LsposedClipboard"
        const val CLIPBOARD_PULSE_MS = 10_000L
        const val SCREENSHOT_PULSE_MS = 15_000L
        const val MAX_PULSE_MS = 20_000L

        private val lockGuard = Any()
        private var pulseLock: PowerManager.WakeLock? = null

        fun isPulseAllowed(context: Context): Boolean {
            return (LsposedClipboardSettings.isEnabled(context) || ScreenshotSettings.enabled(context)) &&
                LsposedClipboardSettings.preferences(context).getBoolean(LsposedClipboardSettings.KEY_KEEP_ALIVE, true)
        }

        /**
         * Briefly holds a bounded PARTIAL_WAKE_LOCK so an in-flight clipboard or screenshot
         * sync can complete over LAN before the device returns to Deep Sleep.
         */
        fun pulse(context: Context, durationMs: Long = CLIPBOARD_PULSE_MS) {
            if (!isPulseAllowed(context)) return
            val boundedMs = durationMs.coerceIn(1_000L, MAX_PULSE_MS)
            val app = context.applicationContext
            synchronized(lockGuard) {
                val lock = pulseLock ?: app.getSystemService<PowerManager>()
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                    ?.apply { setReferenceCounted(false) }
                    ?.also { pulseLock = it }
                    ?: return
                runCatching { lock.acquire(boundedMs) }
            }
        }

        fun releasePulseLock() {
            synchronized(lockGuard) {
                pulseLock?.let { lock ->
                    runCatching { if (lock.isHeld) lock.release() }
                }
                pulseLock = null
            }
        }
    }
}
