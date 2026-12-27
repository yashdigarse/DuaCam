package com.duocam.app.record

import android.content.Context
import android.os.StatFs
import com.duocam.app.core.Dim
import com.duocam.app.core.Quality
import com.duocam.app.core.planOutputs
import com.duocam.app.core.recordableSeconds
import com.duocam.app.core.videoBitrate
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Mode { DUAL_LIVE, MASTER_THEN_EXPORT }

private const val START_RESERVE = 500L shl 20
private const val STOP_RESERVE = 300L shl 20
private const val FILE_LIMIT = 3_900_000_000L

/**
 * start() and stop() block and must be called from one background thread.
 * Fallback order: two live encoders, then one master + export, then the next lower quality.
 */
class Recorder(
    private val context: Context,
    private val renderer: Renderer,
    private val gallery: Gallery,
    private val exports: ExportQueue,
) {
    private class Session(
        val mode: Mode,
        val sinks: List<Mp4Sink>,
        val encoders: List<VideoEncoder>,
        val pending: List<Gallery.Pending>,
        val master: File?,
        val masterFile: RandomAccessFile?,
        val bytesPerSecond: Long,
        val key: String,
    ) {
        var audio: AudioTrackWriter? = null
    }

    private var session: Session? = null
    private val prefs = context.getSharedPreferences("duocam", Context.MODE_PRIVATE)

    private fun freeBytes() = StatFs(context.filesDir.path).availableBytes

    /** Encoder failures seen at runtime are remembered, so that combination is skipped next time. */
    fun markUnreliable() {
        session?.let { prefs.edit().putBoolean(it.key, true).apply() }
    }

    fun start(
        source: Dim,
        quality: Quality,
        fps: Int,
        deviceDegrees: Int,
        withAudio: Boolean,
        onError: (Exception) -> Unit,
    ): Mode {
        check(session == null) { "Already recording" }
        val upright = source.rotated(renderer.sensorDegrees).rotated(deviceDegrees)
        val clip = "DuoCam_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

        var tier: Quality? = quality
        var last: Exception? = null
        while (tier != null) {
            for (mode in Mode.entries) {
                val key = "bad_${mode}_${tier}_$fps"
                if (prefs.getBoolean(key, false)) continue
                try {
                    val (next, targets) = open(mode, clip, upright, tier, fps, withAudio, key, onError)
                    session = next
                    next.audio = if (withAudio) runCatching { AudioTrackWriter(next.sinks) }.getOrNull() else null
                    if (withAudio && next.audio == null) error("Microphone is busy")
                    renderer.startOutputs(targets, deviceDegrees) { e -> onError(e) }
                    return mode
                } catch (e: LowStorage) {
                    throw e
                } catch (e: Exception) {
                    last = e
                    abort()
                }
            }
            tier = tier.lower()
        }
        throw last ?: IllegalStateException("No supported recording format")
    }

    private class LowStorage : Exception("Not enough free storage to record")

    private fun open(
        mode: Mode, clip: String, upright: Dim, quality: Quality, fps: Int,
        withAudio: Boolean, key: String, onError: (Exception) -> Unit,
    ): Pair<Session, List<EncoderTarget>> {
        val outputs = planOutputs(upright, quality)
        val specs: List<Triple<String, Dim, Float?>> = if (mode == Mode.DUAL_LIVE) listOf(
            Triple("16x9", outputs.landscape, 16f / 9f),
            Triple("9x16", outputs.portrait, 9f / 16f),
        ) else listOf(Triple("master", masterSize(upright, fps), null))

        val videoBytes = specs.sumOf { videoBitrate(it.second, fps).toLong() } / 8
        // Export needs room for the master plus both results.
        val perSecond = if (mode == Mode.DUAL_LIVE) videoBytes + 32_000 else videoBytes * 5 / 2
        if (recordableSeconds(freeBytes(), perSecond, START_RESERVE) < 10) throw LowStorage()

        val pending = mutableListOf<Gallery.Pending>()
        val sinks = mutableListOf<Mp4Sink>()
        val encoders = mutableListOf<VideoEncoder>()
        var master: File? = null
        var masterFile: RandomAccessFile? = null
        try {
            for ((suffix, size, _) in specs) {
                val format = videoFormat(size, fps, videoBitrate(size, fps)) ?: error("No encoder for $size")
                val fd = if (mode == Mode.DUAL_LIVE) {
                    gallery.create("${clip}_$suffix").also { pending += it }.file.fileDescriptor
                } else {
                    master = exports.newMaster(clip, size, quality)
                    masterFile = RandomAccessFile(master, "rw")
                    masterFile.fd
                }
                val sink = Mp4Sink(fd, withAudio)
                sinks += sink
                encoders += VideoEncoder(format, sink, onError)
            }
        } catch (e: Exception) {
            encoders.forEach { it.release() }
            sinks.forEach { it.close() }
            pending.forEach { gallery.finish(it, false) }
            masterFile?.close()
            master?.delete()
            throw e
        }
        val targets = specs.mapIndexed { i, s -> EncoderTarget(encoders[i].input, s.second, s.third) }
        return Session(mode, sinks, encoders, pending, master, masterFile, perSecond, key) to targets
    }

    /** Largest scaled version of the frame that an encoder accepts. */
    private fun masterSize(upright: Dim, fps: Int): Dim {
        for (scale in listOf(1f, .75f, .66f, .5f)) {
            val size = Dim((upright.width * scale).toInt() / 16 * 16, (upright.height * scale).toInt() / 16 * 16)
            if (videoFormat(size, fps, videoBitrate(size, fps)) != null) return size
        }
        error("No encoder for the full frame")
    }

    /** Non-null when the recording has to end now. */
    fun limitReached(): String? {
        val s = session ?: return null
        val written = s.sinks.maxOf { it.bytes }
        val exportNeed = if (s.mode == Mode.MASTER_THEN_EXPORT) written * 3 / 2 else 0
        return when {
            freeBytes() < STOP_RESERVE + exportNeed -> "Recording stopped: storage is almost full"
            written > FILE_LIMIT -> "Recording stopped: file size limit reached"
            else -> null
        }
    }

    private fun abort() = close(keep = false)

    fun stop() = close(keep = true)

    private fun close(keep: Boolean) {
        val s = session ?: return
        session = null
        val drained = java.util.concurrent.CountDownLatch(1)
        renderer.stopOutputs {
            s.encoders.forEach { it.signalEnd() }
            drained.countDown()
        }
        drained.await()
        s.audio?.stop()
        s.encoders.forEach { it.awaitEnd() }
        val playable = s.sinks.map { it.close() && keep }
        s.encoders.forEach { it.release() }
        s.pending.forEachIndexed { i, p -> gallery.finish(p, playable[i]) }
        s.masterFile?.close()
        s.master?.let { exports.commit(it, playable.single()) }
    }
}
