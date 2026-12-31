package com.percontext.app.data.file

import android.content.ContentResolver
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.core.net.toUri
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.OutputStream

interface AudioFileStore {
    fun createPendingRecording(recordId: String): PendingAudioRecording

    fun publishOwnedRecording(recordId: String, audioLocation: String): Boolean

    fun openOwnedRecording(recordId: String, audioLocation: String): FileInputStream?

    fun deleteOwnedFile(audioLocation: String): Boolean

    fun sizeOfOwnedFile(audioLocation: String): Long?

}

interface PendingAudioRecording {
    val recordId: String
    val audioLocation: String
    val fileDescriptor: FileDescriptor

    fun publish()

    fun discard()
}

fun createAudioFileStore(context: Context): AudioFileStore =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        MediaStoreAudioFileStore(context.contentResolver)
    } else {
        @Suppress("DEPRECATION")
        FileAudioFileStore(
            File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                RECORDINGS_RELATIVE_DIRECTORY.substringAfter('/'),
            ),
        )
    }

internal fun ContentResolver.openRecordingCopy(destination: String, source: FileInputStream): OutputStream? {
    val uri = destination.toUri()
    if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrEmpty()) return null
    val original = Os.fstat(source.fd)
    val descriptor = openFileDescriptor(uri, "wa") ?: return null
    try {
        val target = Os.fstat(descriptor.fileDescriptor)
        if ((original.st_dev == target.st_dev && original.st_ino == target.st_ino) || target.st_size > 0L) {
            descriptor.close()
            return null
        }
        return ParcelFileDescriptor.AutoCloseOutputStream(descriptor)
    } catch (error: Throwable) {
        descriptor.close()
        throw error
    }
}

internal fun requireSafeRecordId(recordId: String) {
    require(recordId.matches(SAFE_RECORD_ID)) { "Record ID contains unsupported characters" }
}

internal const val RECORDINGS_RELATIVE_DIRECTORY = "Download/PerContext/Recordings"
internal const val M4A_MIME_TYPE = "audio/mp4"
internal const val URI_SCHEME_SEPARATOR = "://"
internal const val RECORD_ID_PREFIX = "record_"
internal val SAFE_RECORD_ID = Regex("[A-Za-z0-9_-]+")
