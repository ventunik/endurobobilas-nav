package com.endurobobilas.nav.dash

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.TextViewCompat
import com.endurobobilas.nav.gpx.Waypoint
import com.endurobobilas.nav.nav.FollowState
import com.endurobobilas.nav.obd.ObdValue
import java.util.Calendar
import java.util.Locale

enum class WidgetType(val title: String, val obd: ObdValue? = null) {
    TRIP1("Trip (partial)"),
    TRIP2("Trip 2"),
    ODO("Odometer"),
    SPEED("Speed"),
    CAP("CAP heading"),
    ALTITUDE("Altitude"),
    CLOCK("Clock"),
    NEXT_WPT("Next waypoint"),
    REMAINING("Distance to track end"),
    TRACK_DONE("Distance done on track"),
    OFF_TRACK("Off-track distance"),
    MAX_SPEED("Max speed"),
    AVG_SPEED("Average speed"),
    GPS_ACC("GPS accuracy"),
    BATTERY("Tablet battery"),
    RPM("OBD · Engine RPM", ObdValue.RPM),
    COOLANT("OBD · Coolant temp", ObdValue.COOLANT),
    OIL_TEMP("OBD · Oil temp", ObdValue.OIL_TEMP),
    INTAKE_TEMP("OBD · Intake air temp", ObdValue.INTAKE_TEMP),
    AMBIENT("OBD · Outside temp", ObdValue.AMBIENT),
    THROTTLE("OBD · Throttle", ObdValue.THROTTLE),
    LOAD("OBD · Engine load", ObdValue.LOAD),
    BIKE_VOLT("OBD · Bike battery voltage", ObdValue.BATTERY_VOLT),
    OBD_SPEED("OBD · Speed from ECU", ObdValue.SPEED),
    ENGINE_TIME("OBD · Time since engine start", ObdValue.RUNTIME),
    EMPTY("Empty"),
}

class DashData(
    val hasFix: Boolean,
    val speedKmh: Double?,
    val trip1Km: Double,
    val trip2Km: Double,
    val odoKm: Double,
    val cap: Double?,
    val alt: Double?,
    val acc: Float?,
    val follow: FollowState?,
    val nearestWpt: Pair<Waypoint, Double>?,
    val maxKmh: Double,
    val avgKmh: Double?,
    val battery: Int,
    val offTrackThreshold: Int,
    val obd: (ObdValue) -> Double?,
)

/** Grid of big, sunlight-readable data cells. Long-press a cell to change it. */
class Dashboard(
    private val ctx: Context,
    private val grid: LinearLayout,
    private val prefs: SharedPreferences,
    private val onTap: (WidgetType) -> Unit,
    private val onLongPress: (Int) -> Unit,
) {
    companion object {
        const val SLOTS = 8
        val DEFAULTS = listOf(
            WidgetType.TRIP1, WidgetType.CAP, WidgetType.SPEED, WidgetType.NEXT_WPT,
            WidgetType.REMAINING, WidgetType.OFF_TRACK, WidgetType.ALTITUDE, WidgetType.CLOCK,
        )
    }

    private val types = Array(SLOTS) { i ->
        runCatching { WidgetType.valueOf(prefs.getString("slot$i", null)!!) }.getOrDefault(DEFAULTS[i])
    }
    private val cells = ArrayList<Cell>()
    private val density = ctx.resources.displayMetrics.density

    fun typeAt(i: Int) = types[i]

    fun setType(i: Int, t: WidgetType) {
        types[i] = t
        prefs.edit().putString("slot$i", t.name).apply()
    }

    fun build(landscape: Boolean) {
        grid.removeAllViews()
        cells.clear()
        val cols = if (landscape) 2 else 4
        val rows = SLOTS / cols
        for (r in 0 until rows) {
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            grid.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            for (c in 0 until cols) {
                val cell = Cell(r * cols + c)
                row.addView(cell.root, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
                cells.add(cell)
            }
        }
    }

    fun update(d: DashData) {
        for (c in cells) c.show(types[c.index], d)
    }

    private inner class Cell(val index: Int) {
        val label = TextView(ctx).apply {
            setTextColor(0xFFA0A0A0.toInt()); textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        val unit = TextView(ctx).apply { setTextColor(0xFFA0A0A0.toInt()); textSize = 13f; maxLines = 1 }
        val value = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, 14, 220, 2, TypedValue.COMPLEX_UNIT_SP
            )
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = (5 * density).toInt()
            setPadding(p, p / 2, p, p / 2)
            background = GradientDrawable().apply {
                setColor(0xFF0B0B0B.toInt())
                setStroke((1 * density).toInt().coerceAtLeast(1), 0xFF333333.toInt())
                cornerRadius = 6 * density
            }
            val header = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            header.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            header.addView(unit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(value, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            setOnClickListener { onTap(types[index]) }
            setOnLongClickListener { onLongPress(index); true }
        }

        fun show(t: WidgetType, d: DashData) {
            var color = Color.WHITE
            val (l, v, u) = when (t) {
                WidgetType.TRIP1 -> { color = 0xFFFFD400.toInt(); Triple("TRIP", fmt("%.2f", d.trip1Km), "km") }
                WidgetType.TRIP2 -> Triple("TRIP 2", fmt("%.2f", d.trip2Km), "km")
                WidgetType.ODO -> Triple("ODO", fmt("%.1f", d.odoKm), "km")
                WidgetType.SPEED -> Triple("SPEED", d.speedKmh?.let { fmt("%.0f", it) } ?: "--", "km/h")
                WidgetType.CAP -> Triple("CAP", d.cap?.let { String.format(Locale.US, "%03d", Math.round(it).toInt() % 360) } ?: "---", "°")
                WidgetType.ALTITUDE -> Triple("ALT", d.alt?.let { fmt("%.0f", it) } ?: "--", "m")
                WidgetType.CLOCK -> {
                    val c = Calendar.getInstance()
                    Triple("TIME", String.format(Locale.US, "%02d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE)), "")
                }
                WidgetType.NEXT_WPT -> {
                    val f = d.follow
                    if (f?.nextWpt != null && f.nextWptDist != null) {
                        color = 0xFF00E5FF.toInt()
                        Triple("▶ " + f.nextWpt.name, km(f.nextWptDist), "km")
                    } else if (d.nearestWpt != null) {
                        color = 0xFF00E5FF.toInt()
                        Triple("◎ " + d.nearestWpt.first.name, km(d.nearestWpt.second), "km")
                    } else Triple("NEXT WPT", "--", "km")
                }
                WidgetType.REMAINING -> Triple("TO END", d.follow?.let { km(it.remaining) } ?: "--", "km")
                WidgetType.TRACK_DONE -> Triple("DONE", d.follow?.let { km(it.progress) } ?: "--", "km")
                WidgetType.OFF_TRACK -> {
                    val f = d.follow
                    if (f == null) Triple("OFF TRACK", "--", "m")
                    else {
                        if (d.offTrackThreshold > 0 && f.offDistance > d.offTrackThreshold) color = 0xFFFF4040.toInt()
                        else color = 0xFF60FF60.toInt()
                        if (f.offDistance >= 1000) Triple("OFF TRACK", km(f.offDistance), "km")
                        else Triple("OFF TRACK", fmt("%.0f", f.offDistance), "m")
                    }
                }
                WidgetType.MAX_SPEED -> Triple("MAX", fmt("%.0f", d.maxKmh), "km/h")
                WidgetType.AVG_SPEED -> Triple("AVG", d.avgKmh?.let { fmt("%.0f", it) } ?: "--", "km/h")
                WidgetType.GPS_ACC -> Triple("GPS", d.acc?.let { "±" + fmt("%.0f", it.toDouble()) } ?: "--", "m")
                WidgetType.BATTERY -> Triple("BATTERY", if (d.battery >= 0) d.battery.toString() else "--", "%")
                WidgetType.RPM -> Triple("RPM", d.obd(ObdValue.RPM)?.let { fmt("%.0f", Math.round(it / 10.0) * 10.0) } ?: "--", "rpm")
                WidgetType.COOLANT -> {
                    val v = d.obd(ObdValue.COOLANT)
                    color = tempColor(v, 98.0, 105.0)
                    Triple("COOLANT", v?.let { fmt("%.0f", it) } ?: "--", "°C")
                }
                WidgetType.OIL_TEMP -> {
                    val v = d.obd(ObdValue.OIL_TEMP)
                    color = tempColor(v, 120.0, 135.0)
                    Triple("OIL", v?.let { fmt("%.0f", it) } ?: "--", "°C")
                }
                WidgetType.INTAKE_TEMP -> Triple("INTAKE AIR", d.obd(ObdValue.INTAKE_TEMP)?.let { fmt("%.0f", it) } ?: "--", "°C")
                WidgetType.AMBIENT -> Triple("OUTSIDE", d.obd(ObdValue.AMBIENT)?.let { fmt("%.0f", it) } ?: "--", "°C")
                WidgetType.THROTTLE -> Triple("THROTTLE", d.obd(ObdValue.THROTTLE)?.let { fmt("%.0f", it) } ?: "--", "%")
                WidgetType.LOAD -> Triple("LOAD", d.obd(ObdValue.LOAD)?.let { fmt("%.0f", it) } ?: "--", "%")
                WidgetType.BIKE_VOLT -> {
                    val v = d.obd(ObdValue.BATTERY_VOLT)
                    color = when {
                        v == null -> Color.WHITE
                        v < 11.8 || v > 15.0 -> 0xFFFF4040.toInt()
                        v < 12.4 -> 0xFFFFA000.toInt()
                        else -> 0xFF60FF60.toInt()
                    }
                    Triple("BIKE BATT", v?.let { fmt("%.1f", it) } ?: "--", "V")
                }
                WidgetType.OBD_SPEED -> Triple("ECU SPEED", d.obd(ObdValue.SPEED)?.let { fmt("%.0f", it) } ?: "--", "km/h")
                WidgetType.ENGINE_TIME -> Triple("ENGINE ON", d.obd(ObdValue.RUNTIME)?.let {
                    val s = it.toInt(); String.format(Locale.US, "%d:%02d", s / 3600, (s / 60) % 60)
                } ?: "--", "h:min")
                WidgetType.EMPTY -> Triple("", "", "")
            }
            if (label.text != l) label.text = l
            if (unit.text != u) unit.text = u
            if (value.text != v) value.text = v
            value.setTextColor(color)
        }
    }

    /** Which OBD values the visible boxes need (so the adapter only polls those). */
    fun wantedObd(): Set<ObdValue> = types.mapNotNull { it.obd }.toSet()

    private fun tempColor(v: Double?, warn: Double, hot: Double) = when {
        v == null -> Color.WHITE
        v >= hot -> 0xFFFF4040.toInt()
        v >= warn -> 0xFFFFA000.toInt()
        else -> 0xFF60FF60.toInt()
    }

    private fun fmt(f: String, v: Double) = String.format(Locale.getDefault(), f, v)
    private fun km(m: Double) = if (m < 10_000) fmt("%.2f", m / 1000) else fmt("%.1f", m / 1000)
}
