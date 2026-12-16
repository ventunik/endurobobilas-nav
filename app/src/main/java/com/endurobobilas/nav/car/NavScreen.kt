package com.endurobobilas.nav.car

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.endurobobilas.nav.App
import com.endurobobilas.nav.R
import com.endurobobilas.nav.gpx.GpxParser
import com.endurobobilas.nav.gpx.Track
import com.endurobobilas.nav.gpx.Waypoint
import com.endurobobilas.nav.nav.FollowState
import com.endurobobilas.nav.nav.TrackFollower
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The Android Auto screen: a map drawn on the head-unit surface plus a small
 * info card (next waypoint, remaining distance, off-track warning). Uses the
 * phone's GPS and the GPX files already imported in the phone app.
 */
class NavScreen(carContext: CarContext) : Screen(carContext), SurfaceCallback, DefaultLifecycleObserver {

    private val prefs = carContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val renderer = CarMapRenderer(carContext)
    private val follower = TrackFollower()
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val lm = carContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private var surface: SurfaceContainer? = null
    private var visible = Rect()
    private var tracks: List<Pair<Track, Int>> = emptyList()
    private var waypoints: List<Waypoint> = emptyList()
    private var gpxStamp: String? = null
    private var loc: Location? = null
    private var bearing = 0f
    private var follow: FollowState? = null
    private var listening = false
    private var wasOffTrack = false
    private var shownTitle = ""
    private var shownText = ""
    private var lastInvalidate = 0L

    private val colors = intArrayOf(
        0xFFFF00FF.toInt(), 0xFF2979FF.toInt(), 0xFFFF7A00.toInt(),
        0xFF00C853.toInt(), 0xFFAA00FF.toInt(), 0xFFFF1744.toInt(),
    )

    private val drawRunnable = Runnable { drawNow() }
    private val periodic = object : Runnable {
        override fun run() {
            reloadGpxIfChanged()
            renderer.applySource(prefs)
            if (!listening) startLocation()
            requestDraw()
            main.postDelayed(this, 10_000)
        }
    }

    // Implement every method: on Android 8–10 they are abstract.
    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) = onLocation(l)
        @Deprecated("old API")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    init {
        lifecycle.addObserver(this)
    }

    override fun onCreate(owner: LifecycleOwner) {
        renderer.onNeedRedraw = ::requestDraw
        renderer.dark = carContext.isDarkMode
        renderer.headingUp = prefs.getBoolean("carHeadingUp", true)
        renderer.zoom = prefs.getInt("carZoom", 15).coerceIn(CarMapRenderer.MIN_ZOOM, CarMapRenderer.MAX_ZOOM)
        renderer.applySource(prefs)
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(this)
        main.post(periodic)
    }

    override fun onDestroy(owner: LifecycleOwner) {
        main.removeCallbacksAndMessages(null)
        if (listening) lm.removeUpdates(listener)
        listening = false
        renderer.detach()
        worker.shutdownNow()
    }

    private fun hasLocationPermission() =
        ContextCompat.checkSelfPermission(carContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun startLocation() {
        if (!hasLocationPermission()) return
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
            listening = true
            if (loc == null) lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { loc = it }
        } catch (e: SecurityException) {
            listening = false
        } catch (e: IllegalArgumentException) {
            listening = false // no GPS provider
        }
        updateInfo()
    }

    private fun onLocation(l: Location) {
        loc = l
        if (l.hasBearing() && l.hasSpeed() && l.speed > 1.5f) bearing = l.bearing
        follow = follower.update(l.latitude, l.longitude)
        updateInfo()
        requestDraw()
    }

    // ---------- GPX ----------

    private fun reloadGpxIfChanged() {
        val files = App.gpxDir(carContext).listFiles { f -> f.isFile && f.name.endsWith(".gpx", true) }
            ?.sortedBy { it.lastModified() }.orEmpty()
        val stamp = files.joinToString("|") { it.name + ":" + it.length() + ":" + it.lastModified() }
        if (stamp == gpxStamp) return
        gpxStamp = stamp
        worker.execute {
            val data = files.mapNotNull { f ->
                runCatching { f.inputStream().use { GpxParser.parse(it, f.name.removeSuffix(".gpx")) } }.getOrNull()
            }
            val t = ArrayList<Pair<Track, Int>>()
            data.forEachIndexed { i, d -> for (tr in d.tracks) t.add(tr to colors[i % colors.size]) }
            val w = data.flatMap { it.waypoints }
            follower.setData(t.map { it.first }, w)
            main.post {
                tracks = t
                waypoints = w
                renderer.forget(t.map { it.first })
                loc?.let { follow = follower.update(it.latitude, it.longitude) }
                updateInfo()
                requestDraw()
            }
        }
    }

    // ---------- template ----------

    override fun onGetTemplate(): Template {
        val strip = ActionStrip.Builder()
            .addAction(iconAction(R.drawable.ic_car_zoom_in) { zoomBy(1) })
            .addAction(iconAction(R.drawable.ic_car_zoom_out) { zoomBy(-1) })
            .addAction(
                Action.Builder()
                    .setTitle(if (renderer.headingUp) "▲ Heading" else "N North")
                    .setOnClickListener {
                        renderer.headingUp = !renderer.headingUp
                        prefs.edit().putBoolean("carHeadingUp", renderer.headingUp).apply()
                        invalidate()
                        requestDraw()
                    }
                    .build()
            )
            .build()
        val (title, text) = infoText()
        shownTitle = title
        shownText = text
        val info = MessageInfo.Builder(title)
        if (text.isNotEmpty()) info.setText(text)
        return NavigationTemplate.Builder()
            .setActionStrip(strip)
            .setNavigationInfo(info.build())
            .build()
    }

    private fun iconAction(res: Int, onClick: () -> Unit): Action =
        Action.Builder()
            .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, res)).build())
            .setOnClickListener { onClick() }
            .build()

    private fun zoomBy(d: Int) {
        val z = (renderer.zoom + d).coerceIn(CarMapRenderer.MIN_ZOOM, CarMapRenderer.MAX_ZOOM)
        if (z == renderer.zoom) return
        renderer.zoom = z
        prefs.edit().putInt("carZoom", z).apply()
        requestDraw()
    }

    private fun infoText(): Pair<String, String> {
        if (!hasLocationPermission())
            return "Location permission needed" to "Open Endurobobilas Nav on the phone once and allow location."
        if (tracks.isEmpty() && waypoints.isEmpty())
            return "No GPX loaded" to "Import a GPX track in the phone app."
        val l = loc ?: return "Waiting for GPS…" to "${tracks.size} track(s) loaded"
        val f = follow
        if (f == null) {
            val n = follower.nearestWaypoint(l.latitude, l.longitude)
            return if (n != null) "${n.first.name.ifBlank { "Waypoint" }} · ${dist(n.second)}" to "Straight-line distance"
            else "No track nearby" to ""
        }
        val thr = prefs.getInt("offTrackM", 50)
        val remaining = "Remaining ${dist(f.remaining)}"
        if (thr > 0 && f.offDistance > thr) return "OFF TRACK · ${dist(f.offDistance)}" to remaining
        val pct = if (f.track.length > 0) (f.progress / f.track.length * 100).toInt() else 0
        val next = f.nextWpt
        return if (next != null && f.nextWptDist != null)
            "${next.name.ifBlank { "Next waypoint" }} · ${dist(f.nextWptDist)}" to "$remaining · $pct % done"
        else "On track" to "$remaining · $pct % done"
    }

    /** Refreshes the info card only when its text changed, at most every 2 s (host rate limits). */
    private fun updateInfo() {
        val f = follow
        val thr = prefs.getInt("offTrackM", 50)
        val off = f != null && thr > 0 && f.offDistance > thr
        if (off && !wasOffTrack) CarToast.makeText(carContext, "Off track — ${dist(f!!.offDistance)}", CarToast.LENGTH_LONG).show()
        wasOffTrack = off

        val (t, x) = infoText()
        if (t == shownTitle && x == shownText) return
        val now = System.currentTimeMillis()
        if (now - lastInvalidate >= 2000) {
            lastInvalidate = now
            invalidate()
        }
    }

    // ---------- surface ----------

    override fun onSurfaceAvailable(container: SurfaceContainer) {
        surface = container
        if (visible.isEmpty) visible = Rect(0, 0, container.width, container.height)
        requestDraw()
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        visible = Rect(visibleArea)
        requestDraw()
    }

    override fun onStableAreaChanged(stableArea: Rect) {}

    override fun onSurfaceDestroyed(container: SurfaceContainer) {
        surface = null
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        if (scaleFactor > 1.15f) zoomBy(1) else if (scaleFactor < 0.87f) zoomBy(-1)
    }

    private fun requestDraw() {
        main.removeCallbacks(drawRunnable)
        main.postDelayed(drawRunnable, 80)
    }

    private fun drawNow() {
        val c = surface ?: return
        val sf = c.surface ?: return
        if (!sf.isValid) return
        renderer.dark = carContext.isDarkMode
        val l = loc
        val f = follow
        val thr = prefs.getInt("offTrackM", 50)
        val (lat, lon) = when {
            l != null -> l.latitude to l.longitude
            tracks.isNotEmpty() -> tracks[0].first.lat[0] to tracks[0].first.lon[0]
            waypoints.isNotEmpty() -> waypoints[0].lat to waypoints[0].lon
            else -> 0.0 to 0.0
        }
        val scene = CarMapRenderer.Scene(
            lat, lon, bearing, l != null, tracks, waypoints,
            if (l != null && f != null && thr > 0 && f.offDistance > thr)
                doubleArrayOf(l.latitude, l.longitude, f.nearestLat, f.nearestLon) else null,
        )
        val canvas = try { sf.lockCanvas(null) } catch (e: Exception) { null } ?: return
        try {
            val area = if (visible.isEmpty) Rect(0, 0, c.width, c.height) else visible
            renderer.draw(canvas, c.width, c.height, area, c.dpi, scene)
        } finally {
            sf.unlockCanvasAndPost(canvas)
        }
    }

    private fun dist(m: Double): String = when {
        m < 1000 -> String.format(Locale.getDefault(), "%.0f m", m)
        m < 10_000 -> String.format(Locale.getDefault(), "%.2f km", m / 1000)
        else -> String.format(Locale.getDefault(), "%.1f km", m / 1000)
    }
}
