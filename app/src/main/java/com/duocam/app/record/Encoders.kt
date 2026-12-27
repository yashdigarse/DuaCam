package com.duocam.app.record

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.duocam.app.core.Dim
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One MP4 file. Holds samples until every expected track has announced its format. */
class Mp4Sink(fd: FileDescriptor, private val expectAudio: Boolean) {
    private class Sample(val video: Boolean, val data: ByteBuffer, val info: MediaCodec.BufferInfo)

    private val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var videoTrack = -1
    private var audioTrack = -1
    private var started = false
    private var closed = false
    private val held = ArrayDeque<Sample>()
    var videoSamples = 0; private set
    var bytes = 0L; private set

    @Synchronized fun addVideo(format: MediaFormat) { videoTrack = muxer.addTrack(format); startIfReady() }
    @Synchronized fun addAudio(format: MediaFormat) {
        if (!started && !closed) { audioTrack = muxer.addTrack(format); startIfReady() }
    }

    @Synchronized fun write(video: Boolean, data: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (closed || info.size <= 0 || info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
        data.position(info.offset)
        data.limit(info.offset + info.size)
        val copy = ByteBuffer.allocate(info.size).put(data.slice())
        copy.flip()
        val meta = MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) }
        val sample = Sample(video, copy, meta)
        if (started) mux(sample) else if (held.size < 600) held.addLast(sample)
    }

    private fun startIfReady() {
        if (started || videoTrack < 0 || (expectAudio && audioTrack < 0)) return
        muxer.start()
        started = true
        while (held.isNotEmpty()) mux(held.removeFirst())
    }

    private fun mux(s: Sample) {
        muxer.writeSampleData(if (s.video) videoTrack else audioTrack, s.data, s.info)
        if (s.video) videoSamples++
        bytes += s.info.size
    }

    /** True if the file is playable. */
    @Synchronized fun close(): Boolean {
        if (closed) return false
        closed = true
        val ok = started && videoSamples > 0 && runCatching { muxer.stop() }.isSuccess
        runCatching { muxer.release() }
        return ok
    }
}

/** Finds an encoder for this size: H.264 first for compatibility, then HEVC. */
fun videoFormat(size: Dim, fps: Int, bitrate: Int): MediaFormat? {
    val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
    for (mime in listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)) {
        val format = MediaFormat.createVideoFormat(mime, size.width, size.height)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        // findEncoderForFormat rejects KEY_FRAME_RATE on some releases, so add it afterwards.
        if (list.findEncoderForFormat(format) != null) {
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            return format
        }
    }
    return null
}

/** Surface-input video encoder. The constructor throws if the device cannot run it. */
class VideoEncoder(format: MediaFormat, private val sink: Mp4Sink, onError: (Exception) -> Unit) {
    private val thread = HandlerThread("duocam-venc").apply { start() }
    private val codec = MediaCodec.createEncoderByType(format.getString(MediaFormat.KEY_MIME)!!)
    private val eos = CountDownLatch(1)
    val input: Surface

    init {
        try {
            codec.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(c: MediaCodec, index: Int) = Unit
                override fun onOutputFormatChanged(c: MediaCodec, f: MediaFormat) = sink.addVideo(f)
                override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    try {
                        c.getOutputBuffer(index)?.let { sink.write(true, it, info) }
                        c.releaseOutputBuffer(index, false)
                    } catch (e: Exception) {
                        onError(e)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) eos.countDown()
                }
                override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                    eos.countDown()
                    onError(e)
                }
            }, Handler(thread.looper))
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            input = codec.createInputSurface()
            codec.start()
        } catch (e: Exception) {
            codec.release()
            thread.quitSafely()
            throw e
        }
    }

    fun signalEnd() { runCatching { codec.signalEndOfInputStream() } }
    fun awaitEnd() { eos.await(3, TimeUnit.SECONDS) }
    fun release() {
        runCatching { codec.stop() }
        codec.release()
        input.release()
        thread.quitSafely()
    }
}

/** One microphone and one AAC encoder, written to every file, so both clips share identical audio. */
@SuppressLint("MissingPermission") // only constructed when RECORD_AUDIO is granted
class AudioTrackWriter(private val sinks: List<Mp4Sink>) {
    private val rate = 48_000
    private val record: AudioRecord
    private val codec: MediaCodec
    @Volatile private var running = true
    private val thread: Thread

    init {
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        record = AudioRecord(
            MediaRecorder.AudioSource.CAMCORDER, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 2, 16_384),
        )
        check(record.state == AudioRecord.STATE_INITIALIZED) { "Microphone unavailable" }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        record.startRecording()
        thread = Thread(::pump, "duocam-audio").apply { start() }
    }

    private fun pump() {
        val pcm = ByteArray(4096)
        var start = -1L
        var samples = 0L
        while (running) {
            val read = record.read(pcm, 0, pcm.size)
            if (read <= 0) continue
            if (start < 0) start = System.nanoTime() / 1000 - read / 2 * 1_000_000L / rate
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) {
                codec.getInputBuffer(index)!!.put(pcm, 0, read)
                codec.queueInputBuffer(index, 0, read, start + samples * 1_000_000L / rate, 0)
            }
            samples += read / 2
            drain(false)
        }
        val index = codec.dequeueInputBuffer(100_000)
        if (index >= 0) codec.queueInputBuffer(
            index, 0, 0, maxOf(start, 0) + samples * 1_000_000L / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM,
        )
        drain(true)
    }

    private fun drain(toEnd: Boolean) {
        val info = MediaCodec.BufferInfo()
        var tries = 0
        while (true) {
            val index = codec.dequeueOutputBuffer(info, if (toEnd) 10_000 else 0)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                sinks.forEach { it.addAudio(codec.outputFormat) }
            } else if (index >= 0) {
                val buffer = codec.getOutputBuffer(index)!!
                sinks.forEach { it.write(false, buffer.duplicate(), info) }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            } else if (!toEnd || ++tries > 50) {
                return
            }
        }
    }

    fun stop() {
        running = false
        thread.join(2_000)
        runCatching { record.stop() }
        record.release()
        runCatching { codec.stop() }
        codec.release()
    }
}
