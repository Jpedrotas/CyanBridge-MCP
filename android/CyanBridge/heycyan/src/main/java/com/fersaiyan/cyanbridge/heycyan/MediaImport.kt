package com.fersaiyan.cyanbridge.heycyan

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class MediaKind { PHOTO, VIDEO, AUDIO }

internal data class RemoteMedia private constructor(val path: String, val name: String, val kind: MediaKind) {
    companion object {
        private val segment = Regex("[A-Za-z0-9._ -]{1,160}")

        fun parse(path: String, prefix: String): RemoteMedia? {
            val relative = path.removePrefix(prefix)
            if (relative == path || relative.length > 512) return null
            val parts = relative.split('/')
            if (parts.any { !segment.matches(it) || it == "." || it == ".." }) return null
            val name = parts.last()
            val kind = when (name.substringAfterLast('.', "").lowercase()) {
                "jpg", "jpeg", "png", "heic" -> MediaKind.PHOTO
                "mp4", "mov", "m4v" -> MediaKind.VIDEO
                "opus", "ogg", "wav", "mp3", "aac", "m4a" -> MediaKind.AUDIO
                else -> return null
            }
            return RemoteMedia(path, name, kind)
        }
    }
}

internal interface GlassesMediaSource {
    fun list(): List<RemoteMedia>
    fun open(item: RemoteMedia): MediaDownload
}

internal class MediaDownload(
    val bytes: InputStream,
    val length: Long,
    private val release: () -> Unit = {},
) : AutoCloseable {
    override fun close() {
        try {
            bytes.close()
        } finally {
            release()
        }
    }
}

/** App-private catalogue. A committed file is visible only after a same-directory atomic rename. */
internal class LocalMediaStore(private val directory: File) {
    fun entries(): List<File> = directory.listFiles().orEmpty().filter(File::isDirectory)
        .flatMap { device -> device.listFiles().orEmpty().filter(File::isDirectory) }
        .flatMap { item -> item.listFiles().orEmpty().filter { it.isFile && !it.name.startsWith('.') } }
        .sortedByDescending(File::lastModified)

    fun owns(file: File): Boolean {
        val root = directory.absoluteFile.toPath().normalize()
        val path = file.absoluteFile.toPath().normalize()
        if (!path.startsWith(root) || root.relativize(path).nameCount != 3 || file.name.startsWith('.')) return false
        val expected = directory.canonicalFile.toPath().resolve(root.relativize(path))
        return file.isFile && file.canonicalFile.toPath() == expected
    }

    fun target(device: String, item: RemoteMedia): File =
        File(File(File(directory, digest(device)), digest(item.path)), item.name)

    suspend fun reconcile(
        device: String,
        source: GlassesMediaSource,
        onListed: suspend (List<RemoteMedia>) -> Unit = {},
        onCommitted: suspend (File) -> Unit = {},
        include: (RemoteMedia) -> Boolean = { true },
        progress: suspend (String, Long, Long) -> Unit = { _, _, _ -> },
    ): Int {
        val scope = currentCoroutineContext()
        val remote = source.list().distinctBy(RemoteMedia::path)
            .sortedWith(compareBy<RemoteMedia> { it.kind }.thenByDescending { it.name })
        onListed(remote)
        var imported = 0
        for (item in remote.filter(include)) {
            scope.ensureActive()
            val target = target(device, item)
            val itemDirectory = checkNotNull(target.parentFile)
            if (target.isFile) continue
            if (!itemDirectory.mkdirs() && !itemDirectory.isDirectory) throw IOException("storage")
            val partial = File(itemDirectory, ".partial")
            try {
                source.open(item).use { download ->
                    if (download.length != -1L && download.length !in 1..MAX_FILE_BYTES) throw IOException("size")
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var received = 0L
                        progress(item.name, received, download.length)
                        while (true) {
                            scope.ensureActive()
                            val size = download.bytes.read(buffer)
                            if (size < 0) break
                            received += size
                            if (received > MAX_FILE_BYTES || (download.length >= 0 && received > download.length)) {
                                throw IOException("size")
                            }
                            output.write(buffer, 0, size)
                            progress(item.name, received, download.length)
                        }
                        if (received == 0L || (download.length >= 0 && received != download.length)) {
                            throw IOException("incomplete")
                        }
                        output.fd.sync()
                    }
                }
                scope.ensureActive()
                if (!partial.renameTo(target)) throw IOException("commit")
                imported++
                onCommitted(target)
            } finally {
                partial.delete()
            }
        }
        return imported
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        private const val MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024
    }
}
