package app.dashgrab

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class Library(val drives: List<Drive> = emptyList(), val events: List<Event> = emptyList())

class AppViewModel : ViewModel() {
    private val _library = MutableStateFlow(Library())
    val library: StateFlow<Library> = _library

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    /** Which cameras to download: front, rear or both. */
    private val _cams = MutableStateFlow(setOf(Cam.FRONT, Cam.REAR))
    val cams: StateFlow<Set<Cam>> = _cams

    /** When the list on screen was saved, if it came from the phone rather than the camera. */
    private val _savedAt = MutableStateFlow<java.time.Instant?>(null)
    val savedAt: StateFlow<java.time.Instant?> = _savedAt

    /** Whether this session has read the camera yet. */
    private var fresh = false

    init {
        viewModelScope.launch {
            // Show the last saved list straight away, until the camera answers.
            LibraryStore.load()?.let { (raws, at) ->
                if (!fresh) {
                    _library.value = withContext(Dispatchers.Default) { LibraryStore.build(raws) }
                    _savedAt.value = at
                }
            }
        }
        viewModelScope.launch {
            CamConnection.status.collect {
                if (it == CamConnection.Status.CONNECTED && !fresh) refresh()
            }
        }
    }

    fun toggleCam(cam: Cam) {
        val next = if (cam in _cams.value) _cams.value - cam else _cams.value + cam
        if (next.isNotEmpty()) _cams.value = next
    }

    fun refresh() {
        if (_loading.value) return
        viewModelScope.launch {
            _loading.value = true
            _error.value = null
            try {
                val raws = LibraryStore.fetch()
                _library.value = withContext(Dispatchers.Default) { LibraryStore.build(raws) }
                _savedAt.value = null
                fresh = true
                LibraryStore.save(raws)
                // Fetch GPS for every drive now, so maps work away from the car.
                GpsRepo.prefetchAll()
            } catch (e: Exception) {
                _error.value = "Couldn't read the camera's recordings: ${e.message ?: e}"
                CamConnection.check()
            } finally {
                _loading.value = false
            }
        }
    }

    fun requestsFor(clips: List<Clip>) = clips.map {
        DownloadRequest(it.name, it.sizeBytes, "${it.cam.label} ${Fmt.dayHm(it.start)}:${"%02d".format(it.start.second)}")
    }

    /** Queue [clips]; if [join], each camera's clips become one video once downloaded. */
    fun queueClips(context: android.content.Context, clips: List<Clip>, join: Boolean, deleteParts: Boolean): Int {
        if (!join) return Downloads.enqueue(context, requestsFor(clips))
        val groups = clips.groupBy { it.cam }.filterValues { it.size > 1 }.map { (cam, cs) ->
            val sorted = cs.sortedBy { it.start }
            val first = sorted.first()
            JoinGroup(
                id = "${first.name}-${sorted.last().name}",
                label = "${cam.label}, ${Fmt.dayHm(first.start)} – ${Fmt.hm(sorted.last().end)} (${sorted.size} clips)",
                outputName = "Drive ${first.start.format(FILE_TIME)} ${cam.label.lowercase()}.mp4",
                names = sorted.map { it.name },
                deleteParts = deleteParts,
            )
        }
        return Downloads.enqueueJoined(context, requestsFor(clips), groups)
    }

    private companion object {
        val FILE_TIME: java.time.format.DateTimeFormatter =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm")
    }

    fun requestsForEvent(event: Event, cams: Set<Cam>) = event.clips(cams).map {
        DownloadRequest(it.video, it.sizeBytes, "Event ${it.cam.label.lowercase()} ${Fmt.dayHm(it.time)}")
    }
}
