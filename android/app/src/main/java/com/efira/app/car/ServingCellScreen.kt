package com.efira.app.car

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.view.Surface
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.core.graphics.drawable.IconCompat
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MapController
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.efira.app.EfiraApp
import com.efira.app.modem.SimControl
import com.efira.app.widget.ServingView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.tan
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Efira AA-MAP: SIM info list on the left (host-rendered content template),
 * self-drawn OpenStreetMap tiles on the right half of the map surface.
 * Row titles stay fixed across refreshes (host template quota).
 */
class ServingCellScreen(carContext: CarContext) : Screen(carContext), SurfaceCallback {
    @Volatile private var views: List<ServingView> = emptyList()
    @Volatile private var shownAt = 0L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    @Volatile private var surface: Surface? = null
    @Volatile private var surfaceWidth = 0
    @Volatile private var surfaceHeight = 0
    @Volatile private var visibleArea: Rect? = null

    @Volatile private var zoom = 15
    @Volatile private var panX = 0.0 // screen px offset from current location
    @Volatile private var panY = 0.0
    @Volatile private var scaleAccum = 1.0f

    // Heading-up: rotate map so travel direction is up. Default ON.
    @Volatile private var headingUp = true
    @Volatile private var headingDeg = 0f // smoothed, 0 = north
    @Volatile private var hasHeading = false
    @Volatile private var lastHeadingDrawAt = 0L
    private var sensorManager: SensorManager? = null
    private var locationManager: LocationManager? = null

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) { onLocation(loc) }
        @Deprecated("deprecated") override fun onStatusChanged(p: String?, st: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    private val compassListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            // Compass is only a fallback when GPS bearing is unavailable
            // (parked / slow); phone orientation in a car is approximate.
            val loc = lastLocation()
            val moving = loc != null && loc.hasBearing() && loc.hasSpeed() && loc.speed > 1.5f
            if (moving) return
            val rotation = FloatArray(9)
            SensorManager.getRotationMatrixFromVector(rotation, event.values)
            val orientation = FloatArray(3)
            SensorManager.getOrientation(rotation, orientation)
            var azimuth = Math.toDegrees(orientation[0].toDouble()).toFloat()
            if (azimuth < 0) azimuth += 360f
            updateHeading(azimuth, alpha = 0.08f)
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private fun onLocation(loc: Location) {
        if (loc.hasBearing() && loc.hasSpeed() && loc.speed > 1.5f) {
            updateHeading(loc.bearing, alpha = 0.25f)
        }
        // Keep last heading when slow / no bearing.
    }

    /** Low-pass filter on circular heading; redraw throttled. */
    private fun updateHeading(raw: Float, alpha: Float) {
        if (!hasHeading) {
            headingDeg = raw; hasHeading = true
        } else {
            var diff = (raw - headingDeg) % 360f
            if (diff > 180f) diff -= 360f
            if (diff < -180f) diff += 360f
            headingDeg = (headingDeg + diff * alpha + 360f) % 360f
        }
        val now = System.currentTimeMillis()
        if (headingUp && now - lastHeadingDrawAt >= 500L) {
            lastHeadingDrawAt = now
            drawMap()
        }
    }

    private fun startHeadingSensors() {
        runCatching {
            val lm = carContext.getSystemService(android.content.Context.LOCATION_SERVICE) as LocationManager
            locationManager = lm
            lastLocation()?.let { onLocation(it) }
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                runCatching {
                    if (lm.isProviderEnabled(provider)) {
                        @Suppress("MissingPermission")
                        lm.requestLocationUpdates(provider, 1000L, 1f, locationListener)
                    }
                }
            }
        }
        runCatching {
            val sm = carContext.getSystemService(android.content.Context.SENSOR_SERVICE) as SensorManager
            sensorManager = sm
            sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
                sm.registerListener(compassListener, it, SensorManager.SENSOR_DELAY_UI)
            }
        }
    }

    private fun stopHeadingSensors() {
        runCatching { locationManager?.removeUpdates(locationListener) }
        runCatching { sensorManager?.unregisterListener(compassListener) }
    }

    private val tileCache = ConcurrentHashMap<String, Bitmap>()
    private val tilePending = ConcurrentHashMap.newKeySet<String>()

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                runCatching {
                    carContext.getCarService(AppManager::class.java).setSurfaceCallback(this@ServingCellScreen)
                }
                startHeadingSensors()
                val app = carContext.applicationContext as EfiraApp
                job = scope.launch {
                    app.services.modem.state.collect { state ->
                        val slots = state.sims.map { it.sim.slot }.distinct().sorted()
                        val next = slots.mapNotNull { slot ->
                            ServingView.of(state, slot).takeIf { it.slot == slot }
                        }.ifEmpty {
                            listOf(ServingView.of(state, runCatching { SimControl.dataSlot(carContext) }.getOrNull()))
                        }
                        val now = System.currentTimeMillis()
                        if (now - shownAt >= 3_000L) {
                            views = next
                            shownAt = now
                            invalidate()
                            drawMap()
                        }
                    }
                }
            }

            override fun onDestroy(owner: LifecycleOwner) {
                stopHeadingSensors()
                job?.cancel()
                scope.cancel()
                surface = null
            }
        })
    }

    // ---- SurfaceCallback ----

    override fun onSurfaceAvailable(container: SurfaceContainer) {
        surface = container.surface
        surfaceWidth = container.width
        surfaceHeight = container.height
        drawMap()
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        this.visibleArea = Rect(visibleArea)
        drawMap()
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        drawMap()
    }

    override fun onSurfaceDestroyed(container: SurfaceContainer) {
        surface = null
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        scaleAccum *= scaleFactor
        when {
            scaleAccum >= 1.4f -> { setZoom(zoom + 1); scaleAccum = 1.0f }
            scaleAccum <= 0.7f -> { setZoom(zoom - 1); scaleAccum = 1.0f }
        }
    }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        if (headingUp && hasHeading) {
            val rad = Math.toRadians(headingDeg.toDouble())
            val cos = kotlin.math.cos(rad); val sin = kotlin.math.sin(rad)
            // Screen delta -> map (unrotated) delta: rotate by +heading.
            panX -= (distanceX * cos - distanceY * sin)
            panY -= (distanceX * sin + distanceY * cos)
        } else {
            panX -= distanceX
            panY -= distanceY
        }
        drawMap()
    }

    private fun setZoom(newZoom: Int) {
        val clamped = newZoom.coerceIn(10, 18)
        if (clamped == zoom) return
        val factor = 2.0.pow(clamped - zoom)
        panX *= factor; panY *= factor
        zoom = clamped
        drawMap()
    }

    // ---- Template ----

    override fun onGetTemplate(): Template = runCatching { template() }.getOrElse {
        MessageTemplate.Builder("Efira: " + (it.message ?: it.javaClass.simpleName))
            .setTitle("Efira AA-MAP").setHeaderAction(Action.APP_ICON).build()
    }

    private fun template(): Template {
        val current = views
        if (current.isEmpty() || current.all { it.none != null }) {
            val text = current.firstOrNull()?.none?.let { carContext.getString(it.text) } ?: "Reading the modem…"
            return MessageTemplate.Builder(text)
                .setTitle("Efira AA-MAP").setHeaderAction(Action.APP_ICON).build()
        }
        val list = ItemList.Builder()
        current.take(2).forEach { v ->
            val label = if (v.slot >= 0) "SIM${v.slot + 1}" else "SIM"
            if (v.none != null) {
                list.addItem(
                    Row.Builder().setTitle("$label  ${v.network ?: ""}".trim())
                        .addText(carContext.getString(v.none.text))
                        .build()
                )
            } else {
                list.addItem(
                    Row.Builder()
                        .setTitle("$label ${v.network ?: ""}".trim())
                        .addText(
                            "${listOfNotNull(v.mode, v.aggregation).joinToString(" ")}  " +
                                (listOfNotNull(v.band?.let { b -> b + (v.mhz?.let { "(${it}MHz)" } ?: "") }) +
                                    v.carriers.map { c -> "+" + (c.band ?: c.rat.label) + (c.mhz?.let { "(${it}MHz)" } ?: "") })
                                    .joinToString("") +
                                "  RSRP ${num(v.level)} · SINR ${num(v.sinr)} · RSRQ ${num(v.rsrq)} · PCI ${v.pci ?: "—"} · ARFCN ${v.arfcn ?: "—"}"
                        )
                        .addText(
                            if (v.carriers.isEmpty()) "—"
                            else v.carriers.joinToString("  ") { c ->
                                "${c.band ?: c.rat.label}${c.mhz?.let { " ${it}MHz" } ?: ""} RSRP ${num(c.level)} SINR ${num(c.sinr)} PCI ${c.pci ?: "—"}"
                            }
                        )
                        .build()
                )
            }
        }
        val content = ListTemplate.Builder()
            .setTitle("Efira AA-MAP")
            .setHeaderAction(Action.APP_ICON)
            .setSingleList(list.build())
            .build()
        val zoomStrip = ActionStrip.Builder()
            .addAction(Action.Builder().setIcon(iconPlus).setOnClickListener { setZoom(zoom + 1) }.build())
            .addAction(Action.Builder().setIcon(iconMinus).setOnClickListener { setZoom(zoom - 1) }.build())
            .addAction(Action.Builder().setIcon(iconCenter).setOnClickListener { panX = 0.0; panY = 0.0; drawMap() }.build())
            .addAction(Action.Builder().setIcon(if (headingUp) iconHeading else iconNorth)
                .setOnClickListener { headingUp = !headingUp; invalidate(); drawMap() }.build())
            .build()
        return MapWithContentTemplate.Builder()
            .setContentTemplate(content)
            .setMapController(MapController.Builder().setMapActionStrip(zoomStrip).build())
            .build()
    }

    private val iconPlus: CarIcon by lazy { symbolIcon("+") }
    private val iconMinus: CarIcon by lazy { symbolIcon("−") }
    private val iconCenter: CarIcon by lazy { symbolIcon("◎") }
    private val iconHeading: CarIcon by lazy { symbolIcon("➤") }
    private val iconNorth: CarIcon by lazy { symbolIcon("N") }

    private fun symbolIcon(symbol: String): CarIcon {
        val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 72f; textAlign = Paint.Align.CENTER
        }
        val y = 48f - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(symbol, 48f, y, paint)
        return CarIcon.Builder(IconCompat.createWithBitmap(bmp)).build()
    }

    private fun lastLocation(): android.location.Location? = runCatching {
        val lm = carContext.getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager
        lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
    }.getOrNull()

    // ---- Map drawing (right half only) ----

    private fun drawMap() {
        val s = surface ?: return
        val w = surfaceWidth
        val h = surfaceHeight
        if (w <= 0 || h <= 0 || !s.isValid) return
        val canvas: Canvas = runCatching { s.lockCanvas(null) }.getOrNull() ?: return
        try {
            canvas.drawColor(Color.rgb(18, 18, 22)) // left half stays dark under the content card
            val right = Rect(w / 2, 0, w, h)
            canvas.save()
            canvas.clipRect(right)
            canvas.drawColor(Color.rgb(32, 36, 40))
            val loc = lastLocation()
            loc?.let { onLocation(it) }
            if (loc == null) {
                val paint = Paint().apply {
                    color = Color.WHITE; textSize = 28f; isAntiAlias = true; textAlign = Paint.Align.CENTER
                }
                canvas.drawText("No location", right.centerX().toFloat(), h / 2f, paint)
            } else {
                val rotation = if (headingUp && hasHeading) -headingDeg else 0f
                if (rotation != 0f) {
                    canvas.save()
                    // Rotate around the marker position (right-half center + pan).
                    canvas.rotate(rotation, (right.centerX() + panX).toFloat(), (h / 2 + panY).toFloat())
                    drawTiles(canvas, right, loc.latitude, loc.longitude, expand = true)
                    canvas.restore()
                } else {
                    drawTiles(canvas, right, loc.latitude, loc.longitude)
                }
                // Center marker (not rotated)
                val cx = (right.centerX() + panX).toFloat()
                val cy = (h / 2 + panY).toFloat()
                canvas.drawCircle(cx, cy, 14f, Paint().apply { color = Color.WHITE; isAntiAlias = true })
                canvas.drawCircle(cx, cy, 10f, Paint().apply { color = Color.rgb(30, 120, 255); isAntiAlias = true })
                if (headingUp && hasHeading) {
                    // Direction arrow above marker (travel direction = up)
                    val arrow = Paint().apply { color = Color.rgb(30, 120, 255); isAntiAlias = true }
                    val path = android.graphics.Path().apply {
                        moveTo(cx, cy - 34f); lineTo(cx - 10f, cy - 14f); lineTo(cx + 10f, cy - 14f); close()
                    }
                    canvas.drawPath(path, arrow)
                    // North indicator, top-right of map area
                    val nx = (w - 36).toFloat(); val ny = 44f
                    val nRad = Math.toRadians((-headingDeg).toDouble())
                    val nPaint = Paint().apply {
                        color = Color.rgb(200, 40, 40); textSize = 26f; isAntiAlias = true
                        textAlign = Paint.Align.CENTER; isFakeBoldText = true
                    }
                    canvas.drawText(
                        "N",
                        nx + (kotlin.math.sin(nRad) * 22).toFloat(),
                        ny - (kotlin.math.cos(nRad) * 22).toFloat() + 9f,
                        nPaint
                    )
                    canvas.drawCircle(nx, ny, 30f, Paint().apply {
                        color = Color.argb(90, 255, 255, 255); isAntiAlias = true
                    })
                }
            }
            val attr = Paint().apply {
                color = Color.argb(200, 0, 0, 0); textSize = 18f; isAntiAlias = true; textAlign = Paint.Align.RIGHT
            }
            canvas.drawText("z$zoom " + (if (headingUp) "heading-up " else "north-up ") + "© OpenStreetMap contributors", (w - 8).toFloat(), (h - 8).toFloat(), attr)
            canvas.restore()
        } finally {
            runCatching { s.unlockCanvasAndPost(canvas) }
        }
    }

    private fun drawTiles(canvas: Canvas, right: Rect, lat: Double, lon: Double, expand: Boolean = false) {
        val zoom = this.zoom
        val n = 2.0.pow(zoom)
        val tileSize = 256.0
        // World pixel coordinates of the center
        val centerX = (lon + 180.0) / 360.0 * n * tileSize
        val latRad = lat * PI / 180.0
        val centerY = (1.0 - asinh(tan(latRad)) / PI) / 2.0 * n * tileSize
        val originX = right.centerX() + panX - centerX // screen x of world pixel 0
        val originY = right.centerY() + panY - centerY

        // When rotated, corners need tiles beyond the right-half rect:
        // expand coverage by half the diagonal around the center.
        val cx = right.centerX() + panX
        val cy = right.centerY() + panY
        val halfDiag = if (expand) hypot(right.width() / 2.0, right.height() / 2.0) else 0.0
        val left = if (expand) cx - halfDiag else right.left.toDouble()
        val rightEdge = if (expand) cx + halfDiag else right.right.toDouble()
        val top = if (expand) cy - halfDiag else right.top.toDouble()
        val bottom = if (expand) cy + halfDiag else right.bottom.toDouble()
        val firstTileX = floor((left - originX) / tileSize).toInt()
        val lastTileX = floor((rightEdge - originX) / tileSize).toInt()
        val firstTileY = floor((top - originY) / tileSize).toInt()
        val lastTileY = floor((bottom - originY) / tileSize).toInt()
        val maxTile = n.toInt() - 1

        for (tx in firstTileX..lastTileX) {
            for (ty in firstTileY..lastTileY) {
                if (ty !in 0..maxTile) continue
                val wrappedX = ((tx % n.toInt()) + n.toInt()) % n.toInt()
                val key = "$zoom/$wrappedX/$ty"
                val dest = Rect(
                    (originX + tx * tileSize).toInt(),
                    (originY + ty * tileSize).toInt(),
                    (originX + (tx + 1) * tileSize).toInt(),
                    (originY + (ty + 1) * tileSize).toInt()
                )
                val bmp = tileCache[key]
                if (bmp != null) {
                    canvas.drawBitmap(bmp, null, dest, null)
                } else {
                    fetchTile(key, zoom, wrappedX, ty)
                }
            }
        }
    }

    private fun fetchTile(key: String, zoom: Int, x: Int, y: Int) {
        if (!tilePending.add(key)) return
        scope.launch(Dispatchers.IO) {
            try {
                val conn = URL("https://tile.openstreetmap.org/$zoom/$x/$y.png")
                    .openConnection() as HttpURLConnection
                conn.setRequestProperty(
                    "User-Agent",
                    "Efira-AA-MAP/1.95.53 (Android Auto; https://github.com/chuta1983/Efira-AA)"
                )
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                conn.inputStream.use { input ->
                    BitmapFactory.decodeStream(input)?.let { bmp ->
                        if (tileCache.size > 256) tileCache.clear()
                        tileCache[key] = bmp
                    }
                }
                conn.disconnect()
            } catch (_: Exception) {
                // Leave uncached; next refresh retries.
            } finally {
                tilePending.remove(key)
            }
            drawMap()
        }
    }

    private fun num(value: Double?): String =
        value?.takeIf { it.isFinite() }?.let { String.format(Locale.US, "%.0f", it) } ?: "—"
}
