package app.dashgrab.ui

import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.dashgrab.Cam
import app.dashgrab.CamApi
import app.dashgrab.Drive
import app.dashgrab.Event
import app.dashgrab.Fmt

/** One stop in a playlist: the same moment from the front and rear cameras. */
data class PlayItem(val label: String, val front: String?, val rear: String?) {
    fun file(cam: Cam): String? = if (cam == Cam.FRONT) front ?: rear else rear ?: front
}

data class Playlist(val title: String, val items: List<PlayItem>, val start: Int = 0, val startMs: Long = 0)

fun Drive.playlist(start: Int = 0, startMs: Long = 0) = Playlist(
    title = "${Fmt.day(this.start)}, ${Fmt.hm(this.start)} – ${Fmt.hm(end)}",
    items = segments.map { PlayItem(Fmt.hms(it.start), it.front?.name, it.rear?.name) },
    start = start,
    startMs = startMs,
)

fun Event.playlist() = Playlist(
    title = "Event",
    items = listOf(PlayItem(Fmt.dayHm(time), front?.video, rear?.video)),
)

/**
 * Streams clips straight from the camera without saving them. A drive plays as
 * one continuous video, moving on to the next minute by itself, and you can
 * flip between front and rear at the same point.
 */
@OptIn(UnstableApi::class)
@Composable
fun PlayerDialog(playlist: Playlist, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val first = playlist.items[playlist.start]
    var cam by remember { mutableStateOf(if (first.front != null) Cam.FRONT else Cam.REAR) }
    var index by remember { mutableIntStateOf(playlist.start) }
    var error by remember { mutableStateOf<String?>(null) }
    val player = remember { ExoPlayer.Builder(context).build() }

    fun load(c: Cam, idx: Int, positionMs: Long) {
        error = null
        player.setMediaItems(
            playlist.items.mapNotNull { it.file(c) }.map { MediaItem.fromUri(CamApi.fileUrl(it)) },
            idx,
            positionMs,
        )
        player.prepare()
        player.playWhenReady = true
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                index = player.currentMediaItemIndex
            }

            override fun onPlayerError(e: PlaybackException) {
                error = "Couldn't play this clip (${e.errorCodeName}). " +
                    "Check you're still on the dash cam's Wi-Fi."
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    LaunchedEffect(Unit) { load(cam, playlist.start, playlist.startMs) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxWidth().background(Color.Black)) {
            Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(playlist.title, color = Color.White, style = MaterialTheme.typography.titleSmall)
                    val item = playlist.items.getOrNull(index)
                    if (item != null) {
                        Text(
                            if (playlist.items.size > 1) "${item.label} · clip ${index + 1} of ${playlist.items.size}"
                            else item.label,
                            color = Color.LightGray,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White)
                }
            }
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f), contentAlignment = Alignment.Center) {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            this.player = player
                            setShowNextButton(true)
                            setShowPreviousButton(true)
                            setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                error?.let {
                    Text(
                        it,
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(24.dp),
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            ) {
                Cam.entries.forEach { c ->
                    val available = playlist.items.any { (if (c == Cam.FRONT) it.front else it.rear) != null }
                    FilterChip(
                        selected = cam == c,
                        enabled = available,
                        onClick = {
                            if (cam != c) {
                                val idx = player.currentMediaItemIndex
                                val pos = player.currentPosition
                                cam = c
                                load(c, idx, pos)
                            }
                        },
                        label = { Text("${c.label} camera") },
                        colors = FilterChipDefaults.filterChipColors(labelColor = Color.White),
                    )
                }
            }
        }
    }
}
