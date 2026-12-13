package app.dashgrab

import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs

enum class Cam(val label: String) { FRONT("Front"), REAR("Rear") }

/** One loop-recording file on the card (normally one minute long). */
data class Clip(
    val name: String,
    val cam: Cam,
    val start: LocalDateTime,
    val seconds: Int,
    val sizeBytes: Long,
) {
    val end: LocalDateTime get() = start.plusSeconds(seconds.toLong())
}

/** One minute of driving: the front clip and its matching rear clip, if any. */
data class Segment(val front: Clip?, val rear: Clip?) {
    val start: LocalDateTime get() = (front ?: rear)!!.start
    val end: LocalDateTime get() = listOfNotNull(front?.end, rear?.end).max()
    val seconds: Int get() = maxOf(front?.seconds ?: 0, rear?.seconds ?: 0)
    fun clips(cams: Set<Cam>): List<Clip> = listOfNotNull(
        front?.takeIf { Cam.FRONT in cams },
        rear?.takeIf { Cam.REAR in cams },
    )
}

/** A continuous run of recording, split from the next one by a gap. */
data class Drive(val segments: List<Segment>) {
    val start: LocalDateTime get() = segments.first().start
    val end: LocalDateTime get() = segments.last().end
    val duration: Duration get() = Duration.between(start, end)
    val id: String get() = start.toString()
    fun clips(cams: Set<Cam>): List<Clip> = segments.flatMap { it.clips(cams) }
    fun bytes(cams: Set<Cam>): Long = clips(cams).sumOf { it.sizeBytes }
}

/** A G-sensor / button event clip (about 10 seconds) with a snapshot image. */
data class EventClip(
    val video: String,
    val image: String,
    val cam: Cam,
    val time: LocalDateTime,
    val seconds: Int,
    val sizeBytes: Long,
)

data class Event(val front: EventClip?, val rear: EventClip?) {
    val time: LocalDateTime get() = (front ?: rear)!!.time
    val image: String get() = (front ?: rear)!!.image
    fun clips(cams: Set<Cam>): List<EventClip> = listOfNotNull(
        front?.takeIf { Cam.FRONT in cams },
        rear?.takeIf { Cam.REAR in cams },
    )
}

object Names {
    private val TS = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")

    /** "20250101120000_0060.mp4" / "20250101120001_0060_A.mp4" (rear). */
    fun parseLoop(name: String, sizeKb: Long): Clip? {
        val parts = name.substringBeforeLast('.').split('_')
        if (parts.size < 2 || parts[0].length != 14) return null
        val start = runCatching { LocalDateTime.parse(parts[0], TS) }.getOrNull() ?: return null
        val secs = parts[1].toIntOrNull() ?: 60
        val cam = if (parts.getOrNull(2) == "A") Cam.REAR else Cam.FRONT
        return Clip(name, cam, start, secs, sizeKb * 1024)
    }

    /**
     * "G_20250101120000_050_0010.mp4" (front) / "U_..." (rear): the timestamp is
     * the start of the loop clip it was cut from, 050 is the offset in seconds
     * into that clip, and 0010 is the length.
     */
    fun parseEvent(video: String, image: String, sizeBytes: Long): EventClip? {
        val parts = video.substringBeforeLast('.').split('_')
        if (parts.size < 2 || parts[1].length != 14) return null
        val loopStart = runCatching { LocalDateTime.parse(parts[1], TS) }.getOrNull() ?: return null
        val time = loopStart.plusSeconds(parts.getOrNull(2)?.toLongOrNull() ?: 0L)
        val secs = parts.getOrNull(3)?.toIntOrNull() ?: 10
        val cam = if (parts[0] == "U") Cam.REAR else Cam.FRONT
        return EventClip(video, image, cam, time, secs, sizeBytes)
    }
}

object Grouping {
    /** A pause longer than this between clips starts a new drive. */
    const val DRIVE_GAP_SECONDS = 120L

    /** Rear clips start a second or so after their front clip. */
    private const val PAIR_TOLERANCE_SECONDS = 10L

    fun segments(front: List<Clip>, rear: List<Clip>): List<Segment> {
        val rearLeft = rear.sortedBy { it.start }.toMutableList()
        val out = mutableListOf<Segment>()
        for (f in front.sortedBy { it.start }) {
            val match = rearLeft.firstOrNull {
                abs(Duration.between(f.start, it.start).seconds) <= PAIR_TOLERANCE_SECONDS
            }
            if (match != null) rearLeft.remove(match)
            out += Segment(f, match)
        }
        rearLeft.forEach { out += Segment(null, it) }
        return out.sortedBy { it.start }
    }

    /** Newest drive first. */
    fun drives(front: List<Clip>, rear: List<Clip>): List<Drive> {
        val drives = mutableListOf<MutableList<Segment>>()
        for (s in segments(front, rear)) {
            val current = drives.lastOrNull()
            val gap = current?.let { Duration.between(it.last().end, s.start).seconds }
            if (current == null || gap!! > DRIVE_GAP_SECONDS) drives += mutableListOf(s)
            else current += s
        }
        return drives.map { Drive(it) }.reversed()
    }

    /** Newest event first; front and rear of the same moment are paired. */
    fun events(front: List<EventClip>, rear: List<EventClip>): List<Event> {
        val rearLeft = rear.toMutableList()
        val out = mutableListOf<Event>()
        for (f in front) {
            val match = rearLeft.minByOrNull { abs(Duration.between(f.time, it.time).seconds) }
                ?.takeIf { abs(Duration.between(f.time, it.time).seconds) <= PAIR_TOLERANCE_SECONDS }
            if (match != null) rearLeft.remove(match)
            out += Event(f, match)
        }
        rearLeft.forEach { out += Event(null, it) }
        return out.sortedByDescending { it.time }
    }
}

object Fmt {
    private val DAY = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy")
    private val HM = DateTimeFormatter.ofPattern("HH:mm")
    private val HMS = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val DAY_HM = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm")

    fun day(t: LocalDateTime): String = t.format(DAY)
    fun hm(t: LocalDateTime): String = t.format(HM)
    fun hms(t: LocalDateTime): String = t.format(HMS)
    fun dayHm(t: LocalDateTime): String = t.format(DAY_HM)

    fun bytes(b: Long): String = when {
        b >= 1_000_000_000 -> "%.1f GB".format(b / 1e9)
        b >= 1_000_000 -> "%.0f MB".format(b / 1e6)
        else -> "%.0f KB".format(b / 1e3)
    }

    fun minutes(d: Duration): String {
        val m = (d.seconds + 30) / 60
        return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
    }

    /** Rough time to fetch [bytes] at [bytesPerSec]. */
    fun eta(bytes: Long, bytesPerSec: Double): String {
        val s = (bytes / bytesPerSec.coerceAtLeast(1.0)).toLong()
        return when {
            s < 60 -> "under a minute"
            s < 3600 -> "about ${(s + 30) / 60} min"
            else -> "about ${s / 3600} h ${(s % 3600) / 60} min"
        }
    }
}
