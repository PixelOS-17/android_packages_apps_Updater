/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package net.pixelos.ota.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.UpdateEngine
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.pixelos.ota.data.UserPreferencesRepository
import net.pixelos.ota.R

class BatteryMonitor(
    private val appContext: Context,
    private val coroutineScope: CoroutineScope,
    userPreferencesRepository: UserPreferencesRepository,
) {
    data class BatteryState(
        val level: Int,
        val isAcCharging: Boolean,
        val isCharging: Boolean,
    ) {
        // Battery saver can trigger at up to 20%, so keep thresholds at or above that
        // to avoid installing while the device may be in a power-restricted state.
        val isLevelOk: Boolean
            get() = level >= if (isCharging) MIN_BATT_PCT_CHARGING else MIN_BATT_PCT_DISCHARGING

        companion object {
            const val MIN_BATT_PCT_CHARGING = 20
            const val MIN_BATT_PCT_DISCHARGING = 30
        }
    }

    val currentBatteryState: BatteryState
        get() = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.let { fromIntent(it) }
            ?: BATTERYLESS_STATE

    private val abPerfMode = userPreferencesRepository.abPerfModeFlow

    val batteryState: SharedFlow<BatteryState> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                trySend(fromIntent(intent))
            }
        }

        appContext.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

        trySend(currentBatteryState)

        awaitClose {
            appContext.unregisterReceiver(receiver)
        }
    }.stateIn(
        scope = coroutineScope,
        started = SharingStarted.WhileSubscribed(),
        initialValue = currentBatteryState
    )

    private var installMonitorJob: Job? = null
    private var installEngine: UpdateEngine? = null

    @Synchronized
    fun setInstallEngine(engine: UpdateEngine?) {
        if (installEngine === engine || !appContext.resources.getBoolean(R.bool.config_ab_perf_mode)) {
            return
        }
        installMonitorJob?.cancel()
        installEngine?.let { setPerformanceMode(it, false) }
        installEngine = engine
        if (engine == null) {
            installMonitorJob = null
            return
        }

        installMonitorJob = coroutineScope.launch {
            batteryState.combine(abPerfMode) { battery, enabled -> battery.isAcCharging || enabled }
                .distinctUntilChanged()
                .collect { enabled ->
                    // Serialize the final reset with any in-flight AC or preference change.
                    synchronized(this@BatteryMonitor) {
                        if (isActive) setPerformanceMode(engine, enabled)
                    }
                }
        }
    }

    private fun setPerformanceMode(engine: UpdateEngine, enabled: Boolean) {
        try {
            engine.setPerformanceMode(enabled)
        } catch (e: RuntimeException) {
            Log.w("BatteryMonitor", "Could not set performance mode", e)
        }
    }

    companion object {
        private val BATTERYLESS_STATE =
            BatteryState(level = 100, isAcCharging = false, isCharging = false)

        private fun fromIntent(intent: Intent): BatteryState {
            if (!intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)) {
                return BATTERYLESS_STATE
            }

            val level: Int = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale: Int = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val batteryPct = level * 100 / scale

            val chargePlug: Int = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
            val isAcCharging: Boolean = chargePlug == BatteryManager.BATTERY_PLUGGED_AC

            val status: Int = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val isCharging: Boolean = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL

            return BatteryState(
                level = batteryPct,
                isAcCharging = isAcCharging,
                isCharging = isCharging
            )
        }
    }
}
