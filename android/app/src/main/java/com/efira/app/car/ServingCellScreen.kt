package com.efira.app.car

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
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

    private val tileCache = ConcurrentHashMap<String, Bitmap>()
    private val tilePending = ConcurrentHashMap.newKeySet<String>()

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                runCatching {
                    carContext.getCarService(AppManager::class.java).setSurfaceCallback(this@ServingCellScreen)
                }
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
        panX -= distanceX
        panY -= distanceY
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
            .build()
        return MapWithContentTemplate.Builder()
            .setContentTemplate(content)
            .setMapController(MapController.Builder().setMapActionStrip(zoomStrip).build())
            .build()
    }

    private val iconPlus: CarIcon by lazy { symbolIcon("+") }
    private val iconMinus: CarIcon by lazy { symbolIcon("−") }
    private val iconCenter: CarIcon by lazy { symbolIcon("◎") }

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
            if (loc == null) {
                val paint = Paint().apply {
                    color = Color.WHITE; textSize = 28f; isAntiAlias = true; textAlign = Paint.Align.CENTER
                }
                canvas.drawText("No location", right.centerX().toFloat(), h / 2f, paint)
            } else {
                drawTiles(canvas, right, loc.latitude, loc.longitude)
                // Center marker
                val cx = (right.centerX() + panX).toFloat()
                val cy = (h / 2 + panY).toFloat()
                canvas.drawCircle(cx, cy, 14f, Paint().apply { color = Color.WHITE; isAntiAlias = true })
                canvas.drawCircle(cx, cy, 10f, Paint().apply { color = Color.rgb(30, 120, 255); isAntiAlias = true })
            }
            val attr = Paint().apply {
                color = Color.argb(200, 0, 0, 0); textSize = 18f; isAntiAlias = true; textAlign = Paint.Align.RIGHT
            }
            canvas.drawText("z$zoom © OpenStreetMap contributors", (w - 8).toFloat(), (h - 8).toFloat(), attr)
            canvas.restore()
        } finally {
            runCatching { s.unlockCanvasAndPost(canvas) }
        }
    }

    private fun drawTiles(canvas: Canvas, right: Rect, lat: Double, lon: Double) {
        val zoom = this.zoom
        val n = 2.0.pow(zoom)
        val tileSize = 256.0
        // World pixel coordinates of the center
        val centerX = (lon + 180.0) / 360.0 * n * tileSize
        val latRad = lat * PI / 180.0
        val centerY = (1.0 - asinh(tan(latRad)) / PI) / 2.0 * n * tileSize
        val originX = right.centerX() + panX - centerX // screen x of world pixel 0
        val originY = right.centerY() + panY - centerY

        val firstTileX = floor((right.left - originX) / tileSize).toInt()
        val lastTileX = floor((right.right - originX) / tileSize).toInt()
        val firstTileY = floor((right.top - originY) / tileSize).toInt()
        val lastTileY = floor((right.bottom - originY) / tileSize).toInt()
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
                    "Efira-AA-MAP/1.95.51 (Android Auto; https://github.com/chuta1983/Efira-AA)"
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
