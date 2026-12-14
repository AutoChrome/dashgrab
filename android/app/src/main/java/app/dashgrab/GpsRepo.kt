package app.dashgrab

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * Fetches GPS for a drive from the camera and keeps a small copy on the phone,
 * so opening the same drive again is instant.
 */
object GpsRepo {
    /** Every minute's positions sit in the first ~9 KB of its archive entry. */
    private const val ENTRY_READ = 48 * 1024

    private lateinit var dir: File

    fun init(context: Context) {
        dir = File(context.filesDir, "gps").apply { mkdirs() }
    }

    suspend fun routeFor(drive: Drive): Route = withContext(Dispatchers.IO) {
        val files = CamApi.gpsFiles()
        // The newest file may still be being written, so never cache it.
        val newest = files.maxByOrNull { it.start }
        val needed = files.filter {
            it.end.isAfter(drive.start.minusSeconds(5)) && it.start.isBefore(drive.end.plusSeconds(5))
        }
        val points = needed.flatMap { load(it, cache = it != newest) }
        Route.forDrive(drive, points)
    }

    private fun load(f: GpsFile, cache: Boolean): List<TrackPoint> {
        val cached = File(dir, f.name + ".csv")
        if (cached.exists()) return readCsv(cached)
        val points = if (f.isArchive) fetchArchive(f.name) else Nmea.parse(fetchText(f.name))
        if (cache) writeCsv(cached, points)
        return points
    }

    private fun fetchText(name: String): String {
        val conn = CamApi.open(CamApi.fileUrl(name))
        try {
            if (conn.responseCode != 200) throw IOException("GPS file $name: HTTP ${conn.responseCode}")
            return conn.inputStream.use { String(it.readBytes(), Charsets.ISO_8859_1) }
        } finally {
            conn.disconnect()
        }
    }

    /** Reads just the start of each minute inside an 8-minute archive, using Range requests. */
    private fun fetchArchive(name: String): List<TrackPoint> {
        val out = mutableListOf<TrackPoint>()
        var off = 0L
        var total = Long.MAX_VALUE
        while (off + 512 <= total) {
            val conn = CamApi.open(CamApi.fileUrl(name))
            conn.setRequestProperty("Range", "bytes=$off-${off + 512 + ENTRY_READ - 1}")
            val bytes = try {
                if (conn.responseCode != 206) throw IOException("GPS archive $name: HTTP ${conn.responseCode}")
                total = conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: total
                conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
            val (entry, size) = Tar.header(bytes) ?: break
            if (entry.isEmpty()) break
            val end = minOf(512 + size.toInt(), bytes.size)
            out += Nmea.parse(String(bytes, 512, end - 512, Charsets.ISO_8859_1))
            off += 512 + (size + 511) / 512 * 512
        }
        return out
    }

    /** Saves the route as a standard .gpx file in Downloads/DashGrab. Returns where it went. */
    suspend fun saveGpx(context: Context, fileName: String, title: String, route: Route): String =
        withContext(Dispatchers.IO) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/gpx+xml")
                put(
                    android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_DOWNLOADS + "/DashGrab",
                )
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Couldn't create $fileName")
            resolver.openOutputStream(uri)!!.use { it.write(Gpx.write(title, route).toByteArray()) }
            "Downloads/DashGrab/$fileName"
        }

    private fun writeCsv(file: File, points: List<TrackPoint>) {
        file.writeText(points.joinToString("\n") {
            "${it.utc.epochSecond},${it.camTime.toEpochSecond(ZoneOffset.UTC)},${it.lat},${it.lon},${it.mph},${it.course}"
        })
    }

    private fun readCsv(file: File): List<TrackPoint> = file.readLines().mapNotNull { line ->
        val f = line.split(',')
        if (f.size < 6) return@mapNotNull null
        TrackPoint(
            utc = Instant.ofEpochSecond(f[0].toLong()),
            camTime = LocalDateTime.ofEpochSecond(f[1].toLong(), 0, ZoneOffset.UTC),
            lat = f[2].toDouble(),
            lon = f[3].toDouble(),
            mph = f[4].toFloat(),
            course = f[5].toFloat(),
        )
    }
}
