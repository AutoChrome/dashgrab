package app.dashgrab

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

data class DownloadRequest(val name: String, val sizeHint: Long, val label: String)

enum class JobState { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

data class Job(
    val req: DownloadRequest,
    val state: JobState = JobState.QUEUED,
    val bytes: Long = 0,
    val total: Long = req.sizeHint,
    val error: String? = null,
) {
    val progress: Float get() = if (total > 0) (bytes.toFloat() / total).coerceIn(0f, 1f) else 0f
}

enum class JoinState { WAITING, RUNNING, DONE, FAILED }

/** Clips from one camera to be joined into a single video once all are downloaded. */
data class JoinGroup(
    val id: String,
    val label: String,
    val outputName: String,
    val names: List<String>,
    val deleteParts: Boolean,
    val state: JoinState = JoinState.WAITING,
    val progress: Float = 0f,
    val error: String? = null,
)

/**
 * The download queue. Files are fetched one at a time (the camera's Wi-Fi is
 * the bottleneck, ~3 MB/s), into a partial file that can resume after a
 * drop-out, then moved into the phone's gallery under Movies/DashGrab.
 */
object Downloads {
    private const val FOLDER = "DashGrab"
    private const val MAX_RETRIES = 30

    private val _jobs = MutableStateFlow<List<Job>>(emptyList())
    val jobs: StateFlow<List<Job>> = _jobs

    /** Names already saved to the gallery (survives restarts). */
    private val _done = MutableStateFlow<Set<String>>(emptySet())
    val done: StateFlow<Set<String>> = _done

    /** Recent average speed in bytes/second, used for time estimates. */
    private val _speed = MutableStateFlow(3_000_000.0)
    val speed: StateFlow<Double> = _speed

    private val _joins = MutableStateFlow<List<JoinGroup>>(emptyList())
    val joins: StateFlow<List<JoinGroup>> = _joins

    private lateinit var prefs: SharedPreferences
    /** name -> gallery Uri of each saved clip, so joins can find them later. */
    private lateinit var uris: SharedPreferences
    private val running = AtomicBoolean(false)

    /** Remembered choices for the "Get all" dialog. */
    var joinChoice: Boolean
        get() = prefs.getBoolean("join", true)
        set(v) = prefs.edit().putBoolean("join", v).apply()
    var deletePartsChoice: Boolean
        get() = prefs.getBoolean("deleteParts", false)
        set(v) = prefs.edit().putBoolean("deleteParts", v).apply()

    fun init(context: Context) {
        prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
        uris = context.getSharedPreferences("uris", Context.MODE_PRIVATE)
        _done.value = prefs.getStringSet("done", emptySet())!!.toSet()
        _speed.value = prefs.getFloat("speed", 3_000_000f).toDouble()
    }

    fun enqueue(context: Context, requests: List<DownloadRequest>, refetch: Set<String> = emptySet()): Int {
        var added = 0
        _jobs.update { list ->
            val active = list.filter { it.state == JobState.QUEUED || it.state == JobState.RUNNING }
                .map { it.req.name }.toSet()
            val fresh = requests.filter { it.name !in active && (it.name !in _done.value || it.name in refetch) }
                .distinctBy { it.name }
            added = fresh.size
            // Replace old entries for the same file.
            list.filterNot { j -> fresh.any { it.name == j.req.name } } + fresh.map { Job(it) }
        }
        if (added > 0) DownloadService.start(context)
        return added
    }

    /**
     * Downloads [requests], then joins each group's clips into one video.
     * Clips saved earlier are reused if they're still in the gallery.
     */
    fun enqueueJoined(context: Context, requests: List<DownloadRequest>, groups: List<JoinGroup>): Int {
        val missing = groups.flatMap { it.names }.filter { it in _done.value && !stillInGallery(context, it) }.toSet()
        val added = enqueue(context, requests, refetch = missing)
        _joins.update { list -> list.filterNot { j -> groups.any { it.id == j.id } } + groups }
        DownloadService.start(context)
        return added
    }

    fun retryJoin(context: Context, id: String) {
        val g = _joins.value.firstOrNull { it.id == id } ?: return
        val missing = g.names.filter { !stillInGallery(context, it) }
        val requeue = _jobs.value.filter { it.req.name in missing }.map { it.req }
        enqueue(context, requeue, refetch = missing.toSet())
        setJoin(id) { it.copy(state = JoinState.WAITING, error = null, progress = 0f) }
        DownloadService.start(context)
    }

    private fun stillInGallery(context: Context, name: String): Boolean {
        val u = uris.getString(name, null) ?: return false
        return runCatching {
            context.contentResolver.openFileDescriptor(Uri.parse(u), "r")?.use { true } ?: false
        }.getOrDefault(false)
    }

    private fun setJoin(id: String, f: (JoinGroup) -> JoinGroup) =
        _joins.update { list -> list.map { if (it.id == id) f(it) else it } }

    fun cancel(name: String) = setState(name) {
        if (it.state == JobState.QUEUED || it.state == JobState.RUNNING) it.copy(state = JobState.CANCELLED) else it
    }

    fun cancelAll() = _jobs.update { list ->
        list.map {
            if (it.state == JobState.QUEUED || it.state == JobState.RUNNING) it.copy(state = JobState.CANCELLED) else it
        }
    }

    fun retry(context: Context, name: String) {
        setState(name) { it.copy(state = JobState.QUEUED, error = null) }
        DownloadService.start(context)
    }

    fun clearFinished() {
        _jobs.update { list -> list.filter { it.state == JobState.QUEUED || it.state == JobState.RUNNING } }
        _joins.update { list -> list.filter { it.state == JoinState.WAITING || it.state == JoinState.RUNNING } }
    }

    private fun setState(name: String, f: (Job) -> Job) =
        _jobs.update { list -> list.map { if (it.req.name == name) f(it) else it } }

    private fun job(name: String) = _jobs.value.firstOrNull { it.req.name == name }

    private fun isCancelled(name: String) = job(name)?.state == JobState.CANCELLED

    fun hasQueued() = _jobs.value.any { it.state == JobState.QUEUED } ||
        _joins.value.any { it.state == JoinState.WAITING }

    /** Runs downloads, then joins, until nothing is left. Called from [DownloadService]'s single worker. */
    suspend fun runQueue(context: Context) {
        if (!running.compareAndSet(false, true)) return
        try {
            while (true) {
                val next = _jobs.value.firstOrNull { it.state == JobState.QUEUED }
                if (next == null) {
                    if (runNextJoin(context)) continue else break
                }
                setState(next.req.name) { it.copy(state = JobState.RUNNING, error = null) }
                try {
                    download(context, next.req)
                    if (!isCancelled(next.req.name)) {
                        setState(next.req.name) { it.copy(state = JobState.DONE, bytes = it.total) }
                        markDone(next.req.name)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isCancelled(next.req.name)) {
                        setState(next.req.name) { it.copy(state = JobState.FAILED, error = e.message ?: e.toString()) }
                    }
                }
            }
        } finally {
            running.set(false)
        }
    }

    /** Runs one waiting join if possible. Returns false when there's nothing left to try. */
    private suspend fun runNextJoin(context: Context): Boolean {
        val waiting = _joins.value.filter { it.state == JoinState.WAITING }
        if (waiting.isEmpty()) return false
        // Downloads are finished at this point, so any clip still missing failed or was cancelled.
        val g = waiting.first()
        val missing = g.names.count { !stillInGallery(context, it) }
        if (missing > 0) {
            setJoin(g.id) {
                it.copy(state = JoinState.FAILED, error = "$missing clip${if (missing == 1) "" else "s"} didn't download")
            }
            return true
        }
        setJoin(g.id) { it.copy(state = JoinState.RUNNING, progress = 0f, error = null) }
        try {
            join(context, g)
            setJoin(g.id) { it.copy(state = JoinState.DONE, progress = 1f) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setJoin(g.id) { it.copy(state = JoinState.FAILED, error = e.message ?: e.toString()) }
        }
        return true
    }

    private suspend fun join(context: Context, g: JoinGroup) = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val sources = g.names.map { Uri.parse(uris.getString(it, null)!!) }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, g.outputName)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/$FOLDER")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val out = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw IOException("Could not create the joined video")
        try {
            resolver.openFileDescriptor(out, "rw")!!.use { pfd ->
                Merger.join(context, sources, pfd.fileDescriptor) { p -> setJoin(g.id) { it.copy(progress = p) } }
            }
            resolver.update(out, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(out, null, null)
            throw e
        }
        if (g.deleteParts) {
            // Only delete the separate clips once the joined video is safely saved.
            for ((name, uri) in g.names.zip(sources)) {
                runCatching { resolver.delete(uri, null, null) }
                uris.edit().remove(name).apply()
            }
        }
    }

    private fun markDone(name: String) {
        _done.update { it + name }
        prefs.edit().putStringSet("done", _done.value).apply()
    }

    private suspend fun download(context: Context, req: DownloadRequest) = withContext(Dispatchers.IO) {
        val partDir = File(context.getExternalFilesDir(null), "partial").apply { mkdirs() }
        val part = File(partDir, req.name)
        var attempts = 0
        var total = -1L

        while (true) {
            if (isCancelled(req.name)) {
                part.delete()
                return@withContext
            }
            try {
                total = fetchChunked(req, part)
                break
            } catch (e: IOException) {
                attempts++
                if (attempts > MAX_RETRIES) throw IOException("Gave up after $MAX_RETRIES retries: ${e.message}")
                // Wi-Fi blip or camera busy: wait and resume from where we got to.
                delay(if (CamConnection.network == null) 5000 else 2000)
            }
        }

        if (isCancelled(req.name)) {
            part.delete()
            return@withContext
        }
        if (total > 0 && part.length() != total) throw IOException("Incomplete file (${part.length()} of $total bytes)")
        saveToGallery(context, part, req.name)
        part.delete()
        Unit
    }

    /** Downloads (or resumes) into [part]. Returns the full file size. */
    private fun fetchChunked(req: DownloadRequest, part: File): Long {
        val have = if (part.exists()) part.length() else 0L
        val conn = CamApi.open(CamApi.fileUrl(req.name), timeoutMs = 15000)
        if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
        try {
            val code = conn.responseCode
            if (code == 416) return have // already complete
            if (code != 200 && code != 206) throw IOException("Camera replied HTTP $code")
            val append = code == 206 && have > 0
            val total = conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                ?: (conn.contentLengthLong.takeIf { it > 0 }?.plus(if (append) have else 0))
                ?: -1L
            var got = if (append) have else 0L
            setState(req.name) { it.copy(bytes = got, total = if (total > 0) total else it.total) }

            val buf = ByteArray(128 * 1024)
            var lastUi = System.nanoTime()
            var windowStart = lastUi
            var windowBytes = 0L
            conn.inputStream.use { input ->
                FileOutputStream(part, append).use { out ->
                    while (true) {
                        if (isCancelled(req.name)) return total
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        windowBytes += n
                        val now = System.nanoTime()
                        if (now - lastUi > 300_000_000) {
                            lastUi = now
                            val g = got
                            setState(req.name) { it.copy(bytes = g) }
                        }
                        if (now - windowStart > 3_000_000_000) {
                            val bps = windowBytes / ((now - windowStart) / 1e9)
                            _speed.value = _speed.value * 0.7 + bps * 0.3
                            prefs.edit().putFloat("speed", _speed.value.toFloat()).apply()
                            windowStart = now
                            windowBytes = 0
                        }
                    }
                }
            }
            if (total > 0 && got < total) throw IOException("Connection dropped at $got of $total bytes")
            return total
        } finally {
            conn.disconnect()
        }
    }

    private fun saveToGallery(context: Context, file: File, name: String) {
        val isImage = name.endsWith(".jpg", ignoreCase = true)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, if (isImage) "image/jpeg" else "video/mp4")
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                (if (isImage) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES) + "/$FOLDER",
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = if (isImage) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values) ?: throw IOException("Could not create gallery entry")
        try {
            resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out, 256 * 1024) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            uris.edit().putString(name, uri.toString()).apply()
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }
}
