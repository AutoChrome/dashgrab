package app.dashgrab

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

/**
 * Keeps the camera's last clip lists on the phone, so drives (and their saved
 * GPS maps) can be browsed away from the car.
 */
object LibraryStore {
    private val LISTS = listOf(
        "APP_PlaybackListReq", "APP_PlaybackListReq_RearCam",
        "APP_EventListReq", "APP_EventListReq_RearCam",
    )

    private lateinit var dir: File

    fun init(context: Context) {
        dir = File(context.filesDir, "library").apply { mkdirs() }
    }

    /** Reads all four lists from the camera, one at a time (it's a small device). */
    suspend fun fetch(): Map<String, String> = LISTS.associateWith { CamApi.raw(it) }

    suspend fun save(raws: Map<String, String>) = withContext(Dispatchers.IO) {
        for ((name, raw) in raws) writeAtomically(File(dir, "$name.json"), raw)
        writeAtomically(File(dir, "saved_at"), Instant.now().epochSecond.toString())
    }

    /** The last saved lists and when they were saved, or null if there are none. */
    suspend fun load(): Pair<Map<String, String>, Instant>? = withContext(Dispatchers.IO) {
        val stamp = File(dir, "saved_at").takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull()
            ?: return@withContext null
        val raws = LISTS.associateWith { File(dir, "$it.json").takeIf { f -> f.exists() }?.readText() ?: return@withContext null }
        raws to Instant.ofEpochSecond(stamp)
    }

    fun build(raws: Map<String, String>): Library = Library(
        Grouping.drives(Parse.loopClips(raws.getValue(LISTS[0])), Parse.loopClips(raws.getValue(LISTS[1]))),
        Grouping.events(Parse.events(raws.getValue(LISTS[2])), Parse.events(raws.getValue(LISTS[3]))),
    )

    private fun writeAtomically(file: File, text: String) {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }
}
