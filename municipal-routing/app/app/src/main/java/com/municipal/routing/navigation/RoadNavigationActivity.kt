package com.municipal.routing.navigation

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.gson.Gson
import com.municipal.routing.BuildConfig
import com.municipal.routing.R
import com.municipal.routing.databinding.ActivityRoadNavigationBinding
import com.municipal.routing.worker.WorkerApi
import com.municipal.routing.worker.WorkerApiException
import com.municipal.routing.worker.WorkerProgressControls
import com.municipal.routing.worker.WorkerTask
import com.municipal.routing.worker.workerLines
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Foreground guidance over the OSM road graph for the signed-in executor's own active assignment. */
class RoadNavigationActivity : AppCompatActivity() {
    private lateinit var binding: ActivityRoadNavigationBinding
    private lateinit var map: OsmNavigationMap
    private lateinit var coverage: WorkerProgressControls
    private val api by lazy { WorkerApi(this) }
    private val manager by lazy { getSystemService(LocationManager::class.java) }
    private val planner by lazy { OsrmNavigationPlanner(BuildConfig.OSM_ROUTER_URL) }
    private var task: WorkerTask? = null
    private var work: List<List<NavigationPoint>> = emptyList()
    private var plan: NavigationPlan? = null
    private var guidance: NavigationGuidance? = null
    private var routeJob: Job? = null
    private var taskJob: Job? = null
    private var sessionJob: Job? = null
    private var lastFix: Location? = null
    private var foreground = false
    private var subscribed = false
    private var waitingForRetry = false
    private var following = true
    private var rerouteAfter = 0L
    private var tts: TextToSpeech? = null
    private var voiceReady = false
    private var voiceEnabled = true
    private var announcedId: String? = null
    private var announcedStage = 0
    private var announcedArrival = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) = onFix(location)
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
        @Deprecated("Required on Android versions before API 30")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }
    private val requestLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (foreground) startLocation()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRoadNavigationBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        map = OsmNavigationMap(this)
        binding.navigationMap.addView(map)
        map.setViewportPadding(151, 94)
        map.setOnFollowInterrupted { setFollowing(false) }
        map.setOnAttributionRequested {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.openstreetmap.org/copyright"))
            runCatching { startActivity(intent) }
        }
        coverage = WorkerProgressControls(this, binding.navigationCoverage, binding.navigationCoverageLabel,
            binding.navigationCoverageBar, binding.navigationCoveragePermission, api, ::askForLocation)
        binding.navigationClose.setOnClickListener { finish() }
        binding.navigationCamera.setOnClickListener {
            setFollowing(!following)
            if (following) map.follow() else map.overview()
        }
        binding.navigationSound.setOnClickListener { toggleVoice() }
        prepareSpeech()
        if (BuildConfig.OSM_ROUTER_URL.isBlank()) {
            showStatus(R.string.road_nav_unconfigured)
        } else {
            readTask()
        }
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        coverage.onResume()
        if (BuildConfig.OSM_ROUTER_URL.isNotBlank()) startLocation()
        sessionJob = lifecycleScope.launch {
            while (isActive) {
                delay(12_000)
                val current = task ?: continue
                try {
                    val fresh = api.tasks().firstOrNull { it.id == current.id && it.status == "in_progress" }
                    if (fresh == null || fresh.routeLeg != current.routeLeg) {
                        finish()
                        break
                    }
                    task = fresh
                    coverage.setTask(fresh)
                } catch (failure: IOException) {
                    if (failure is WorkerApiException && failure.statusCode in setOf(401, 403)) {
                        finish()
                        break
                    }
                }
            }
        }
    }

    override fun onPause() {
        foreground = false
        coverage.onPause()
        stopLocation()
        routeJob?.cancel()
        routeJob = null
        sessionJob?.cancel()
        sessionJob = null
        lastFix = null
        tts?.stop()
        super.onPause()
    }

    override fun onDestroy() {
        tts?.shutdown()
        map.destroy()
        super.onDestroy()
    }

    private fun readTask() {
        if (taskJob?.isActive == true) return
        val id = intent.getIntExtra(TASK_ID, 0)
        if (id <= 0) {
            showStatus(R.string.road_nav_bad_task)
            return
        }
        showStatus(R.string.road_nav_load)
        taskJob = lifecycleScope.launch {
            try {
                val selected = api.tasks().firstOrNull { it.id == id && it.status == "in_progress" }
                val lines = selected?.let { workerLines(it.features) }
                if (selected == null || lines.isNullOrEmpty()) {
                    showStatus(R.string.road_nav_bad_task)
                    return@launch
                }
                task = selected
                work = lines.map { line -> line.map { NavigationPoint(it.latitude, it.longitude) } }
                coverage.setTask(selected)
                if (foreground) startLocation()
            } catch (_: IOException) {
                showStatus(R.string.road_nav_bad_task, R.string.road_nav_retry, ::readTask)
            }
        }
    }

    private fun hasPreciseAccess(): Boolean = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED

    private fun askForLocation() {
        requestLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        if (!foreground || task == null) return
        if (!hasPreciseAccess()) {
            showStatus(R.string.road_nav_permission, R.string.road_nav_allow, ::askForLocation)
            return
        }
        val locationManager = manager ?: return
        if (!LocationManagerCompat.isLocationEnabled(locationManager)) {
            showStatus(R.string.road_nav_enable_location, R.string.road_nav_retry) {
                startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            }
            return
        }
        if (subscribed) return
        val enabled = locationManager.getProviders(true)
        val providers = listOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { it in enabled }.take(2)
        if (plan == null) showStatus(R.string.road_nav_waiting)
        for (provider in providers) {
            runCatching {
                locationManager.requestLocationUpdates(provider, 1_000L, 0f, listener, Looper.getMainLooper())
                subscribed = true
                locationManager.getLastKnownLocation(provider)?.let(::onFix)
            }
        }
    }

    private fun stopLocation() {
        if (subscribed) manager?.removeUpdates(listener)
        subscribed = false
    }

    private fun onFix(fix: Location) {
        val elapsed = SystemClock.elapsedRealtime()
        val fixTime = fix.elapsedRealtimeNanos / 1_000_000
        val pos = NavigationPoint(fix.latitude, fix.longitude)
        if (!foreground || !pos.isValid() || !fix.hasAccuracy() || fix.accuracy > 42f || elapsed - fixTime !in 0L..10_000L ||
            (lastFix?.elapsedRealtimeNanos ?: 0L) >= fix.elapsedRealtimeNanos
        ) return
        lastFix = fix
        map.showLocation(pos.toMapPoint(), fix.bearing.takeIf { fix.hasBearing() && fix.speed > 1.5f })
        val active = guidance
        if (active == null) {
            if (!waitingForRetry) buildInitial(pos)
            return
        }
        if (routeJob?.isActive == true) return
        val state = active.update(pos, fix.accuracy.toDouble(), fixTime)
        renderGuidance(state)
        speakGuidance(state)
        if (state.offRoute && !state.blockedByUnmatchedRoute && elapsed >= rerouteAfter) rejoin(pos, state.legIndex)
    }

    private fun buildInitial(position: NavigationPoint) {
        val selected = task ?: return
        if (routeJob?.isActive == true) return
        waitingForRetry = false
        showStatus(R.string.road_nav_plan)
        routeJob = lifecycleScope.launch {
            try {
                val cache = WorkNavigationCache(this@RoadNavigationActivity, selected, work)
                val outbound = withContext(Dispatchers.IO) { cache.load() }
                    ?: planner.planWork(work).also { if (it.isComplete) withContext(Dispatchers.IO) { cache.save(it) } }
                val returning = selected.routeLeg == "return"
                val workPlan = if (returning) planner.planWork(work, returning = true, outbound = outbound) else outbound
                val start = workPlan.start ?: throw IOException("No work geometry")
                val approach = if (returning) null else planner.approach(position, start)
                setPlan(workPlan.withApproach(approach))
            } catch (_: IOException) {
                retryInitial()
            } catch (_: IllegalArgumentException) {
                retryInitial()
            }
        }
    }

    private fun retryInitial() {
        waitingForRetry = true
        showStatus(R.string.road_nav_no_route, R.string.road_nav_retry) {
            waitingForRetry = false
            currentPosition()?.let(::buildInitial) ?: showStatus(R.string.road_nav_waiting)
        }
    }

    private fun rejoin(position: NavigationPoint, legIndex: Int) {
        val current = plan ?: return
        val remaining = current.remainingFromLeg(legIndex.coerceAtLeast(0)).withoutApproach()
        val next = remaining.legs.firstOrNull() ?: return
        if (!next.isRouted) return
        val destination = next.geometry.firstOrNull() ?: return
        rerouteAfter = SystemClock.elapsedRealtime() + 20_000L
        showStatus(R.string.road_nav_rerouting)
        routeJob = lifecycleScope.launch {
            try {
                setPlan(remaining.withApproach(planner.approach(position, destination)))
            } catch (_: IOException) {
                showStatus(R.string.road_nav_no_route, R.string.road_nav_retry) {
                    currentPosition()?.let { rejoin(it, legIndex) }
                }
            }
        }
    }

    private fun setPlan(next: NavigationPlan) {
        plan = next
        guidance = NavigationGuidance(next)
        announcedId = null
        announcedStage = 0
        announcedArrival = false
        val approach = next.legs.firstOrNull { it.kind == NavigationLegKind.APPROACH }?.geometry.orEmpty()
        val workLines = next.legs.filter { it.kind == NavigationLegKind.WORK || it.kind == NavigationLegKind.UNMATCHED_WORK }
            .map { it.geometry.map(NavigationPoint::toMapPoint) }
        val transfers = next.legs.filter { it.kind == NavigationLegKind.TRANSFER && it.isRouted }
            .map { it.geometry.map(NavigationPoint::toMapPoint) }
        map.setRoute(approach.map(NavigationPoint::toMapPoint), workLines, transfers)
        map.follow()
        setFollowing(true)
        binding.navigationRetry.isVisible = false
        if (next.legs.none { it.isRouted }) {
            showStatus(R.string.road_nav_partial, R.string.road_nav_retry) {
                currentPosition()?.let(::buildInitial)
            }
        } else {
            lastFix?.let {
                guidance?.update(NavigationPoint(it.latitude, it.longitude), it.accuracy.toDouble(),
                    it.elapsedRealtimeNanos / 1_000_000)?.let(::renderGuidance)
            }
        }
    }

    private fun renderGuidance(state: NavigationGuidanceState) {
        val currentPlan = plan ?: return
        if (state.blockedByUnmatchedRoute) {
            showStatus(R.string.road_nav_partial, R.string.road_nav_retry) {
                currentPosition()?.let(::buildInitial)
            }
            return
        }
        binding.navigationRetry.isVisible = false
        binding.navigationInstruction.text = if (state.arrived) getString(R.string.road_nav_arrived) else state.instruction
        binding.navigationDistance.isVisible = !state.arrived && state.distanceToManeuverMeters != null
        binding.navigationDistance.text = state.distanceToManeuverMeters?.let(::formatDistance).orEmpty()
        val maneuverKey = state.nextManeuverId?.split(':').orEmpty()
        val maneuverLeg = maneuverKey.firstOrNull()?.toIntOrNull() ?: state.legIndex
        val maneuverIndex = maneuverKey.lastOrNull()?.toIntOrNull() ?: -1
        val maneuver = currentPlan.legs.getOrNull(maneuverLeg)?.steps?.getOrNull(maneuverIndex)
        binding.navigationArrow.text = when {
            state.arrived -> "✓"
            maneuver?.maneuverModifier?.contains("left") == true -> "↰"
            maneuver?.maneuverModifier?.contains("right") == true -> "↱"
            maneuver?.maneuverModifier == "uturn" -> "↶"
            else -> "↑"
        }
        val stage = when (currentPlan.legs.getOrNull(state.legIndex)?.kind) {
            NavigationLegKind.APPROACH -> R.string.road_nav_approach
            NavigationLegKind.TRANSFER -> R.string.road_nav_transfer
            else -> R.string.road_nav_work
        }
        val total = currentPlan.legs.lastOrNull()?.endOffsetMeters ?: 0.0
        val scale = if (total > 0) (state.remainingDistanceMeters / total).coerceIn(0.0, 1.0) else 0.0
        binding.navigationStats.isVisible = true
        binding.navigationStats.text = getString(R.string.road_nav_remaining, getString(stage),
            formatDistance(state.remainingDistanceMeters), getString(R.string.road_nav_minute,
                kotlin.math.ceil(currentPlan.durationSeconds * scale / 60).roundToInt()))
    }

    private fun showStatus(@StringRes message: Int, @StringRes action: Int? = null, run: (() -> Unit)? = null) {
        binding.navigationInstruction.setText(message)
        binding.navigationArrow.text = "↑"
        binding.navigationDistance.isVisible = false
        binding.navigationStats.isVisible = false
        binding.navigationRetry.isVisible = action != null && run != null
        if (action != null && run != null) {
            binding.navigationRetry.setText(action)
            binding.navigationRetry.setOnClickListener { run() }
        }
    }

    private fun prepareSpeech() {
        tts = TextToSpeech(this) { result ->
            if (result == TextToSpeech.SUCCESS) {
                tts?.let { voice ->
                    voiceReady = voice.setLanguage(Locale.forLanguageTag("ru-RU")) >= TextToSpeech.LANG_AVAILABLE
                    voice.setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                }
            }
        }
    }

    private fun toggleVoice() {
        if (!voiceReady) {
            android.widget.Toast.makeText(this, R.string.road_nav_no_voice, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        voiceEnabled = !voiceEnabled
        if (!voiceEnabled) tts?.stop()
        binding.navigationSound.setText(if (voiceEnabled) R.string.road_nav_mute else R.string.road_nav_unmute)
    }

    private fun speakGuidance(state: NavigationGuidanceState) {
        if (!voiceReady || !voiceEnabled || state.offRoute || state.blockedByUnmatchedRoute) return
        if (state.arrived) {
            if (!announcedArrival) tts?.speak(getString(R.string.road_nav_arrived), TextToSpeech.QUEUE_FLUSH, null, "arrival")
            announcedArrival = true
            return
        }
        val id = state.nextManeuverId ?: return
        val distance = state.distanceToManeuverMeters ?: return
        if (id != announcedId) {
            announcedId = id
            announcedStage = 0
        }
        val stage = when {
            distance <= 35 -> 2
            distance <= 150 -> 1
            else -> return
        }
        if (stage <= announcedStage) return
        announcedStage = stage
        val phrase = if (stage == 1) getString(R.string.road_nav_voice_in_distance,
            (distance / 10).roundToInt() * 10, state.instruction) else state.instruction
        tts?.speak(phrase, TextToSpeech.QUEUE_FLUSH, null, "$id:$stage")
    }

    private fun setFollowing(value: Boolean) {
        following = value
        binding.navigationCamera.setText(if (value) R.string.road_nav_overview else R.string.road_nav_follow)
    }

    private fun currentPosition(): NavigationPoint? = lastFix?.takeIf {
        SystemClock.elapsedRealtime() - it.elapsedRealtimeNanos / 1_000_000 in 0L..10_000L
    }?.let { NavigationPoint(it.latitude, it.longitude) }

    private fun formatDistance(meters: Double): String = if (meters >= 1_000) getString(R.string.road_nav_km, meters / 1_000)
        else getString(R.string.road_nav_meter, meters.roundToInt().coerceAtLeast(0))

    companion object {
        private const val TASK_ID = "roadmap.navigation.task_id"

        fun intent(context: Context, taskId: Int): Intent =
            Intent(context, RoadNavigationActivity::class.java).putExtra(TASK_ID, taskId)
    }
}

private fun NavigationPoint.toMapPoint() = OsmNavigationMap.Coordinate(latitude, longitude)

/** Only the canonical outbound work route is reusable for the return. The GPS approach is ephemeral. */
private class WorkNavigationCache(context: Context, task: WorkerTask, work: List<List<NavigationPoint>>) {
    private val gson = Gson()
    private val folder = File(context.noBackupFilesDir, "osm-work-routes")
    private val identity = listOf(BuildConfig.OSM_ROUTER_URL, task.executorId, task.id, task.createdAt, gson.toJson(work))
        .joinToString("\u0000")
    private val key = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    private val file = File(folder, "$key.json")

    fun load(): NavigationPlan? = runCatching {
        if (file.length() !in 1..500_000 || System.currentTimeMillis() - file.lastModified() !in 0..2_592_000_000L) null
        else gson.fromJson(file.readText(), NavigationPlan::class.java)?.takeIf { data ->
            data.isComplete && !data.returning && data.legs.none { it.kind == NavigationLegKind.APPROACH }
        }
    }.getOrNull()

    fun save(plan: NavigationPlan) {
        runCatching {
            val json = gson.toJson(plan.withoutApproach())
            if (json.length > 500_000) return
            folder.mkdirs()
            val temporary = File.createTempFile("plan", ".tmp", folder)
            try {
                temporary.writeText(json)
                if (temporary.renameTo(file)) folder.listFiles { item -> item.extension == "json" }
                    ?.sortedByDescending(File::lastModified)?.drop(8)?.forEach(File::delete)
            } finally {
                temporary.delete()
            }
        }
    }
}
