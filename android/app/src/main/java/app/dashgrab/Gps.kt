package app.dashgrab

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/** One GPS fix. [camTime] is on the camera's clock, the same clock as clip names. */
data class TrackPoint(
    val utc: Instant,
    val camTime: LocalDateTime,
    val lat: Double,
    val lon: Double,
    val mph: Float,
    val course: Float,
)

/**
 * The camera writes GPS as plain NMEA text, one file per recorded minute,
 * named like its video clip ("20250101120000_0060.gpx"). Every 8 minutes it
 * packs those into a tar archive ("..._0480.git").
 */
data class GpsFile(val name: String, val start: LocalDateTime, val seconds: Int) {
    val isArchive: Boolean get() = name.endsWith(".git")
    val end: LocalDateTime get() = start.plusSeconds(seconds.toLong())

    companion object {
        private val TS = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
        fun parse(name: String): GpsFile? {
            val parts = name.substringBeforeLast('.').split('_')
            if (parts.size < 2 || parts[0].length != 14) return null
            val start = runCatching { LocalDateTime.parse(parts[0], TS) }.getOrNull() ?: return null
            return GpsFile(name, start, parts[1].toIntOrNull() ?: 60)
        }
    }
}

object Nmea {
    private val CAM_TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
    private const val KNOTS_TO_MPH = 1.150779f

    /** Parses one minute file. Points without a fix are dropped. */
    fun parse(text: String): List<TrackPoint> {
        var camStart: LocalDateTime? = null
        val fixes = mutableListOf<Triple<Instant, Pair<Double, Double>, Pair<Float, Float>>>()
        // Archive entries hold text blocks separated by runs of zero bytes.
        for (raw in text.replace('\u0000', '\n').lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("\$GPSCAMTIME")) {
                camStart = runCatching {
                    LocalDateTime.parse(line.substringAfter(' ').trim(), CAM_TIME)
                }.getOrNull()
                continue
            }
            if (!(line.startsWith("\$GPRMC") || line.startsWith("\$GNRMC")) || !checksumOk(line)) continue
            val f = line.substringBefore('*').split(',')
            if (f.size < 10 || f[2] != "A") continue
            val time = parseTime(f[1]) ?: continue
            val date = parseDate(f[9]) ?: continue
            val lat = coord(f[3], f[4]) ?: continue
            val lon = coord(f[5], f[6]) ?: continue
            val mph = (f[7].toFloatOrNull() ?: 0f) * KNOTS_TO_MPH
            val course = f[8].toFloatOrNull() ?: 0f
            fixes += Triple(LocalDateTime.of(date, time).toInstant(ZoneOffset.UTC), lat to lon, mph to course)
        }
        if (fixes.isEmpty()) return emptyList()
        // The camera's clock may be UTC or local time: work out its offset from
        // GPS time, rounded to the nearest quarter hour.
        val offset = camStart?.let { cam ->
            val secs = Duration.between(cam.toInstant(ZoneOffset.UTC), fixes.first().first).seconds
            Duration.ofMinutes(((secs / 60.0) / 15.0).roundToLong() * 15)
        } ?: Duration.ZERO
        return fixes.map { (utc, ll, sc) ->
            TrackPoint(utc, LocalDateTime.ofInstant(utc.minus(offset), ZoneOffset.UTC), ll.first, ll.second, sc.first, sc.second)
        }
    }

    fun checksumOk(line: String): Boolean {
        val star = line.lastIndexOf('*')
        if (!line.startsWith("$") || star < 0 || star + 3 > line.length) return false
        var sum = 0
        for (c in line.substring(1, star)) sum = sum xor c.code
        return line.substring(star + 1, star + 3).toIntOrNull(16) == sum
    }

    private fun parseTime(s: String): LocalTime? = runCatching {
        LocalTime.of(s.substring(0, 2).toInt(), s.substring(2, 4).toInt(), s.substring(4, 6).toInt())
    }.getOrNull()

    private fun parseDate(s: String): LocalDate? = runCatching {
        LocalDate.of(2000 + s.substring(4, 6).toInt(), s.substring(2, 4).toInt(), s.substring(0, 2).toInt())
    }.getOrNull()

    /** "5130.04200","N" -> 51.5007 (ddmm.mmmm / dddmm.mmmm). */
    private fun coord(v: String, hemi: String): Double? {
        val dot = v.indexOf('.')
        if (dot < 3) return null
        val deg = v.substring(0, dot - 2).toDoubleOrNull() ?: return null
        val min = v.substring(dot - 2).toDoubleOrNull() ?: return null
        val d = deg + min / 60.0
        return if (hemi == "S" || hemi == "W") -d else d
    }
}

object Tar {
    /** (name, contents) for each file in a tar archive, with zero padding removed. */
    fun members(bytes: ByteArray): List<Pair<String, ByteArray>> {
        val out = mutableListOf<Pair<String, ByteArray>>()
        var off = 0
        while (off + 512 <= bytes.size && bytes[off] != 0.toByte()) {
            val h = header(bytes, off) ?: break
            val start = off + 512
            val end = minOf(start + h.second.toInt(), bytes.size)
            out += h.first to trimZeros(bytes.copyOfRange(start, end))
            off = start + ((h.second + 511) / 512 * 512).toInt()
        }
        return out
    }

    /** Parses a 512-byte tar header: (name, size). */
    fun header(b: ByteArray, off: Int = 0): Pair<String, Long>? {
        if (off + 512 > b.size) return null
        val name = String(b, off, 100, Charsets.ISO_8859_1).substringBefore('\u0000')
        val size = String(b, off + 124, 12, Charsets.ISO_8859_1).trim('\u0000', ' ').toLongOrNull(8) ?: return null
        return name to size
    }

    fun trimZeros(b: ByteArray): ByteArray {
        var n = b.size
        while (n > 0 && b[n - 1] == 0.toByte()) n--
        return if (n == b.size) b else b.copyOf(n)
    }
}

/** A drive's route plus its numbers. */
data class Route(val points: List<TrackPoint>) {
    /** The car never really moved: a recording made while parked. */
    val isParked: Boolean by lazy {
        points.isNotEmpty() && maxMph < MOVING_MPH &&
            points.all { Geo.miles(points[0].lat, points[0].lon, it.lat, it.lon) * METRES_PER_MILE <= PARKED_RADIUS_M }
    }

    val miles: Double by lazy {
        points.zipWithNext().sumOf { (a, b) -> Geo.miles(a.lat, a.lon, b.lat, b.lon) }
    }
    val maxMph: Float get() = points.maxOfOrNull { it.mph } ?: 0f
    /** Average while moving (ignores time stopped at junctions). */
    val movingMph: Float
        get() = points.filter { it.mph > 3f }.map { it.mph }.average().takeIf { !it.isNaN() }?.toFloat() ?: 0f

    /** Index of the point nearest [lat]/[lon], or null if none within [maxMiles]. */
    fun nearest(lat: Double, lon: Double, maxMiles: Double): Int? {
        val best = points.indices.minByOrNull { Geo.miles(lat, lon, points[it].lat, points[it].lon) } ?: return null
        return best.takeIf { Geo.miles(lat, lon, points[it].lat, points[it].lon) <= maxMiles }
    }

    companion object {
        const val METRES_PER_MILE = 1609.344
        /** Below this the car is treated as standing still. */
        const val MOVING_MPH = 3f
        /** GPS wanders a few metres even when stationary; ignore moves smaller than this when stopped. */
        const val MIN_STEP_M = 10.0
        /** A jump implying more than this is a GPS glitch, not driving. */
        const val MAX_PLAUSIBLE_MPH = 150.0
        const val PARKED_RADIUS_M = 50.0

        /** Points for one drive, from all the GPS minutes that overlap it, with GPS wobble removed. */
        fun forDrive(drive: Drive, all: List<TrackPoint>): Route = Route(
            clean(
                all.asSequence()
                    .filter { !it.camTime.isBefore(drive.start) && !it.camTime.isAfter(drive.end) }
                    .distinctBy { it.utc }
                    .sortedBy { it.utc }
                    .toList()
            )
        )

        /**
         * Drops GPS wobble while stopped (small moves at walking pace or below)
         * and glitches (jumps no car could make).
         */
        fun clean(points: List<TrackPoint>): List<TrackPoint> {
            val out = mutableListOf<TrackPoint>()
            for (p in points) {
                val last = out.lastOrNull()
                if (last == null) {
                    out += p
                    continue
                }
                val metres = Geo.miles(last.lat, last.lon, p.lat, p.lon) * METRES_PER_MILE
                val secs = maxOf(1L, java.time.Duration.between(last.utc, p.utc).seconds)
                if (metres / secs * 2.236936 > MAX_PLAUSIBLE_MPH) continue
                if (p.mph < MOVING_MPH && metres < MIN_STEP_M) continue
                out += p
            }
            return out
        }
    }
}

object Geo {
    fun miles(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 3958.8
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).let { it * it } +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).let { it * it }
        return 2 * r * asin(sqrt(a))
    }
}

/** Which clip of a drive a moment falls in, and how far into it. */
fun Drive.locate(t: LocalDateTime): Pair<Int, Long> {
    val i = segments.indexOfFirst { !t.isBefore(it.start) && t.isBefore(it.end) }
        .takeIf { it >= 0 }
        ?: segments.indices.minBy { abs(Duration.between(segments[it].start, t).seconds) }
    val ms = Duration.between(segments[i].start, t).toMillis().coerceIn(0, segments[i].seconds * 1000L)
    return i to ms
}

object Gpx {
    private val ISO = DateTimeFormatter.ISO_INSTANT

    fun write(name: String, route: Route): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        append("""<gpx version="1.1" creator="DashGrab" xmlns="http://www.topografix.com/GPX/1/1">""").append('\n')
        append("  <trk><name>").append(escape(name)).append("</name><trkseg>\n")
        for (p in route.points) {
            append("    <trkpt lat=\"%.6f\" lon=\"%.6f\"><time>%s</time><extensions><speed>%.2f</speed></extensions></trkpt>\n"
                .format(java.util.Locale.ROOT, p.lat, p.lon, ISO.format(p.utc), p.mph / 2.236936f))
        }
        append("  </trkseg></trk>\n</gpx>\n")
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
