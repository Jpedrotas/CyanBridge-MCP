package com.fersaiyan.cyanbridge.heycyan

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import java.io.ByteArrayOutputStream
import java.io.File

internal fun extractVideoFrame(file: File, timeMs: Long): ByteArray = MediaMetadataRetriever().use { retriever ->
    retriever.setDataSource(file.path)
    val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
    require(duration != null && timeMs in 0 until duration)
    val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: error("bad_video")
    val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: error("bad_video")
    require(width > 0 && height > 0)
    val scale = minOf(1.0, 960.0 / maxOf(width, height))
    val image = retriever.getScaledFrameAtTime(timeMs * 1_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
        (width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1)) ?: error("frame_unavailable")
    try {
        ByteArrayOutputStream().use { output ->
            check(image.compress(Bitmap.CompressFormat.JPEG, 85, output))
            output.toByteArray()
        }
    } finally {
        image.recycle()
    }
}
