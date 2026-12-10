package com.fersaiyan.cyanbridge.heycyan

import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.text.SimpleDateFormat
import java.util.Locale
import kotlinx.serialization.json.*

internal enum class DeviceMcpMode { PRIVATE, MANUAL, ASSISTED, PERMANENT }

internal class DeviceMcpCatalogue(private val store: LocalMediaStore) {
    private data class Approved(val file: File, val mime: String, val size: Long, val added: Long, val source: Long, val modified: Long)

    @Volatile var snapshot = PhoneSnapshot(false, null, false, false, 0)
    private var mode = DeviceMcpMode.PRIVATE
    private val approved = mutableMapOf<String, Approved>()

    @Synchronized
    fun setMode(value: DeviceMcpMode) {
        mode = value
        approved.clear()
    }

    @Synchronized
    fun approve(file: File, automatic: Boolean = false): Boolean {
        if (mode == DeviceMcpMode.PRIVATE || (automatic && mode !in setOf(DeviceMcpMode.ASSISTED, DeviceMcpMode.PERMANENT))) return false
        if (!store.owns(file)) return false
        val mime = mediaMime(file) ?: return false
        if (automatic && !mime.startsWith("image/")) return false
        val size = file.length()
        if (size <= 0L) return false
        val modified = file.lastModified()
        val id = fileId(file, modified, size)
        approved[id] = Approved(file, mime, size, System.currentTimeMillis(),
            captureTime(file.name) ?: modified, modified)
        return true
    }

    fun findPreviouslyApproved(ids: Set<String>): List<File> =
        if (ids.isEmpty()) emptyList() else store.entries().filter {
            store.owns(it) && fileId(it, it.lastModified(), it.length()) in ids
        }

    @Synchronized
    fun approvedIds(): Set<String> = approved.keys.toSet()

    @Synchronized
    fun list(limit: Int, kind: String?, before: String?, maxBytes: Int = LOCAL_MEDIA_BYTES): JsonObject {
        val sorted = approved.entries.sortedWith(
            compareByDescending<Map.Entry<String, Approved>> { it.value.source }.thenByDescending { it.key },
        )
        val index = if (before == null) -1 else sorted.indexOfFirst { it.key == before }.also { require(it >= 0) }
        val matches = sorted.drop(index + 1).filter { kind == null || it.value.mime.startsWith("$kind/") }
        return buildJsonObject {
            putJsonArray("items") {
                matches.take(limit).forEach { (id, item) ->
                    add(buildJsonObject {
                        put("id", id)
                        put("mime_type", item.mime)
                        put("size", item.size)
                        put("inline_available", item.size <= maxBytes)
                        put("range_available", !item.mime.startsWith("image/"))
                        if (item.mime == "audio/opus") put("ogg_supported", true)
                        if (item.mime.startsWith("video/")) put("frame_supported", true)
                        put("added_ms", item.added)
                        put("source_ms", item.source)
                    })
                }
            }
            put("next_cursor", if (matches.size > limit) JsonPrimitive(matches[limit - 1].key) else JsonNull)
        }
    }

    fun content(id: String?, maxBytes: Int = LOCAL_MEDIA_BYTES, offset: Long? = null, ogg: Boolean = false, frameMs: Long? = null): JsonObject {
        val selection = synchronized(this) {
            if (id == null) approved.entries.filter { it.value.mime.startsWith("image/") }
                .maxWithOrNull(compareBy<Map.Entry<String, Approved>> { it.value.source }.thenBy { it.key })
                ?.toPair()
            else approved[id]?.let { id to it }
        } ?: error(if (snapshot.localCount == 0) "catalogue_empty" else "media_not_authorized")

        val (key, item) = selection
        check(store.owns(item.file) && item.file.lastModified() == item.modified && item.file.length() == item.size)
        if (ogg || frameMs != null) {
            require(offset == null)
            val bytes = if (ogg) {
                require(item.mime == "audio/opus" && frameMs == null)
                val audio = RecordingAudio.derivative(item.file) ?: error("media_format_unavailable")
                check(audio.isFile && audio.canonicalFile == audio.absoluteFile)
                if (audio.length() > maxBytes) error("media_too_large")
                audio.readBytes()
            } else {
                require(item.mime.startsWith("video/"))
                extractVideoFrame(item.file, checkNotNull(frameMs))
            }
            if (bytes.size > maxBytes) error("media_too_large")
            check(store.owns(item.file) && item.file.lastModified() == item.modified && item.file.length() == item.size)
            synchronized(this) { check(approved[key] == item) }
            return buildJsonObject {
                put("type", if (ogg) "audio" else "image")
                put("mimeType", if (ogg) "audio/ogg" else "image/jpeg")
                put("data", Base64.getEncoder().encodeToString(bytes))
            }
        }
        val start = offset ?: 0L
        if (offset == null && item.size > maxBytes) error("media_too_large")
        require(offset == null || (!item.mime.startsWith("image/") && start in 0 until item.size))
        val length = (item.size - start).coerceAtMost(if (offset == null) maxBytes.toLong() else minOf(maxBytes, RANGE_MEDIA_BYTES).toLong()).toInt()
        val data = java.io.RandomAccessFile(item.file, "r").use { input ->
            check(input.length() == item.size)
            input.seek(start)
            val bytes = ByteArray(length)
            input.readFully(bytes)
            Base64.getEncoder().encodeToString(bytes)
        }
        check(store.owns(item.file) && item.file.lastModified() == item.modified && item.file.length() == item.size)
        synchronized(this) { check(approved[key] == item) }
        return buildJsonObject {
            if (item.mime in INLINE_IMAGES) {
                put("type", "image")
                put("mimeType", item.mime)
                put("data", data)
            } else {
                put("type", "resource")
                putJsonObject("resource") {
                    val range = if (offset == null) "" else "?offset=$start&length=$length"
                    put("uri", "cyanbridge://media/$key$range")
                    put("mimeType", item.mime)
                    put("blob", data)
                }
                if (offset != null) putJsonObject("_meta") {
                    put("offset", start)
                    put("length", length)
                    put("total_size", item.size)
                    put("next_offset", (start + length).takeIf { it < item.size }?.let(::JsonPrimitive) ?: JsonNull)
                }
            }
        }
    }

    companion object {
        const val LOCAL_MEDIA_BYTES = 16 * 1024 * 1024
        const val RANGE_MEDIA_BYTES = 4 * 1024 * 1024
        fun fileId(file: File, source: Long, size: Long): String = MessageDigest.getInstance("SHA-256")
            .digest("${file.path}\u0000$source\u0000$size".toByteArray())
            .joinToString("") { "%02x".format(it) }

        private val INLINE_IMAGES = setOf("image/jpeg", "image/png", "image/webp", "image/gif")

        // HeyCyan filenames use yyyyMMddHHmmss with optional fractional milliseconds.
        private fun captureTime(name: String): Long? {
            val digits = name.takeWhile { it in '0'..'9' }
            if (digits.length < 14) return null
            return runCatching {
                val format = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply { isLenient = false }
                val time = format.parse(digits.take(14))?.time ?: return null
                if (time < 1_577_836_800_000L || time > System.currentTimeMillis() + 86_400_000L) return null
                time + (digits.drop(14).take(3).padEnd(3, '0').toIntOrNull() ?: 0)
            }.getOrNull()
        }

        fun mediaMime(file: File): String? = when (file.extension.lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "heic" -> "image/heic"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "opus" -> "audio/opus"
            "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            "mp3" -> "audio/mpeg"
            "aac" -> "audio/aac"
            "m4a" -> "audio/mp4"
            else -> null
        }
    }
}
