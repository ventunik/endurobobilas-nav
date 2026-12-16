package com.endurobobilas.nav.map

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import com.endurobobilas.nav.gpx.Waypoint
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.TileSystem
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay

/** The rider: yellow arrow pointing to the GPS heading, plus accuracy circle. */
class RiderOverlay(private val density: Float) : Overlay() {
    var position: GeoPoint? = null
    var bearing = 0f
    var accuracy = 0f

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFD400.toInt(); style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2.5f * density; strokeJoin = Paint.Join.ROUND
    }
    private val accPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x352196F3; style = Paint.Style.FILL }
    private val path = Path().apply {
        val s = 17 * density
        moveTo(0f, -s); lineTo(s * 0.75f, s); lineTo(0f, s * 0.45f); lineTo(-s * 0.75f, s); close()
    }
    private val pt = Point()

    override fun draw(c: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow) return
        val p = position ?: return
        val pj = mapView.projection
        pj.toPixels(p, pt)
        val x = pt.x.toFloat()
        val y = pt.y.toFloat()
        val r = (accuracy / TileSystem.GroundResolution(p.latitude, pj.zoomLevel)).toFloat()
        if (r > 12 * density) c.drawCircle(x, y, r, accPaint)
        c.save()
        c.translate(x, y)
        c.rotate(bearing)
        c.drawPath(path, fill)
        c.drawPath(path, stroke)
        c.restore()
    }
}

/** Waypoints as cyan dots with names that stay upright when the map rotates. */
class WaypointOverlay(private val density: Float) : Overlay() {
    var waypoints: List<Waypoint> = emptyList()

    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF00E5FF.toInt(); style = Paint.Style.FILL }
    private val dotStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2f * density
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 15 * density; isFakeBoldText = true
    }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; textSize = 15 * density; isFakeBoldText = true
        style = Paint.Style.STROKE; strokeWidth = 4 * density
    }
    private val pt = Point()

    override fun draw(c: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow || waypoints.isEmpty()) return
        val pj = mapView.projection
        val bb = pj.boundingBox
        val showNames = pj.zoomLevel >= 12
        val rot = -mapView.mapOrientation
        val r = 7 * density
        for (w in waypoints) {
            if (w.lat > bb.latNorth + 0.05 || w.lat < bb.latSouth - 0.05) continue
            pj.toPixels(GeoPoint(w.lat, w.lon), pt)
            val x = pt.x.toFloat()
            val y = pt.y.toFloat()
            c.drawCircle(x, y, r, dot)
            c.drawCircle(x, y, r, dotStroke)
            if (showNames && w.name.isNotEmpty()) {
                c.save()
                c.rotate(rot, x, y)
                c.drawText(w.name, x + r * 1.6f, y + r * 0.7f, halo)
                c.drawText(w.name, x + r * 1.6f, y + r * 0.7f, text)
                c.restore()
            }
        }
    }
}
