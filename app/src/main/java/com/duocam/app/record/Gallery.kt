package com.duocam.app.record

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File

/** Silent MediaStore writes: no dialogs, toasts or notifications. */
class Gallery(context: Context) {
    private val resolver = context.applicationContext.contentResolver

    class Pending(val uri: Uri, val file: ParcelFileDescriptor)

    fun create(name: String): Pending {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/DuoCam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: error("MediaStore refused the file")
        val fd = resolver.openFileDescriptor(uri, "rw") ?: run {
            resolver.delete(uri, null, null)
            error("Cannot open the new video")
        }
        return Pending(uri, fd)
    }

    fun finish(pending: Pending, keep: Boolean) {
        runCatching { pending.file.close() }
        if (keep) {
            val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            resolver.update(pending.uri, values, null, null)
        } else {
            resolver.delete(pending.uri, null, null)
        }
    }

    fun publish(file: File, name: String) {
        val pending = create(name)
        var ok = false
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(pending.file.dup()).use { out ->
                file.inputStream().use { it.copyTo(out, 1 shl 20) }
            }
            ok = true
        } finally {
            finish(pending, ok)
        }
    }
}
