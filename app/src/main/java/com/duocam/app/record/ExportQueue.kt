package com.duocam.app.record

import android.content.Context
import android.net.Uri
import android.os.StatFs
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import com.duocam.app.core.Dim
import com.duocam.app.core.Quality
import com.duocam.app.core.planOutputs
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Fallback path: a full-frame master is cut into the two files after recording. Masters stay
 * on disk until both files are published, so an interrupted export resumes at the next launch.
 * File name carries the job: <clip>~<width>x<height>~<quality>.mp4
 */
@OptIn(UnstableApi::class)
class ExportQueue(private val context: Context, private val gallery: Gallery, private val scope: CoroutineScope) {
    private val dir = File(context.filesDir, "masters").apply { mkdirs() }
    private var job: Job? = null

    fun newMaster(clip: String, size: Dim, quality: Quality) =
        File(dir, "$clip~${size.width}x${size.height}~${quality.name}.mp4.part")

    fun commit(part: File, keep: Boolean) {
        if (keep) part.renameTo(File(dir, part.name.removeSuffix(".part"))) else part.delete()
    }

    /** Main thread only, like resume(): Transformer is bound to the thread that started it. */
    fun pause() { job?.cancel() }

    fun resume(onError: (String) -> Unit = {}) {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.Main) {
            val masters = dir.listFiles { f -> f.name.endsWith(".mp4") }.orEmpty().sortedBy { it.name }
            for (master in masters) {
                try {
                    process(master)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onError("Couldn't finish a video. It will be retried next time.")
                    return@launch
                }
            }
        }
    }

    private suspend fun process(master: File) {
        val (clip, sizeText, qualityName) = master.nameWithoutExtension.split("~")
        val (w, h) = sizeText.split("x").map(String::toInt)
        val outputs = planOutputs(Dim(w, h), Quality.valueOf(qualityName))
        for ((suffix, size) in listOf("16x9" to outputs.landscape, "9x16" to outputs.portrait)) {
            val done = File(dir, "$clip-$suffix.done")
            if (done.exists()) continue
            check(StatFs(dir.path).availableBytes > master.length() * 2) { "Low storage" }
            val temp = File(context.cacheDir, "$clip-$suffix.mp4")
            try {
                export(master, temp, size)
                withContext(Dispatchers.IO) {
                    gallery.publish(temp, "${clip}_$suffix")
                    done.createNewFile()
                }
            } finally {
                temp.delete()
            }
        }
        scope.coroutineContext.ensureActive()
        master.delete()
        File(dir, "$clip-16x9.done").delete()
        File(dir, "$clip-9x16.done").delete()
    }

    private suspend fun export(from: File, to: File, size: Dim) = suspendCancellableCoroutine<Unit> { cont ->
        val crop = Presentation.createForWidthAndHeight(size.width, size.height, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP)
        val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(from)))
            .setEffects(Effects(emptyList(), listOf(crop)))
            .build()
        val transformer = Transformer.Builder(context)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, result: ExportResult) = cont.resume(Unit)
                override fun onError(composition: Composition, result: ExportResult, e: ExportException) =
                    cont.resumeWithException(e)
            })
            .build()
        transformer.start(item, to.path)
        cont.invokeOnCancellation { transformer.cancel() }
    }
}
