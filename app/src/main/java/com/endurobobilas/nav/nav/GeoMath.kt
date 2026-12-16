package com.endurobobilas.nav.nav

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

object GeoMath {
    const val R = 6371008.8
    const val D2R = Math.PI / 180.0

    fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = (lat2 - lat1) * D2R
        val dLon = (lon2 - lon1) * D2R
        val s1 = sin(dLat / 2)
        val s2 = sin(dLon / 2)
        val a = s1 * s1 + cos(lat1 * D2R) * cos(lat2 * D2R) * s2 * s2
        return 2 * R * asin(min(1.0, sqrt(a)))
    }

    /** Initial bearing in degrees 0..360 (0 = north, clockwise). */
    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = lat1 * D2R
        val p2 = lat2 * D2R
        val dl = (lon2 - lon1) * D2R
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (atan2(y, x) / D2R + 360.0) % 360.0
    }
}
