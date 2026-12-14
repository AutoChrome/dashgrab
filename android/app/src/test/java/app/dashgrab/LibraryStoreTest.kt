package app.dashgrab

import org.junit.Assert.assertEquals
import org.junit.Test

class LibraryStoreTest {
    private fun fixture(name: String) = javaClass.classLoader!!.getResource("$name.json")!!.readText()

    @Test
    fun savedListsRebuildTheSameLibrary() {
        val names = listOf(
            "APP_PlaybackListReq", "APP_PlaybackListReq_RearCam",
            "APP_EventListReq", "APP_EventListReq_RearCam",
        )
        val lib = LibraryStore.build(names.associateWith { fixture(it) })
        val live = Grouping.drives(
            Parse.loopClips(fixture(names[0])), Parse.loopClips(fixture(names[1])),
        )
        assertEquals(live, lib.drives)
        assertEquals(11, lib.events.size)
    }
}
