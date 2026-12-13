package app.dashgrab

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.FileDescriptor
import java.nio.ByteBuffer

/**
 * Joins clips from the same camera into one MP4 without re-encoding: every
 * video and audio frame is copied across as-is, with its timestamp shifted so
 * each clip follows on from the last. Fast, and no loss of quality.
 */
object Merger {
    @SuppressLint("WrongConstant")
    fun join(
        context: Context,
        sources: List<Uri>,
        output: FileDescriptor,
        onProgress: (Float) -> Unit,
    ) {
        require(sources.isNotEmpty())

        // Take the track formats from the first clip that has each kind
        // (a clip recorded while muted may have no audio track).
        var videoFormat: MediaFormat? = null
        var audioFormat: MediaFormat? = null
        for (src in sources) {
            val ex = MediaExtractor()
            try {
                ex.setDataSource(context, src, null)
                for (t in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(t)
                    val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") && videoFormat == null) videoFormat = f
                    if (mime.startsWith("audio/") && audioFormat == null) audioFormat = f
                }
            } finally {
                ex.release()
            }
            if (videoFormat != null && audioFormat != null) break
        }
        if (videoFormat == null) throw IllegalStateException("No video found in the clips")

        val muxer = MediaMuxer(output, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val outVideo = muxer.addTrack(videoFormat)
        val outAudio = audioFormat?.let { muxer.addTrack(it) }
        muxer.start()

        val bufSize = maxOf(
            videoFormat.maxInput(), audioFormat?.maxInput() ?: 0, 4 * 1024 * 1024,
        )
        val buffer = ByteBuffer.allocateDirect(bufSize)
        val info = MediaCodec.BufferInfo()
        var offsetUs = 0L

        try {
            sources.forEachIndexed { i, src ->
                val ex = MediaExtractor()
                try {
                    ex.setDataSource(context, src, null)
                    // Map this clip's tracks onto the output tracks.
                    val map = HashMap<Int, Int>()
                    for (t in 0 until ex.trackCount) {
                        val mime = ex.getTrackFormat(t).getString(MediaFormat.KEY_MIME) ?: continue
                        val out = when {
                            mime.startsWith("video/") -> outVideo
                            mime.startsWith("audio/") -> outAudio
                            else -> null
                        } ?: continue
                        if (map.containsValue(out)) continue // only one track of each kind
                        map[t] = out
                        ex.selectTrack(t)
                    }

                    var firstUs = -1L
                    val lastUs = HashMap<Int, Long>()   // per output track
                    val stepUs = HashMap<Int, Long>()   // last frame spacing
                    while (true) {
                        buffer.clear()
                        val size = ex.readSampleData(buffer, 0)
                        if (size < 0) break
                        val out = map[ex.sampleTrackIndex]
                        if (out != null) {
                            val t = ex.sampleTime
                            if (firstUs < 0) firstUs = t
                            val pts = (t - firstUs).coerceAtLeast(0) + offsetUs
                            val flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                                MediaCodec.BUFFER_FLAG_KEY_FRAME
                            } else 0
                            info.set(0, size, pts, flags)
                            muxer.writeSampleData(out, buffer, info)
                            lastUs[out]?.let { prev -> if (pts > prev) stepUs[out] = pts - prev }
                            lastUs[out] = maxOf(lastUs[out] ?: 0L, pts)
                        }
                        ex.advance()
                    }
                    // Next clip starts where the longest track of this one ended.
                    val end = lastUs.maxOfOrNull { (track, last) -> last + (stepUs[track] ?: 33_333L) }
                    if (end != null) offsetUs = end
                } finally {
                    ex.release()
                }
                onProgress((i + 1).toFloat() / sources.size)
            }
        } finally {
            try {
                muxer.stop()
            } finally {
                muxer.release()
            }
        }
    }

    private fun MediaFormat.maxInput(): Int =
        if (containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
}
