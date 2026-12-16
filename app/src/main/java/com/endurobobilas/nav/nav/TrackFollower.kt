package com.endurobobilas.nav.nav

import com.endurobobilas.nav.gpx.Track
import com.endurobobilas.nav.gpx.Waypoint
import kotlin.math.cos
import kotlin.math.sqrt

class FollowState(
    val track: Track,
    /** Straight distance from rider to the nearest point of the track, metres. */
    val offDistance: Double,
    /** Distance already covered along the track, metres. */
    val progress: Double,
    val remaining: Double,
    val nearestLat: Double,
    val nearestLon: Double,
    val nextWpt: Waypoint?,
    /** Along-track distance to next waypoint, metres. */
    val nextWptDist: Double?,
)

/**
 * Finds where the rider is on the loaded tracks. Searches near the last
 * matched point first so self-crossing / out-and-back tracks don't jump.
 */
class TrackFollower {

    private class Hit(val track: Track, val index: Int, val frac: Double, val dist: Double)

    private class Data(
        val tracks: List<Track>,
        val waypoints: List<Waypoint>,
        val wptsOnTrack: Map<Track, List<Pair<Double, Waypoint>>>,
    )

    @Volatile private var data = Data(emptyList(), emptyList(), emptyMap())
    private var lastTrack: Track? = null
    private var lastIndex = 0

    /** Heavy for big files — call off the main thread. */
    fun setData(tracks: List<Track>, waypoints: List<Waypoint>) {
        val m = HashMap<Track, List<Pair<Double, Waypoint>>>()
        for (t in tracks) {
            val l = ArrayList<Pair<Double, Waypoint>>()
            for (w in waypoints) {
                val h = search(t, w.lat, w.lon, 0, t.size - 2) ?: continue
                if (h.dist < 250) l.add(along(h) to w)
            }
            l.sortBy { it.first }
            m[t] = l
        }
        data = Data(tracks, waypoints, m)
        lastTrack = null
    }

    fun update(lat: Double, lon: Double): FollowState? {
        val d = data
        if (d.tracks.isEmpty()) return null
        var hit: Hit? = null
        val lt = lastTrack
        if (lt != null && d.tracks.any { it === lt }) {
            hit = search(lt, lat, lon, lastIndex - 30, lastIndex + 400)
            if (hit != null && hit.dist > 150) hit = null
        }
        if (hit == null) {
            for (t in d.tracks) {
                val h = search(t, lat, lon, 0, t.size - 2) ?: continue
                if (hit == null || h.dist < hit.dist) hit = h
            }
        }
        val h = hit ?: return null
        lastTrack = h.track
        lastIndex = h.index
        val t = h.track
        val i = h.index
        val prog = along(h)
        val nLat = t.lat[i] + h.frac * (t.lat[i + 1] - t.lat[i])
        val nLon = t.lon[i] + h.frac * (t.lon[i + 1] - t.lon[i])
        val next = d.wptsOnTrack[t]?.firstOrNull { it.first > prog + 15 }
        return FollowState(
            t, h.dist, prog, (t.length - prog).coerceAtLeast(0.0), nLat, nLon,
            next?.second, next?.let { it.first - prog }
        )
    }

    /** Nearest waypoint in a straight line (used when no track is being followed). */
    fun nearestWaypoint(lat: Double, lon: Double): Pair<Waypoint, Double>? {
        var best: Waypoint? = null
        var bestD = Double.MAX_VALUE
        for (w in data.waypoints) {
            val dd = GeoMath.distance(lat, lon, w.lat, w.lon)
            if (dd < bestD) { bestD = dd; best = w }
        }
        return best?.let { it to bestD }
    }

    private fun along(h: Hit): Double {
        val c = h.track.cum
        return c[h.index] + h.frac * (c[h.index + 1] - c[h.index])
    }

    private fun search(t: Track, lat: Double, lon: Double, from: Int, to: Int): Hit? {
        if (t.size < 2) return null
        val a = from.coerceIn(0, t.size - 2)
        val b = to.coerceIn(0, t.size - 2)
        val k = GeoMath.D2R * GeoMath.R
        val kx = k * cos(lat * GeoMath.D2R)
        var bestI = -1
        var bestF = 0.0
        var bestD2 = Double.MAX_VALUE
        var x1 = (t.lon[a] - lon) * kx
        var y1 = (t.lat[a] - lat) * k
        for (i in a..b) {
            val x2 = (t.lon[i + 1] - lon) * kx
            val y2 = (t.lat[i + 1] - lat) * k
            val dx = x2 - x1
            val dy = y2 - y1
            val len2 = dx * dx + dy * dy
            var f = if (len2 <= 0.0) 0.0 else -(x1 * dx + y1 * dy) / len2
            if (f < 0) f = 0.0 else if (f > 1) f = 1.0
            val px = x1 + f * dx
            val py = y1 + f * dy
            val d2 = px * px + py * py
            if (d2 < bestD2) { bestD2 = d2; bestI = i; bestF = f }
            x1 = x2; y1 = y2
        }
        return if (bestI < 0) null else Hit(t, bestI, bestF, sqrt(bestD2))
    }
}
