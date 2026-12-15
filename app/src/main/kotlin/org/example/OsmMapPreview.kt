package org.example

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourcePolicy
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polygon
import java.io.File

internal const val OSM_USER_AGENT = "CAMCSCHAR-CampusTour/1.0 (SabanciUniversity-Capstone; Android)"

/**
 * OpenStreetMap tile source mirroring [org.osmdroid.tileprovider.tilesource.TileSourceFactory.MAPNIK]
 * EXCEPT omitting [TileSourcePolicy.FLAG_USER_AGENT_NORMALIZED].
 *
 * `TileSourceFactory.MAPNIK` sets `FLAG_USER_AGENT_NORMALIZED`, which forces `TileDownloader` in
 * osmdroid 6.1.18 to send `Configuration.getNormalizedUserAgent()` (`<applicationId>/<versionCode>`,
 * i.e. `org.example/1`) and completely ignore `Configuration.userAgentValue`. OSM's tile servers
 * reject generic `org.example` User-Agents with HTTP 403. Omitting that flag lets osmdroid send
 * [OSM_USER_AGENT] while keeping all OSM usage-policy limits (max 2 concurrent, no bulk/preventive,
 * meaningful User-Agent required).
 */
internal val OSM_TILE_SOURCE = XYTileSource(
    "Mapnik",
    0,
    19,
    256,
    ".png",
    arrayOf("https://tile.openstreetmap.org/"),
    "© OpenStreetMap contributors",
    TileSourcePolicy(
        2,
        TileSourcePolicy.FLAG_NO_BULK or
            TileSourcePolicy.FLAG_NO_PREVENTIVE or
            TileSourcePolicy.FLAG_USER_AGENT_MEANINGFUL
    )
)

private val osmConfigLock = Any()
@Volatile
private var osmDroidConfigured = false

/**
 * Configures osmdroid once per process to store its SQLite tile cache inside app-private
 * [Context.getCacheDir] (required on Android 11–15 / Samsung One UI scoped storage where
 * `/sdcard/osmdroid` fails with EACCES) and persists [OSM_USER_AGENT].
 */
fun ensureOsmDroidConfigured(context: Context) {
    if (osmDroidConfigured) return
    synchronized(osmConfigLock) {
        if (osmDroidConfigured) return
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences("osmdroid_prefs", Context.MODE_PRIVATE)
        val cfg = Configuration.getInstance()

        val baseDir = File(appCtx.cacheDir, "osmdroid").apply { if (!exists()) mkdirs() }
        val tileCacheDir = File(baseDir, "tiles").apply { if (!exists()) mkdirs() }

        // Pre-seed prefs before cfg.load() so load() never probes unwritable external storage
        // or computes free-space cache limits against an inaccessible path.
        prefs.edit()
            .putString("osmdroid.basePath", baseDir.absolutePath)
            .putString("osmdroid.cachePath", tileCacheDir.absolutePath)
            .putString("osmdroid.userAgentValue", OSM_USER_AGENT)
            .apply()

        cfg.load(appCtx, prefs)
        cfg.osmdroidBasePath = baseDir
        cfg.osmdroidTileCache = tileCacheDir
        cfg.userAgentValue = OSM_USER_AGENT
        cfg.save(appCtx, prefs)
        osmDroidConfigured = true
    }
}

@Composable
fun OsmMapPreview(
    location: android.location.Location?,
    isManualGpsMode: Boolean = false,
    manualLat: Double? = null,
    manualLon: Double? = null,
    resetTrigger: Int = 0,
    onManualLocationChange: ((Double, Double) -> Unit)? = null,
    modifier: Modifier = Modifier.fillMaxWidth().height(250.dp),
    isMinimap: Boolean = false
) {
    var isDragging by remember { mutableStateOf(false) }
    val mapViewRef = remember { arrayOfNulls<MapView>(1) }
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            val mapView = mapViewRef[0] ?: return@LifecycleEventObserver
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = Color.White)
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    ensureOsmDroidConfigured(context)
                    val lastResetTrigger = resetTrigger
                    MapView(context).apply {
                        // Prevent transient Compose/AndroidView window detaches from
                        // permanently destroying the tile writer and MapViewRepository.
                        setDestroyMode(false)
                        tag = lastResetTrigger
                        setTileSource(OSM_TILE_SOURCE)
                        setUseDataConnection(true)
                        isTilesScaledToDpi = true

                        setOnTouchListener { v, event ->
                            when (event.action) {
                                android.view.MotionEvent.ACTION_DOWN -> v.parent.requestDisallowInterceptTouchEvent(true)
                                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> v.parent.requestDisallowInterceptTouchEvent(false)
                            }
                            false
                        }
                        setMultiTouchControls(true)
                        zoomController.setVisibility(
                            if (isMinimap) CustomZoomButtonsController.Visibility.NEVER
                            else CustomZoomButtonsController.Visibility.SHOW_AND_FADEOUT
                        )
                        controller.setZoom(16.0)

                        // Read POIs directly from GeoJSON via repository (Single Source of Truth)
                        val pois = PoiRepository.loadPois(context)

                        for (poi in pois) {
                            val center = GeoPoint(poi.lat, poi.lon)
                            val marker = Marker(this)
                            marker.position = center
                            marker.title = poi.name
                            overlays.add(marker)

                            val circle = Polygon(this)
                            val pts = Polygon.pointsAsCircle(center, poi.radiusMeters)
                            circle.points = pts
                            circle.fillPaint.color = 0x220000FF
                            circle.outlinePaint.color = 0x880000FF.toInt()
                            circle.outlinePaint.strokeWidth = 2.0f
                            overlays.add(circle)
                        }

                        val centerPt = if (isManualGpsMode && manualLat != null && manualLon != null) {
                            GeoPoint(manualLat, manualLon)
                        } else if (location != null) {
                            GeoPoint(location.latitude, location.longitude)
                        } else {
                            GeoPoint(40.892, 29.377)
                        }
                        controller.setCenter(centerPt)
                        onResume()
                        mapViewRef[0] = this
                    }
                },
                update = { mapView ->
                    if (mapViewRef[0] !== mapView) return@AndroidView
                    var manualMarker = mapView.overlays.find { it is Marker && it.title == "Manual" } as? Marker
                    var userMarker = mapView.overlays.find { it is Marker && it.title == "User" } as? Marker

                    val lastResetTrigger = mapView.tag as? Int ?: 0
                    val forceUpdate = resetTrigger != lastResetTrigger
                    if (forceUpdate) {
                        mapView.tag = resetTrigger
                    }

                    if (isManualGpsMode && manualLat != null && manualLon != null) {
                        if (userMarker != null) {
                            mapView.overlays.remove(userMarker)
                        }
                        if (manualMarker == null) {
                            manualMarker = Marker(mapView)
                            manualMarker.title = "Manual"
                            manualMarker.isDraggable = true
                            manualMarker.icon = ContextCompat.getDrawable(mapView.context, android.R.drawable.ic_menu_edit)
                            manualMarker.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                            manualMarker.setOnMarkerDragListener(object : Marker.OnMarkerDragListener {
                                override fun onMarkerDragStart(marker: Marker) {
                                    isDragging = true
                                }
                                override fun onMarkerDrag(marker: Marker) {}
                                override fun onMarkerDragEnd(marker: Marker) {
                                    isDragging = false
                                    onManualLocationChange?.invoke(marker.position.latitude, marker.position.longitude)
                                }
                            })
                            mapView.overlays.add(manualMarker)
                            manualMarker.position = GeoPoint(manualLat, manualLon)
                            mapView.invalidate()
                        }

                        if (forceUpdate && !isDragging) {
                            manualMarker.position = GeoPoint(manualLat, manualLon)
                            mapView.invalidate()
                        }

                    } else if (!isManualGpsMode && location != null) {
                        if (manualMarker != null) {
                            mapView.overlays.remove(manualMarker)
                        }

                        val userPt = GeoPoint(location.latitude, location.longitude)
                        if (userMarker == null) {
                            userMarker = Marker(mapView)
                            userMarker.title = "User"
                            userMarker.icon = ContextCompat.getDrawable(mapView.context, android.R.drawable.ic_menu_mylocation)
                            userMarker.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                            mapView.overlays.add(userMarker)
                        }
                        userMarker.position = userPt
                        mapView.invalidate()
                    } else {
                        if (manualMarker != null) mapView.overlays.remove(manualMarker)
                        if (userMarker != null) mapView.overlays.remove(userMarker)
                        mapView.invalidate()
                    }
                },
                onRelease = { mapView ->
                    if (mapViewRef[0] === mapView) {
                        mapViewRef[0] = null
                    }
                    mapView.onPause()
                    mapView.onDetach()
                }
            )

            if (isMinimap) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Surface(
                        onClick = { mapViewRef[0]?.controller?.zoomIn() },
                        modifier = Modifier.size(28.dp),
                        shape = MaterialTheme.shapes.extraSmall,
                        color = Color.White.copy(alpha = 0.8f),
                        tonalElevation = 2.dp
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.Add, contentDescription = "Zoom In", modifier = Modifier.size(16.dp))
                        }
                    }
                    Surface(
                        onClick = { mapViewRef[0]?.controller?.zoomOut() },
                        modifier = Modifier.size(28.dp),
                        shape = MaterialTheme.shapes.extraSmall,
                        color = Color.White.copy(alpha = 0.8f),
                        tonalElevation = 2.dp
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.Remove, contentDescription = "Zoom Out", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }
    }
}
