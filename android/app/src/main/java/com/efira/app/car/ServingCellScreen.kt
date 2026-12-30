package com.efira.app.car

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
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
import java.util.Locale

/** Car display: both SIMs' serving cells plus an RSRP history graph, refreshed every few seconds. */
class ServingCellScreen(carContext: CarContext) : Screen(carContext) {
    @Volatile private var views: List<ServingView> = emptyList()
    @Volatile private var shownAt = 0L
    private val history = mutableMapOf<Int, ArrayDeque<Double>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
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
                            next.forEach { v ->
                                v.level?.takeIf { it.isFinite() }?.let { level ->
                                    val deque = history.getOrPut(v.slot) { ArrayDeque() }
                                    deque.addLast(level)
                                    while (deque.size > 90) deque.removeFirst()
                                }
                            }
                            views = next
                            shownAt = now
                            invalidate()
                        }
                    }
                }
            }

            override fun onDestroy(owner: LifecycleOwner) {
                job?.cancel()
                scope.cancel()
            }
        })
    }

    override fun onGetTemplate(): Template = runCatching { template() }.getOrElse {
        MessageTemplate.Builder("Efira: " + (it.message ?: it.javaClass.simpleName))
            .setTitle("Efira AA").setHeaderAction(Action.APP_ICON).build()
    }

    private fun template(): Template {
        val current = views
        if (current.isEmpty() || current.all { it.none != null }) {
            val text = current.firstOrNull()?.none?.let { carContext.getString(it.text) } ?: "Reading the modem…"
            return MessageTemplate.Builder(text)
                .setTitle("Efira AA").setHeaderAction(Action.APP_ICON).build()
        }
        val pane = Pane.Builder()
        runCatching { pane.setImage(CarIcon.Builder(IconCompat.createWithBitmap(graph())).build()) }
        current.take(2).forEach { v ->
            val label = if (v.slot >= 0) "SIM${v.slot + 1}" else "SIM"
            if (v.none != null) {
                pane.addRow(Row.Builder().setTitle("$label  ${v.network ?: ""}".trim())
                    .addText(carContext.getString(v.none.text)).build())
            } else {
                pane.addRow(
                    Row.Builder()
                        .setTitle("$label ${v.network ?: ""}".trim())
                        .addText(
                            "${listOfNotNull(v.mode, v.aggregation).joinToString(" ")}  " +
                                (listOfNotNull(v.band) + v.carriers.map { c -> c.band ?: c.rat.label }).joinToString("+") +
                                "  RSRP ${num(v.level)} · SINR ${num(v.sinr)} · RSRQ ${num(v.rsrq)} · PCI ${v.pci ?: "—"} · ARFCN ${v.arfcn ?: "—"}" +
                                (if (v.carriers.isEmpty()) "" else " · " + v.carriers.joinToString(" ") { c -> "${c.band ?: c.rat.label} ${num(c.level)}" })
                        )
                        .build()
                )
                pane.addRow(
                    Row.Builder()
                        .setTitle("$label cell")
                        .addText("TAC ${v.tac ?: "—"} · ${v.identity ?: "—"} · " + (v.site?.let { name -> listOfNotNull(name, v.siteM?.let { "${it.toInt()} m" }).joinToString(" · ") } ?: "Carriers: ${v.carriers.size + 1}"))
                        .build()
                )
            }
        }
        val main = current.firstOrNull { it.carriers.isNotEmpty() }
        if (main != null) {
            pane.addAction(
                Action.Builder().setTitle("Carriers")
                    .setOnClickListener { screenManager.push(CarriersScreen(carContext) { main }) }
                    .build()
            )
        }
        return PaneTemplate.Builder(pane.build())
            .setTitle("Efira AA").setHeaderAction(Action.APP_ICON).build()
    }

    /** RSRP history per SIM slot: SIM1 cyan, SIM2 orange. Range -140..-60 dBm. */
    private fun graph(): Bitmap {
        val w = 900; val h = 320
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(24, 24, 28))
        val grid = Paint().apply { color = Color.argb(70, 255, 255, 255); strokeWidth = 1f }
        val label = Paint().apply { color = Color.argb(200, 255, 255, 255); textSize = 26f; isAntiAlias = true }
        fun y(level: Double): Float = ((level + 60.0) / -80.0 * (h - 40) + 20).toFloat()
        listOf(-70.0, -90.0, -110.0, -130.0).forEach { level ->
            canvas.drawLine(60f, y(level), w - 10f, y(level), grid)
            canvas.drawText(level.toInt().toString(), 4f, y(level) + 9f, label)
        }
        val colors = listOf(Color.CYAN, Color.rgb(255, 165, 0))
        history.entries.sortedBy { it.key }.forEachIndexed { index, (_, deque) ->
            if (deque.size < 2) return@forEachIndexed
            val paint = Paint().apply {
                color = colors[index % colors.size]; strokeWidth = 5f
                style = Paint.Style.STROKE; isAntiAlias = true
            }
            val path = Path()
            deque.forEachIndexed { i, level ->
                val x = 60f + (w - 80f) * i / 89f
                if (i == 0) path.moveTo(x, y(level)) else path.lineTo(x, y(level))
            }
            canvas.drawPath(path, paint)
        }
        return bmp
    }

    private fun num(value: Double?): String =
        value?.takeIf { it.isFinite() }?.let { String.format(Locale.US, "%.0f", it) } ?: "—"
}

/** Secondary carriers (CA / NSA legs), one row each. */
internal class CarriersScreen(carContext: CarContext, private val current: () -> ServingView?) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val v = current()
        val list = androidx.car.app.model.ItemList.Builder()
        val carriers = v?.carriers.orEmpty()
        if (carriers.isEmpty()) {
            list.addItem(Row.Builder().setTitle("No secondary carriers").build())
        } else {
            carriers.forEachIndexed { index, c ->
                list.addItem(
                    Row.Builder()
                        .setTitle("S${index + 1}  ${c.band ?: c.rat.label}")
                        .addText(
                            listOfNotNull(
                                c.mhz?.let { "$it MHz" },
                                c.pci?.let { "PCI $it" },
                                c.level?.let { String.format(Locale.US, "RSRP %.0f dBm", it) },
                                c.sinr?.let { String.format(Locale.US, "SINR %.0f dB", it) },
                            ).joinToString(" · ")
                        )
                        .build()
                )
            }
        }
        return androidx.car.app.model.ListTemplate.Builder()
            .setTitle("Carriers")
            .setHeaderAction(Action.BACK)
            .setSingleList(list.build())
            .build()
    }
}
