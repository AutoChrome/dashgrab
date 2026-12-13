package app.dashgrab

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    @Test
    fun comparesVersions() {
        assertTrue(Updater.isNewer("v1.12", "1.11"))
        assertTrue(Updater.isNewer("v1.12", "1.9"))   // numeric, not alphabetical
        assertTrue(Updater.isNewer("v1.3", "0.0-dev")) // local builds always update
        assertFalse(Updater.isNewer("v1.12", "1.12"))
        assertFalse(Updater.isNewer("v1.11", "1.12"))
    }
}
