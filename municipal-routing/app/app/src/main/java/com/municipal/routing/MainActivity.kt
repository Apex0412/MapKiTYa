package com.municipal.routing

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.gson.JsonObject
import com.municipal.routing.databinding.ActivityWorkerBinding
import com.municipal.routing.worker.WorkerApi
import com.municipal.routing.worker.WorkerApiException
import com.municipal.routing.worker.WorkerLocationControls
import com.municipal.routing.worker.WorkerMap
import com.municipal.routing.worker.WorkerSession
import com.municipal.routing.worker.WorkerTask
import com.yandex.mapkit.MapKitFactory
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Mobile work inbox and map for the assigned executor. */
class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityWorkerBinding
    private lateinit var locationControls: WorkerLocationControls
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
    private var route: TaskRoute? = null
    private var loadingRouteId: Int? = null
    private var failedRouteId: Int? = null

    private val task: WorkerTask?
        get() = tasks.firstOrNull { it.id == selectedTaskId }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWorkerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        locationControls = WorkerLocationControls(this, binding.workerLocation, binding.workerLocationNotice) { workMap }
        selectedTaskId = savedInstanceState?.getInt(SELECTED_TASK, -1)?.takeIf { it >= 0 }

        binding.workerAction.setOnClickListener { handlePrimaryAction() }
        binding.workerQueue.setOnClickListener { showTaskList() }
        binding.workerFitMap.setOnClickListener {
            locationControls.cancelCentering()
            workMap?.fit()
        }
        binding.workerReadMore.setOnClickListener { showFullInstructions() }
        binding.workerCode.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_GO) {
                handlePrimaryAction()
                true
            } else {
                false
            }
        }

        render()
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
        if (signedIn == true) startMap()
    }

    override fun onStop() {
        stopMap()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        locationControls.onResume()
    }

    override fun onPause() {
        locationControls.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        selectedTaskId?.let { outState.putInt(SELECTED_TASK, it) }
        super.onSaveInstanceState(outState)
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
                    needsRoute(selected) && routeFeatures(selected).isEmpty() -> loadRoute(retry = true)
                    isOutboundRoundTrip(selected) -> {
                        updateTask(api.leg(selected.id, "return"))
                        loadRoute()
                    }
                    else -> updateTask(api.status(selected.id, "completed"))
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
            loadingRouteId = null
            failedRouteId = null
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

    private suspend fun loadRoute(retry: Boolean = false) {
        val selected = task?.takeIf(::needsRoute) ?: return
        if (!retry && (routeFeatures(selected).isNotEmpty() || failedRouteId == selected.id)) return

        loadingRouteId = selected.id
        failedRouteId = null
        render()
        try {
            val paths = api.route(selected.id)
            route = TaskRoute(selected.id, paths)
            if (routeFeatures(selected).isEmpty()) failedRouteId = selected.id
        } catch (failure: IOException) {
            if (failure is WorkerApiException && failure.statusCode == 401) {
                throw failure
            }
            failedRouteId = selected.id
        } finally {
            loadingRouteId = null
        }
    }

    private fun needsRoute(selected: WorkerTask): Boolean = selected.status == "in_progress" &&
        selected.features.any { feature ->
            feature.getAsJsonObject("geometry")?.get("type")?.asString in ROUTABLE_GEOMETRY
        }

    private fun isOutboundRoundTrip(selected: WorkerTask): Boolean =
        selected.roundTrip && selected.routeLeg != "return" && needsRoute(selected)

    private fun routeFeatures(selected: WorkerTask): List<JsonObject> =
        route?.takeIf { it.taskId == selected.id }?.features.orEmpty().filter { feature ->
            feature.getAsJsonObject("properties")?.get("direction")?.asString == selected.routeLeg
        }

    private fun render() {
        val selected = task
        val authenticated = signedIn == true
        val activeCount = tasks.count { it.status != "completed" }
        val routeRequired = selected?.let(::needsRoute) == true
        val currentRoute = if (routeRequired && selected != null) routeFeatures(selected) else emptyList()
        val loadingRoute = selected != null && routeRequired && loadingRouteId == selected.id
        val routeFailed = selected != null && routeRequired && failedRouteId == selected.id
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
                loadingRoute -> R.string.worker_route_loading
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

        val displayedError = error ?: if (routeFailed) getString(R.string.worker_route_failed) else null
        binding.workerError.isVisible = displayedError != null
        binding.workerError.text = displayedError
        binding.workerAction.isEnabled = !busy && !loadingRoute
        binding.workerAction.isVisible = selected?.status != "completed" || busy
        binding.workerAction.setText(
            when {
                loadingRoute -> R.string.worker_route_loading
                busy -> R.string.worker_processing
                !authenticated -> R.string.worker_sign_in
                selected?.status == "assigned" -> R.string.worker_start
                routeRequired && currentRoute.isEmpty() -> R.string.worker_route_retry
                selected?.status == "in_progress" && isOutboundRoundTrip(selected) -> R.string.worker_route_start_return
                selected?.status == "in_progress" -> R.string.worker_complete
                else -> R.string.worker_refresh
            },
        )

        val visibleFeatures = if (routeRequired) currentRoute else selected?.features.orEmpty()
        val visibleLeg = if (currentRoute.isNotEmpty()) selected?.routeLeg else null
        binding.workerFitMap.isVisible = workMap?.render(visibleFeatures, visibleLeg) == true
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
                if (task?.let(::needsRoute) == true) runAction { loadRoute() }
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
        const val POLL_DELAY_MS = 8_000L
        const val YANDEX_MAPS_TERMS = "https://yandex.ru/legal/maps_termsofuse"
        const val YANDEX_MAPKIT_TERMS = "https://yandex.ru/legal/maps_api/ru/"
        val ROUTABLE_GEOMETRY = setOf("LineString", "MultiLineString", "Polygon", "MultiPolygon")
    }

    private data class TaskRoute(val taskId: Int, val features: List<JsonObject>)
}
