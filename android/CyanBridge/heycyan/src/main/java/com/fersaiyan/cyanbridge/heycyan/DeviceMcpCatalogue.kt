package com.fersaiyan.cyanbridge.heycyan

import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.*

internal enum class DeviceMcpMode { PRIVATE, MANUAL, ASSISTED }

internal class DeviceMcpCatalogue(private val store: LocalMediaStore) {
    private data class Approved(val file: File, val mime: String, val size: Long, val added: Long, val source: Long)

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
        if (mode == DeviceMcpMode.PRIVATE || (automatic && mode != DeviceMcpMode.ASSISTED)) return false
        if (!store.owns(file)) return false
        val mime = mediaMime(file) ?: return false
        if (automatic && !mime.startsWith("image/")) return false
        val size = file.length()
        val limit = if (mime.startsWith("image/")) 5L * 1024 * 1024 else 16L * 1024 * 1024
        if (size !in 1..limit) return false
        val source = file.lastModified()
        val id = MessageDigest.getInstance("SHA-256")
            .digest("${file.path}\u0000$source\u0000$size".toByteArray())
            .joinToString("") { "%02x".format(it) }
        approved[id] = Approved(file, mime, size, System.currentTimeMillis(), source)
        return true
    }

    @Synchronized
    fun list(limit: Int, kind: String?, before: String?): JsonObject {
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
                        put("added_ms", item.added)
                        put("source_ms", item.source)
                    })
                }
            }
            put("next_cursor", if (matches.size > limit) JsonPrimitive(matches[limit - 1].key) else JsonNull)
        }
    }

    fun content(id: String?, maxBytes: Int = Int.MAX_VALUE): JsonObject {
        val selection = synchronized(this) {
            if (id == null) approved.entries.filter { it.value.mime.startsWith("image/") }
                .maxWithOrNull(compareBy<Map.Entry<String, Approved>> { it.value.source }.thenBy { it.key })
                ?.toPair()
            else approved[id]?.let { id to it }
        } ?: error("No matching item in the shared catalogue")
        val (key, item) = selection
        require(item.size <= maxBytes)
        check(store.owns(item.file) && item.file.lastModified() == item.source && item.file.length() == item.size)
        val data = item.file.inputStream().use { input ->
            val bytes = ByteArray(item.size.toInt())
            java.io.DataInputStream(input).readFully(bytes)
            check(input.read() == -1)
            Base64.getEncoder().encodeToString(bytes)
        }
        synchronized(this) { check(approved[key] == item) }
        return buildJsonObject {
            if (item.mime in INLINE_IMAGES) {
                put("type", "image")
                put("mimeType", item.mime)
                put("data", data)
            } else {
                put("type", "resource")
                putJsonObject("resource") {
                    put("uri", "cyanbridge://media/$key")
                    put("mimeType", item.mime)
                    put("blob", data)
                }
            }
        }
    }

    companion object {
        private val INLINE_IMAGES = setOf("image/jpeg", "image/png", "image/webp", "image/gif")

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
