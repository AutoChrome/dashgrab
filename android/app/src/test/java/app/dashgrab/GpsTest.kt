package app.dashgrab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime

/**
 * Same layout as the camera's files, but with made-up positions (around
 * Westminster) so no real locations end up in the repository.
 */
class GpsTest {
    private fun withChecksum(body: String): String {
        var sum = 0
        for (c in body) sum = sum xor c.code
        return "$" + body + "*" + "%02X".format(sum)
    }

    /** "$GPRMC" for [sec] seconds after 12:00:00 UTC on 14 Dec 2026, moving north. */
    private fun rmc(sec: Int, knots: Double = 20.0, fix: String = "A", date: String = "141226"): String {
        val hhmmss = "12%02d%02d.000".format(sec / 60, sec % 60)
        val latMin = 30.042 + sec * 0.001 // 51°30.042'N, creeping north
        return withChecksum("GPRMC,$hhmmss,$fix,51%08.5f,N,00007.476,W,%.2f,0.00,$date,,,D".format(latMin, knots))
    }

    private fun minuteFile(camTime: String, fromSec: Int, count: Int = 60, date: String = "141226"): String = buildString {
        append("\$GPSCAMTIME $camTime\n")
        for (s in fromSec until fromSec + count) {
            append(rmc(s, date = date)).append('\n')
            append(withChecksum("GPGGA,ignored")).append('\n')
        }
    }

    @Test
    fun checksums() {
        assertTrue(Nmea.checksumOk(rmc(0)))
        assertTrue(!Nmea.checksumOk(rmc(0).replace("51", "52")))
    }

    @Test
    fun parsesPositionsSpeedAndTime() {
        val pts = Nmea.parse(minuteFile("20261214120000", 4, 3))
        assertEquals(3, pts.size)
        val p = pts.first()
        assertEquals(51 + 30.046 / 60, p.lat, 1e-6)
        assertEquals(-(7.476 / 60), p.lon, 1e-6) // West is negative
        assertEquals(23.0f, p.mph, 0.1f) // 20 knots
        // Camera clock matches GPS here (UTC in winter).
        assertEquals(LocalDateTime.of(2026, 12, 14, 12, 0, 4), p.camTime)
    }

    @Test
    fun handlesCameraClockOnLocalTime() {
        // In summer the camera might be on BST: camera says 13:00 for 12:00 UTC.
        val pts = Nmea.parse(minuteFile("20260714130000", 3, 2, date = "140726"))
        assertEquals(LocalDateTime.of(2026, 7, 14, 13, 0, 3), pts.first().camTime)
    }

    @Test
    fun dropsLinesWithoutAFixOrBadChecksum() {
        val text = "\$GPSCAMTIME 20261214120000\n" + rmc(1, fix = "V") + "\n" +
            rmc(2).dropLast(2) + "00\n" + rmc(3) + "\n"
        assertEquals(1, Nmea.parse(text).size)
    }

    private fun tarOf(vararg files: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((name, text) in files) {
            val data = text.toByteArray()
            val padded = ByteArray(307200) // the camera pads each minute to 300 KB
            data.copyInto(padded)
            val h = ByteArray(512)
            name.toByteArray().copyInto(h)
            "%011o".format(padded.size).toByteArray().copyInto(h, 124)
            out.write(h)
            out.write(padded)
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    @Test
    fun readsArchives() {
        val tar = tarOf(
            "20261214120000_0060.gpx" to minuteFile("20261214120000", 0),
            "20261214120100_0060.gpx" to minuteFile("20261214120100", 60),
        )
        val members = Tar.members(tar)
        assertEquals(listOf("20261214120000_0060.gpx", "20261214120100_0060.gpx"), members.map { it.first })
        assertEquals(60, Nmea.parse(String(members[1].second)).size)
        assertTrue(members.all { it.second.last() != 0.toByte() }) // padding trimmed
    }

    @Test
    fun namesGpsFiles() {
        val g = GpsFile.parse("20250101120000_0480.git")!!
        assertTrue(g.isArchive)
        assertEquals(LocalDateTime.of(2025, 1, 1, 12, 8, 0), g.end)
        assertNull(GpsFile.parse("current.gsn"))
    }

    private fun drive(): Drive {
        val start = LocalDateTime.of(2026, 12, 14, 12, 0, 0)
        return Drive((0 until 3).map { i ->
            Segment(Clip("f$i.mp4", Cam.FRONT, start.plusMinutes(i.toLong()), 60, 1), null)
        })
    }

    @Test
    fun buildsRouteForADriveAndFindsTheMoment() {
        val pts = (0 until 4).flatMap { m ->
            Nmea.parse(minuteFile("2026121412%02d00".format(m), m * 60))
        }
        val d = drive()
        val route = Route.forDrive(d, pts)
        // Minute 3 is after the drive ends (12:03:00 is the very end), so it's excluded.
        assertEquals(181, route.points.size)
        // The fake track creeps north 0.001' a second: 180 s is about 0.21 miles.
        assertTrue("${route.miles}", route.miles in 0.18..0.24)
        assertEquals(23.0f, route.maxMph, 0.1f)

        // A tap 90 s into the drive should play clip 2 from 30 s.
        val idx = route.nearest(route.points[90].lat, route.points[90].lon, 0.05)!!
        val (clip, ms) = d.locate(route.points[idx].camTime)
        assertEquals(1, clip)
        assertEquals(30_000L, ms)
        assertNull(route.nearest(52.0, 0.0, 0.05))
    }

    @Test
    fun writesGpx() {
        val pts = Nmea.parse(minuteFile("20261214120000", 0, 2))
        val gpx = Gpx.write("Drive <test>", Route(pts))
        assertTrue(gpx.contains("<name>Drive &lt;test&gt;</name>"))
        assertTrue(gpx.contains("<trkpt lat=\"51.500700\" lon=\"-0.124600\"><time>2026-12-14T12:00:00Z</time>"))
        assertNotNull(Regex("<trkpt").findAll(gpx).count().takeIf { it == 2 })
    }

    private fun pt(sec: Long, dLatM: Double, dLonM: Double, mph: Float): TrackPoint {
        val utc = java.time.Instant.parse("2026-12-14T12:00:00Z").plusSeconds(sec)
        return TrackPoint(
            utc, LocalDateTime.ofInstant(utc, java.time.ZoneOffset.UTC),
            51.5007 + dLatM / 111_320.0, -0.1246 + dLonM / 69_400.0, mph, 0f,
        )
    }

    @Test
    fun parkedWobbleBecomesASinglePoint() {
        // Like a real parked recording: an hour of points wandering a metre or two (real median was 1.4 m).
        val rnd = java.util.Random(1)
        val pts = (0L until 3600L).map { pt(it, rnd.nextGaussian() * 1.2, rnd.nextGaussian() * 1.2, 0f) } +
            listOf(pt(3600, 5.0, 0.0, 0f))
        val route = Route(Route.clean(pts))
        assertTrue("kept ${route.points.size}", route.points.size <= 5)
        assertTrue(route.isParked)
        assertTrue(route.miles < 0.01)
    }

    @Test
    fun dropsGlitchesButKeepsRealDriving() {
        val pts = (0L until 60L).map { pt(it, it * 13.4, 0.0, 30f) }.toMutableList() // 30 mph north
        pts[30] = pt(30, 30 * 13.4, 2_000.0, 30f) // a 2 km jump sideways for one second
        val route = Route(Route.clean(pts))
        assertEquals(59, route.points.size)
        assertTrue(!route.isParked)
        assertEquals(0.49, route.miles, 0.02) // 59 s at 30 mph
    }
}
