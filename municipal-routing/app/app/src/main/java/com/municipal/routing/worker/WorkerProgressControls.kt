package com.municipal.routing.worker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.municipal.routing.BuildConfig
import com.municipal.routing.R
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Tracks and syncs coverage intervals without storing or sending position samples. */
internal class WorkerProgressControls(
    private val activity: AppCompatActivity,
    private val indicator: View,
    private val label: TextView,
    private val bar: ProgressBar,
    private val permissionAction: View,
    private val api: WorkerApi,
    requestPrecise: () -> Unit,
) {
    private data class WorkKey(
        val id: Int,
        val executor: String,
        val createdAt: String?,
        val startedAt: String?,
        val geometryHash: Int,
    )

    private class CoverageState(
        val key: WorkKey,
        val geometry: WorkCoverage,
        val pending: MutableMap<String, List<CoveredRange>>,
    ) {
        val received = mutableMapOf<String, List<CoveredRange>>()
        var serverPercent = 0
    }

    private val manager by lazy { activity.getSystemService(LocationManager::class.java) }
    private val preferences = activity.getSharedPreferences("worker_coverage", Context.MODE_PRIVATE)
    private val endpoint = BuildConfig.BACKEND_URL.hashCode()
    private var foreground = false
    private var task: WorkerTask? = null
    private var current: CoverageState? = null
    private var subscribedProvider: String? = null
    private var syncJob: Job? = null
    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) = record(location)

        override fun onProviderEnabled(provider: String) = Unit

        override fun onProviderDisabled(provider: String) {
            current?.geometry?.resetMotion()
        }

        @Deprecated("Required on older Android versions")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    init {
        permissionAction.setOnClickListener { requestPrecise() }
    }

    fun onResume() {
        foreground = true
        refreshSubscription()
        render()
        if (syncJob == null) syncJob = activity.lifecycleScope.launch {
            while (true) {
                syncPending()
                delay(SYNC_INTERVAL_MS)
            }
        }
    }

    fun onPause() {
        foreground = false
        syncJob?.cancel()
        syncJob = null
        stopCollecting()
    }

    fun setTask(next: WorkerTask?) {
        val key = next?.let {
            val executor = it.executorId?.let { id -> "id:$id" } ?: "name:${it.executorName.orEmpty()}"
            WorkKey(it.id, executor, it.createdAt, it.startedAt, it.features.hashCode())
        }
        if (key != current?.key) {
            current?.geometry?.resetMotion()
            current = if (next != null && key != null) {
                CoverageState(key, WorkCoverage(next.features), LEGS.associateWith { restore(key, it) }.toMutableMap())
            } else {
                null
            }
        } else if (next?.routeLeg != task?.routeLeg || next?.status != task?.status) {
            current?.geometry?.resetMotion()
        }
        task = next
        if (next != null) current?.let { mergeRemote(it, next) }
        refreshSubscription()
        render()
    }

    private fun record(location: Location) {
        val selected = task?.takeIf { foreground && it.status == "in_progress" } ?: return
        val state = current ?: return
        val ageNanos = SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos
        if (!hasPrecisePermission() || !location.hasAccuracy() || ageNanos !in 0L..MAX_FIX_AGE_NS) {
            state.geometry.resetMotion()
            return
        }
        val measured = state.geometry.measure(
            GpsFix(location.latitude, location.longitude, location.accuracy, location.elapsedRealtimeNanos),
        ) ?: return
        val leg = selected.routeLeg.takeIf { it in LEGS } ?: return
        if (state.received[leg].orEmpty().any { it.start <= measured.start && it.end >= measured.end }) return
        val previous = state.pending[leg].orEmpty()
        val merged = mergeCoverage(previous + measured)
        if (merged == previous) return
        state.pending[leg] = merged
        save(state, leg)
        render()
    }

    private suspend fun syncPending() {
        val selected = task?.takeIf { foreground && it.status in setOf("in_progress", "completed") } ?: return
        val state = current ?: return
        for (leg in LEGS) {
            if (!foreground || state !== current) return
            val batch = state.pending[leg].orEmpty().take(MAX_SYNC_RANGES)
            if (batch.isEmpty()) continue
            try {
                val updated = api.progress(selected.id, leg, batch.map(CoveredRange::wire))
                mergeRemote(state, updated)
                if (state === current) render()
            } catch (_: IOException) {
                return
            }
        }
    }

    private fun mergeRemote(state: CoverageState, updated: WorkerTask) {
        state.serverPercent = maxOf(state.serverPercent, updated.progressPercent)
        for (leg in LEGS) {
            val combined = mergeCoverage(state.received[leg].orEmpty() + updated.progress[leg].orEmpty().mapNotNull { CoveredRange.parse(it) })
            state.received[leg] = combined
            val original = state.pending[leg].orEmpty()
            val pending = original.filterNot { range -> combined.any { it.start <= range.start && it.end >= range.end } }
            if (pending != original) {
                state.pending[leg] = pending
                save(state, leg)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun refreshSubscription() {
        val locationManager = manager
        val active = foreground && task?.status == "in_progress" && current?.geometry?.hasWork == true && hasPrecisePermission()
        if (!active || locationManager == null || !LocationManagerCompat.isLocationEnabled(locationManager)) {
            stopCollecting()
            return
        }
        val enabled = locationManager.getProviders(true)
        val provider = listOf(LocationManager.GPS_PROVIDER, "fused", LocationManager.NETWORK_PROVIDER).firstOrNull { it in enabled }
        if (provider == subscribedProvider) return
        stopCollecting()
        if (provider == null) return
        try {
            locationManager.requestLocationUpdates(provider, FIX_INTERVAL_MS, 0f, listener, Looper.getMainLooper())
            subscribedProvider = provider
        } catch (_: SecurityException) {
            subscribedProvider = null
        } catch (_: IllegalArgumentException) {
            subscribedProvider = null
        }
    }

    private fun stopCollecting() {
        if (subscribedProvider != null) {
            manager?.removeUpdates(listener)
            subscribedProvider = null
        }
        current?.geometry?.resetMotion()
    }

    private fun render() {
        val selected = task
        val state = current
        if (selected == null || state == null || !state.geometry.hasWork || selected.status == "assigned") {
            indicator.isVisible = false
            return
        }
        indicator.isVisible = true
        val legs = if (selected.roundTrip) LEGS else listOf("outbound")
        val total = legs.sumOf { leg ->
            mergeCoverage(state.received[leg].orEmpty() + state.pending[leg].orEmpty()).sumOf { it.end - it.start }
        }
        val percent = maxOf(state.serverPercent, total * 100 / (FULL_COVERAGE * legs.size)).coerceIn(0, 100)
        label.text = activity.getString(R.string.worker_progress_percent, percent)
        bar.progress = percent
        permissionAction.isVisible = selected.status == "in_progress" && !hasPrecisePermission()
    }

    private fun hasPrecisePermission(): Boolean =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun storageKey(key: WorkKey, leg: String): String =
        "$endpoint:${key.id}:${key.executor}:${key.createdAt}:${key.startedAt}:${key.geometryHash}:$leg"

    private fun restore(key: WorkKey, leg: String): List<CoveredRange> =
        preferences.getString(storageKey(key, leg), null).orEmpty().split(',').mapNotNull { pair ->
            val numbers = pair.split(':').mapNotNull(String::toIntOrNull)
            CoveredRange.parse(numbers)
        }

    private fun save(state: CoverageState, leg: String) {
        val key = storageKey(state.key, leg)
        val ranges = state.pending[leg].orEmpty()
        val editor = preferences.edit()
        if (ranges.isEmpty()) editor.remove(key)
        else editor.putString(key, ranges.joinToString(",") { "${it.start}:${it.end}" })
        editor.apply()
    }

    private companion object {
        val LEGS = listOf("outbound", "return")
        const val MAX_SYNC_RANGES = 128
        const val MAX_FIX_AGE_NS = 10_000_000_000L
        const val FIX_INTERVAL_MS = 1_500L
        const val SYNC_INTERVAL_MS = 7_000L
    }
}
