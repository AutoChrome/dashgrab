package app.dashgrab.ui

import android.graphics.Bitmap
import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.dashgrab.CamApi
import app.dashgrab.Cam
import app.dashgrab.Downloads
import app.dashgrab.Event
import app.dashgrab.Fmt
import app.dashgrab.Job
import app.dashgrab.JobState
import app.dashgrab.JoinGroup
import app.dashgrab.JoinState
import app.dashgrab.Clip
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Button
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.clickable

// ---------- Events ----------

@Composable
fun EventsGrid(
    events: List<Event>,
    cams: Set<Cam>,
    done: Set<String>,
    onPlay: (Event) -> Unit,
    onQueue: (Event) -> Unit,
) {
    if (events.isEmpty()) {
        Centred { Text("No event clips. These are saved when the camera feels a bump or you press its button.") }
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(170.dp),
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(events, key = { it.time.toString() + it.image }) { ev ->
            val clips = ev.clips(cams)
            val allSaved = clips.isNotEmpty() && clips.all { it.video in done }
            Card {
                Box {
                    Thumb(ev.image, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                    IconButton(
                        onClick = { onPlay(ev) },
                        modifier = Modifier.align(Alignment.Center),
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Play", tint = Color.White)
                    }
                }
                Column(Modifier.padding(10.dp)) {
                    Text(Fmt.dayHm(ev.time), style = MaterialTheme.typography.titleSmall)
                    Text(
                        listOfNotNull(ev.front?.let { "front" }, ev.rear?.let { "rear" }).joinToString(" + "),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (allSaved) {
                        SavedLabel("Saved")
                    } else {
                        FilledTonalButton(
                            onClick = { onQueue(ev) },
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        ) { Text("Download") }
                    }
                }
            }
        }
    }
}

@Composable
fun Thumb(name: String, modifier: Modifier = Modifier) {
    val bmp by produceState<Bitmap?>(null, name) { value = CamApi.thumbnail(name) }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) {
            Image(b.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    }
}

// ---------- Downloads ----------

@Composable
fun DownloadsList(jobs: List<Job>, joins: List<JoinGroup>, speed: Double) {
    val context = LocalContext.current
    if (jobs.isEmpty() && joins.isEmpty()) {
        Centred {
            Text("Nothing downloading. Pick a drive or event to download.")
            Spacer(Modifier.padding(6.dp))
            Text(
                "Saved clips go to your gallery, in Movies/DashGrab.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        return
    }
    val active = jobs.filter { it.state == JobState.QUEUED || it.state == JobState.RUNNING }
    val remaining = active.sumOf { (it.total - it.bytes).coerceAtLeast(0) }
    val saved = jobs.count { it.state == JobState.DONE }
    val failed = jobs.count { it.state == JobState.FAILED }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(16.dp)) {
            if (active.isNotEmpty()) {
                Text(
                    "${active.size} to go · ${Fmt.bytes(remaining)} · ${Fmt.eta(remaining, speed)} left",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    "%.1f MB/s · carries on with the screen off".format(speed / 1e6),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    "Finished: $saved saved" + if (failed > 0) ", $failed failed" else "",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text("Saved to your gallery, in Movies/DashGrab.", style = MaterialTheme.typography.bodySmall)
            }
            Row(Modifier.padding(top = 8.dp)) {
                if (active.isNotEmpty()) {
                    OutlinedButton(onClick = Downloads::cancelAll) { Text("Cancel all") }
                    Spacer(Modifier.width(8.dp))
                }
                TextButton(onClick = Downloads::clearFinished) { Text("Clear finished") }
            }
        }
        LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
            items(joins, key = { "join-" + it.id }) { g -> JoinRow(g) }
            items(jobs, key = { it.req.name }) { job ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(job.req.label, style = MaterialTheme.typography.bodyMedium)
                        val detail = when (job.state) {
                            JobState.QUEUED -> "Waiting · ${Fmt.bytes(job.total)}"
                            JobState.RUNNING -> "${Fmt.bytes(job.bytes)} of ${Fmt.bytes(job.total)}"
                            JobState.DONE -> "Saved"
                            JobState.FAILED -> "Failed: ${job.error}"
                            JobState.CANCELLED -> "Cancelled"
                        }
                        Text(
                            detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = when (job.state) {
                                JobState.DONE -> Color(0xFF5CB85C)
                                JobState.FAILED -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        if (job.state == JobState.RUNNING) {
                            LinearProgressIndicator(
                                progress = { job.progress },
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                            )
                        }
                    }
                    when (job.state) {
                        JobState.QUEUED, JobState.RUNNING ->
                            IconButton(onClick = { Downloads.cancel(job.req.name) }) {
                                Icon(Icons.Default.Close, contentDescription = "Cancel")
                            }
                        JobState.FAILED, JobState.CANCELLED ->
                            IconButton(onClick = { Downloads.retry(context, job.req.name) }) {
                                Icon(Icons.Default.Refresh, contentDescription = "Retry")
                            }
                        JobState.DONE -> {}
                    }
                }
            }
        }
    }
}

@Composable
private fun JoinRow(g: JoinGroup) {
    val context = LocalContext.current
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Join into one video", style = MaterialTheme.typography.labelMedium)
                Text(g.label, style = MaterialTheme.typography.bodyMedium)
                val detail = when (g.state) {
                    JoinState.WAITING -> "Starts when its clips have downloaded"
                    JoinState.RUNNING -> "Joining… ${(g.progress * 100).toInt()}%"
                    JoinState.DONE -> "Saved as ${g.outputName}" + if (g.deleteParts) " · separate clips removed" else ""
                    JoinState.FAILED -> "Couldn't join: ${g.error}"
                }
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = when (g.state) {
                        JoinState.DONE -> Color(0xFF5CB85C)
                        JoinState.FAILED -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                if (g.state == JoinState.RUNNING) {
                    LinearProgressIndicator(progress = { g.progress }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                }
            }
            if (g.state == JoinState.FAILED) {
                IconButton(onClick = { Downloads.retryJoin(context, g.id) }) {
                    Icon(Icons.Default.Refresh, contentDescription = "Retry")
                }
            }
        }
    }
}

/** Confirms a batch download and offers to join each camera's clips into one video. */
@Composable
fun GetDialog(
    clips: List<Clip>,
    speed: Double,
    onDismiss: () -> Unit,
    onConfirm: (join: Boolean, deleteParts: Boolean) -> Unit,
) {
    val done by Downloads.done.collectAsState()
    var join by remember { mutableStateOf(Downloads.joinChoice) }
    var deleteParts by remember { mutableStateOf(Downloads.deletePartsChoice) }
    val toFetch = clips.filter { it.name !in done }
    val bytes = toFetch.sumOf { it.sizeBytes }
    val canJoin = clips.groupBy { it.cam }.values.any { it.size > 1 }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Download ${clips.size} clips") },
        text = {
            Column {
                Text(
                    if (toFetch.isEmpty()) "You already have all of these."
                    else "${toFetch.size} to download · ${Fmt.bytes(bytes)} · ${Fmt.eta(bytes, speed)}"
                )
                if (canJoin) {
                    Spacer(Modifier.padding(6.dp))
                    OptionRow(join, "Join into one video per camera", "Lossless and quick, done on the phone after downloading") { join = it }
                    if (join) {
                        OptionRow(deleteParts, "Delete the separate clips afterwards", "Only once the joined video is saved") { deleteParts = it }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                Downloads.joinChoice = join
                Downloads.deletePartsChoice = deleteParts
                onConfirm(canJoin && join, canJoin && join && deleteParts)
            }) { Text(if (toFetch.isEmpty() && canJoin && join) "Join" else "Download") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun OptionRow(checked: Boolean, title: String, hint: String, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Column {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
