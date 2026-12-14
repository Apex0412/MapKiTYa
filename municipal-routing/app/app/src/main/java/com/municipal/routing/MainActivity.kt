package com.municipal.routing

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.municipal.routing.databinding.ActivityWorkerBinding
import com.municipal.routing.worker.ApproachOrigin
import com.municipal.routing.worker.NativeWorkerRoute
import com.municipal.routing.worker.WorkerApi
import com.municipal.routing.worker.WorkerApiException
import com.municipal.routing.worker.WorkerDrivingRouter
import com.municipal.routing.worker.WorkerLocationControls
import com.municipal.routing.worker.WorkerMap
import com.municipal.routing.worker.WorkerProgressControls
import com.municipal.routing.worker.WorkerRouteCache
import com.municipal.routing.worker.WorkerRoutePoint
import com.municipal.routing.worker.WorkerSession
import com.municipal.routing.worker.WorkerTask
import com.municipal.routing.worker.buildWorkerRoute
import com.municipal.routing.worker.hasWorkerLines
import com.municipal.routing.worker.workerLines
import com.yandex.mapkit.MapKitFactory
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Mobile work inbox and map for the assigned executor. */
class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityWorkerBinding
    private lateinit var locationControls: WorkerLocationControls
    private lateinit var progressControls: WorkerProgressControls
    private val api by lazy { WorkerApi(this) }
    private var workMap: WorkerMap? = null
    private var initializedMap = false
    private var startedMap = false
    private var loadedMap = false
    private val requests = Mutex()
    private var signedIn: Boolean? = null
    private var executorName: String? = null
    private var tasks: List<WorkerTask> = emptyList()
    private var selectedTaskId: Int? = null
    private var receivedTaskList = false
    private var busy = false
    private var error: String? = null
    private val routeCache by lazy { WorkerRouteCache(this, BuildConfig.BACKEND_URL) }
    private val drivingRouter by lazy { WorkerDrivingRouter() }
    private var route: TaskRoute? = null
    private var routeJob: Job? = null
    private var loadingRoute: RouteSource? = null
    private var failedRoute: RouteSource? = null
    private var foreground = false
    private var approach: TaskApproach? = null
    private var approachRequest: Job? = null
    private var taskPanelCollapsed = false
    private var renderedTaskPanel: Pair<Boolean, Boolean>? = null

    private val task: WorkerTask?
        get() = tasks.firstOrNull { it.id == selectedTaskId }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWorkerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        locationControls = WorkerLocationControls(
            this, binding.workerLocation, binding.workerLocationNotice,
            onPermissionChanged = ::onApproachPermissionChanged,
            map = { workMap },
        )
        progressControls = WorkerProgressControls(
            this, binding.workerProgress, binding.workerProgressLabel, binding.workerProgressBar,
            binding.workerProgressPermission, api, locationControls::requestPreciseForProgress,
        )
        selectedTaskId = savedInstanceState?.getInt(SELECTED_TASK, -1)?.takeIf { it >= 0 }
        taskPanelCollapsed = savedInstanceState?.getBoolean(TASK_PANEL_COLLAPSED)
            ?: getPreferences(MODE_PRIVATE).getBoolean(TASK_PANEL_COLLAPSED, false)
        bindTaskPanelGesture()

        binding.workerAction.setOnClickListener { handlePrimaryAction() }
        binding.workerQueue.setOnClickListener { showTaskList() }
        binding.workerFitMap.setOnClickListener {
            locationControls.cancelCentering()
            workMap?.fit()
        }
        binding.workerReadMore.setOnClickListener { showFullInstructions() }
        binding.workerRouteRetry.setOnClickListener { loadRoute(retry = true) }
        binding.workerApproachAction.setOnClickListener {
            when (approach?.phase) {
                ApproachPhase.Permission, ApproachPhase.Disabled -> locationControls.requestLocationForApproach()
                else -> {
                    clearApproach()
                    render()
                }
            }
        }
        binding.workerCode.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_GO) {
                handlePrimaryAction()
                true
            } else {
                false
            }
        }

        render()
        lifecycleScope.launch(Dispatchers.IO) { routeCache.pruneExpired() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                refresh(checkSession = true)
                while (true) {
                    delay(POLL_DELAY_MS)
                    if (!busy && signedIn != false) refresh(checkSession = signedIn == null)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (signedIn == true) {
            startMap()
            loadRoute()
        }
    }

    override fun onStop() {
        cancelRouteLoad()
        stopMap()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        locationControls.onResume()
        progressControls.onResume()
        onApproachPermissionChanged()
    }

    override fun onPause() {
        foreground = false
        if (approachRequest != null) clearApproach()
        progressControls.onPause()
        locationControls.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        selectedTaskId?.let { outState.putInt(SELECTED_TASK, it) }
        outState.putBoolean(TASK_PANEL_COLLAPSED, taskPanelCollapsed)
        super.onSaveInstanceState(outState)
    }

    private fun bindTaskPanelGesture() {
        var initialY = 0f
        binding.workerTaskHandle.setOnTouchListener { _, event ->
            if (signedIn != true || task == null) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> initialY = event.rawY
                MotionEvent.ACTION_UP -> {
                    val delta = event.rawY - initialY
                    if (delta >= panelDp(24) && !taskPanelCollapsed) setTaskPanelCollapsed(true)
                    if (delta <= -panelDp(24) && taskPanelCollapsed) setTaskPanelCollapsed(false)
                }
            }
            true
        }
    }

    private fun setTaskPanelCollapsed(collapsed: Boolean) {
        if (signedIn != true || task == null || taskPanelCollapsed == collapsed) return
        taskPanelCollapsed = collapsed
        getPreferences(MODE_PRIVATE).edit().putBoolean(TASK_PANEL_COLLAPSED, collapsed).apply()
        renderTaskPanel(true)
    }

    private fun renderTaskPanel(hasTask: Boolean) {
        val collapsed = hasTask && taskPanelCollapsed
        val state = hasTask to collapsed
        if (renderedTaskPanel == state) return
        renderedTaskPanel = state
        binding.workerTaskPanelContent.isVisible = !collapsed
        val panel = binding.workerTaskPanel
        panel.setPaddingRelative(panel.paddingStart, panelDp(if (hasTask) 3 else 10), panel.paddingEnd, panelDp(if (collapsed) 6 else 14))

        val handle = binding.workerTaskHandle
        handle.layoutParams = handle.layoutParams.apply { height = panelDp(if (hasTask) 48 else 15) }
        handle.isFocusable = hasTask
        handle.importantForAccessibility = if (hasTask) View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO
        handle.contentDescription = if (hasTask) getString(if (collapsed) R.string.worker_expand_task else R.string.worker_collapse_task) else null
        ViewCompat.removeAccessibilityAction(handle, AccessibilityActionCompat.ACTION_EXPAND.id)
        ViewCompat.removeAccessibilityAction(handle, AccessibilityActionCompat.ACTION_COLLAPSE.id)
        if (hasTask) {
            val action = if (collapsed) AccessibilityActionCompat.ACTION_EXPAND else AccessibilityActionCompat.ACTION_COLLAPSE
            ViewCompat.replaceAccessibilityAction(handle, action, handle.contentDescription) { _, _ ->
                setTaskPanelCollapsed(!collapsed)
                true
            }
        }
    }

    private fun panelDp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun createMap() {
        initializedMap = true
        if (BuildConfig.MAPKIT_KEY.isBlank()) {
            binding.workerMapMessage.setText(R.string.worker_map_unavailable)
            return
        }
        MapKitFactory.initialize(this)
        workMap = WorkerMap(
            this,
            onMapLoaded = {
                loadedMap = true
                binding.workerMapMessage.isVisible = false
            },
            onLocationAvailable = locationControls::onLocationAvailable,
            onMapGesture = locationControls::cancelCentering,
        ).also { map ->
            binding.workerMapContainer.addView(
                map.view,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
            )
        }
    }

    private fun startMap() {
        if (!startedMap) workMap?.let { map ->
            map.start()
            startedMap = true
        }
    }

    private fun stopMap() {
        if (startedMap) {
            workMap?.stop()
            startedMap = false
        }
    }

    private fun handlePrimaryAction() {
        if (busy) return
        if (signedIn != true) {
            val code = binding.workerCode.text.toString().trim()
            if (code.isEmpty()) {
                error = getString(R.string.worker_enter_code)
                render()
                binding.workerCode.requestFocus()
                return
            }
            runAction {
                applySession(api.login(code))
                if (signedIn == true) {
                    hideKeyboard()
                    binding.workerCode.text.clear()
                    readTasks()
                }
            }
            return
        }

        val selected = task
        runAction {
            when (selected?.status) {
                "assigned" -> {
                    updateTask(api.status(selected.id, "in_progress"))
                    loadRoute()
                }
                "in_progress" -> when {
                    isOutboundRoundTrip(selected) -> {
                        updateTask(api.leg(selected.id, "return"))
                        loadRoute()
                    }
                    else -> {
                        updateTask(api.status(selected.id, "completed"))
                        loadRoute()
                    }
                }
                else -> readTasks()
            }
        }
    }

    private suspend fun refresh(checkSession: Boolean) {
        try {
            requests.withLock {
                if (checkSession) applySession(api.session())
                if (signedIn == true) readTasks()
                error = null
            }
        } catch (failure: IOException) {
            showFailure(failure)
        }
        render()
    }

    private fun runAction(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        render()
        lifecycleScope.launch {
            try {
                requests.withLock { action() }
            } catch (failure: IOException) {
                showFailure(failure)
            } finally {
                busy = false
                render()
            }
        }
    }

    private fun showFailure(failure: IOException) {
        if (failure is WorkerApiException && failure.statusCode == 401 && signedIn == true) {
            applySession(WorkerSession(authenticated = false, name = null))
            error = getString(R.string.worker_session_expired)
        } else {
            error = failure.message ?: getString(R.string.worker_unreachable)
        }
    }

    private fun applySession(session: WorkerSession) {
        signedIn = session.authenticated
        executorName = session.name
        if (!session.authenticated) {
            tasks = emptyList()
            selectedTaskId = null
            receivedTaskList = false
            route = null
            clearApproach()
            cancelRouteLoad()
            failedRoute = null
        }
    }

    private suspend fun readTasks() {
        val existing = tasks.map { it.id }.toSet()
        tasks = api.tasks().sortedBy { entry ->
            when (entry.status) {
                "in_progress" -> 0
                "assigned" -> 1
                else -> 2
            }
        }
        if (task == null) selectedTaskId = tasks.firstOrNull()?.id
        if (receivedTaskList && tasks.any { it.status == "assigned" && it.id !in existing }) {
            Toast.makeText(this, R.string.worker_new_task, Toast.LENGTH_SHORT).show()
        }
        receivedTaskList = true
        loadRoute()
    }

    private fun updateTask(updated: WorkerTask) {
        tasks = tasks.map { if (it.id == updated.id) updated else it }
        render()
    }

    private fun loadRoute(retry: Boolean = false) {
        val selected = task
        val source = routeSource(selected)
        if (source == null) {
            cancelRouteLoad()
            failedRoute = null
            route = null
            return
        }
        if (loadingRoute != null && loadingRoute != source) cancelRouteLoad()
        val existing = route?.takeIf { it.source == source }
        if (existing != null && (!retry || existing.isComplete)) return
        if (source == loadingRoute || (!retry && source == failedRoute)) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return

        loadingRoute = source
        failedRoute = null
        render()
        routeJob = lifecycleScope.launch {
            try {
                val lines = workerLines(source.features) ?: throw IOException("Invalid work geometry")
                val key = routeCache.key(source.worker, source.taskId, lines)
                val cached = withContext(Dispatchers.IO) { routeCache.load(key, lines) }
                if (cached == null && !startedMap) throw IOException("MapKit is unavailable")
                val outbound = cached ?: buildWorkerRoute(lines, drivingRouter::connect, drivingRouter::matchWork)
                if (cached == null && outbound.isComplete) {
                    val saved = withContext(Dispatchers.IO) {
                        runCatching { routeCache.store(key, outbound) }.getOrDefault(false)
                    }
                    if (!saved && selected?.roundTrip == true) throw IOException("Could not cache the outbound route")
                }
                if (loadingRoute === source) route = TaskRoute(source, outbound)
            } catch (_: IOException) {
                if (loadingRoute === source) failedRoute = source
            } finally {
                if (loadingRoute === source) {
                    loadingRoute = null
                    routeJob = null
                    render()
                }
            }
        }
    }

    private fun cancelRouteLoad() {
        loadingRoute = null
        routeJob?.cancel()
        routeJob = null
    }

    private fun onApproachPermissionChanged() {
        if (approach?.phase == ApproachPhase.Permission || approach?.phase == ApproachPhase.Disabled) clearApproach()
        if (foreground && signedIn == true) render()
    }

    private fun clearApproach() {
        val request = approachRequest
        approachRequest = null
        approach = null
        request?.cancel()
    }

    private fun updateApproach(source: RouteSource?, currentRoute: TaskRoute?, returning: Boolean) {
        val requested = source?.takeUnless { returning }
        if (approach?.source != requested) clearApproach()
        if (requested == null || !foreground || !startedMap) return
        val destination = currentRoute?.start() ?: workerLines(requested.features)?.firstOrNull()?.firstOrNull()
        if (approach?.destination != destination) clearApproach()
        if (approach != null) return
        if (destination == null) {
            approach = TaskApproach(requested, ApproachPhase.Failed)
            return
        }
        fun state(phase: ApproachPhase, feature: JsonObject? = null) = TaskApproach(requested, phase, feature, destination)
        approach = state(ApproachPhase.Locating)
        val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            val request = coroutineContext[Job]
            val result = try {
                when (val origin = locationControls.routeOrigin()) {
                    is ApproachOrigin.Ready -> {
                        approach = state(ApproachPhase.Building)
                        render()
                        val position = WorkerRoutePoint(origin.point.longitude, origin.point.latitude)
                        val routePoints = drivingRouter.approach(position, destination)
                        if (routePoints.isEmpty()) state(ApproachPhase.AtStart)
                        else state(ApproachPhase.Ready, approachFeature(routePoints))
                    }
                    ApproachOrigin.NeedsPrecisePermission -> state(ApproachPhase.Permission)
                    ApproachOrigin.LocationDisabled -> state(ApproachPhase.Disabled)
                    ApproachOrigin.Unavailable -> state(ApproachPhase.Unavailable)
                }
            } catch (_: IOException) {
                state(ApproachPhase.Failed)
            }
            if (approachRequest === request) {
                approachRequest = null
                approach = result
                render()
            }
        }
        approachRequest = job
        job.start()
    }

    private fun approachFeature(points: List<WorkerRoutePoint>): JsonObject = JsonObject().apply {
        addProperty("type", "Feature")
        add("geometry", JsonObject().apply {
            addProperty("type", "LineString")
            add("coordinates", JsonArray().apply {
                points.forEach { point ->
                    add(JsonArray().apply {
                        add(point.longitude)
                        add(point.latitude)
                    })
                }
            })
        })
        add("properties", JsonObject().apply { addProperty("kind", "approach") })
    }

    private fun renderApproach(visible: Boolean) {
        val phase = approach?.phase ?: ApproachPhase.Unavailable
        binding.workerApproach.isVisible = visible
        if (!visible) return
        val label = getString(when (phase) {
            ApproachPhase.Locating -> R.string.worker_approach_locating
            ApproachPhase.Permission -> R.string.worker_approach_permission
            ApproachPhase.Disabled -> R.string.worker_approach_disabled
            ApproachPhase.Building -> R.string.worker_approach_building
            ApproachPhase.Ready -> R.string.worker_approach_ready
            ApproachPhase.AtStart -> R.string.worker_approach_at_start
            ApproachPhase.Unavailable -> R.string.worker_approach_no_fix
            ApproachPhase.Failed -> R.string.worker_approach_failed
        })
        if (binding.workerApproachLabel.text != label) binding.workerApproachLabel.text = label
        binding.workerApproachAction.isVisible = phase !in setOf(ApproachPhase.Locating, ApproachPhase.Building)
        binding.workerApproachAction.setText(when (phase) {
            ApproachPhase.Permission -> R.string.worker_approach_allow
            ApproachPhase.Disabled -> R.string.worker_location_settings
            ApproachPhase.Ready, ApproachPhase.AtStart -> R.string.worker_approach_rebuild
            else -> R.string.worker_approach_retry
        })
    }

    private fun needsRoute(selected: WorkerTask): Boolean =
        selected.status == "in_progress" && hasWorkerLines(selected.features)

    private fun routeSource(selected: WorkerTask?): RouteSource? =
        selected?.takeIf(::needsRoute)?.let {
            val worker = it.executorId?.let { id -> "id:$id" } ?: "name:${executorName.orEmpty()}"
            RouteSource(it.id, worker, it.features)
        }

    private fun isOutboundRoundTrip(selected: WorkerTask): Boolean =
        selected.roundTrip && selected.routeLeg != "return" && needsRoute(selected)

    private fun render() {
        val selected = task
        val authenticated = signedIn == true
        renderTaskPanel(authenticated && selected != null)
        val activeCount = tasks.count { it.status != "completed" }
        val source = routeSource(selected)
        val displayRoute = route?.takeIf { it.source == source }
        val returning = selected?.routeLeg == "return"
        val currentRoute = displayRoute?.features(returning).orEmpty()
        val loading = source != null && loadingRoute == source
        val routeFailed = source != null && failedRoute == source
        val partialRoute = displayRoute?.isComplete == false
        binding.workerHeader.isVisible = authenticated
        binding.workerEntry.isVisible = !authenticated
        binding.workerMapContainer.isVisible = authenticated
        if (authenticated) {
            if (!initializedMap) createMap()
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) startMap()
        } else {
            stopMap()
        }
        binding.workerMapMessage.isVisible = authenticated && !loadedMap
        locationControls.setMapVisible(authenticated && workMap != null)
        binding.workerIdentity.text = executorName ?: getString(R.string.worker_role)
        binding.workerQueue.isVisible = authenticated
        binding.workerQueue.isEnabled = !busy
        binding.workerQueue.text = if (activeCount > 0) getString(R.string.worker_jobs_count, activeCount) else getString(R.string.worker_jobs)
        binding.workerCode.isVisible = !authenticated
        binding.workerCode.isEnabled = !busy
        binding.workerState.isVisible = selected != null
        binding.workerState.text = selected?.let {
            getString(when {
                loading -> R.string.worker_route_loading
                partialRoute -> R.string.worker_route_partial
                currentRoute.isNotEmpty() && it.routeLeg == "return" -> R.string.worker_route_back
                currentRoute.isNotEmpty() && it.roundTrip -> R.string.worker_route_outbound
                currentRoute.isNotEmpty() -> R.string.worker_route_ready
                else -> statusLabel(it.status)
            })
        }.orEmpty()
        val amberBadge = selected?.status == "assigned" || selected?.routeLeg == "return"
        binding.workerState.setTextColor(ContextCompat.getColor(this, if (amberBadge) R.color.worker_phase_amber_ink else R.color.worker_phase_ink))
        binding.workerState.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (amberBadge) R.color.worker_phase_amber else R.color.worker_phase_mint),
        )
        binding.workerTitle.text = selected?.title ?: getString(if (authenticated) R.string.worker_no_jobs else R.string.worker_sign_in_title)

        val instructions = when {
            selected != null -> selected.instructions
            authenticated -> getString(R.string.worker_wait_dispatcher)
            else -> getString(R.string.worker_sign_in_help)
        }
        binding.workerInstructions.text = instructions
        binding.workerInstructions.isVisible = instructions.isNotBlank()
        binding.workerReadMore.isVisible = false
        if (selected != null) {
            binding.workerInstructions.post {
                val view = binding.workerInstructions
                val lastLine = view.lineCount - 1
                binding.workerReadMore.isVisible = task == selected && lastLine >= 0 &&
                    (view.layout?.getEllipsisCount(lastLine) ?: 0) > 0
            }
        }

        val displayedError = error ?: when {
            routeFailed -> getString(R.string.worker_route_failed)
            partialRoute && !loading -> getString(R.string.worker_route_partial_help)
            else -> null
        }
        binding.workerError.isVisible = displayedError != null
        binding.workerError.text = displayedError
        binding.workerRouteRetry.isVisible = routeFailed || (partialRoute && !loading)
        binding.workerRouteRetry.isEnabled = !busy
        binding.workerAction.isEnabled = !busy
        binding.workerAction.isVisible = selected?.status != "completed" || busy
        binding.workerAction.setText(
            when {
                busy -> R.string.worker_processing
                !authenticated -> R.string.worker_sign_in
                selected?.status == "assigned" -> R.string.worker_start
                selected?.status == "in_progress" && isOutboundRoundTrip(selected) -> R.string.worker_route_start_return
                selected?.status == "in_progress" -> R.string.worker_complete
                else -> R.string.worker_refresh
            },
        )

        updateApproach(source, displayRoute, returning)
        renderApproach(source != null && !returning && workMap != null)
        val visibleFeatures = listOfNotNull(approach?.feature) + currentRoute.ifEmpty { selected?.features.orEmpty() }
        val visibleLeg = if (currentRoute.isNotEmpty()) selected?.routeLeg else null
        binding.workerFitMap.isVisible = workMap?.render(visibleFeatures, visibleLeg) == true
        binding.workerFitMap.setText(if (source != null) R.string.worker_fit_route else R.string.worker_fit_map)
        progressControls.setTask(selected.takeIf { authenticated })
    }

    private fun showTaskList() {
        val snapshot = tasks
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.worker_jobs)
            .setPositiveButton(R.string.worker_close, null)
            .setNegativeButton(R.string.worker_about) { _, _ -> showAbout() }
            .setNeutralButton(R.string.worker_logout) { _, _ ->
                runAction {
                    api.logout()
                    applySession(WorkerSession(authenticated = false, name = null))
                }
            }
        if (snapshot.isEmpty()) {
            dialog.setMessage(R.string.worker_wait_dispatcher)
        } else {
            val labels = snapshot.map { getString(R.string.worker_task_list_item, it.title, getString(statusLabel(it.status))) }
            dialog.setItems(labels.toTypedArray()) { _, position ->
                selectedTaskId = snapshot[position].id
                render()
                loadRoute()
            }
        }
        dialog.show()
    }

    private fun showAbout() {
        val labels = arrayOf(getString(R.string.worker_map_terms), getString(R.string.worker_mapkit_terms))
        val links = arrayOf(YANDEX_MAPS_TERMS, YANDEX_MAPKIT_TERMS)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.worker_about)
            .setItems(labels) { _, position ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(links[position])))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(this, R.string.worker_link_unavailable, Toast.LENGTH_SHORT).show()
                }
            }
            .setPositiveButton(R.string.worker_close, null)
            .show()
    }

    private fun showFullInstructions() {
        task?.let { selected ->
            MaterialAlertDialogBuilder(this)
                .setTitle(selected.title)
                .setMessage(selected.instructions)
                .setPositiveButton(R.string.worker_close, null)
                .show()
        }
    }

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(binding.workerCode.windowToken, 0)
        binding.workerCode.clearFocus()
    }

    @StringRes
    private fun statusLabel(status: String): Int = when (status) {
        "in_progress" -> R.string.worker_in_progress
        "completed" -> R.string.worker_completed
        else -> R.string.worker_assigned
    }

    private companion object {
        const val SELECTED_TASK = "selected_worker_task"
        const val TASK_PANEL_COLLAPSED = "worker_task_panel_collapsed"
        const val POLL_DELAY_MS = 8_000L
        const val YANDEX_MAPS_TERMS = "https://yandex.ru/legal/maps_termsofuse"
        const val YANDEX_MAPKIT_TERMS = "https://yandex.ru/legal/maps_api/ru/"
    }

    private data class RouteSource(val taskId: Int, val worker: String, val features: List<JsonObject>)

    private enum class ApproachPhase { Locating, Permission, Disabled, Building, Ready, AtStart, Unavailable, Failed }

    private data class TaskApproach(
        val source: RouteSource,
        val phase: ApproachPhase,
        val feature: JsonObject? = null,
        val destination: WorkerRoutePoint? = null,
    )

    private class TaskRoute(val source: RouteSource, private val route: NativeWorkerRoute) {
        private val outbound = route.features(returning = false)
        private val inbound by lazy { route.features(returning = true) }
        val isComplete: Boolean get() = route.isComplete

        fun features(returning: Boolean): List<JsonObject> = if (returning) inbound else outbound

        fun start(): WorkerRoutePoint? = route.start(returning = false)
    }
}
