package com.endurobobilas.nav

import android.Manifest
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.endurobobilas.nav.dash.DashData
import com.endurobobilas.nav.dash.Dashboard
import com.endurobobilas.nav.dash.WidgetType
import com.endurobobilas.nav.gpx.GpxData
import com.endurobobilas.nav.gpx.GpxParser
import com.endurobobilas.nav.input.KeyAction
import com.endurobobilas.nav.input.KeyMapper
import com.endurobobilas.nav.map.RiderOverlay
import com.endurobobilas.nav.map.WaypointOverlay
import com.endurobobilas.nav.nav.FollowState
import com.endurobobilas.nav.nav.GeoMath
import com.endurobobilas.nav.nav.TrackFollower
import com.endurobobilas.nav.obd.ObdManager
import com.endurobobilas.nav.obd.ObdUi
import com.endurobobilas.nav.trip.TripMeter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.mapsforge.MapsForgeTileProvider
import org.osmdroid.mapsforge.MapsForgeTileSource
import org.osmdroid.tileprovider.MapTileProviderBasic
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.tileprovider.util.SimpleRegisterReceiver
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.CopyrightOverlay
import org.osmdroid.views.overlay.Polyline
import org.osmdroid.views.overlay.TilesOverlay
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity(), LocationListener {

    private class LoadedGpx(val file: File, val data: GpxData, val color: Int)

    private lateinit var prefs: SharedPreferences
    private lateinit var map: MapView
    private lateinit var trip: TripMeter
    private lateinit var keys: KeyMapper
    private lateinit var dashboard: Dashboard
    private val follower = TrackFollower()
    private val loaded = mutableListOf<LoadedGpx>()

    private lateinit var waypointOverlay: WaypointOverlay
    private lateinit var riderOverlay: RiderOverlay
    private lateinit var offTrackLine: Polyline
    private lateinit var copyright: CopyrightOverlay
    private lateinit var banner: TextView
    private lateinit var gpsStatus: TextView
    private lateinit var btnRecenter: Button
    private lateinit var btnOrientation: Button

    private var forgeProvider: MapsForgeTileProvider? = null
    private var locationManager: LocationManager? = null
    private var lastLoc: Location? = null
    private var lastFixAt = 0L
    private var bearing = 0f
    private var hasBearing = false
    private var follow: FollowState? = null
    private var followMode = true
    private var headingUp = false
    private var night = false
    private var offTrack = false
    private var lastBeepAt = 0L
    private var tone: ToneGenerator? = null
    private val ui = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() { refreshDashboard(); ui.postDelayed(this, 1000) }
    }

    private val density by lazy { resources.displayMetrics.density }
    private val trackColors = intArrayOf(
        0xFFFF00FF.toInt(), 0xFF2979FF.toInt(), 0xFFFF7A00.toInt(),
        0xFF00C853.toInt(), 0xFFAA00FF.toInt(), 0xFFFF1744.toInt(),
    )

    private lateinit var obd: ObdManager
    private lateinit var obdUi: ObdUi
    private lateinit var obdStatus: TextView
    private var onBtGranted: (() -> Unit)? = null

    private val permissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { startLocation() }
    private val btPermissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            val cb = onBtGranted
            onBtGranted = null
            if (res.values.all { it }) cb?.invoke() else toast("Bluetooth permission is needed for the OBD adapter")
        }
    private val gpxPicker =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) importGpx(uris)
        }
    private val mapPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importMapFile(uri)
        }

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("settings", MODE_PRIVATE)
        trip = TripMeter(prefs)
        keys = KeyMapper(prefs)
        headingUp = prefs.getBoolean("headingUp", false)
        night = prefs.getBoolean("night", false)
        applyOrientationLock()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        setupFullscreen()

        banner = findViewById(R.id.offTrackBanner)
        gpsStatus = findViewById(R.id.gpsStatus)
        btnRecenter = findViewById(R.id.btnRecenter)
        btnOrientation = findViewById(R.id.btnOrientation)

        setupMap()
        setupButtons()

        dashboard = Dashboard(this, findViewById(R.id.dashGrid), prefs, ::onCellTap, ::pickWidget)
        applyLayout()

        tone = runCatching { ToneGenerator(AudioManager.STREAM_ALARM, 100) }.getOrNull()

        obd = ObdManager(applicationContext)
        obdUi = ObdUi(this, prefs, obd, ::requestBluetooth)
        obdStatus = findViewById(R.id.obdStatus)
        obdStatus.setOnClickListener { obdUi.showMain() }
        obdUi.startIfConfigured()
        refreshDashboard()

        loadSavedGpx()
        handleIntent(intent)
        requestLocationPermission()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        map.onResume()
        startLocation()
        ui.removeCallbacks(ticker)
        ui.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        map.onPause()
        ui.removeCallbacks(ticker)
        trip.save()
        val c = map.mapCenter
        prefs.edit()
            .putFloat("lat", c.latitude.toFloat())
            .putFloat("lon", c.longitude.toFloat())
            .putFloat("zoom", map.zoomLevelDouble.toFloat())
            .apply()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopLocation()
        obd.stop()
        tone?.release()
        map.onDetach()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayout()
        setupFullscreen()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) setupFullscreen()
    }

    // ---------------------------------------------------------------- layout

    private fun setupFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        val root = findViewById<LinearLayout>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            v.setPadding(cut.left, cut.top, cut.right, cut.bottom)
            insets
        }
    }

    /** Landscape: map left, dashboard right. Portrait: map top, dashboard bottom. */
    private fun applyLayout() {
        val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val root = findViewById<LinearLayout>(R.id.root)
        val mapC = findViewById<FrameLayout>(R.id.mapContainer)
        val dash = findViewById<LinearLayout>(R.id.dashPanel)
        val dm = resources.displayMetrics
        val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        if (land) {
            root.orientation = LinearLayout.HORIZONTAL
            mapC.layoutParams = LinearLayout.LayoutParams(0, MATCH, 1f)
            dash.layoutParams = LinearLayout.LayoutParams((dm.widthPixels * 0.36f).toInt(), MATCH)
        } else {
            root.orientation = LinearLayout.VERTICAL
            mapC.layoutParams = LinearLayout.LayoutParams(MATCH, 0, 1f)
            dash.layoutParams = LinearLayout.LayoutParams(MATCH, (dm.heightPixels * 0.40f).toInt())
        }
        // Keep map first in both orientations.
        if (root.getChildAt(0) !== mapC) { root.removeView(mapC); root.addView(mapC, 0) }
        dashboard.build(land)
        refreshDashboard()
    }

    private fun applyOrientationLock() {
        requestedOrientation = when (prefs.getString("screenOrient", "auto")) {
            "land" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            "port" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        }
    }

    // ---------------------------------------------------------------- map

    private fun setupMap() {
        map = MapView(this)
        map.setMultiTouchControls(true)
        map.zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        map.isTilesScaledToDpi = true
        map.minZoomLevel = 3.0
        map.maxZoomLevel = 20.0
        map.isVerticalMapRepetitionEnabled = false
        findViewById<FrameLayout>(R.id.mapContainer)
            .addView(map, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        offTrackLine = Polyline(map).apply {
            outlinePaint.color = Color.RED
            outlinePaint.strokeWidth = 4 * density
            outlinePaint.pathEffect = DashPathEffect(floatArrayOf(14 * density, 10 * density), 0f)
            isEnabled = false
            infoWindow = null
        }
        waypointOverlay = WaypointOverlay(density)
        riderOverlay = RiderOverlay(density)
        copyright = CopyrightOverlay(this)

        applyMapSource()
        rebuildOverlays()

        if (prefs.contains("lat")) {
            map.controller.setZoom(prefs.getFloat("zoom", 14f).toDouble())
            map.controller.setCenter(GeoPoint(prefs.getFloat("lat", 0f).toDouble(), prefs.getFloat("lon", 0f).toDouble()))
        } else {
            map.controller.setZoom(5.0)
            map.controller.setCenter(GeoPoint(48.0, 10.0))
        }
        map.mapOrientation = 0f

        // Dragging the map stops "follow me"; the ◎ button turns it back on.
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        map.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = ev.x; downY = ev.y }
                MotionEvent.ACTION_MOVE ->
                    if (followMode && (abs(ev.x - downX) > slop * 2 || abs(ev.y - downY) > slop * 2)) setFollow(false)
            }
            false
        }
    }

    private fun applyMapSource() {
        val src = prefs.getString("mapSource", "topo")
        if (src == "offline") {
            val files = offlineMaps()
            if (files.isNotEmpty()) {
                forgeProvider?.detach()
                val ts = MapsForgeTileSource.createFromFiles(files.toTypedArray())
                val prov = MapsForgeTileProvider(SimpleRegisterReceiver(this), ts, null)
                forgeProvider = prov
                map.setTileProvider(prov)
                applyNight()
                return
            }
            toast("No offline maps imported yet — using online map")
        }
        if (forgeProvider != null) {
            forgeProvider?.detach()
            forgeProvider = null
            map.setTileProvider(MapTileProviderBasic(applicationContext))
        }
        map.setTileSource(if (src == "osm") TileSourceFactory.MAPNIK else TileSourceFactory.OpenTopo)
        applyNight()
    }

    private fun applyNight() {
        val to = map.overlayManager.tilesOverlay
        to.setColorFilter(if (night) TilesOverlay.INVERT_COLORS else null)
        to.loadingBackgroundColor = if (night) Color.BLACK else Color.rgb(230, 230, 230)
        to.loadingLineColor = if (night) Color.DKGRAY else Color.LTGRAY
        map.invalidate()
    }

    private fun offlineMaps(): List<File> =
        App.mapsDir(this).listFiles { f -> f.isFile && f.name.endsWith(".map", true) }?.sortedBy { it.name }.orEmpty()

    private fun rebuildOverlays() {
        map.overlays.clear()
        for (g in loaded) for (t in g.data.tracks) {
            val pl = Polyline(map)
            pl.setPoints((0 until t.size).map { GeoPoint(t.lat[it], t.lon[it]) })
            pl.outlinePaint.apply {
                color = g.color
                strokeWidth = 7 * density
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                isAntiAlias = true
            }
            pl.infoWindow = null
            map.overlays.add(pl)
        }
        map.overlays.add(offTrackLine)
        map.overlays.add(waypointOverlay)
        map.overlays.add(riderOverlay)
        map.overlays.add(copyright)
        map.invalidate()
    }

    private fun setFollow(on: Boolean) {
        followMode = on
        btnRecenter.isSelected = !on
        if (on) lastLoc?.let { map.controller.animateTo(GeoPoint(it.latitude, it.longitude)) }
    }

    private fun toggleHeading() {
        headingUp = !headingUp
        prefs.edit().putBoolean("headingUp", headingUp).apply()
        btnOrientation.text = if (headingUp) "▲" else "N"
        map.mapOrientation = if (headingUp && hasBearing) -bearing else 0f
        toast(if (headingUp) "Heading up" else "North up")
    }

    private fun toggleNight() {
        night = !night
        prefs.edit().putBoolean("night", night).apply()
        applyNight()
    }

    private fun fitToTracks() {
        var n = -90.0; var s = 90.0; var e = -180.0; var w = 180.0
        var any = false
        for (g in loaded) {
            for (t in g.data.tracks) for (i in 0 until t.size) {
                n = max(n, t.lat[i]); s = min(s, t.lat[i]); e = max(e, t.lon[i]); w = min(w, t.lon[i]); any = true
            }
            for (p in g.data.waypoints) {
                n = max(n, p.lat); s = min(s, p.lat); e = max(e, p.lon); w = min(w, p.lon); any = true
            }
        }
        if (!any) return
        zoomTo(BoundingBox(n, e, s, w))
    }

    private fun zoomTo(bb: BoundingBox) {
        setFollow(false)
        map.post {
            if (bb.latitudeSpan < 0.001 && bb.longitudeSpan < 0.001) {
                map.controller.setZoom(15.0); map.controller.setCenter(bb.centerWithDateLine)
            } else map.zoomToBoundingBox(bb, true, (60 * density).toInt())
        }
    }

    // ---------------------------------------------------------------- buttons

    private fun setupButtons() {
        findViewById<Button>(R.id.btnGpx).setOnClickListener { gpxPicker.launch(arrayOf("*/*")) }
        findViewById<Button>(R.id.btnTracks).setOnClickListener { showTracks() }
        findViewById<Button>(R.id.btnSettings).setOnClickListener { showSettings() }
        findViewById<Button>(R.id.btnZoomIn).setOnClickListener { map.controller.zoomIn() }
        findViewById<Button>(R.id.btnZoomOut).setOnClickListener { map.controller.zoomOut() }
        btnRecenter.setOnClickListener { setFollow(true) }
        btnOrientation.text = if (headingUp) "▲" else "N"
        btnOrientation.setOnClickListener { toggleHeading() }

        findViewById<Button>(R.id.btnTripPlus).setOnClickListener { adjustTrip(+1) }
        findViewById<Button>(R.id.btnTripMinus).setOnClickListener { adjustTrip(-1) }
        val reset = findViewById<Button>(R.id.btnTripReset)
        reset.setOnClickListener { toast("Hold RESET to zero the trip") }
        reset.setOnLongClickListener { trip.resetTrip1(); refreshDashboard(); toast("Trip reset"); true }
    }

    private fun adjustTrip(dir: Int) {
        trip.adjustTrip1(dir * prefs.getInt("tripStep", 10).toDouble())
        refreshDashboard()
    }

    private fun perform(a: KeyAction) {
        when (a) {
            KeyAction.TRIP_PLUS -> adjustTrip(+1)
            KeyAction.TRIP_MINUS -> adjustTrip(-1)
            KeyAction.RESET_TRIP1 -> { trip.resetTrip1(); refreshDashboard(); toast("Trip reset") }
            KeyAction.ZOOM_IN -> map.controller.zoomIn()
            KeyAction.ZOOM_OUT -> map.controller.zoomOut()
            KeyAction.RECENTER -> setFollow(true)
            KeyAction.TOGGLE_HEADING -> toggleHeading()
            KeyAction.TOGGLE_NIGHT -> toggleNight()
        }
    }

    /** Handlebar remote buttons. Intercepted before views so arrows don't move focus. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val a = keys.actionFor(event.keyCode) ?: return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && (event.repeatCount == 0 || a.repeatable)) perform(a)
        return true
    }

    // ---------------------------------------------------------------- dashboard

    private fun onCellTap(t: WidgetType) {
        val (what, action) = when (t) {
            WidgetType.TRIP2 -> "trip 2" to { trip.resetTrip2() }
            WidgetType.MAX_SPEED -> "max speed" to { trip.resetMax() }
            WidgetType.AVG_SPEED -> "average speed" to { trip.resetAvg() }
            else -> return
        }
        AlertDialog.Builder(this)
            .setTitle("Reset $what?")
            .setPositiveButton("Reset") { _, _ -> action(); refreshDashboard() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickWidget(slot: Int) {
        val all = WidgetType.values()
        AlertDialog.Builder(this)
            .setTitle("Show in this box")
            .setSingleChoiceItems(all.map { it.title }.toTypedArray(), all.indexOf(dashboard.typeAt(slot))) { d, which ->
                dashboard.setType(slot, all[which]); refreshDashboard(); d.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshDashboard() {
        if (!::dashboard.isInitialized || !::obdUi.isInitialized) return
        val loc = lastLoc
        val fresh = loc != null && SystemClock.elapsedRealtime() - lastFixAt < 5000
        val f = follow
        val nearest = if (f?.nextWpt == null && loc != null) follower.nearestWaypoint(loc.latitude, loc.longitude) else null
        val alt = if (loc != null && fresh) {
            if (Build.VERSION.SDK_INT >= 34 && loc.hasMslAltitude()) loc.mslAltitudeMeters
            else if (loc.hasAltitude()) loc.altitude else null
        } else null
        dashboard.update(
            DashData(
                hasFix = fresh,
                speedKmh = if (fresh) (if (loc!!.hasSpeed()) loc.speed * 3.6 else 0.0) else null,
                trip1Km = trip.trip1 / 1000,
                trip2Km = trip.trip2 / 1000,
                odoKm = trip.odo / 1000,
                cap = if (hasBearing) bearing.toDouble() else null,
                alt = alt,
                acc = if (fresh && loc!!.hasAccuracy()) loc.accuracy else null,
                follow = f,
                nearestWpt = nearest,
                maxKmh = trip.maxSpeed * 3.6,
                avgKmh = trip.avgSpeed()?.times(3.6),
                battery = batteryPercent(),
                offTrackThreshold = prefs.getInt("offTrackM", 50),
                obd = obd::get,
            )
        )
        obd.wanted = dashboard.wantedObd()
        val (obdText, obdColor) = obdUi.label()
        obdStatus.text = obdText
        obdStatus.setTextColor(obdColor)
        when {
            locationManager == null -> gpsStatus.text = "GPS: no permission"
            loc == null -> gpsStatus.text = "GPS: searching…"
            !fresh -> gpsStatus.text = "GPS: signal lost"
            else -> gpsStatus.text = String.format(Locale.US, "GPS ±%.0f m", loc.accuracy)
        }
        gpsStatus.setTextColor(if (fresh) 0xFF60FF60.toInt() else 0xFFFF6060.toInt())
    }

    private fun requestBluetooth(onGranted: () -> Unit) {
        if (Build.VERSION.SDK_INT < 31) { onGranted(); return }
        val perms = arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        if (perms.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) { onGranted(); return }
        onBtGranted = onGranted
        btPermissionRequest.launch(perms)
    }

    private fun batteryPercent(): Int {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return -1
        val l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val s = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (l >= 0 && s > 0) l * 100 / s else -1
    }

    // ---------------------------------------------------------------- location

    private fun requestLocationPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            permissionRequest.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }

    private fun startLocation() {
        if (locationManager != null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
            locationManager = lm
            if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) askEnableGps()
            if (lastLoc == null) lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let {
                map.controller.setZoom(max(map.zoomLevelDouble, 14.0))
                map.controller.setCenter(GeoPoint(it.latitude, it.longitude))
            }
        } catch (e: Exception) {
            toast("Cannot start GPS: ${e.message}")
        }
    }

    private fun stopLocation() {
        locationManager?.removeUpdates(this)
        locationManager = null
    }

    private fun askEnableGps() {
        AlertDialog.Builder(this)
            .setTitle("GPS is off")
            .setMessage("Turn on Location to navigate.")
            .setPositiveButton("Open settings") { _, _ -> startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            .setNegativeButton("Later", null)
            .show()
    }

    override fun onLocationChanged(loc: Location) {
        lastLoc = loc
        lastFixAt = SystemClock.elapsedRealtime()
        trip.onLocation(loc)
        if (loc.hasBearing() && loc.hasSpeed() && loc.speed > 1.5f) { bearing = loc.bearing; hasBearing = true }

        val gp = GeoPoint(loc.latitude, loc.longitude)
        riderOverlay.position = gp
        riderOverlay.bearing = bearing
        riderOverlay.accuracy = if (loc.hasAccuracy()) loc.accuracy else 0f

        follow = follower.update(loc.latitude, loc.longitude)
        updateOffTrack(gp)

        if (headingUp && hasBearing) map.mapOrientation = -bearing
        if (followMode) map.controller.animateTo(gp)
        map.invalidate()
        refreshDashboard()
    }

    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) { askEnableGps() }
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    private fun updateOffTrack(gp: GeoPoint) {
        val f = follow
        val thr = prefs.getInt("offTrackM", 50)
        if (f != null && thr > 0 && f.offDistance > thr) {
            offTrackLine.setPoints(listOf(gp, GeoPoint(f.nearestLat, f.nearestLon)))
            offTrackLine.isEnabled = true
            val toTrack = GeoMath.bearing(gp.latitude, gp.longitude, f.nearestLat, f.nearestLon)
            val arrow = if (hasBearing) arrowFor(toTrack - bearing) else ""
            val dist = if (f.offDistance >= 1000) String.format(Locale.getDefault(), "%.2f km", f.offDistance / 1000)
                       else String.format(Locale.getDefault(), "%.0f m", f.offDistance)
            banner.text = "OFF TRACK  $dist  $arrow".trim()
            banner.visibility = TextView.VISIBLE
            val now = SystemClock.elapsedRealtime()
            if (prefs.getBoolean("offTrackSound", true) && (!offTrack || now - lastBeepAt > 15_000)) {
                tone?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 700)
                lastBeepAt = now
            }
            offTrack = true
        } else {
            offTrackLine.isEnabled = false
            banner.visibility = TextView.GONE
            offTrack = false
        }
    }

    /** Arrow showing which way the track is, relative to where the bike points. */
    private fun arrowFor(rel: Double): String {
        val r = ((rel % 360) + 360) % 360
        val arrows = arrayOf("↑", "↗", "→", "↘", "↓", "↙", "←", "↖")
        return arrows[(((r + 22.5) / 45).toInt()) % 8]
    }

    // ---------------------------------------------------------------- GPX files

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        }
        if (uri != null) {
            if (queryName(uri)?.endsWith(".map", true) == true) importMapFile(uri) else importGpx(listOf(uri))
            intent.action = null
        }
    }

    private fun loadSavedGpx() {
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                App.gpxDir(this@MainActivity).listFiles { f -> f.isFile }?.sortedBy { it.lastModified() }.orEmpty()
                    .mapNotNull { f -> runCatching { f to f.inputStream().use { GpxParser.parse(it, f.name.removeSuffix(".gpx")) } }.getOrNull() }
            }
            for ((f, d) in list) addLoaded(f, d)
            onTracksChanged(fit = false)
        }
    }

    private fun addLoaded(f: File, d: GpxData) {
        loaded.removeAll { it.file.name == f.name }
        val used = loaded.map { it.color }.toSet()
        val color = trackColors.firstOrNull { it !in used } ?: trackColors[loaded.size % trackColors.size]
        loaded.add(LoadedGpx(f, d, color))
    }

    private fun importGpx(uris: List<Uri>) {
        lifecycleScope.launch {
            val results = withContext(Dispatchers.IO) { uris.map { runCatching { importOne(it) } } }
            var ok = 0
            var lastError: String? = null
            for (r in results) {
                r.onSuccess { (f, d) -> addLoaded(f, d); ok++ }
                r.onFailure { lastError = it.message }
            }
            if (ok > 0) onTracksChanged(fit = true)
            when {
                ok > 0 && lastError == null -> toast("Loaded $ok GPX file${if (ok > 1) "s" else ""}")
                ok > 0 -> toast("Loaded $ok, some files failed: $lastError")
                else -> toast("Could not read GPX: $lastError")
            }
        }
    }

    private fun importOne(uri: Uri): Pair<File, GpxData> {
        var name = queryName(uri) ?: "track_${System.currentTimeMillis()}.gpx"
        name = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        if (!name.lowercase(Locale.ROOT).endsWith(".gpx")) name += ".gpx"
        val dest = File(App.gpxDir(this), name)
        val tmp = File(dest.path + ".part")
        contentResolver.openInputStream(uri)!!.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
        val data = try {
            tmp.inputStream().use { GpxParser.parse(it, name.removeSuffix(".gpx")) }
        } catch (e: Exception) {
            tmp.delete(); throw IllegalArgumentException("$name is not a valid GPX file")
        }
        if (data.tracks.isEmpty() && data.waypoints.isEmpty()) {
            tmp.delete(); throw IllegalArgumentException("$name has no tracks or waypoints")
        }
        dest.delete()
        tmp.renameTo(dest)
        return dest to data
    }

    private fun onTracksChanged(fit: Boolean) {
        rebuildOverlays()
        val tracks = loaded.flatMap { it.data.tracks }
        val wpts = loaded.flatMap { it.data.waypoints }
        waypointOverlay.waypoints = wpts
        lifecycleScope.launch(Dispatchers.Default) { follower.setData(tracks, wpts) }
        if (tracks.isEmpty()) { follow = null; offTrackLine.isEnabled = false; banner.visibility = TextView.GONE }
        if (fit) fitToTracks()
        map.invalidate()
    }

    private fun showTracks() {
        if (loaded.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("No tracks loaded")
                .setMessage("Tap GPX to load .gpx files. You can also open a .gpx from your file manager, e-mail or WhatsApp with Endurobobilas Nav.")
                .setPositiveButton("Load GPX") { _, _ -> gpxPicker.launch(arrayOf("*/*")) }
                .setNegativeButton("Close", null)
                .show()
            return
        }
        val items = loaded.map { g ->
            val km = g.data.tracks.sumOf { it.length } / 1000
            String.format(Locale.getDefault(), "%s\n   %.1f km · %d wpt", g.file.name.removeSuffix(".gpx"), km, g.data.waypoints.size)
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Loaded tracks")
            .setItems(items) { _, which -> trackOptions(loaded[which]) }
            .setPositiveButton("Show all") { _, _ -> fitToTracks() }
            .setNeutralButton("Remove all") { _, _ ->
                AlertDialog.Builder(this).setTitle("Remove all tracks?")
                    .setPositiveButton("Remove") { _, _ ->
                        loaded.forEach { it.file.delete() }; loaded.clear(); onTracksChanged(false)
                    }
                    .setNegativeButton("Cancel", null).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun trackOptions(g: LoadedGpx) {
        AlertDialog.Builder(this)
            .setTitle(g.file.name.removeSuffix(".gpx"))
            .setItems(arrayOf("Show on map", "Remove")) { _, which ->
                when (which) {
                    0 -> {
                        val pts = g.data.tracks.flatMap { t -> (0 until t.size).map { GeoPoint(t.lat[it], t.lon[it]) } } +
                            g.data.waypoints.map { GeoPoint(it.lat, it.lon) }
                        if (pts.isNotEmpty()) zoomTo(BoundingBox.fromGeoPoints(pts))
                    }
                    1 -> { g.file.delete(); loaded.remove(g); onTracksChanged(false) }
                }
            }
            .show()
    }

    // ---------------------------------------------------------------- offline maps

    private fun importMapFile(uri: Uri) {
        val name = (queryName(uri) ?: "map.map").replace(Regex("[\\\\/:*?\"<>|]"), "_")
        if (!name.endsWith(".map", true)) {
            AlertDialog.Builder(this).setTitle("Not a map file")
                .setMessage("Offline maps must be Mapsforge .map files (for example from download.mapsforge.org or openandromaps.org).")
                .setPositiveButton("OK", null).show()
            return
        }
        val dialog = AlertDialog.Builder(this).setTitle("Importing map").setMessage("Copying…").setCancelable(false).show()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = App.mapsDir(this@MainActivity)
                    val tmp = File(dir, "$name.part")
                    contentResolver.openInputStream(uri)!!.use { input ->
                        tmp.outputStream().use { out ->
                            val buf = ByteArray(1 shl 16)
                            var total = 0L
                            var shown = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                total += n
                                if (total - shown > 8L * 1024 * 1024) {
                                    shown = total
                                    val mb = total / (1024 * 1024)
                                    withContext(Dispatchers.Main) { dialog.setMessage("Copying… $mb MB") }
                                }
                            }
                        }
                    }
                    val dest = File(dir, name)
                    dest.delete()
                    if (!tmp.renameTo(dest)) error("could not save file")
                }
            }
            dialog.dismiss()
            result.onSuccess {
                prefs.edit().putString("mapSource", "offline").apply()
                applyMapSource()
                rebuildOverlays()
                toast("Offline map ready: $name")
            }.onFailure { toast("Map import failed: ${it.message}") }
        }
    }

    private fun manageOfflineMaps() {
        val files = offlineMaps()
        if (files.isEmpty()) {
            AlertDialog.Builder(this).setTitle("Offline maps")
                .setMessage("No offline maps yet.\n\nDownload a Mapsforge .map file for your country (download.mapsforge.org, openandromaps.org), then import it here. Offline maps work with no mobile signal.")
                .setPositiveButton("Import .map") { _, _ -> mapPicker.launch(arrayOf("*/*")) }
                .setNegativeButton("Close", null).show()
            return
        }
        val items = files.map { String.format(Locale.getDefault(), "%s  (%.0f MB)", it.name, it.length() / 1048576.0) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Offline maps — tap to delete")
            .setItems(items) { _, which ->
                val f = files[which]
                AlertDialog.Builder(this).setTitle("Delete ${f.name}?")
                    .setPositiveButton("Delete") { _, _ -> f.delete(); applyMapSource(); rebuildOverlays() }
                    .setNegativeButton("Cancel", null).show()
            }
            .setPositiveButton("Import .map") { _, _ -> mapPicker.launch(arrayOf("*/*")) }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---------------------------------------------------------------- settings

    private fun showSettings() {
        val src = when (prefs.getString("mapSource", "topo")) {
            "osm" -> "OpenStreetMap (online)"; "offline" -> "Offline .map files"; else -> "OpenTopoMap (online)"
        }
        val thr = prefs.getInt("offTrackM", 50)
        val orient = when (prefs.getString("screenOrient", "auto")) { "land" -> "Landscape"; "port" -> "Portrait"; else -> "Auto-rotate" }
        val items = arrayOf(
            "Map: $src",
            "Offline maps (${offlineMaps().size})…",
            "Night mode: ${if (night) "ON" else "OFF"}",
            "Off-track alarm: ${if (thr > 0) "$thr m" else "OFF"}",
            "Off-track beep: ${if (prefs.getBoolean("offTrackSound", true)) "ON" else "OFF"}",
            "Trip +/- step: ${prefs.getInt("tripStep", 10)} m",
            "Remote control buttons…",
            "Screen: $orient",
            "Reset odometer…",
            "About",
            "OBD2 engine data…",
        )
        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> chooseMapSource()
                    1 -> manageOfflineMaps()
                    2 -> toggleNight()
                    3 -> choose("Off-track alarm", listOf("OFF" to 0, "25 m" to 25, "50 m" to 50, "100 m" to 100, "200 m" to 200, "500 m" to 500), thr) {
                        prefs.edit().putInt("offTrackM", it).apply(); refreshDashboard()
                    }
                    4 -> prefs.edit().putBoolean("offTrackSound", !prefs.getBoolean("offTrackSound", true)).apply()
                    5 -> choose("Trip +/- step", listOf("10 m" to 10, "50 m" to 50, "100 m" to 100), prefs.getInt("tripStep", 10)) {
                        prefs.edit().putInt("tripStep", it).apply()
                    }
                    6 -> showRemoteButtons()
                    7 -> {
                        val opts = listOf("Auto-rotate" to "auto", "Landscape" to "land", "Portrait" to "port")
                        val cur = opts.indexOfFirst { it.second == prefs.getString("screenOrient", "auto") }
                        AlertDialog.Builder(this).setTitle("Screen")
                            .setSingleChoiceItems(opts.map { it.first }.toTypedArray(), cur) { d, w ->
                                prefs.edit().putString("screenOrient", opts[w].second).apply(); applyOrientationLock(); d.dismiss()
                            }.show()
                    }
                    8 -> AlertDialog.Builder(this).setTitle("Reset odometer to 0?")
                        .setPositiveButton("Reset") { _, _ -> trip.resetOdo(); refreshDashboard() }
                        .setNegativeButton("Cancel", null).show()
                    9 -> AlertDialog.Builder(this).setTitle("Endurobobilas Nav ${BuildConfig.VERSION_NAME}")
                        .setMessage("GPX track navigation and rally tripmeter.\n\nMap data © OpenStreetMap contributors. OpenTopoMap © CC-BY-SA.\n\nTips:\n• Long-press a dashboard box to change what it shows.\n• Tap Trip 2 / Max / Avg boxes to reset them.\n• Hold RESET to zero the trip.")
                        .setPositiveButton("OK", null).show()
                    10 -> obdUi.showMain()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun chooseMapSource() {
        val opts = listOf("OpenTopoMap (online, terrain)" to "topo", "OpenStreetMap (online)" to "osm", "Offline .map files" to "offline")
        val cur = opts.indexOfFirst { it.second == prefs.getString("mapSource", "topo") }
        AlertDialog.Builder(this).setTitle("Map")
            .setSingleChoiceItems(opts.map { it.first }.toTypedArray(), cur) { d, w ->
                d.dismiss()
                if (opts[w].second == "offline" && offlineMaps().isEmpty()) { manageOfflineMaps(); return@setSingleChoiceItems }
                prefs.edit().putString("mapSource", opts[w].second).apply()
                applyMapSource()
                rebuildOverlays()
            }.show()
    }

    private fun choose(title: String, opts: List<Pair<String, Int>>, current: Int, onPick: (Int) -> Unit) {
        AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(opts.map { it.first }.toTypedArray(), opts.indexOfFirst { it.second == current }) { d, w ->
                onPick(opts[w].second); d.dismiss()
            }.show()
    }

    private fun showRemoteButtons() {
        val actions = KeyAction.values()
        val items = actions.map { a ->
            val k = keys.keysFor(a)
            "${a.label}:  " + if (k.isEmpty()) "—" else k.joinToString(", ") { KeyMapper.keyName(it) }
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Remote buttons — tap to learn")
            .setItems(items) { _, which -> learnKey(actions[which]) }
            .setNeutralButton("Defaults") { _, _ -> keys.resetDefaults(); showRemoteButtons() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun learnKey(a: KeyAction) {
        val d = AlertDialog.Builder(this)
            .setTitle(a.label)
            .setMessage("Press the remote button you want for \"${a.label}\" now.")
            .setNeutralButton("Clear") { _, _ -> keys.clear(a); showRemoteButtons() }
            .setNegativeButton("Cancel") { _, _ -> showRemoteButtons() }
            .create()
        d.setOnKeyListener { dlg, code, ev ->
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_HOME) return@setOnKeyListener false
            if (ev.action == KeyEvent.ACTION_UP) {
                keys.assign(code, a)
                toast("${KeyMapper.keyName(code)} → ${a.label}")
                dlg.dismiss()
                showRemoteButtons()
            }
            true
        }
        d.show()
    }

    // ---------------------------------------------------------------- helpers

    private fun queryName(uri: Uri): String? {
        val n = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        return n ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
