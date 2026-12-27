package com.rustrec

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RecordedVideo(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val dateAddedSec: Long,
    val isFileUri: Boolean
)

object VideoRepository {

    fun listVideos(ctx: Context): List<RecordedVideo> {
        val results = mutableListOf<RecordedVideo>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.DATE_ADDED
            )
            val selection = "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ? AND ${MediaStore.Video.Media.IS_PENDING} = 0"
            val selectionArgs = arrayOf("RustRec_%")
            val sortOrder = "${MediaStore.Video.Media.DATE_ADDED} DESC"

            try {
                ctx.contentResolver.query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    sortOrder
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                    val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                    val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)

                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol) ?: "RustRec.mp4"
                        val size = cursor.getLong(sizeCol)
                        val dur = cursor.getLong(durCol)
                        val date = cursor.getLong(dateCol)
                        if (size <= 0L) continue
                        val uri = ContentUris.withAppendedId(
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                            id
                        )
                        results.add(
                            RecordedVideo(
                                uri = uri,
                                name = name,
                                sizeBytes = size,
                                durationMs = dur,
                                dateAddedSec = date,
                                isFileUri = false
                            )
                        )
                    }
                }
            } catch (_: Throwable) {
            }
        } else {
            val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "RustRec")
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".mp4") && f.length() > 0L }
                ?.sortedByDescending { it.lastModified() }
                ?: emptyList()
            for (f in files) {
                results.add(
                    RecordedVideo(
                        uri = Uri.fromFile(f),
                        name = f.name,
                        sizeBytes = f.length(),
                        durationMs = 0L,
                        dateAddedSec = f.lastModified() / 1000L,
                        isFileUri = true
                    )
                )
            }
        }

        return results
    }

    fun deleteVideo(ctx: Context, video: RecordedVideo): Boolean {
        return try {
            if (video.isFileUri) {
                val path = video.uri.path ?: return false
                File(path).delete()
            } else {
                ctx.contentResolver.delete(video.uri, null, null) > 0
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun copyVideoToUri(ctx: Context, source: Uri, dest: Uri): Boolean {
        return try {
            val input = ctx.contentResolver.openInputStream(source) ?: return false
            val output = ctx.contentResolver.openOutputStream(dest, "w") ?: run {
                input.close()
                return false
            }
            input.use { ins ->
                output.use { outs ->
                    ins.copyTo(outs, 65536)
                    outs.flush()
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) {
            String.format(Locale.US, "%.1f MB", mb)
        } else {
            String.format(Locale.US, "%d KB", (bytes / 1024L).coerceAtLeast(1L))
        }
    }

    fun formatDuration(ms: Long): String {
        if (ms <= 0L) return ""
        val totalSec = ms / 1000L
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d", min, sec)
    }

    fun formatDate(sec: Long): String {
        if (sec <= 0L) return ""
        return SimpleDateFormat("MMM dd, HH:mm", Locale.US).format(Date(sec * 1000L))
    }
}
