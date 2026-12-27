package com.rustrec

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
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

data class Mp4ValidationResult(
    val ok: Boolean,
    val detail: String,
    val durationMs: Long = 0L
)

object VideoRepository {

    fun validateLocalMp4(file: File): Mp4ValidationResult {
        if (!file.exists()) return Mp4ValidationResult(false, "temp file missing")
        val len = file.length()
        if (len < 1024L) return Mp4ValidationResult(false, "file too small (${len}B)")

        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var videoTrack = -1
            var videoFmt: MediaFormat? = null
            var hasAudioTrack = false
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/") && videoTrack < 0) {
                    videoTrack = i
                    videoFmt = fmt
                } else if (mime.startsWith("audio/")) {
                    hasAudioTrack = true
                }
            }
            if (videoTrack < 0 || videoFmt == null) {
                return Mp4ValidationResult(false, "no video track in MP4")
            }

            extractor.selectTrack(videoTrack)
            val sampleSize = extractor.sampleSize
            val probeCap = if (sampleSize > 0L) {
                sampleSize.coerceIn(65536L, 4L * 1024L * 1024L).toInt()
            } else {
                2 * 1024 * 1024
            }
            val probe = ByteBuffer.allocate(probeCap)
            val firstSampleBytes = extractor.readSampleData(probe, 0)
            if (firstSampleBytes <= 0) {
                return Mp4ValidationResult(false, "MP4 has 0 readable samples")
            }

            val w = if (videoFmt.containsKey(MediaFormat.KEY_WIDTH)) videoFmt.getInteger(MediaFormat.KEY_WIDTH) else 0
            val h = if (videoFmt.containsKey(MediaFormat.KEY_HEIGHT)) videoFmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
            val durUs = if (videoFmt.containsKey(MediaFormat.KEY_DURATION)) videoFmt.getLong(MediaFormat.KEY_DURATION) else 0L
            val durMs = (durUs / 1000L).coerceAtLeast(0L)
            if (!videoFmt.containsKey("csd-0")) {
                return Mp4ValidationResult(false, "MP4 missing codec config (csd-0)")
            }

            val audioTag = if (hasAudioTrack) "+AAC" else "Video-only"
            Mp4ValidationResult(
                ok = true,
                detail = "${w}x${h} $audioTag, ${formatSize(len)}, ${String.format(Locale.US, "%.1fs", durMs / 1000.0)}",
                durationMs = durMs
            )
        } catch (t: Throwable) {
            Mp4ValidationResult(false, "MP4 corrupt (${t.javaClass.simpleName}: ${t.message})")
        } finally {
            try {
                extractor.release()
            } catch (_: Throwable) {
            }
        }
    }

    fun publishLocalMp4ToGallery(ctx: Context, localFile: File, displayName: String, durationMs: Long): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/RustRec")
                put(MediaStore.Video.Media.SIZE, localFile.length())
                if (durationMs > 0L) {
                    put(MediaStore.Video.Media.DURATION, durationMs)
                }
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null
            try {
                val out = ctx.contentResolver.openOutputStream(uri, "w") ?: run {
                    ctx.contentResolver.delete(uri, null, null)
                    return null
                }
                FileInputStream(localFile).use { ins ->
                    out.use { outs ->
                        ins.copyTo(outs, 65536)
                        outs.flush()
                    }
                }
                val doneValues = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                ctx.contentResolver.update(uri, doneValues, null, null)
                uri
            } catch (_: Throwable) {
                try {
                    ctx.contentResolver.delete(uri, null, null)
                } catch (_: Throwable) {
                }
                null
            }
        } else {
            val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "RustRec")
            dir.mkdirs()
            val dest = File(dir, displayName)
            try {
                localFile.copyTo(dest, overwrite = true)
                Uri.fromFile(dest)
            } catch (_: Throwable) {
                null
            }
        }
    }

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
