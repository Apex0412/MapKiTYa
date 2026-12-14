package com.municipal.routing.ui

import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.municipal.routing.R
import com.municipal.routing.api.ApiClient
import com.municipal.routing.api.AssignRequest
import com.municipal.routing.api.BuildRoutesRequest
import com.municipal.routing.api.GridRequest
import com.municipal.routing.databinding.FragmentMapBinding
import com.municipal.routing.util.TractorColors
import com.yandex.mapkit.MapKitFactory
import com.yandex.mapkit.geometry.LinearRing
import com.yandex.mapkit.geometry.Point
import com.yandex.mapkit.geometry.Polygon
import com.yandex.mapkit.geometry.Polyline
import com.yandex.mapkit.map.CameraPosition
import com.yandex.mapkit.map.MapObjectCollection
import com.yandex.mapkit.map.PolygonMapObject
import com.yandex.mapkit.map.PolylineMapObject
import com.yandex.mapkit.mapview.MapView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Fragment displaying the MapKit map and orchestrating API calls.
 */
class MapFragment : Fragment(), LayersPanel.Listener {

    private var _binding: FragmentMapBinding? = null
    private val binding get() = _binding!!

    private lateinit var mapView: MapView
    private lateinit var zoneCollection: MapObjectCollection
    private lateinit var roadsCollection: MapObjectCollection
    private lateinit var gridCollection: MapObjectCollection
    private lateinit var routesCollection: MapObjectCollection
    private lateinit var baseCollection: MapObjectCollection

    private val legendAdapter = LegendAdapter(::toggleLegendItem, ::showColorPicker)
    private val legendItems = mutableListOf<LegendItem>()
    private val gridPolygons = mutableListOf<PolygonMapObject>()
    private val routeLines = mutableMapOf<Int, List<PolylineMapObject>>()

    private var lastAssignments: List<Map<String, Any>>? = null
    private var lastColors: MutableMap<Int, String> = mutableMapOf()
    private var lastBase: List<Double>? = null
    private var geoVisible = true
    private var gridOpacity = 0.8f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapKitFactory.initialize(requireContext())
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentMapBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        mapView = binding.mapView
        mapView.map.isNightModeEnabled = true
        zoneCollection = mapView.map.mapObjects.addCollection()
        roadsCollection = mapView.map.mapObjects.addCollection()
        gridCollection = mapView.map.mapObjects.addCollection()
        routesCollection = mapView.map.mapObjects.addCollection()
        baseCollection = mapView.map.mapObjects.addCollection()

        binding.legendRecycler.layoutManager = LinearLayoutManager(requireContext())
        binding.legendRecycler.adapter = legendAdapter

        binding.layersPanel.listener = this
        setupRouterSpinner()
        setupButtons()
    }

    override fun onStart() {
        super.onStart()
        MapKitFactory.getInstance().onStart()
        mapView.onStart()
    }

    override fun onStop() {
        mapView.onStop()
        MapKitFactory.getInstance().onStop()
        super.onStop()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        gridPolygons.clear()
        routeLines.clear()
        _binding = null
    }

    private fun setupRouterSpinner() {
        val options = listOf("OSRM", "ORS", "GraphHopper")
        val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, options)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.routerSpinner.adapter = adapter
    }

    private fun setupButtons() {
        binding.loadDataButton.setOnClickListener { loadData() }
        binding.buildGridButton.setOnClickListener { buildGrid() }
        binding.assignButton.setOnClickListener { assignZones() }
        binding.buildRoutesButton.setOnClickListener { buildRoutes() }
        binding.exportButton.setOnClickListener { exportData() }
        binding.toggleGeoButton.setOnClickListener { toggleGeo() }
    }

    private fun loadData() {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val zonesResponse = withContext(Dispatchers.IO) { ApiClient.service.zones() }
                val roadsResponse = withContext(Dispatchers.IO) { ApiClient.service.roads() }
                if (zonesResponse.polygon == null) {
                    Toast.makeText(requireContext(), "Нет полигона. Проверьте GEO.kml", Toast.LENGTH_LONG).show()
                    highlightError(binding.loadDataButton)
                    return@launch
                }
                drawPolygon(zonesResponse.polygon)
                drawRoads(roadsResponse.features)
                Toast.makeText(requireContext(), "Данные загружены", Toast.LENGTH_SHORT).show()
                binding.buildGridButton.isVisible = true
                binding.assignButton.isVisible = true
                binding.toggleGeoButton.isVisible = true
                binding.loadDataButton.setBackgroundColor(Color.parseColor("#2E7D32"))
            } catch (ex: Exception) {
                Toast.makeText(requireContext(), "Ошибка загрузки: ${ex.localizedMessage}", Toast.LENGTH_LONG).show()
                highlightError(binding.loadDataButton)
            }
        }
    }

    private fun buildGrid() {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val response = withContext(Dispatchers.IO) {
                    ApiClient.service.buildGrid(
                        GridRequest(rows = 8, cols = 8)
                    )
                }
                drawGrid(response.cells)
                Toast.makeText(requireContext(), "Сетка построена", Toast.LENGTH_SHORT).show()
            } catch (ex: Exception) {
                Toast.makeText(requireContext(), "Ошибка сетки: ${ex.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun assignZones() {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val response = withContext(Dispatchers.IO) {
                    ApiClient.service.assign(AssignRequest(tractors = 3, strategy = "compact"))
                }
                lastAssignments = response.zones.map { it.mapValues { value -> value as Any } }
                lastColors = response.colors.mapKeys { it.key.toInt() }.toMutableMap()
                Toast.makeText(requireContext(), "Зоны распределены", Toast.LENGTH_SHORT).show()
                binding.buildRoutesButton.isVisible = true
                updateLegend(emptyList())
            } catch (ex: Exception) {
                Toast.makeText(requireContext(), "Ошибка назначения: ${ex.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun buildRoutes() {
        if (lastAssignments == null) {
            Toast.makeText(requireContext(), "Сначала выполните автораспределение", Toast.LENGTH_LONG).show()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val base = promptBaseCoordinates() ?: return@launch
            lastBase = base
            try {
                val router = when (binding.routerSpinner.selectedItemPosition) {
                    1 -> "ors"
                    2 -> "graphhopper"
                    else -> "osrm"
                }
                val response = withContext(Dispatchers.IO) {
                    ApiClient.service.buildRoutes(
                        BuildRoutesRequest(
                            assignments = lastAssignments,
                            base = base,
                            router = router,
                            limitKm = 30.0,
                            returnToBase = binding.returnToBaseCheckbox.isChecked
                        )
                    )
                }
                drawRoutes(response.routes)
                binding.exportButton.isVisible = true
                Toast.makeText(requireContext(), "Маршруты построены", Toast.LENGTH_SHORT).show()
            } catch (ex: Exception) {
                Toast.makeText(requireContext(), "Ошибка маршрутов: ${ex.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun exportData() {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val kml = withContext(Dispatchers.IO) { ApiClient.service.exportKml() }
                val geojson = withContext(Dispatchers.IO) { ApiClient.service.exportGeojson() }
                Toast.makeText(requireContext(), "Файлы сохранены в backend/exports/", Toast.LENGTH_LONG).show()
            } catch (ex: Exception) {
                Toast.makeText(requireContext(), "Ошибка экспорта: ${ex.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun toggleGeo() {
        geoVisible = !geoVisible
        zoneCollection.isVisible = geoVisible
        binding.toggleGeoButton.text = if (geoVisible) "Скрыть GEO" else "Показать GEO"
    }

    private fun highlightError(view: View) {
        view.setBackgroundColor(Color.parseColor("#B71C1C"))
    }

    private fun drawPolygon(geo: Map<String, Any>) {
        zoneCollection.clear()
        val coordinates = geo["coordinates"] as? List<*>
        val exterior = coordinates?.firstOrNull() as? List<*>
        val points = exterior?.mapNotNull { coord ->
            (coord as? List<*>)?.let {
                Point((it[1] as Number).toDouble(), (it[0] as Number).toDouble())
            }
        } ?: return
        if (points.size < 3) return
        val polygon = Polygon(LinearRing(points), emptyList())
        zoneCollection.addPolygon(polygon).apply {
            strokeColor = Color.parseColor("#4DB6AC")
            fillColor = Color.parseColor("#334DB6AC")
        }
        val latitudes = points.map { it.latitude }
        val longitudes = points.map { it.longitude }
        val cameraPosition = mapView.map.cameraPosition
        val target = Point(
            (latitudes.minOrNull()!! + latitudes.maxOrNull()!!) / 2,
            (longitudes.minOrNull()!! + longitudes.maxOrNull()!!) / 2
        )
        mapView.map.move(CameraPosition(target, 12.5f, cameraPosition.azimuth, cameraPosition.tilt))
    }

    private fun drawRoads(features: List<Map<String, Any>>) {
        roadsCollection.clear()
        features.forEach { feature ->
            val geometry = feature["geometry"] as? Map<*, *> ?: return@forEach
            val coords = geometry["coordinates"] as? List<*>
            val points = coords?.mapNotNull { coord ->
                (coord as? List<*>)?.let {
                    Point((it[1] as Number).toDouble(), (it[0] as Number).toDouble())
                }
            } ?: emptyList()
            if (points.size >= 2) {
                roadsCollection.addPolyline(Polyline(points)).apply {
                    setStrokeColor(Color.parseColor("#90CAF9"))
                    strokeWidth = 2f
                }
            }
        }
    }

    private fun drawGrid(cells: List<Map<String, Any>>) {
        gridCollection.clear()
        gridPolygons.clear()
        cells.forEach { cell ->
            val geometry = cell["geometry"] as? Map<*, *> ?: return@forEach
            val coordinates = geometry["coordinates"] as? List<*>
            val exterior = coordinates?.firstOrNull() as? List<*>
            val points = exterior?.mapNotNull { coord ->
                (coord as? List<*>)?.let {
                    Point((it[1] as Number).toDouble(), (it[0] as Number).toDouble())
                }
            } ?: emptyList()
            if (points.size >= 3) {
                val polygon = gridCollection.addPolygon(Polygon(LinearRing(points), emptyList())).apply {
                    strokeWidth = 1f
                }
                gridPolygons.add(polygon)
            }
        }
        onOpacityChanged(gridOpacity)
    }

    private fun drawRoutes(routes: List<Map<String, Any>>) {
        routesCollection.clear()
        baseCollection.clear()
        routeLines.clear()
        legendItems.clear()
        routes.forEach { route ->
            val tractorId = (route["tractorId"] as Number).toInt()
            val color = (route["color"] as? String) ?: lastColors[tractorId] ?: TractorColors.palette.first()
            val distance = (route["distance_km"] as Number).toDouble()
            val lineCount = (route["line_count"] as Number).toInt()
            val geojson = route["route_geojson"] as? Map<*, *> ?: return@forEach
            val features = geojson["features"] as? List<*> ?: emptyList<Any>()
            val polylineObjects = mutableListOf<PolylineMapObject>()
            features.forEach { feature ->
                val featureMap = feature as? Map<*, *> ?: return@forEach
                val geometry = featureMap["geometry"] as? Map<*, *> ?: return@forEach
                if (geometry["type"] == "LineString") {
                    val coords = geometry["coordinates"] as? List<*>
                    val points = coords?.mapNotNull { coord ->
                        (coord as? List<*>)?.let {
                            Point((it[1] as Number).toDouble(), (it[0] as Number).toDouble())
                        }
                    } ?: emptyList()
                    if (points.size >= 2) {
                        val featureType = (featureMap["properties"] as? Map<*, *>)?.get("type") as? String
                        val polyline = routesCollection.addPolyline(Polyline(points)).apply {
                            val colorValue = if (featureType == "transfer" || featureType == "return") {
                                Color.parseColor("#B0BEC5")
                            } else {
                                Color.parseColor(color)
                            }
                            setStrokeColor(colorValue)
                            strokeWidth = 4f
                            userData = Pair(tractorId, featureType ?: "work")
                        }
                        polylineObjects.add(polyline)
                    }
                }
            }
            routeLines[tractorId] = polylineObjects
            legendItems.add(LegendItem(tractorId, color, distance, lineCount, visible = true))
        }
        legendAdapter.submitList(legendItems.toList())
        lastBase?.let {
            val point = Point(it[0], it[1])
            baseCollection.addPlacemark(point)
        }
    }

    private fun toggleLegendItem(item: LegendItem) {
        item.visible = !item.visible
        routeLines[item.id].orEmpty().forEach { mapObject ->
            mapObject.isVisible = item.visible
        }
        legendAdapter.submitList(legendItems.toList())
    }

    private fun showColorPicker(item: LegendItem) {
        val colors = TractorColors.palette.toTypedArray()
        AlertDialog.Builder(requireContext())
            .setTitle("Выберите цвет для трактора ${item.id}")
            .setItems(colors) { _, which ->
                item.color = colors[which]
                routeLines[item.id].orEmpty().forEach { poly ->
                    val userData = poly.userData as? Pair<*, *>
                    val type = userData?.second as? String
                    if (type == "work") {
                        poly.setStrokeColor(Color.parseColor(item.color))
                    }
                }
                legendAdapter.submitList(legendItems.toList())
            }
            .show()
    }

    private fun updateLegend(routes: List<Map<String, Any>>) {
        if (routes.isEmpty()) {
            legendItems.clear()
            legendAdapter.submitList(emptyList())
        }
    }

    private suspend fun promptBaseCoordinates(): List<Double>? = suspendCancellableCoroutine { cont ->
        val dialogView = layoutInflater.inflate(R.layout.dialog_base_coordinates, null)
        val latInput = dialogView.findViewById<android.widget.EditText>(R.id.latitudeInput)
        val lonInput = dialogView.findViewById<android.widget.EditText>(R.id.longitudeInput)
        AlertDialog.Builder(requireContext())
            .setTitle("Координаты базы")
            .setView(dialogView)
            .setPositiveButton("Сохранить") { _, _ ->
                val lat = latInput.text.toString().replace(',', '.').toDoubleOrNull()
                val lon = lonInput.text.toString().replace(',', '.').toDoubleOrNull()
                if (lat == null || lon == null) {
                    Toast.makeText(requireContext(), "Введите корректные координаты", Toast.LENGTH_LONG).show()
                    if (cont.isActive) cont.resume(null)
                } else {
                    if (cont.isActive) cont.resume(listOf(lat, lon))
                }
            }
            .setNegativeButton("Отмена") { _, _ -> if (cont.isActive) cont.resume(null) }
            .setOnCancelListener { if (cont.isActive) cont.resume(null) }
            .show()
    }

    override fun onLayerToggled(layer: LayersPanel.Layer, enabled: Boolean) {
        when (layer) {
            LayersPanel.Layer.GEO -> zoneCollection.isVisible = enabled
            LayersPanel.Layer.ROADS -> roadsCollection.isVisible = enabled
            LayersPanel.Layer.GRID -> gridCollection.isVisible = enabled
            LayersPanel.Layer.ROUTES -> routesCollection.isVisible = enabled
            LayersPanel.Layer.BASE -> baseCollection.isVisible = enabled
        }
    }

    override fun onOpacityChanged(alpha: Float) {
        gridOpacity = alpha
        val strokeColor = Color.argb((255 * alpha).roundToInt(), 255, 255, 255)
        val fillColor = Color.argb((17 * alpha).roundToInt(), 255, 255, 255)
        gridPolygons.forEach {
            it.strokeColor = strokeColor
            it.fillColor = fillColor
        }
    }

    companion object {
        fun newInstance(): MapFragment = MapFragment()
    }
}
