package com.municipal.routing.worker

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.os.CancellationSignal
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.municipal.routing.R
import com.yandex.mapkit.geometry.Point
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface ApproachOrigin {
    data class Ready(val point: Point) : ApproachOrigin
    data object NeedsPrecisePermission : ApproachOrigin
    data object LocationDisabled : ApproachOrigin
    data object Unavailable : ApproachOrigin
}

/** Controls foreground location access and one-time map centering. */
internal class WorkerLocationControls(
    private val activity: AppCompatActivity,
    private val button: View,
    private val notice: TextView,
    private val onPermissionChanged: () -> Unit = {},
    private val map: () -> WorkerMap?,
) {
    private var mapVisible = false
    private var foreground = false
    private var centerOnResume = false
    private var centerAfterPermission = false
    private var lateCenterUntil = 0L
    private var centerJob: Job? = null
    private var cancelOriginRequest: (() -> Unit)? = null
    private var noticeMessage: Int? = null
    private val preferences = activity.getPreferences(Context.MODE_PRIVATE)
    private val manager by lazy { activity.getSystemService(LocationManager::class.java) }
    private val permissions = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasLocationPermission()) {
            showNotice(null)
            updateLocationLayer()
            if (centerAfterPermission) {
                centerOnResume = true
                tryPendingCentering()
            }
        } else {
            showNotice(R.string.worker_location_denied)
        }
        centerAfterPermission = false
        onPermissionChanged()
    }

    init {
        button.setOnClickListener { requestCentering() }
    }

    fun onResume() {
        foreground = true
        updateLocationLayer()
        if (hasLocationPermission() && isLocationEnabled() &&
            noticeMessage in listOf(R.string.worker_location_denied, R.string.worker_location_disabled)
        ) {
            showNotice(null)
        }
        tryPendingCentering()
    }

    fun onPause() {
        foreground = false
        cancelCentering()
        cancelOriginRequest?.invoke()
        updateLocationLayer()
    }

    fun setMapVisible(visible: Boolean) {
        mapVisible = visible
        button.isVisible = visible
        if (!visible) {
            cancelCentering()
            cancelOriginRequest?.invoke()
            showNotice(null)
        } else {
            notice.isVisible = noticeMessage != null
        }
        updateLocationLayer()
        tryPendingCentering()
    }

    fun cancelCentering() {
        centerJob?.cancel()
        centerJob = null
        lateCenterUntil = 0L
        if (noticeMessage == R.string.worker_location_searching) showNotice(null)
    }

    fun onLocationAvailable() {
        if (noticeMessage != R.string.worker_location_not_found) return
        // A late fix may satisfy the explicit request for a brief grace period.
        if (lateCenterUntil >= SystemClock.elapsedRealtime()) {
            map()?.centerOnUserLocation(hasPermission(Manifest.permission.ACCESS_FINE_LOCATION))
        }
        lateCenterUntil = 0L
        showNotice(null)
    }

    fun requestPreciseForProgress() {
        if (hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) return
        centerAfterPermission = false
        if (hasLocationPermission() && !preferences.getBoolean(REQUESTED_PRECISE_UPGRADE, false)) {
            preferences.edit().putBoolean(REQUESTED_PRECISE_UPGRADE, true).apply()
            askForPermission()
        } else {
            requestPermission()
        }
    }

    fun requestLocationForApproach() {
        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
            requestPreciseForProgress()
        } else if (!isLocationEnabled()) {
            centerAfterPermission = false
            offerSettings(
                R.string.worker_location_disabled,
                Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS),
                centerAfterSettings = false,
            )
        }
    }

    /** Coordinates remain in this foreground request and are passed only to the native route builder. */
    @SuppressLint("MissingPermission")
    suspend fun routeOrigin(): ApproachOrigin {
        if (!foreground || !mapVisible) return ApproachOrigin.Unavailable
        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) return ApproachOrigin.NeedsPrecisePermission
        if (!isLocationEnabled()) return ApproachOrigin.LocationDisabled
        val locationManager = manager ?: return ApproachOrigin.Unavailable
        val enabled = locationManager.getProviders(true)
        val providers = listOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { it in enabled }
        val cached = providers.mapNotNull { provider ->
            runCatching { locationManager.getLastKnownLocation(provider) }.getOrNull()?.takeIf(::recentPreciseFix)
        }.maxByOrNull(Location::getElapsedRealtimeNanos)
        val current = cached ?: requestFreshOrigin(locationManager, providers.take(2))
        if (!foreground || !mapVisible) return ApproachOrigin.Unavailable
        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) return ApproachOrigin.NeedsPrecisePermission
        if (!isLocationEnabled()) return ApproachOrigin.LocationDisabled
        return if (current != null && recentPreciseFix(current)) {
            ApproachOrigin.Ready(Point(current.latitude, current.longitude))
        } else {
            ApproachOrigin.Unavailable
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestFreshOrigin(locationManager: LocationManager, providers: List<String>): Location? {
        if (providers.isEmpty()) return null
        cancelOriginRequest?.invoke()
        val result = CompletableDeferred<Location?>()
        val cancel: () -> Unit = { result.complete(null) }
        cancelOriginRequest = cancel
        val signals = providers.map { CancellationSignal() }
        var remaining = providers.size
        fun consume(candidate: Location?) {
            if (result.isCompleted) return
            if (candidate != null && recentPreciseFix(candidate)) {
                result.complete(candidate)
            } else if (--remaining == 0) {
                result.complete(null)
            }
        }
        try {
            providers.zip(signals).forEach { (provider, signal) ->
                try {
                    LocationManagerCompat.getCurrentLocation(
                        locationManager, provider, signal, ContextCompat.getMainExecutor(activity), ::consume,
                    )
                } catch (_: SecurityException) {
                    consume(null)
                } catch (_: IllegalArgumentException) {
                    consume(null)
                }
            }
            return withTimeoutOrNull(ORIGIN_TIMEOUT_MS) { result.await() }
        } finally {
            signals.forEach(CancellationSignal::cancel)
            if (cancelOriginRequest === cancel) cancelOriginRequest = null
        }
    }

    private fun recentPreciseFix(location: Location): Boolean {
        val ageNanos = SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos
        return ageNanos in 0L..ORIGIN_MAX_AGE_NS && location.hasAccuracy() &&
            location.accuracy > 0f && location.accuracy <= 30f &&
            location.latitude in -90.0..90.0 && location.longitude in -180.0..180.0
    }

    private fun requestCentering() {
        if (hasLocationPermission()) {
            moveToLocation()
            return
        }
        centerAfterPermission = true
        requestPermission()
    }

    private fun requestPermission() {
        if (activity.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION) ||
            activity.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)
        ) {
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.worker_my_location)
                .setMessage(R.string.worker_location_rationale)
                .setPositiveButton(R.string.worker_location_allow) { _, _ -> askForPermission() }
                .setNegativeButton(R.string.worker_close, null)
                .show()
        } else if (preferences.getBoolean(REQUESTED_LOCATION_PERMISSION, false)) {
            offerSettings(
                R.string.worker_location_denied,
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)),
            )
        } else {
            askForPermission()
        }
    }

    private fun askForPermission() {
        preferences.edit().putBoolean(REQUESTED_LOCATION_PERMISSION, true).apply()
        permissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    private fun moveToLocation() {
        val workerMap = map()?.takeIf { foreground && mapVisible } ?: return
        cancelCentering()
        if (!isLocationEnabled()) {
            updateLocationLayer()
            offerSettings(R.string.worker_location_disabled, Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            return
        }
        updateLocationLayer()
        val precise = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        if (workerMap.centerOnUserLocation(precise)) {
            showNotice(null)
            return
        }

        showNotice(R.string.worker_location_searching)
        lateCenterUntil = SystemClock.elapsedRealtime() + CENTER_TIMEOUT_MS + LATE_FIX_GRACE_MS
        centerJob = activity.lifecycleScope.launch {
            val located = withTimeoutOrNull(CENTER_TIMEOUT_MS) {
                while (!workerMap.centerOnUserLocation(precise)) delay(350L)
                true
            } == true
            if (located) lateCenterUntil = 0L
            showNotice(if (located) null else R.string.worker_location_not_found)
        }
    }

    private fun tryPendingCentering() {
        if (!centerOnResume || !foreground || !mapVisible) return
        centerOnResume = false
        if (hasLocationPermission() && isLocationEnabled()) moveToLocation()
    }

    private fun offerSettings(
        @StringRes message: Int,
        intent: Intent,
        centerAfterSettings: Boolean = centerAfterPermission || message == R.string.worker_location_disabled,
    ) {
        showNotice(message)
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.worker_my_location)
            .setMessage(message)
            .setPositiveButton(R.string.worker_location_settings) { _, _ ->
                try {
                    activity.startActivity(intent)
                    centerOnResume = centerAfterSettings
                } catch (_: ActivityNotFoundException) {
                    showNotice(message)
                }
            }
            .setNegativeButton(R.string.worker_close, null)
            .show()
    }

    private fun showNotice(@StringRes message: Int?) {
        noticeMessage = message
        notice.isVisible = mapVisible && message != null
        message?.let(notice::setText)
    }

    private fun updateLocationLayer() {
        map()?.setUserLocationVisible(foreground && mapVisible && hasLocationPermission() && isLocationEnabled())
    }

    private fun isLocationEnabled(): Boolean = manager?.let(LocationManagerCompat::isLocationEnabled) == true

    private fun hasLocationPermission(): Boolean =
        hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION) || hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(activity, permission) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val REQUESTED_LOCATION_PERMISSION = "requested_worker_location_permission"
        const val REQUESTED_PRECISE_UPGRADE = "requested_worker_precise_upgrade"
        const val CENTER_TIMEOUT_MS = 12_000L
        const val LATE_FIX_GRACE_MS = 6_000L
        const val ORIGIN_TIMEOUT_MS = 9_000L
        const val ORIGIN_MAX_AGE_NS = 10_000_000_000L
    }
}
