package com.endurobobilas.nav.gpx

import android.util.Xml
import com.endurobobilas.nav.nav.GeoMath
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream

class Track(val name: String, val lat: DoubleArray, val lon: DoubleArray, val ele: DoubleArray) {
    val size: Int get() = lat.size

    /** Cumulative distance in metres from the first point. */
    val cum: DoubleArray = DoubleArray(lat.size).also { c ->
        for (i in 1 until lat.size) c[i] = c[i - 1] + GeoMath.distance(lat[i - 1], lon[i - 1], lat[i], lon[i])
    }
    val length: Double get() = if (cum.isEmpty()) 0.0 else cum[cum.size - 1]
}

class Waypoint(val lat: Double, val lon: Double, val ele: Double?, val name: String, val desc: String?)

class GpxData(val name: String, val tracks: List<Track>, val waypoints: List<Waypoint>)

/**
 * Reads GPX 1.0 / 1.1: tracks (all segments of one <trk> joined), routes (<rte>)
 * and waypoints (<wpt>, plus named route points).
 */
object GpxParser {

    fun parse(input: InputStream, fileName: String): GpxData {
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        p.setInput(input, null)

        val tracks = ArrayList<Track>()
        val wpts = ArrayList<Waypoint>()
        val text = StringBuilder()

        var container: String? = null
        var trackName: String? = null
        val lats = ArrayList<Double>()
        val lons = ArrayList<Double>()
        val eles = ArrayList<Double>()

        var point: String? = null
        var pLat = 0.0
        var pLon = 0.0
        var pEle: Double? = null
        var pName: String? = null
        var pDesc: String? = null

        var event = p.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (local(p.name)) {
                        "trk", "rte" -> {
                            container = local(p.name); trackName = null
                            lats.clear(); lons.clear(); eles.clear()
                        }
                        "trkpt", "rtept", "wpt" -> {
                            point = local(p.name)
                            pLat = p.getAttributeValue(null, "lat")?.trim()?.toDoubleOrNull() ?: Double.NaN
                            pLon = p.getAttributeValue(null, "lon")?.trim()?.toDoubleOrNull() ?: Double.NaN
                            pEle = null; pName = null; pDesc = null
                        }
                    }
                    text.setLength(0)
                }
                XmlPullParser.TEXT -> text.append(p.text)
                XmlPullParser.END_TAG -> {
                    val t = text.toString().trim()
                    when (local(p.name)) {
                        "ele" -> if (point != null) pEle = t.toDoubleOrNull()
                        "name" -> if (point != null) pName = t
                                  else if (container != null && trackName == null) trackName = t
                        "desc", "cmt" -> if (point != null && pDesc.isNullOrEmpty()) pDesc = t
                        "trkpt", "rtept" -> {
                            if (!pLat.isNaN() && !pLon.isNaN()) {
                                lats.add(pLat); lons.add(pLon); eles.add(pEle ?: Double.NaN)
                                if (point == "rtept" && !pName.isNullOrBlank())
                                    wpts.add(Waypoint(pLat, pLon, pEle, pName!!, pDesc))
                            }
                            point = null
                        }
                        "wpt" -> {
                            if (!pLat.isNaN() && !pLon.isNaN())
                                wpts.add(Waypoint(pLat, pLon, pEle, pName ?: "WPT ${wpts.size + 1}", pDesc))
                            point = null
                        }
                        "trk", "rte" -> {
                            if (lats.size >= 2) {
                                tracks.add(
                                    Track(
                                        trackName?.takeIf { it.isNotBlank() } ?: fileName,
                                        lats.toDoubleArray(), lons.toDoubleArray(), eles.toDoubleArray()
                                    )
                                )
                            }
                            container = null
                        }
                    }
                    text.setLength(0)
                }
            }
            event = p.next()
        }
        return GpxData(fileName, tracks, wpts)
    }

    private fun local(n: String) = n.substringAfter(':')
}
