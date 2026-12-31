package app.panorama13mp

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream

/** Galeriye (MediaStore) izin gerektirmeden kayıt. */
object Gallery {
    const val FOLDER = "Pictures/Panorama 13MP"

    fun write(
        context: Context, name: String, mime: String, folder: String, takenAt: Long,
        block: (ParcelFileDescriptor) -> Unit,
    ): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, folder)
            put(MediaStore.Images.Media.DATE_TAKEN, takenAt)
            put(MediaStore.Images.Media.IS_PENDING, 1) // yazma bitene kadar galeride görünmez
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: throw StitchException(StitchException.STORAGE, "MediaStore insert")
        try {
            checkNotNull(resolver.openFileDescriptor(uri, "rw")).use(block)
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
        return uri
    }

    fun copyFrames(context: Context, frames: List<File>, stamp: String, takenAt: Long) {
        frames.forEachIndexed { i, file ->
            write(context, "KARE_${stamp}_%02d.jpg".format(i + 1), "image/jpeg", "$FOLDER/Kareler $stamp", takenAt) { pfd ->
                file.inputStream().use { input -> FileOutputStream(pfd.fileDescriptor).use { input.copyTo(it, 1 shl 18) } }
            }
        }
    }

    fun size(context: Context, uri: Uri): Long =
        runCatching { context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } }.getOrNull() ?: 0
}
