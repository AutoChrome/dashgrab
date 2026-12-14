package app.dashgrab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.dashgrab.Drive
import app.dashgrab.Fmt
import app.dashgrab.GpsRepo
import app.dashgrab.Route
import app.dashgrab.locate
import kotlinx.coroutines.launch
import java.time.format.DateTimeFormatter

/**
 * The drive's route on a map, with distance and speeds. Tap the route to play
 * the video from that moment; export it as a .gpx file.
 */
@Composable
fun RouteSection(drive: Drive, snackbar: SnackbarHostState, onPlay: (clip: Int, fromMs: Long) -> Unit) {
    var shown by rememberSaveable { mutableStateOf(true) }
    var route by remember(drive.id) { mutableStateOf<Route?>(null) }
    var error by remember(drive.id) { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by app.dashgrab.CamConnection.status.collectAsState()
    val online = status == app.dashgrab.CamConnection.Status.CONNECTED

    LaunchedEffect(drive.id) {
        try {
            route = GpsRepo.routeFor(drive)
        } catch (e: Exception) {
            error = "Couldn't read the GPS track: ${e.message ?: e}"
        }
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val r = route
            Text(
                when {
                    error != null -> error!!
                    r == null -> "Loading route…"
                    r.points.isEmpty() && !online -> "No saved GPS for this drive yet: connect to the camera once to fetch it"
                    r.points.isEmpty() -> "No GPS for this drive"
                    r.isParked -> "Parked: the car didn't move during this recording"
                    else -> "%.1f miles · top %.0f mph · %.0f mph average moving"
                        .format(r.miles, r.maxMph, r.movingMph)
                },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            if (r != null && r.points.isNotEmpty()) {
                if (!r.isParked && r.points.size >= 2) TextButton(onClick = {
                    scope.launch {
                        val stamp = drive.start.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm"))
                        val msg = runCatching {
                            GpsRepo.saveGpx(context, "Drive $stamp.gpx", "Drive ${Fmt.dayHm(drive.start)}", r)
                        }.fold({ "Route saved to $it" }, { "Couldn't save the route: ${it.message}" })
                        snackbar.showSnackbar(msg)
                    }
                }) { Text("Export GPX") }
                TextButton(onClick = { shown = !shown }) { Text(if (shown) "Hide map" else "Show map") }
            }
        }
        val r = route
        when {
            r == null && error == null -> Box(
                Modifier.fillMaxWidth().height(60.dp), contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator(Modifier.size(24.dp)) }

            r != null && r.points.isNotEmpty() && shown && !app.dashgrab.Net.mapsReady -> Text(
                "The map couldn't start on this phone, but you can still export the route.",
                style = MaterialTheme.typography.bodySmall,
            )

            r != null && r.points.isNotEmpty() && shown -> {
                RouteMap(
                    route = r,
                    modifier = Modifier.fillMaxWidth().height(260.dp).clip(MaterialTheme.shapes.medium),
                    onPick = { p ->
                        val (clip, ms) = drive.locate(p.camTime)
                        onPlay(clip, ms)
                    },
                )
                if (!r.isParked) Legend()
            }
        }
    }
}

@Composable
private fun Legend() {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SPEED_BANDS.forEachIndexed { i, (mph, colour) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(Color(colour)))
                Spacer(Modifier.size(4.dp))
                Text(
                    if (i == SPEED_BANDS.lastIndex) "$mph+ mph" else "$mph",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
        Spacer(Modifier.weight(1f))
        Text(
            "Tap the route to play from there",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
