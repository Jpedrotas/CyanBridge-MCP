package com.fersaiyan.cyanbridge.heycyan

import com.fersaiyan.cyanbridge.shared.media.OggOpusMuxer
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The measured HeyCyan format is mono, 40 bytes per packet and 20 ms per packet. */
internal object RecordingAudio {
    private const val PACKET_BYTES = 40
    private const val MAX_RAW_BYTES = 6 * 1024 * 1024

    fun normalize(raw: ByteArray): ByteArray? {
        if (raw.size < PACKET_BYTES || raw.size % PACKET_BYTES != 0) return null
        if (raw.take(4).toByteArray().decodeToString() == "OggS") return null
        val packets = List(raw.size / PACKET_BYTES) { index ->
            raw.copyOfRange(index * PACKET_BYTES, (index + 1) * PACKET_BYTES)
        }
        if (!packets.all(::isMono20ms)) return null
        return OggOpusMuxer.buildOggOpusFromPackets(packets, 20, serial = 1, inputSampleRate = 16_000)
    }

    private fun isMono20ms(packet: ByteArray): Boolean {
        val toc = packet[0].toInt() and 0xff
        if (toc and 4 != 0) return false
        val config = toc ushr 3
        val samples = when (config) {
            in 0..11 -> intArrayOf(480, 960, 1920, 2880)[config and 3]
            in 12..15 -> if (config and 1 == 0) 480 else 960
            else -> 120 shl (config and 3)
        }
        val frames = when (toc and 3) {
            0 -> 1
            1, 2 -> 2
            else -> packet[1].toInt() and 63
        }
        return samples * frames == 960
    }

    fun derivative(original: File): File? {
        if (!original.extension.equals("opus", ignoreCase = true) || original.length() !in 1..MAX_RAW_BYTES.toLong()) return null
        val result = File(original.parentFile, ".recording-v1.ogg")
        if (result.isFile && result.lastModified() >= original.lastModified()) return result
        val wrapped = original.inputStream().use { normalize(it.readNBytes(MAX_RAW_BYTES + 1).takeIf { data ->
            data.size <= MAX_RAW_BYTES
        } ?: return null) } ?: return null
        val tmp = File.createTempFile(".recording-", ".tmp", original.parentFile)
        try {
            tmp.writeBytes(wrapped)
            Files.move(tmp.toPath(), result.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return result
        } finally {
            tmp.delete()
        }
    }
}
