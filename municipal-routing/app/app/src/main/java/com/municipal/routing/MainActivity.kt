package com.municipal.routing

import android.app.Activity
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
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.municipal.routing.databinding.ActivityWorkerBinding
import com.municipal.routing.navigation.RoadNavigationActivity
import com.municipal.routing.worker.ApproachOrigin
import com.municipal.routing.worker.NativeWorkerRoute
import com.municipal.routing.worker.WorkerApi
import com.municipal.routing.worker.WorkerApiException
import com.municipal.routing.worker.WorkerDrivingRouter
import com.municipal.routing.worker.WorkerLocationControls
import com.municipal.routing.worker.WorkerMap
import com.municipal.routing.worker.WorkerProgressControls
import com.municipal.routing.worker.WorkerProfileEditor
import com.municipal.routing.worker.WorkerRole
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
    private lateinit var profileEditor: WorkerProfileEditor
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
    private var loginRole = WorkerRole.WORKER
    private var legacySignIn = false
    private var checkedInitialRole = false
    private var dispatcherOpen = false

    private val dispatcherLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        dispatcherOpen = false
        if (result.resultCode == Activity.RESULT_OK) {
            loginRole = WorkerRole.DISPATCHER
            legacySignIn = false
            binding.workerSignInRole.check(R.id.workerLoginRoleDispatcher)
            applySession(WorkerSession(authenticated = false, name = null))
            render()
        } else {
            finish()
        }
    }

    private val task: WorkerTask?
        get() = tasks.firstOrNull { it.id == selectedTaskId }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWorkerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        profileEditor = WorkerProfileEditor(this, api, onSaved = { profile ->
            executorName = profile.name
            render()
            Toast.makeText(this, R.string.worker_profile_saved, Toast.LENGTH_SHORT).show()
        }, onSessionExpired = ::expireWorkerSession)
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
        loginRole = if (savedInstanceState?.getString(LOGIN_ROLE) == WorkerRole.DISPATCHER.name) WorkerRole.DISPATCHER else WorkerRole.WORKER
        legacySignIn = savedInstanceState?.getBoolean(LEGACY_SIGN_IN) == true && loginRole == WorkerRole.WORKER
        dispatcherOpen = savedInstanceState?.getBoolean(DISPATCHER_OPEN) == true
        checkedInitialRole = dispatcherOpen
        bindTaskPanelGesture()
        bindSignIn()

        binding.workerAction.setOnClickListener { handlePrimaryAction() }
        binding.workerQueue.setOnClickListener { showTaskList() }
        binding.workerNavigation.setOnClickListener {
            task?.takeIf { it.status == "in_progress" && hasWorkerLines(it.features) }?.let {
                startActivity(RoadNavigationActivity.intent(this, it.id))
            }
        }
        binding.workerProfileButton.setOnClickListener { if (signedIn == true) profileEditor.show() }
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
        outState.putString(LOGIN_ROLE, loginRole.name)
        outState.putBoolean(LEGACY_SIGN_IN, legacySignIn)
        outState.putBoolean(DISPATCHER_OPEN, dispatcherOpen)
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
        val bottomPadding = panelDp(if (collapsed) 10 else if (hasTask) 16 else 14)
        panel.setPaddingRelative(panel.paddingStart, panelDp(if (hasTask) 0 else 10), panel.paddingEnd, bottomPadding)

        val handle = binding.workerTaskHandle
        handle.layoutParams = handle.layoutParams.apply { height = panelDp(if (collapsed) 44 else if (hasTask) 32 else 15) }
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

    private fun bindSignIn() {
        binding.workerSignInRole.check(if (loginRole == WorkerRole.DISPATCHER) R.id.workerLoginRoleDispatcher else R.id.workerLoginRoleWorker)
        binding.workerSignInRole.addOnButtonCheckedListener { _, checked, enabled ->
            if (!enabled || signedIn == true) return@addOnButtonCheckedListener
            loginRole = if (checked == R.id.workerLoginRoleDispatcher) WorkerRole.DISPATCHER else WorkerRole.WORKER
            legacySignIn = false
            binding.workerPassword.text.clear()
            binding.workerCode.text.clear()
            error = null
            render()
        }
        binding.workerLegacySignIn.setOnClickListener {
            legacySignIn = !legacySignIn
            binding.workerPassword.text.clear()
            binding.workerCode.text.clear()
            error = null
            render()
        }
        listOf(binding.workerCode, binding.workerPassword).forEach { field ->
            field.setOnEditorActionListener { _, action, _ ->
                if (action != EditorInfo.IME_ACTION_GO) return@setOnEditorActionListener false
                handlePrimaryAction()
                true
            }
        }
    }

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
            submitSignIn()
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

    private fun submitSignIn() {
        val role = loginRole
        val useCode = legacySignIn && role == WorkerRole.WORKER
        val code = binding.workerCode.text.toString().trim()
        val username = binding.workerUsername.text.toString().trim()
        val password = binding.workerPassword.text.toString()
        val missing = when {
            useCode && code.isEmpty() -> R.string.worker_enter_code to binding.workerCode
            !useCode && username.isEmpty() -> R.string.worker_enter_username to binding.workerUsername
            !useCode && password.isBlank() -> R.string.worker_enter_password to binding.workerPassword
            else -> null
        }
        if (missing != null) {
            error = getString(missing.first)
            render()
            missing.second.requestFocus()
            return
        }
        runAction {
            val session = try {
                if (useCode) api.login(code) else api.login(username, password, role)
            } catch (failure: IOException) {
                error = getString(when ((failure as? WorkerApiException)?.statusCode) {
                    0 -> R.string.worker_unreachable
                    401, 403 -> if (useCode) R.string.worker_code_invalid else R.string.worker_login_invalid
                    429 -> R.string.worker_login_limited
                    else -> R.string.worker_login_error
                })
                return@runAction
            }
            if (!session.authenticated || (role == WorkerRole.DISPATCHER && session.role != WorkerRole.DISPATCHER) ||
                (role == WorkerRole.WORKER && session.role == WorkerRole.DISPATCHER)
            ) {
                error = getString(R.string.worker_login_error)
                return@runAction
            }
            hideKeyboard()
            binding.workerCode.text.clear()
            binding.workerPassword.text.clear()
            checkedInitialRole = true
            applySession(session)
            if (signedIn == true) readTasks()
        }
    }

    private suspend fun refresh(checkSession: Boolean) {
        try {
            requests.withLock {
                if (checkSession && !dispatcherOpen) {
                    val session = if (checkedInitialRole) api.session() else api.currentSession()
                    checkedInitialRole = true
                    applySession(session)
                }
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
            expireWorkerSession()
        } else {
            error = failure.message ?: getString(R.string.worker_unreachable)
        }
    }

    private fun expireWorkerSession() {
        applySession(WorkerSession(authenticated = false, name = null))
        error = getString(R.string.worker_session_expired)
        render()
    }

    private fun applySession(session: WorkerSession) {
        if (session.authenticated && session.role == WorkerRole.DISPATCHER) {
            if (dispatcherOpen) return
            applySession(WorkerSession(authenticated = false, name = null))
            dispatcherOpen = true
            render()
            dispatcherLauncher.launch(Intent(this, DispatcherUsersActivity::class.java))
            return
        }
        signedIn = session.authenticated
        executorName = session.name
        if (!session.authenticated) {
            profileEditor.dismiss()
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
                val origin = locationControls.routeOrigin {
                    if (approachRequest === request) {
                        approach = state(ApproachPhase.Unavailable)
                        render()
                    }
                }
                when (origin) {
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
        if (binding.workerHeader.isVisible != authenticated) applyHomeAppearance(authenticated)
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
        val jobsLabel = if (activeCount > 0) getString(R.string.worker_jobs_count, activeCount) else getString(R.string.worker_jobs)
        binding.workerQueue.contentDescription = jobsLabel
        binding.workerQueue.tooltipText = jobsLabel
        binding.workerProfileButton.isVisible = authenticated
        binding.workerProfileButton.isEnabled = !busy
        renderSignIn(authenticated)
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
        val amberBadge = routeFailed || partialRoute
        binding.workerState.setTextColor(ContextCompat.getColor(this, if (amberBadge) R.color.worker_phase_amber_ink else R.color.worker_home_teal))
        binding.workerState.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (amberBadge) R.color.worker_phase_amber else R.color.worker_home_teal_soft),
        )
        val title = selected?.title ?: getString(when {
            authenticated -> R.string.worker_no_jobs
            loginRole == WorkerRole.DISPATCHER -> R.string.worker_sign_in_dispatcher_title
            else -> R.string.worker_sign_in_title
        })
        val titleChanged = binding.workerTitle.text != title
        if (titleChanged) binding.workerTitle.text = title
        binding.workerTitle.textSize = if (selected != null) 18f else 27f
        binding.workerTitle.maxLines = if (selected != null) 1 else 2

        val instructions = when {
            selected != null -> selected.instructions
            authenticated -> getString(R.string.worker_wait_dispatcher)
            loginRole == WorkerRole.DISPATCHER -> ""
            !legacySignIn -> getString(R.string.worker_sign_in_worker_help)
            else -> getString(R.string.worker_sign_in_help)
        }
        val instructionsChanged = binding.workerInstructions.text != instructions
        if (instructionsChanged) binding.workerInstructions.text = instructions
        binding.workerInstructions.textSize = if (selected != null) 13f else 15f
        binding.workerInstructions.maxLines = if (selected != null) 1 else 3
        binding.workerInstructions.isVisible = instructions.isNotBlank()
        if (selected == null || titleChanged || instructionsChanged) binding.workerReadMore.isVisible = false
        if (selected != null) {
            binding.workerInstructions.post {
                binding.workerReadMore.isVisible = task == selected &&
                    (isEllipsized(binding.workerInstructions) || isEllipsized(binding.workerTitle))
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
        binding.workerAction.isVisible = !dispatcherOpen && (selected?.status != "completed" || busy)
        renderHomeActions(authenticated, source != null)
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
        val fitLabel = getString(if (source != null) R.string.worker_fit_route else R.string.worker_fit_map)
        binding.workerFitMap.contentDescription = fitLabel
        binding.workerFitMap.tooltipText = fitLabel
        progressControls.setTask(selected.takeIf { authenticated })
    }

    private fun applyHomeAppearance(authenticated: Boolean) {
        val statusBar = ContextCompat.getColor(this, if (authenticated) R.color.worker_home_surface else R.color.worker_background)
        val navigationBar = ContextCompat.getColor(this, if (authenticated) R.color.worker_home_surface else R.color.worker_sheet_surface)
        window.statusBarColor = statusBar
        window.navigationBarColor = navigationBar
        WindowInsetsControllerCompat(window, binding.root).isAppearanceLightStatusBars = authenticated
        binding.root.setBackgroundColor(ContextCompat.getColor(this, if (authenticated) R.color.worker_home_background else R.color.worker_background))
        binding.workerMapSpace.setBackgroundColor(ContextCompat.getColor(this, if (authenticated) R.color.worker_home_background else R.color.worker_input))
        binding.workerTaskPanel.setBackgroundResource(if (authenticated) R.drawable.worker_home_sheet else R.drawable.worker_sheet_background)
        val sidePadding = panelDp(if (authenticated) 16 else 22)
        val panel = binding.workerTaskPanel
        panel.setPaddingRelative(sidePadding, panel.paddingTop, sidePadding, panel.paddingBottom)
    }

    private fun renderHomeActions(authenticated: Boolean, canNavigate: Boolean) {
        val showNavigation = authenticated && canNavigate
        binding.workerNavigation.isVisible = showNavigation
        binding.workerNavigation.isEnabled = !busy
        val stacked = showNavigation && resources.configuration.fontScale >= 1.3f
        binding.workerActionRow.orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        listOf(binding.workerNavigation, binding.workerAction).forEach { button ->
            val navigation = button === binding.workerNavigation
            val minHeight = panelDp(if (authenticated) 48 else 58)
            val height = if (stacked) LinearLayout.LayoutParams.WRAP_CONTENT else minHeight
            val width = if (stacked) LinearLayout.LayoutParams.MATCH_PARENT else 0
            val endMargin = if (navigation && !stacked) panelDp(8) else 0
            val topMargin = if (!navigation && stacked) panelDp(6) else 0
            val params = button.layoutParams as LinearLayout.LayoutParams
            button.minimumHeight = minHeight
            if (params.width != width || params.height != height || params.marginEnd != endMargin || params.topMargin != topMargin) {
                button.layoutParams = params.apply {
                    this.width = width
                    this.height = height
                    marginEnd = endMargin
                    this.topMargin = topMargin
                    weight = if (stacked) 0f else if (navigation) 1.1f else 1f
                }
            }
        }
        val action = binding.workerAction
        action.backgroundTintList = when {
            showNavigation -> ColorStateList.valueOf(ContextCompat.getColor(this, R.color.worker_home_blue_soft))
            authenticated -> ContextCompat.getColorStateList(this, R.color.worker_home_primary_background)
            else -> ColorStateList.valueOf(ContextCompat.getColor(this, R.color.worker_mint))
        }
        val actionColor = when {
            showNavigation -> ColorStateList.valueOf(ContextCompat.getColor(this, R.color.worker_home_blue))
            authenticated -> requireNotNull(ContextCompat.getColorStateList(this, R.color.worker_home_primary_foreground))
            else -> ColorStateList.valueOf(ContextCompat.getColor(this, R.color.worker_mint_ink))
        }
        action.setTextColor(actionColor)
        if (authenticated) action.icon = null else if (action.icon == null) action.setIconResource(R.drawable.ic_worker_forward)
    }

    private fun renderSignIn(authenticated: Boolean) {
        val show = !authenticated && !dispatcherOpen
        val codeMode = loginRole == WorkerRole.WORKER && legacySignIn
        binding.workerSignInRole.isVisible = show
        binding.workerLoginRoleWorker.isEnabled = !busy
        binding.workerLoginRoleDispatcher.isEnabled = !busy
        val selected = ContextCompat.getColor(this, R.color.worker_phase_mint)
        val plain = ContextCompat.getColor(this, R.color.worker_sheet_surface)
        binding.workerLoginRoleWorker.backgroundTintList = ColorStateList.valueOf(if (loginRole == WorkerRole.WORKER) selected else plain)
        binding.workerLoginRoleDispatcher.backgroundTintList = ColorStateList.valueOf(if (loginRole == WorkerRole.DISPATCHER) selected else plain)
        binding.workerUsername.isVisible = show && !codeMode
        binding.workerPassword.isVisible = show && !codeMode
        binding.workerCode.isVisible = show && codeMode
        binding.workerUsername.isEnabled = !busy
        binding.workerPassword.isEnabled = !busy
        binding.workerCode.isEnabled = !busy
        binding.workerLegacySignIn.isVisible = show && loginRole == WorkerRole.WORKER
        binding.workerLegacySignIn.isEnabled = !busy
        binding.workerLegacySignIn.setText(if (codeMode) R.string.worker_login_with_password else R.string.worker_login_with_code)
    }

    private fun isEllipsized(text: android.widget.TextView): Boolean {
        val line = text.lineCount - 1
        return line >= 0 && (text.layout?.getEllipsisCount(line) ?: 0) > 0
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
            .hideSoftInputFromWindow(binding.root.windowToken, 0)
        currentFocus?.clearFocus()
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
        const val LOGIN_ROLE = "worker_login_role"
        const val LEGACY_SIGN_IN = "worker_legacy_sign_in"
        const val DISPATCHER_OPEN = "worker_dispatcher_open"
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
