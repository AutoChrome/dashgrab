@file:OptIn(ExperimentalMaterial3Api::class)

package app.dashgrab.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.activity.compose.BackHandler
import app.dashgrab.AppViewModel
import app.dashgrab.Cam
import app.dashgrab.Clip
import app.dashgrab.CamConnection
import app.dashgrab.DownloadRequest
import app.dashgrab.Downloads
import app.dashgrab.JobState
import kotlinx.coroutines.launch

@Composable
fun AppScreen(vm: AppViewModel) {
    val status by CamConnection.status.collectAsState()
    val library by vm.library.collectAsState()
    val loading by vm.loading.collectAsState()
    val error by vm.error.collectAsState()
    val cams by vm.cams.collectAsState()
    val jobs by Downloads.jobs.collectAsState()
    val done by Downloads.done.collectAsState()
    val speed by Downloads.speed.collectAsState()
    val joins by Downloads.joins.collectAsState()

    var tab by rememberSaveable { mutableIntStateOf(0) }
    var openDriveId by rememberSaveable { mutableStateOf<String?>(null) }
    var playlist by remember { mutableStateOf<Playlist?>(null) }
    var getting by remember { mutableStateOf<List<Clip>?>(null) }

    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val savedAt by vm.savedAt.collectAsState()
    val gpsSync by app.dashgrab.GpsRepo.syncing.collectAsState()
    val online = status == CamConnection.Status.CONNECTED

    /** Playing and downloading need the camera; say so rather than failing. */
    fun needCamera(what: String, action: () -> Unit) {
        if (online) action() else scope.launch { snackbar.showSnackbar("Connect to the dash cam to $what") }
    }

    fun queue(requests: List<DownloadRequest>) {
        val n = Downloads.enqueue(context, requests)
        scope.launch {
            snackbar.showSnackbar(
                if (n == 0) "Already downloaded or in the queue"
                else "Added $n clip${if (n == 1) "" else "s"} to downloads"
            )
        }
    }

    playlist?.let { PlayerDialog(it) { playlist = null } }
    getting?.let { clips ->
        GetDialog(
            clips = clips,
            speed = speed,
            onDismiss = { getting = null },
            onConfirm = { join, deleteParts ->
                getting = null
                val n = vm.queueClips(context, clips, join, deleteParts)
                scope.launch {
                    snackbar.showSnackbar(
                        when {
                            n == 0 && join -> "Joining clips you already have"
                            n == 0 -> "Already downloaded or in the queue"
                            else -> "Added $n clip${if (n == 1) "" else "s"} to downloads"
                        }
                    )
                }
            },
        )
    }

    val openDrive = openDriveId?.let { id -> library.drives.firstOrNull { it.id == id } }
    if (openDrive != null) {
        BackHandler { openDriveId = null }
        DriveDetail(
            drive = openDrive,
            cams = cams,
            done = done,
            jobs = jobs,
            speed = speed,
            snackbar = snackbar,
            onToggleCam = vm::toggleCam,
            onBack = { openDriveId = null },
            onQueue = { needCamera("download clips") { getting = it } },
            onPlay = { clip, ms -> needCamera("play the video") { playlist = openDrive.playlist(clip, ms) } },
        )
        return
    }

    val activeCount = jobs.count { it.state == JobState.QUEUED || it.state == JobState.RUNNING }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("DashGrab") },
                actions = {
                    IconButton(onClick = { CamConnection.check(); vm.refresh() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            UpdateBanner()
            StatusBanner(
                status = status,
                onWifi = { context.startActivity(Intent(Settings.Panel.ACTION_WIFI)) },
                onRetry = { CamConnection.check(); vm.refresh() },
            )
            OfflineNote(online, savedAt, gpsSync)
            PrimaryTabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Drives") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Events") })
                Tab(selected = tab == 2, onClick = { tab = 2 }, text = {
                    BadgedBox(badge = { if (activeCount > 0) Badge { Text("$activeCount") } }) {
                        Text("Downloads")
                    }
                })
            }
            if (tab != 2) CamChips(cams, vm::toggleCam)

            Column(Modifier.weight(1f)) {
                when {
                    tab == 2 -> DownloadsList(jobs, joins, speed)
                    loading && library.drives.isEmpty() -> Centred {
                        CircularProgressIndicator()
                        Spacer(Modifier.padding(8.dp))
                        Text("Reading the camera's recordings…")
                    }
                    error != null && library.drives.isEmpty() -> Centred {
                        Text(error!!, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        Spacer(Modifier.padding(8.dp))
                        Button(onClick = vm::refresh) { Text("Try again") }
                    }
                    tab == 0 -> DrivesList(
                        drives = library.drives,
                        cams = cams,
                        done = done,
                        speed = speed,
                        onOpen = { openDriveId = it.id },
                        onQueue = { d -> needCamera("download clips") { getting = d.clips(cams) } },
                        onPlay = { d -> needCamera("play the video") { playlist = d.playlist() } },
                    )
                    else -> EventsGrid(
                        events = library.events,
                        cams = cams,
                        done = done,
                        onPlay = { e -> needCamera("play the video") { playlist = e.playlist() } },
                        onQueue = { e -> needCamera("download clips") { queue(vm.requestsForEvent(e, cams)) } },
                    )
                }
            }
        }
    }
}

@Composable
fun CamChips(cams: Set<Cam>, onToggle: (Cam) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Download:", style = MaterialTheme.typography.labelLarge)
        Cam.entries.forEach { cam ->
            FilterChip(
                selected = cam in cams,
                onClick = { onToggle(cam) },
                label = { Text("${cam.label} camera") },
            )
        }
    }
}

@Composable
private fun StatusBanner(status: CamConnection.Status, onWifi: () -> Unit, onRetry: () -> Unit) {
    val (text, showButtons) = when (status) {
        CamConnection.Status.CONNECTED -> return
        CamConnection.Status.CHECKING -> "Looking for the dash cam…" to false
        CamConnection.Status.NO_WIFI ->
            "Not on Wi-Fi. Switch on the car and join the dash cam's Wi-Fi network." to true
        CamConnection.Status.NOT_CAMERA ->
            "This Wi-Fi isn't the dash cam. Join the camera's network (it ends in HaloPro)." to true
    }
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            if (showButtons) {
                Row(Modifier.padding(top = 8.dp)) {
                    Button(onClick = onWifi) { Text("Wi-Fi settings") }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = onRetry) { Text("Check again") }
                }
            }
        }
    }
}

@Composable
fun Centred(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) { content() }
}

@Composable
private fun UpdateBanner() {
    val state by app.dashgrab.Updater.state.collectAsState()
    val context = LocalContext.current
    val text = when (val s = state) {
        is app.dashgrab.Updater.State.Idle -> return
        is app.dashgrab.Updater.State.Downloading -> "Downloading update ${s.version}… ${(s.progress * 100).toInt()}%"
        is app.dashgrab.Updater.State.Ready -> "Update ${s.version} is ready to install."
        is app.dashgrab.Updater.State.Failed -> s.message
    }
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            if (state is app.dashgrab.Updater.State.Ready) {
                Button(onClick = { app.dashgrab.Updater.install(context) }) { Text("Install") }
            }
        }
    }
}

/** Explains the saved list when away from the camera, and shows the GPS sync. */
@Composable
private fun OfflineNote(online: Boolean, savedAt: java.time.Instant?, gpsSync: Pair<Int, Int>?) {
    val text = when {
        gpsSync != null -> "Saving GPS for offline maps… ${gpsSync.first + 1} of ${gpsSync.second}"
        !online && savedAt != null -> {
            val at = java.time.LocalDateTime.ofInstant(savedAt, java.time.ZoneId.systemDefault())
            "Showing drives saved ${app.dashgrab.Fmt.dayHm(at)}. Maps work from saved GPS; " +
                "playing and downloading need the camera."
        }
        else -> return
    }
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    )
}
