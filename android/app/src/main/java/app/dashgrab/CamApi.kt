package app.dashgrab

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * The Halo Pro is a DDPai X2S Pro inside. It serves a small HTTP API on
 * 193.168.0.1 and the recordings themselves as plain files at /<name>.
 * Everything here is read-only: no settings, deletes or formatting.
 */
object CamApi {
    const val HOST = "http://193.168.0.1"

    fun fileUrl(name: String) = "$HOST/$name"

    /** Opens a connection over the dash cam's Wi-Fi, even if mobile data is on. */
    fun open(url: String, timeoutMs: Int = 8000): HttpURLConnection {
        val u = URL(url)
        val conn = (CamConnection.network?.openConnection(u) ?: u.openConnection()) as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("Connection", "close")
        return conn
    }

    private suspend fun cmd(name: String, timeoutMs: Int = 15000): String = withContext(Dispatchers.IO) {
        val conn = open("$HOST/vcam/cmd.cgi?cmd=$name", timeoutMs)
        try {
            if (conn.responseCode != 200) throw IOException("Camera replied HTTP ${conn.responseCode}")
            conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            conn.disconnect()
        }
    }

    /** A command's raw reply, for storing on the phone. */
    suspend fun raw(name: String): String = cmd(name)

    suspend fun ping(): Boolean = runCatching {
        Parse.data(cmd("API_GetRearCamConnectInfo", 3000)) != null
    }.getOrDefault(false)

    suspend fun loopClips(cam: Cam): List<Clip> {
        val c = if (cam == Cam.FRONT) "APP_PlaybackListReq" else "APP_PlaybackListReq_RearCam"
        return Parse.loopClips(cmd(c))
    }

    suspend fun events(cam: Cam): List<EventClip> {
        val c = if (cam == Cam.FRONT) "APP_EventListReq" else "APP_EventListReq_RearCam"
        return Parse.events(cmd(c))
    }

    /** The per-minute GPS files (.gpx) and 8-minute archives (.git) on the card. */
    suspend fun gpsFiles(): List<GpsFile> = Parse.gpsFiles(cmd("API_GpsFileListReq"))

    private val thumbs = LruCache<String, Bitmap>(40)

    suspend fun thumbnail(name: String): Bitmap? {
        thumbs.get(name)?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val conn = open(fileUrl(name))
                try {
                    conn.inputStream.use { BitmapFactory.decodeStream(it) }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()?.also { thumbs.put(name, it) }
        }
    }
}

/** Pure JSON parsing, kept separate so it can be unit-tested. */
object Parse {
    /**
     * Replies look like {"errcode":0,"data":"{...json as a string...}"}.
     * Returns the inner object, or null if the camera reported an error.
     */
    fun data(raw: String): JSONObject? {
        val o = JSONObject(raw)
        if (o.optInt("errcode", -1) != 0) return null
        return when (val d = o.opt("data")) {
            is JSONObject -> d
            is String -> if (d.isBlank()) JSONObject() else JSONObject(d)
            null -> JSONObject()
            else -> JSONObject()
        }
    }

    fun loopClips(raw: String): List<Clip> {
        val arr = data(raw)?.optJSONArray("file") ?: return emptyList()
        return (0 until arr.length()).mapNotNull {
            val f = arr.getJSONObject(it)
            Names.parseLoop(f.getString("name"), f.optLong("size"))
        }
    }

    fun gpsFiles(raw: String): List<GpsFile> {
        val arr = data(raw)?.optJSONArray("file") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { GpsFile.parse(arr.getJSONObject(it).optString("name")) }
    }

    fun events(raw: String): List<EventClip> {
        val arr = data(raw)?.optJSONArray("event") ?: return emptyList()
        return (0 until arr.length()).mapNotNull {
            val e = arr.getJSONObject(it)
            Names.parseEvent(
                e.optString("bvideoname"),
                e.optString("imgname"),
                e.optString("bvideosize").toLongOrNull() ?: 0L,
            )
        }
    }
}
