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
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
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
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil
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
    private var roadEntry: RoadEntry? = null
    private var retryRejoin = false
    private var staleFix = false
    private val clockFormat = DateTimeFormatter.ofPattern("HH:mm")
    private var routeJob: Job? = null
    private var taskJob: Job? = null
    private var sessionJob: Job? = null
    private var lastFix: Location? = null
    private var previewFix: Location? = null
    private var previewWork: NavigationPlan? = null
    private var previewedEntry = false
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
        configureMapControls()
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
        voiceEnabled = getPreferences(MODE_PRIVATE).getBoolean("voice", true)
        updateSoundIcon()
        prepareSpeech()
        if (BuildConfig.OSM_ROUTER_URL.isBlank()) {
            showStatus(R.string.road_nav_unconfigured)
        } else {
            readTask()
        }
    }

    private fun configureMapControls() {
        val density = resources.displayMetrics.density
        val compact = resources.configuration.screenHeightDp < 470
        val wide = resources.configuration.screenWidthDp > 540
        if (wide) {
            binding.navigationBanner.updateLayoutParams<FrameLayout.LayoutParams> { width = (320 * density).roundToInt() }
            binding.navigationPanel.updateLayoutParams<FrameLayout.LayoutParams> {
                width = (370 * density).roundToInt()
                gravity = Gravity.BOTTOM or if (compact) Gravity.START else Gravity.CENTER_HORIZONTAL
            }
        }
        if (compact) {
            binding.navigationZoom.isVisible = false
            binding.navigationCamera.updateLayoutParams<android.widget.LinearLayout.LayoutParams> {
                topMargin = (10 * density).roundToInt()
            }
            binding.navigationControls.updateLayoutParams<FrameLayout.LayoutParams> {
                gravity = Gravity.BOTTOM or Gravity.END
                bottomMargin = (45 * density).roundToInt()
            }
        }
        val onLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val top = (binding.navigationBanner.height / density).roundToInt() + 16
            val bottom = (binding.navigationPanel.height / density).roundToInt() + 16
            map.setViewportPadding(if (compact && wide) 24 else top, bottom)
        }
        binding.navigationBanner.addOnLayoutChangeListener(onLayout)
        binding.navigationPanel.addOnLayoutChangeListener(onLayout)
        binding.navigationZoomIn.setOnClickListener { map.zoomBy(1) }
        binding.navigationZoomOut.setOnClickListener { map.zoomBy(-1) }
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        coverage.onResume()
        if (BuildConfig.OSM_ROUTER_URL.isNotBlank()) startLocation()
        sessionJob = lifecycleScope.launch {
            launch {
                while (isActive) {
                    delay(2_000)
                    if (plan != null && !staleFix && currentPosition() == null && routeJob?.isActive != true &&
                        !binding.navigationRetry.isVisible && hasPreciseAccess() && subscribed
                    ) {
                        pauseGuidance()
                    }
                }
            }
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
        previewFix = null
        if (plan != null && !binding.navigationRetry.isVisible) pauseGuidance()
        else map.clearLocation()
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
        if (!subscribed) {
            showStatus(R.string.road_nav_no_gps, R.string.road_nav_retry, ::startLocation)
        } else if (plan == null && !waitingForRetry) {
            buildInitial()
        }
    }

    private fun pauseGuidance() {
        staleFix = true
        map.setLocationStale(true)
        tts?.stop()
        with(binding) {
            navigationSpeed.setText(R.string.road_nav_speed_unknown)
            navigationDistance.isVisible = false
            navigationArrow.scaleX = 1f
            navigationArrow.setImageResource(R.drawable.road_nav_alert)
            navigationInstruction.setText(R.string.road_nav_no_gps)
            navigationRoad.isVisible = true
            navigationRoad.setText(R.string.road_nav_last_position)
            navigationArrival.setText(R.string.road_nav_speed_unknown)
            navigationStageLabel.setText(R.string.road_nav_paused)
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
        if (!foreground || !pos.isValid() || !fix.hasAccuracy() || !fix.accuracy.isFinite() ||
            fix.accuracy <= 0f || (lastFix?.elapsedRealtimeNanos ?: 0L) >= fix.elapsedRealtimeNanos
        ) return
        val age = elapsed - fixTime
        if (fix.accuracy > 30f || age !in 0L..10_000L) {
            // An approximate fix can orient the initial preview, never the live guidance tracker.
            if (plan == null && !previewedEntry && !waitingForRetry && fix.accuracy <= 105f && age in 0L..40_000L &&
                (previewFix?.elapsedRealtimeNanos ?: 0L) < fix.elapsedRealtimeNanos
            ) {
                previewFix = fix
                if (previewWork != null) buildInitial()
            }
            return
        }
        lastFix = fix
        if (staleFix && !previewedEntry) {
            map.setLocationStale(false)
            staleFix = false
        }
        binding.navigationSpeed.text = if (fix.hasSpeed() && fix.speed.isFinite() && fix.speed >= 0f) {
            (if (fix.speed < 0.7f) 0 else (fix.speed * 3.6f).roundToInt()).toString()
        } else getString(R.string.road_nav_speed_unknown)
        if (guidance == null) {
            if (!previewedEntry) map.showLocation(pos.toMapPoint(), fix.drivingBearing())
            if (!waitingForRetry) buildInitial()
            return
        }
        if (routeJob?.isActive == true) {
            if (guidance?.state?.offRoute == true) map.showLocation(pos.toMapPoint(), fix.drivingBearing())
            return
        }
        guide(fix)
    }

    private fun Location.drivingBearing(): Float? = bearing.takeIf { hasBearing() && speed > 1.5f }

    private fun guide(fix: Location) {
        val active = guidance ?: return
        val current = plan ?: return
        val pos = NavigationPoint(fix.latitude, fix.longitude)
        val entry = roadEntry?.preview(pos)
        if (entry != null) {
            // A stationary departure marker previews the road. No advance or voice prompt until entry.
            map.showLocation((entry.point ?: pos).toMapPoint(), entry.bearing ?: fix.drivingBearing())
            renderGuidance(active.state, entry.meters)
            return
        }
        val state = active.update(pos, fix.accuracy.toDouble(), fix.elapsedRealtimeNanos / 1_000_000)
        val leg = current.legs.getOrNull(state.legIndex)
        if (leg != null) {
            map.setProgress(state.legIndex, if (state.arrived) 1.0 else leg.traveledFraction(state.confirmedDistanceMeters))
        }
        val target = state.displayPoint ?: pos
        map.showLocation(target.toMapPoint(), state.displayBearing?.toFloat() ?: fix.drivingBearing())
        if (!state.offRoute) retryRejoin = false
        if (!retryRejoin) renderGuidance(state)
        if (state.displayPoint != null || state.arrived) speakGuidance(state) else tts?.stop()
        if (state.offRoute && !state.blockedByUnmatchedRoute && SystemClock.elapsedRealtime() >= rerouteAfter) {
            rejoin(state.legIndex)
        }
    }

    private fun buildInitial() {
        val selected = task ?: return
        if (routeJob?.isActive == true) return
        waitingForRetry = false
        showStatus(R.string.road_nav_plan)
        routeJob = lifecycleScope.launch {
            try {
                val workPlan = previewWork ?: run {
                    val cache = WorkNavigationCache(this@RoadNavigationActivity, selected, work)
                    val outbound = withContext(Dispatchers.IO) { cache.load() }
                        ?: planner.planWork(work).also { if (it.isComplete) withContext(Dispatchers.IO) { cache.save(it) } }
                    if (selected.routeLeg == "return") planner.planWork(work, returning = true, outbound = outbound)
                    else outbound
                }
                val destination = workPlan.start ?: throw IOException("No work geometry")
                if (currentPosition() == null) {
                    previewWork = workPlan.takeIf { it.isComplete }
                    showPreview(workPlan, destination)
                    if (currentPosition() == null) return@launch
                }
                connect(workPlan, destination)
            } catch (_: IOException) {
                retryInitial()
            } catch (_: IllegalArgumentException) {
                retryInitial()
            }
        }
    }

    private suspend fun showPreview(workPlan: NavigationPlan, destination: NavigationPoint) {
        val approximate = previewFix?.takeIf {
            SystemClock.elapsedRealtime() - it.elapsedRealtimeNanos / 1_000_000 in 0L..40_000L
        }?.let { NavigationPoint(it.latitude, it.longitude) }
        val approach = if (approximate == null) null else try {
            planner.approach(approximate, destination)
        } catch (_: IOException) {
            null
        }
        if (currentPosition() != null) return
        val preview = workPlan.withApproach(approach)
        map.setPlan(preview)
        showStatus(R.string.road_nav_waiting)
        if (approach == null) {
            map.clearLocation()
            // Keep follow mode armed for the first precise fix unless the driver chose overview.
            if (following) map.follow() else map.overview()
            return
        }
        // The arrow identifies the proposed start, not a live vehicle. Rebuild from the first good fix.
        previewedEntry = true
        staleFix = true
        val entrance = approach.geometry.first()
        val next = approach.geometry.firstOrNull { navigationDistance(entrance, it) >= 1.0 }
        val heading = next?.let { headingTo(entrance, it) }
        map.showLocation(entrance.toMapPoint(), heading)
        map.setLocationStale(true)
        if (following) map.follow() else map.overview()
        val previewState = NavigationGuidance(preview).state
        if (!previewState.blockedByUnmatchedRoute) {
            renderGuidance(previewState, preview = preview)
        }
    }

    private fun retryInitial() {
        waitingForRetry = true
        showStatus(R.string.road_nav_no_route, R.string.road_nav_retry) {
            waitingForRetry = false
            buildInitial()
        }
    }

    private suspend fun connect(remaining: NavigationPlan, destination: NavigationPoint) {
        // Work routing can take several seconds. Sample again before requesting the actual approach.
        repeat(2) {
            val origin = currentPosition() ?: return showStatus(R.string.road_nav_waiting)
            val approach = planner.approach(origin, destination)
            val latest = currentPosition() ?: return showStatus(R.string.road_nav_waiting)
            if (navigationDistance(origin, latest) <= 24.0) {
                setPlan(remaining.withApproach(approach), origin)
                return
            }
        }
        throw IOException("Position changed during routing")
    }

    private fun rejoin(legIndex: Int) {
        val current = plan ?: return
        val remaining = current.remainingFromLeg(legIndex.coerceAtLeast(0)).withoutApproach()
        val next = remaining.legs.firstOrNull() ?: return
        if (!next.isRouted) return
        val destination = next.geometry.firstOrNull() ?: return
        rerouteAfter = SystemClock.elapsedRealtime() + 20_000L
        retryRejoin = false
        showStatus(R.string.road_nav_rerouting)
        routeJob = lifecycleScope.launch {
            try {
                connect(remaining, destination)
            } catch (_: IOException) {
                retryRejoin = true
                showStatus(R.string.road_nav_no_route, R.string.road_nav_retry) {
                    rejoin(legIndex)
                }
            }
        }
    }

    private fun setPlan(next: NavigationPlan, origin: NavigationPoint) {
        plan = next
        previewWork = null
        previewFix = null
        previewedEntry = false
        staleFix = false
        map.setLocationStale(false)
        guidance = NavigationGuidance(next)
        roadEntry = RoadEntry(next, origin)
        retryRejoin = false
        announcedId = null
        announcedStage = 0
        announcedArrival = false
        map.setPlan(next)
        if (following) map.follow() else map.overview()
        binding.navigationRetry.isVisible = false
        lastFix?.let(::guide)
    }

    private fun renderGuidance(
        state: NavigationGuidanceState,
        entryMeters: Double? = null,
        preview: NavigationPlan? = null,
    ) {
        val current = preview ?: plan ?: return
        if (state.blockedByUnmatchedRoute) {
            showStatus(R.string.road_nav_partial, R.string.road_nav_retry, ::buildInitial)
            return
        }
        if (state.offRoute) {
            showStatus(R.string.road_nav_rerouting)
            return
        }
        if (preview == null && entryMeters == null && state.displayPoint == null && !state.arrived) {
            showStatus(R.string.road_nav_align)
            return
        }
        val leg = current.legs.getOrNull(state.legIndex)
        val maneuverKey = state.nextManeuverId?.split(':').orEmpty()
        val maneuverLeg = maneuverKey.firstOrNull()?.toIntOrNull() ?: state.legIndex
        val maneuverIndex = maneuverKey.lastOrNull()?.toIntOrNull() ?: -1
        val maneuver = current.legs.getOrNull(maneuverLeg)?.steps?.getOrNull(maneuverIndex)
        val previewOnly = entryMeters != null && entryMeters > 45.0
        val turn = maneuver?.maneuverModifier.orEmpty()
        val arrow = when {
            previewOnly -> R.drawable.road_nav_enter
            state.arrived -> R.drawable.road_nav_check
            maneuver?.maneuverType in setOf("roundabout", "rotary", "roundabout turn") -> R.drawable.road_nav_roundabout
            turn == "uturn" -> R.drawable.road_nav_uturn
            turn.startsWith("slight") -> R.drawable.road_nav_slight
            turn.startsWith("sharp") -> R.drawable.road_nav_sharp
            turn == "left" || turn == "right" -> R.drawable.road_nav_turn
            maneuver == null && current.isComplete -> R.drawable.road_nav_finish
            else -> R.drawable.road_nav_straight
        }
        val distance = when {
            previewOnly -> entryMeters
            state.arrived -> null
            else -> state.distanceToManeuverMeters ?: state.remainingDistanceMeters
        }
        val street = if (previewOnly) "" else maneuver?.roadText.orEmpty()
        with(binding) {
            navigationRetry.isVisible = false
            navigationStage.isVisible = false
            navigationArrow.scaleX = if (turn.endsWith("left") && arrow in setOf(R.drawable.road_nav_turn,
                R.drawable.road_nav_slight, R.drawable.road_nav_sharp)) -1f else 1f
            navigationArrow.setImageResource(arrow)
            navigationDistance.isVisible = distance != null
            navigationDistance.text = distance?.let(::formatDistance).orEmpty()
            navigationInstruction.text = when {
                preview != null && maneuver != null -> getString(R.string.road_nav_first_maneuver)
                previewOnly -> getString(R.string.road_nav_entry)
                state.arrived -> getString(R.string.road_nav_arrived)
                maneuver == null -> getString(if (current.isComplete) R.string.road_nav_finish else R.string.road_nav_until_gap)
                else -> state.instruction.substringBefore(". Далее — ")
            }
            navigationRoad.isVisible = preview != null || street.isNotBlank()
            navigationRoad.text = if (preview != null) getString(R.string.road_nav_preview_gps) else street
            navigationStats.isVisible = true
            navigationStageLabel.isVisible = true
            navigationStageLabel.text = when {
                preview != null -> getString(R.string.road_nav_preview)
                entryMeters != null -> getString(R.string.road_nav_departure, formatDistance(entryMeters))
                state.arrived -> getString(R.string.road_nav_arrived)
                leg?.kind == NavigationLegKind.APPROACH -> getString(R.string.road_nav_approach)
                leg?.kind == NavigationLegKind.TRANSFER -> getString(R.string.road_nav_transfer)
                current.returning -> getString(R.string.road_nav_return)
                else -> getString(R.string.road_nav_short_work)
            }
            val seconds = if (state.arrived) 0.0 else current.secondsLeft(state.confirmedDistanceMeters)
            navigationDuration.text = getString(R.string.road_nav_minute, ceil(seconds / 60.0).roundToInt())
            navigationRemaining.text = formatDistance(state.remainingDistanceMeters)
            navigationArrival.text = if (preview == null && current.isComplete) {
                LocalTime.now().plusSeconds(seconds.toLong()).format(clockFormat)
            } else "—"
        }
    }

    private fun showStatus(@StringRes message: Int, @StringRes action: Int? = null, run: (() -> Unit)? = null) {
        with(binding) {
            navigationInstruction.setText(message)
            navigationArrow.scaleX = 1f
            navigationArrow.setImageResource(if (action != null) R.drawable.road_nav_alert else R.drawable.road_nav_enter)
            navigationDistance.isVisible = false
            navigationRoad.isVisible = false
            navigationStageLabel.isVisible = false
            navigationStats.isVisible = false
            navigationStage.isVisible = action == null
            navigationStage.setText(R.string.road_nav_open)
            navigationRetry.isVisible = action != null && run != null
            if (action != null && run != null) {
                navigationRetry.setText(action)
                navigationRetry.setOnClickListener { run() }
            }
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
        getPreferences(MODE_PRIVATE).edit().putBoolean("voice", voiceEnabled).apply()
        updateSoundIcon()
    }

    private fun updateSoundIcon() {
        binding.navigationSound.setImageResource(if (voiceEnabled) R.drawable.road_nav_volume else R.drawable.road_nav_mute)
        binding.navigationSound.contentDescription = getString(if (voiceEnabled) R.string.road_nav_mute else R.string.road_nav_unmute)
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
        binding.navigationCamera.contentDescription = getString(if (value) R.string.road_nav_overview else R.string.road_nav_follow)
        binding.navigationCamera.setImageResource(if (value) R.drawable.road_nav_overview else R.drawable.road_nav_follow)
        binding.navigationCamera.setColorFilter(if (value) 0xFF132D4A.toInt() else 0xFF145BEB.toInt())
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
