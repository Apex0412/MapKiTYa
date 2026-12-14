package com.municipal.routing.navigation

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.annotation.MainThread
import com.municipal.routing.BuildConfig
import java.io.ByteArrayInputStream
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/** Foreground OSM map for native navigation. The renderer has no Android JavaScript interface. */
@MainThread
internal class OsmNavigationMap(context: Context) : FrameLayout(context) {
    data class Coordinate(val latitude: Double, val longitude: Double) {
        private val valid: Boolean get() = latitude in -90.0..90.0 && longitude in -180.0..180.0

        internal fun json(): JSONArray? = if (valid) JSONArray().put(latitude).put(longitude) else null
    }

    private val web = WebView(context)
    private var ready = false
    private var disposed = false
    private var following = true
    private var route = JSONObject()
    private var routeProgress: JSONArray? = null
    private var location: JSONObject? = null
    private var locationStale = false
    private var viewport = JSONArray().put(0).put(0)
    private var pendingZoom = 0
    private var onFollowInterrupted: (() -> Unit)? = null
    private var onAttributionRequested: (() -> Unit)? = null
    private val reportMapGesture = Runnable {
        if (ready && !disposed && following) {
            web.evaluateJavascript("window.RoadMapNavigation.isFollowing()", ::reportFollowing)
        }
    }

    init {
        configure()
        addView(web, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        web.loadUrl(MAP_URL)
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun configure() {
        with(web.settings) {
            // Scripts are packaged assets only; the page cannot request Android permissions.
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setGeolocationEnabled(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = "RoadMap/${BuildConfig.VERSION_NAME} (+https://github.com/Apex0412/MapKiTYa) $userAgentString"
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.isForMainFrame && request.hasGesture() && request.url.toString() == COPYRIGHT_URL) {
                    onAttributionRequested?.invoke()
                }
                return true
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                resource(request)

            override fun onPageFinished(view: WebView, url: String) {
                if (url != MAP_URL || disposed) return
                ready = true
                call("setViewportPadding", viewport)
                call("setPlan", route)
                routeProgress?.let { call("setProgress", it) }
                call("setLocationStale", locationStale)
                location?.let { call("showLocation", it) }
                call(if (following) "follow" else "overview")
                if (pendingZoom != 0) call("zoomBy", pendingZoom)
                pendingZoom = 0
                call("loadBasemap")
            }
        }

        web.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                removeCallbacks(reportMapGesture)
                postDelayed(reportMapGesture, 120L)
            }
            false
        }
    }

    private fun resource(request: WebResourceRequest): WebResourceResponse? {
        val url = request.url
        if (request.method != "GET" || url.scheme != "https" || (url.port != -1 && url.port != 443) ||
            url.encodedUserInfo != null || url.encodedQuery != null
        ) return refused()

        val path = url.encodedPath.orEmpty()
        if (url.host == TILE_HOST && !request.isForMainFrame && TILE_PATH.matches(path)) return null
        if (url.host != ASSET_HOST || !path.startsWith("/$ASSET_FOLDER/")) return refused()
        val filename = path.removePrefix("/$ASSET_FOLDER/")
        val contentType = assetTypes[filename] ?: return refused()
        return try {
            WebResourceResponse(contentType, "UTF-8", context.assets.open("$ASSET_FOLDER/$filename"))
        } catch (_: IOException) {
            refused()
        }
    }

    private fun refused(): WebResourceResponse =
        WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    fun setPlan(plan: NavigationPlan) {
        routeProgress = null
        route = JSONObject().put("legs", JSONArray().apply {
            for (leg in plan.legs) {
                addLeg(leg.kind.name, leg.isRouted, leg.geometry.map { Coordinate(it.latitude, it.longitude) })
            }
        })
        call("setPlan", route)
    }

    fun setProgress(legIndex: Int, fraction: Double) {
        if (!fraction.isFinite()) return
        routeProgress = JSONArray().put(legIndex.coerceAtLeast(0)).put(fraction.coerceIn(0.0, 1.0))
        call("setProgress", routeProgress)
    }

    fun zoomBy(delta: Int) {
        if (ready) call("zoomBy", delta.coerceIn(-3, 3))
        else pendingZoom = (pendingZoom + delta.coerceIn(-3, 3)).coerceIn(-3, 3)
    }

    fun showLocation(position: Coordinate, bearing: Float? = null) {
        val geographicPoint = position.json() ?: return
        val nextPosition = JSONObject().put("position", geographicPoint)
        bearing?.takeIf { it.isFinite() }?.let {
            nextPosition.put("bearing", ((it % 360f + 360f) % 360f).toDouble())
        }
        location = nextPosition
        call("showLocation", nextPosition)
    }

    fun clearLocation() {
        location = null
        call("clearLocation")
    }

    /** Keep the last drawn position and course while Android is waiting for a fresh fix. */
    fun setLocationStale(stale: Boolean) {
        if (locationStale == stale) return
        locationStale = stale
        call("setLocationStale", stale)
    }

    fun follow() {
        removeCallbacks(reportMapGesture)
        following = true
        call("follow")
    }

    fun overview() {
        removeCallbacks(reportMapGesture)
        following = false
        call("overview")
    }

    /** Optional padding in dp for native navigation instructions overlapping the map. */
    fun setViewportPadding(topDp: Int, bottomDp: Int) {
        viewport = JSONArray().put(topDp.coerceAtLeast(0)).put(bottomDp.coerceAtLeast(0))
        call("setViewportPadding", viewport)
    }

    fun setOnFollowInterrupted(listener: (() -> Unit)?) {
        onFollowInterrupted = listener
    }

    /** The host can show the official OSM attribution externally after this explicit gesture. */
    fun setOnAttributionRequested(listener: (() -> Unit)?) {
        onAttributionRequested = listener
    }

    fun destroy() {
        if (disposed) return
        disposed = true
        ready = false
        route = JSONObject()
        routeProgress = null
        location = null
        onFollowInterrupted = null
        onAttributionRequested = null
        removeCallbacks(reportMapGesture)
        web.stopLoading()
        removeView(web)
        web.destroy()
    }

    private fun reportFollowing(value: String?) {
        if (disposed || !following || value != "false") return
        following = false
        onFollowInterrupted?.invoke()
    }

    private fun call(method: String, parameter: Any? = null) {
        if (ready && !disposed) {
            // All arguments are JSON assembled from typed navigation state.
            web.evaluateJavascript("window.RoadMapNavigation.$method(${parameter ?: ""})", null)
        }
    }

    private fun line(points: List<Coordinate>): JSONArray {
        val coordinates = JSONArray()
        for (coordinate in points) coordinates.put(coordinate.json() ?: return JSONArray())
        return coordinates
    }

    private fun JSONArray.addLeg(kind: String, routed: Boolean, points: List<Coordinate>) {
        put(JSONObject().put("kind", kind).put("routed", routed).put("points", line(points)))
    }

    private companion object {
        const val ASSET_HOST = "appassets.androidplatform.net"
        const val ASSET_FOLDER = "osm-navigation"
        const val MAP_URL = "https://$ASSET_HOST/$ASSET_FOLDER/index.html"
        const val TILE_HOST = "tile.openstreetmap.org"
        const val COPYRIGHT_URL = "https://www.openstreetmap.org/copyright"
        val TILE_PATH = Regex("^/(?:[0-9]|1[0-9])/[0-9]{1,6}/[0-9]{1,6}\\.png$")
        val assetTypes = mapOf(
            "index.html" to "text/html",
            "map.css" to "text/css",
            "map.js" to "application/javascript",
            "leaflet.js" to "application/javascript",
            "leaflet.css" to "text/css",
        )
    }
}
