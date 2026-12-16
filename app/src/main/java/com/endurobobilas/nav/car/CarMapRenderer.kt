package com.endurobobilas.nav.car

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import com.endurobobilas.nav.App
import com.endurobobilas.nav.gpx.Track
import com.endurobobilas.nav.gpx.Waypoint
import org.osmdroid.mapsforge.MapsForgeTileProvider
import org.osmdroid.mapsforge.MapsForgeTileSource
import org.osmdroid.tileprovider.MapTileProviderBase
import org.osmdroid.tileprovider.MapTileProviderBasic
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.tileprovider.util.SimpleRegisterReceiver
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.overlay.TilesOverlay
import java.util.IdentityHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.tan

/**
 * Draws the map for the Android Auto screen straight onto the host's Surface:
 * osmdroid tiles (online or offline Mapsforge), GPX tracks, waypoints, the
 * off-track line and the rider arrow. The view always follows the rider.
 */
class CarMapRenderer(private val ctx: Context) {

    class Scene(
        val centerLat: Double,
        val centerLon: Double,
        val bearing: Float,
        val hasRider: Boolean,
        val tracks: List<Pair<Track, Int>>,
        val waypoints: List<Waypoint>,
        /** lat1, lon1, lat2, lon2 of the dashed line back to the track, or null. */
        val offLine: DoubleArray?,
    )

    var zoom = 15
    var headingUp = true
    var dark = false
    var onNeedRedraw: (() -> Unit)? = null

    private var provider: MapTileProviderBase? = null
    private var source = ""
    private val tileHandler = Handler(Looper.getMainLooper()) { onNeedRedraw?.invoke(); true }
    /** Tracks pre-projected to Web-Mercator 0..1, cached per Track object. */
    private val projected = IdentityHashMap<Track, FloatArray>()

    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFakeBoldText = true }

    /** Picks the same map the phone app uses (prefs "mapSource"). */
    fun applySource(prefs: SharedPreferences) {
        var want = prefs.getString("mapSource", "topo") ?: "topo"
        val offline = App.mapsDir(ctx).listFiles { f -> f.isFile && f.name.endsWith(".map", true) }
            ?.sortedBy { it.name }.orEmpty()
        if (want == "offline" && offline.isEmpty()) want = "topo"
        val key = if (want == "offline") "offline:" + offline.joinToString { it.name + it.length() } else want
        if (key == source && provider != null) return
        provider?.detach()
        val p: MapTileProviderBase = if (want == "offline") {
            MapsForgeTileProvider(SimpleRegisterReceiver(ctx), MapsForgeTileSource.createFromFiles(offline.toTypedArray()), null)
        } else {
            MapTileProviderBasic(ctx).apply {
                setTileSource(if (want == "osm") TileSourceFactory.MAPNIK else TileSourceFactory.OpenTopo)
            }
        }
        p.tileRequestCompleteHandlers.add(tileHandler)
        p.ensureCapacity(200)
        provider = p
        source = key
    }

    fun attribution(): String = when {
        source.startsWith("offline") -> "Map data © OpenStreetMap contributors"
        source == "osm" -> "© OpenStreetMap contributors"
        else -> "© OpenStreetMap contributors, SRTM | © OpenTopoMap (CC-BY-SA)"
    }

    fun detach() {
        provider?.tileRequestCompleteHandlers?.remove(tileHandler)
        provider?.detach()
        provider = null
        source = ""
    }

    fun forget(keep: Collection<Track>) {
        projected.keys.retainAll(keep.toSet())
    }

    fun draw(c: Canvas, w: Int, h: Int, visible: Rect, dpi: Int, s: Scene) {
        val density = dpi / 160f
        val scale = density.coerceIn(1f, 3f)
        val world = 256.0 * (1 shl zoom)
        val cx = mercX(s.centerLon) * world
        val cy = mercY(s.centerLat) * world
        val ax = visible.exactCenterX()
        val ay = if (headingUp && s.hasRider) visible.top + visible.height() * 0.65f else visible.exactCenterY()
        val rot = if (headingUp && s.hasRider) -s.bearing else 0f
        val rr = rot * PI / 180
        val cosR = cos(rr).toFloat()
        val sinR = sin(rr).toFloat()

        c.drawColor(if (dark) Color.BLACK else Color.rgb(230, 230, 230))

        // --- tiles ---
        val prov = provider
        if (prov != null) {
            c.save()
            c.translate(ax, ay)
            c.rotate(rot)
            c.scale(scale, scale)
            val radius = hypot(w.toDouble(), h.toDouble()) / scale
            val n = 1 shl zoom
            val tx0 = floor((cx - radius) / 256).toInt()
            val tx1 = floor((cx + radius) / 256).toInt()
            val ty0 = floor((cy - radius) / 256).toInt().coerceAtLeast(0)
            val ty1 = floor((cy + radius) / 256).toInt().coerceAtMost(n - 1)
            val invert = if (dark) TilesOverlay.INVERT_COLORS else null
            for (ty in ty0..ty1) for (tx in tx0..tx1) {
                val wx = ((tx % n) + n) % n
                val d = prov.getMapTile(MapTileIndex.getTileIndex(zoom, wx, ty)) ?: continue
                if (d is BitmapDrawable && (d.bitmap == null || d.bitmap.isRecycled)) continue
                val l = (tx * 256 - cx).toInt()
                val t = (ty * 256 - cy).toInt()
                d.setBounds(l, t, l + 257, t + 257)
                d.colorFilter = invert
                d.draw(c)
                d.colorFilter = null
            }
            c.restore()
        }

        fun sx(px: Double, py: Double) = ax + ((px - cx).toFloat() * cosR - (py - cy).toFloat() * sinR) * scale
        fun sy(px: Double, py: Double) = ay + ((px - cx).toFloat() * sinR + (py - cy).toFloat() * cosR) * scale

        // --- tracks ---
        linePaint.pathEffect = null
        for ((t, color) in s.tracks) {
            val pts = projected.getOrPut(t) { project(t) }
            val path = Path()
            var lastX = Float.NaN
            var lastY = Float.NaN
            var i = 0
            while (i < pts.size) {
                val px = pts[i] * world
                val py = pts[i + 1] * world
                val x = sx(px, py)
                val y = sy(px, py)
                if (lastX.isNaN()) path.moveTo(x, y)
                else if (i + 2 >= pts.size || hypot(x - lastX, y - lastY) > 2f) path.lineTo(x, y) else { i += 2; continue }
                lastX = x; lastY = y
                i += 2
            }
            linePaint.color = Color.argb(110, 0, 0, 0)
            linePaint.strokeWidth = 9f * density
            c.drawPath(path, linePaint)
            linePaint.color = color
            linePaint.strokeWidth = 6f * density
            c.drawPath(path, linePaint)
        }

        // --- dashed line back to track ---
        s.offLine?.let { o ->
            linePaint.color = Color.RED
            linePaint.strokeWidth = 4f * density
            linePaint.pathEffect = android.graphics.DashPathEffect(floatArrayOf(14f * density, 10f * density), 0f)
            val x1 = mercX(o[1]) * world; val y1 = mercY(o[0]) * world
            val x2 = mercX(o[3]) * world; val y2 = mercY(o[2]) * world
            c.drawLine(sx(x1, y1), sy(x1, y1), sx(x2, y2), sy(x2, y2), linePaint)
            linePaint.pathEffect = null
        }

        // --- waypoints ---
        textPaint.textSize = 15f * density
        for (wp in s.waypoints) {
            val px = mercX(wp.lon) * world
            val py = mercY(wp.lat) * world
            val x = sx(px, py)
            val y = sy(px, py)
            if (x < -50 || y < -50 || x > w + 50 || y > h + 50) continue
            fillPaint.color = Color.BLACK
            c.drawCircle(x, y, 8f * density, fillPaint)
            fillPaint.color = Color.CYAN
            c.drawCircle(x, y, 6f * density, fillPaint)
            if (zoom >= 12 && wp.name.isNotBlank()) {
                textPaint.style = Paint.Style.STROKE
                textPaint.strokeWidth = 4f * density
                textPaint.color = Color.BLACK
                c.drawText(wp.name, x + 10 * density, y + 5 * density, textPaint)
                textPaint.style = Paint.Style.FILL
                textPaint.color = Color.WHITE
                c.drawText(wp.name, x + 10 * density, y + 5 * density, textPaint)
            }
        }

        // --- rider arrow ---
        if (s.hasRider) {
            c.save()
            c.translate(ax, ay)
            c.rotate(if (headingUp) 0f else s.bearing)
            val a = 22f * density
            val arrow = Path().apply {
                moveTo(0f, -a); lineTo(a * 0.7f, a * 0.75f); lineTo(0f, a * 0.35f); lineTo(-a * 0.7f, a * 0.75f); close()
            }
            fillPaint.color = Color.rgb(0xFF, 0xD4, 0x00)
            c.drawPath(arrow, fillPaint)
            linePaint.color = Color.BLACK
            linePaint.strokeWidth = 3f * density
            c.drawPath(arrow, linePaint)
            c.restore()
        }

        // --- compass hint + attribution ---
        textPaint.style = Paint.Style.FILL
        textPaint.textSize = 10f * density
        textPaint.color = if (dark) Color.LTGRAY else Color.DKGRAY
        val att = attribution()
        c.drawText(att, visible.right - textPaint.measureText(att) - 6 * density, visible.bottom - 6 * density, textPaint)
    }

    private fun project(t: Track): FloatArray {
        val out = FloatArray(t.size * 2)
        for (i in 0 until t.size) {
            out[i * 2] = mercX(t.lon[i]).toFloat()
            out[i * 2 + 1] = mercY(t.lat[i]).toFloat()
        }
        return out
    }

    companion object {
        const val MIN_ZOOM = 5
        const val MAX_ZOOM = 18

        fun mercX(lon: Double) = (lon + 180.0) / 360.0
        fun mercY(lat: Double): Double {
            val l = lat.coerceIn(-85.05, 85.05) * PI / 180
            return (1 - ln(tan(l) + 1 / cos(l)) / PI) / 2
        }
    }
}
