@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package app.dashgrab.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.dashgrab.Cam
import app.dashgrab.Clip
import app.dashgrab.Drive
import app.dashgrab.Fmt
import app.dashgrab.Job
import app.dashgrab.JobState

@Composable
fun DrivesList(
    drives: List<Drive>,
    cams: Set<Cam>,
    done: Set<String>,
    speed: Double,
    onOpen: (Drive) -> Unit,
    onQueue: (Drive) -> Unit,
    onPlay: (Drive) -> Unit,
) {
    if (drives.isEmpty()) {
        Centred { Text("No recordings found on the camera.") }
        return
    }
    val byDay = remember(drives) { drives.groupBy { it.start.toLocalDate() } }
    LazyColumn(contentPadding = PaddingValues(12.dp)) {
        byDay.forEach { (_, dayDrives) ->
            stickyHeader {
                Text(
                    Fmt.day(dayDrives.first().start),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.fillMaxWidth()
                        .background(MaterialTheme.colorScheme.background)
                        .padding(vertical = 8.dp, horizontal = 4.dp),
                )
            }
            items(dayDrives, key = { it.id }) { drive ->
                DriveCard(drive, cams, done, speed, { onOpen(drive) }, { onQueue(drive) }, { onPlay(drive) })
            }
        }
    }
}

@Composable
private fun DriveCard(
    drive: Drive,
    cams: Set<Cam>,
    done: Set<String>,
    speed: Double,
    onOpen: () -> Unit,
    onQueue: () -> Unit,
    onPlay: () -> Unit,
) {
    val clips = drive.clips(cams)
    val saved = clips.count { it.name in done }
    val bytes = clips.filter { it.name !in done }.sumOf { it.sizeBytes }
    Card(onClick = onOpen, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "${Fmt.hm(drive.start)} – ${Fmt.hm(drive.end)}",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    "${Fmt.minutes(drive.duration)} · ${drive.segments.size} clips · ${Fmt.bytes(drive.bytes(cams))}",
                    style = MaterialTheme.typography.bodySmall,
                )
                when {
                    clips.isNotEmpty() && saved == clips.size -> SavedLabel("All saved")
                    saved > 0 -> SavedLabel("$saved of ${clips.size} saved")
                    else -> Text(
                        "Download takes ${Fmt.eta(bytes, speed)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButton(onClick = onPlay) {
                Icon(Icons.Default.PlayArrow, contentDescription = "Play drive")
            }
            if (saved < clips.size) {
                FilledTonalButton(onClick = onQueue) { Text("Get all") }
            }
        }
    }
}

@Composable
fun SavedLabel(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Default.CheckCircle, null,
            tint = Color(0xFF5CB85C),
            modifier = Modifier.padding(end = 4.dp).width(14.dp),
        )
        Text(text, style = MaterialTheme.typography.bodySmall, color = Color(0xFF5CB85C))
    }
}

/**
 * One drive, minute by minute. Tick clips, or long-press to select a whole
 * range from the last clip you ticked, then download the lot in one go.
 */
@Composable
fun DriveDetail(
    drive: Drive,
    cams: Set<Cam>,
    done: Set<String>,
    jobs: List<Job>,
    speed: Double,
    snackbar: SnackbarHostState,
    onToggleCam: (Cam) -> Unit,
    onBack: () -> Unit,
    onQueue: (List<Clip>) -> Unit,
    onPlay: (clip: Int, fromMs: Long) -> Unit,
) {
    var selected by remember(drive.id) { mutableStateOf(setOf<Int>()) }
    var anchor by remember(drive.id) { mutableStateOf<Int?>(null) }
    val jobByName = remember(jobs) { jobs.associateBy { it.req.name } }

    val chosen = selected.sorted().flatMap { drive.segments[it].clips(cams) }.filter { it.name !in done }
    val chosenBytes = chosen.sumOf { it.sizeBytes }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("${Fmt.hm(drive.start)} – ${Fmt.hm(drive.end)}")
                        Text(Fmt.day(drive.start), style = MaterialTheme.typography.bodySmall)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (chosen.isNotEmpty()) {
                Surface(tonalElevation = 3.dp) {
                    Button(
                        onClick = {
                            // Include clips already saved so a join can use them too.
                            onQueue(selected.sorted().flatMap { drive.segments[it].clips(cams) })
                            selected = emptySet()
                        },
                        modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp),
                    ) {
                        Text("Download ${chosen.size} file${if (chosen.size == 1) "" else "s"} · ${Fmt.bytes(chosenBytes)} · ${Fmt.eta(chosenBytes, speed)}")
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            CamChips(cams, onToggleCam)
            RouteSection(drive, snackbar, onPlay)
            Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { selected = drive.segments.indices.toSet() }) { Text("Select all") }
                TextButton(onClick = { selected = emptySet(); anchor = null }) { Text("Clear") }
                Spacer(Modifier.weight(1f))
                Text(
                    "Long-press to select a range",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(end = 8.dp),
                )
            }
            HorizontalDivider()
            LazyColumn(Modifier.fillMaxSize()) {
                itemsIndexed(drive.segments) { i, seg ->
                    val isSel = i in selected
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = {
                                    selected = if (isSel) selected - i else selected + i
                                    anchor = i
                                },
                                onLongClick = {
                                    val a = anchor ?: i
                                    selected = selected + (minOf(a, i)..maxOf(a, i))
                                    anchor = i
                                },
                            )
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = isSel, onCheckedChange = {
                            selected = if (isSel) selected - i else selected + i
                            anchor = i
                        })
                        Column(Modifier.weight(1f)) {
                            Text(Fmt.hms(seg.start), style = MaterialTheme.typography.bodyLarge)
                            Row {
                                listOfNotNull(seg.front, seg.rear).forEach { clip ->
                                    ClipStatus(clip, clip.name in done, jobByName[clip.name])
                                    Spacer(Modifier.width(12.dp))
                                }
                            }
                        }
                        IconButton(onClick = { onPlay(i, 0L) }) {
                            Icon(Icons.Default.PlayArrow, contentDescription = "Play from here")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ClipStatus(clip: Clip, saved: Boolean, job: Job?) {
    val state = when {
        saved -> "saved"
        job?.state == JobState.RUNNING -> "${(job.progress * 100).toInt()}%"
        job?.state == JobState.QUEUED -> "queued"
        job?.state == JobState.FAILED -> "failed"
        else -> Fmt.bytes(clip.sizeBytes)
    }
    Text(
        "${clip.cam.label}: $state",
        style = MaterialTheme.typography.bodySmall,
        color = if (saved) Color(0xFF5CB85C) else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
