package app.dashgrab

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks this app's GitHub releases when it opens. If there's a newer version
 * it downloads the APK straight away, then offers to install it (Android always
 * asks you to confirm an install).
 */
object Updater {
    const val REPO = "AutoChrome/dashgrab"
    private const val LATEST = "https://api.github.com/repos/$REPO/releases/latest"

    sealed interface State {
        data object Idle : State
        data class Downloading(val version: String, val progress: Float) : State
        data class Ready(val version: String, val notes: String) : State
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var checked = false

    /** Version names are "1.<build>"; anything else (e.g. "0.0-dev") counts as oldest. */
    fun isNewer(remote: String, current: String): Boolean {
        fun parts(v: String) = v.removePrefix("v").split('.', '-').map { it.toIntOrNull() ?: -1 }
        val a = parts(remote)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    fun checkOnce(context: Context) {
        if (checked) return
        checked = true
        val app = context.applicationContext
        scope.launch {
            runCatching { check(app) }  // no internet, rate limited, etc: just try next time
        }
    }

    private fun currentVersion(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"

    /**
     * The process is pinned to the dash cam's Wi-Fi, which has no internet, so
     * pick a network that does (home Wi-Fi or mobile data).
     */
    @Suppress("DEPRECATION")
    private fun internet(context: Context): Network? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.let {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } == true
        }
    }

    private fun open(net: Network, url: String): HttpURLConnection =
        (net.openConnection(URL(url)) as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 30000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "DashGrab-updater")
        }

    private fun check(context: Context) {
        val net = internet(context) ?: return
        val json = open(net, LATEST).let { c ->
            try {
                if (c.responseCode != 200) return
                c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            } finally {
                c.disconnect()
            }
        }
        val release = JSONObject(json)
        val tag = release.getString("tag_name")
        if (!isNewer(tag, currentVersion(context))) return
        val assets = release.getJSONArray("assets")
        val apkUrl = (0 until assets.length()).map { assets.getJSONObject(it) }
            .firstOrNull { it.getString("name").endsWith(".apk") }
            ?.getString("browser_download_url") ?: return

        val version = tag.removePrefix("v")
        val file = File(context.cacheDir, "update-$version.apk")
        if (!file.exists()) {
            _state.value = State.Downloading(version, 0f)
            try {
                download(net, apkUrl, file) { _state.value = State.Downloading(version, it) }
            } catch (e: Exception) {
                file.delete()
                _state.value = State.Failed("Couldn't download the update: ${e.message}")
                return
            }
        }
        _state.value = State.Ready(version, release.optString("body"))
    }

    private fun download(net: Network, url: String, dest: File, onProgress: (Float) -> Unit) {
        val tmp = File(dest.path + ".part")
        var current = url
        // GitHub redirects to its file storage; follow it on the same network.
        repeat(5) {
            val c = open(net, current)
            c.instanceFollowRedirects = false
            try {
                when (c.responseCode) {
                    in 300..399 -> {
                        current = c.getHeaderField("Location") ?: throw IOException("Bad redirect")
                        return@repeat
                    }
                    200 -> {
                        val total = c.contentLengthLong
                        var got = 0L
                        c.inputStream.use { input ->
                            tmp.outputStream().use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    got += n
                                    if (total > 0) onProgress(got.toFloat() / total)
                                }
                            }
                        }
                        if (!tmp.renameTo(dest)) throw IOException("Couldn't save the update")
                        return
                    }
                    else -> throw IOException("HTTP ${c.responseCode}")
                }
            } finally {
                c.disconnect()
            }
        }
        throw IOException("Too many redirects")
    }

    /** Hands the downloaded APK to Android's installer. */
    fun install(context: Context) {
        val ready = _state.value as? State.Ready ?: return
        val pm = context.packageManager
        if (!pm.canRequestPackageInstalls()) {
            // One-off: allow DashGrab to install updates.
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return
        }
        val file = File(context.cacheDir, "update-${ready.version}.apk")
        val installer = pm.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("DashGrab.apk", 0, file.length()).use { out ->
                file.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val callback = PendingIntent.getBroadcast(
                context, id,
                Intent(context, InstallResultReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(callback.intentSender)
        }
    }

    internal fun reportFailure(message: String) {
        _state.value = State.Failed(message)
    }
}

/** Android tells us here when it needs you to confirm the install, or if it failed. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            else -> Updater.reportFailure(
                "Update didn't install: " +
                    (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown error")
            )
        }
    }
}
