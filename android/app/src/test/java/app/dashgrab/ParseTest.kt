package app.dashgrab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/** Runs against real replies captured from the Halo Pro (dates shifted by 400 days for privacy). */
class ParseTest {
    private fun fixture(name: String) =
        javaClass.classLoader!!.getResource("$name.json")!!.readText()

    private val front by lazy { Parse.loopClips(fixture("APP_PlaybackListReq")) }
    private val rear by lazy { Parse.loopClips(fixture("APP_PlaybackListReq_RearCam")) }

    @Test
    fun parsesAllLoopClips() {
        assertEquals(816, front.size)
        assertEquals(816, rear.size)
        assertTrue(front.all { it.cam == Cam.FRONT })
        assertTrue(rear.all { it.cam == Cam.REAR })
    }

    @Test
    fun parsesNameTimeAndSize() {
        val c = front.first { it.name == "20251108223546_0060.mp4" }
        assertEquals(LocalDateTime.of(2025, 11, 8, 22, 35, 46), c.start)
        assertEquals(60, c.seconds)
        // Listed as 40960 (KB); the real file was 40,945,368 bytes.
        assertEquals(40960L * 1024, c.sizeBytes)
    }

    @Test
    fun rearNamesEndInA() {
        val c = Names.parseLoop("20250101120001_0060_A.mp4", 40960)!!
        assertEquals(Cam.REAR, c.cam)
        assertNull(Names.parseLoop("rubbish.mp4", 1))
    }

    @Test
    fun pairsFrontAndRearIntoSegments() {
        val segs = Grouping.segments(front, rear)
        val paired = segs.count { it.front != null && it.rear != null }
        // Nearly every minute should have both cameras.
        assertTrue("only $paired paired", paired > 780)
        assertEquals(front.size + rear.size, segs.sumOf { listOfNotNull(it.front, it.rear).size })
    }

    @Test
    fun splitsIntoDrives() {
        val drives = Grouping.drives(front, rear)
        assertTrue("got ${drives.size} drives", drives.size in 40..70)
        // Newest first, and the newest drive includes the last clip recorded.
        assertTrue(drives.first().start > drives.last().start)
        assertNotNull(drives.first().segments.firstOrNull { it.front?.name == "20251108223646_0060.mp4" })
        // Every clip is in exactly one drive.
        assertEquals(front.size, drives.sumOf { d -> d.segments.count { it.front != null } })
        // Inside a drive, clips follow each other with no big gaps.
        for (d in drives) {
            for ((a, b) in d.segments.zipWithNext()) {
                assertTrue(java.time.Duration.between(a.end, b.start).seconds <= Grouping.DRIVE_GAP_SECONDS)
            }
        }
    }

    @Test
    fun parsesAndPairsEvents() {
        val f = Parse.events(fixture("APP_EventListReq"))
        val r = Parse.events(fixture("APP_EventListReq_RearCam"))
        assertEquals(10, f.size)
        assertEquals(10, r.size)
        val first = f.first()
        assertEquals("G_20251024142255_050_0010.mp4", first.video)
        assertEquals("G_20251024142255_055_0005_L.jpg", first.image)
        // 14:22:55 loop clip + 50 s offset; the camera's own start time agrees.
        assertEquals(LocalDateTime.of(2025, 10, 24, 14, 23, 45), first.time)
        assertEquals(Cam.REAR, r.first().cam)

        val events = Grouping.events(f, r)
        // 9 moments have both cameras; one is front-only and one rear-only.
        assertEquals(11, events.size)
        assertEquals(9, events.count { it.front != null && it.rear != null })
        // Two separate events inside the same loop minute stay separate.
        val april18 = events.filter { it.time.toLocalDate().toString() == "2025-03-14" && it.time.hour == 15 }
        assertEquals(2, april18.size)
        assertTrue(april18.all { e -> e.front!!.video.split('_')[2].toInt() - e.rear!!.video.split('_')[2].toInt() in -2..2 })
    }

    @Test
    fun cameraErrorsGiveEmptyLists() {
        val err = """{"errcode":452984846,"data":{"errcode":452984846,"data":["0x1b00000e"]}}"""
        assertNull(Parse.data(err))
        assertTrue(Parse.loopClips(err).isEmpty())
    }

    @Test
    fun formatsSizesAndTimes() {
        assertEquals("41 MB", Fmt.bytes(40_945_368))
        assertEquals("1.5 GB", Fmt.bytes(1_500_000_000))
        assertEquals("about 6 min", Fmt.eta(1_000_000_000, 3_000_000.0))
    }
}
