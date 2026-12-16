package com.endurobobilas.nav.trip

import android.content.SharedPreferences
import android.location.Location

/**
 * Rally-style tripmeter: total odometer, resettable partial trip (with +/-
 * correction for roadbook riding), second trip, max and average speed.
 * Distances in metres, speeds in m/s. GPS jitter is filtered so standing
 * still does not add distance.
 */
class TripMeter(private val prefs: SharedPreferences) {

    var odo = getD("t_odo"); private set
    var trip1 = getD("t_trip1"); private set
    var trip2 = getD("t_trip2"); private set
    var maxSpeed = getD("t_max"); private set
    private var movingDist = getD("t_mdist")
    private var movingTimeS = getD("t_mtime")

    private var anchor: Location? = null
    private var updates = 0

    fun onLocation(loc: Location) {
        if (loc.hasAccuracy() && loc.accuracy > 35f) return
        val prev = anchor
        if (prev == null) { anchor = loc; return }
        val d = prev.distanceTo(loc).toDouble()
        val dt = (loc.elapsedRealtimeNanos - prev.elapsedRealtimeNanos) / 1e9
        if (dt <= 0) return
        if (d / dt > 80.0) { anchor = loc; return } // GPS jump, ignore
        val moving = loc.hasSpeed() && loc.speed > 0.7f
        val minStep = maxOf(4.0, (if (loc.hasAccuracy()) loc.accuracy else 10f) * 0.6)
        if (d >= minStep || (moving && d >= 1.0)) {
            odo += d; trip1 += d; trip2 += d
            movingDist += d; movingTimeS += dt
            anchor = loc
        } else if (dt > 60) {
            anchor = loc // long stop: re-anchor without adding distance
        }
        if (loc.hasSpeed() && loc.speed > maxSpeed && (!loc.hasAccuracy() || loc.accuracy < 15f))
            maxSpeed = loc.speed.toDouble()
        if (++updates % 10 == 0) save()
    }

    fun avgSpeed(): Double? = if (movingTimeS > 30) movingDist / movingTimeS else null

    fun adjustTrip1(meters: Double) { trip1 = (trip1 + meters).coerceAtLeast(0.0); save() }
    fun resetTrip1() { trip1 = 0.0; movingDist = 0.0; movingTimeS = 0.0; save() }
    fun resetTrip2() { trip2 = 0.0; save() }
    fun resetMax() { maxSpeed = 0.0; save() }
    fun resetAvg() { movingDist = 0.0; movingTimeS = 0.0; save() }
    fun resetOdo() { odo = 0.0; save() }

    fun save() {
        prefs.edit()
            .putLong("t_odo", odo.toRawBits())
            .putLong("t_trip1", trip1.toRawBits())
            .putLong("t_trip2", trip2.toRawBits())
            .putLong("t_max", maxSpeed.toRawBits())
            .putLong("t_mdist", movingDist.toRawBits())
            .putLong("t_mtime", movingTimeS.toRawBits())
            .apply()
    }

    private fun getD(key: String): Double =
        if (prefs.contains(key)) Double.fromBits(prefs.getLong(key, 0L)) else 0.0
}
