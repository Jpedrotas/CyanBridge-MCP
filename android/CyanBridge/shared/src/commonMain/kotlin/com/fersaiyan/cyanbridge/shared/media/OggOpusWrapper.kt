package com.fersaiyan.cyanbridge.shared.media

import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlin.random.Random

/**
 * Wraps the glasses' raw Opus recordings into an Ogg/Opus container so standard
 * players can open them. The glasses often store bare Opus packets (commonly fixed
 * 40-byte packets); the official app decodes the unknown layouts with jl_opus.
 */
object OggOpusWrapper {
    private const val PACKET_DURATION_MS = 40

    /** Returns the wrapped bytes, or the input unchanged when the layout is unknown. */
    fun wrapIfNeeded(raw: ByteArray): ByteArray = wrapOpusIfNeeded(raw).first

    /** Same as [wrapIfNeeded], plus a short note describing what was done (for logs). */
    fun wrapOpusIfNeeded(raw: ByteArray): Pair<ByteArray, String> {
        if (raw.size >= 4 && raw[0] == 'O'.code.toByte() && raw[1] == 'g'.code.toByte() &&
            raw[2] == 'g'.code.toByte() && raw[3] == 'S'.code.toByte()
        ) {
            return raw to "ogg-already"
        }
        val packets = parseLengthPrefixedPackets(raw, littleEndian = true)
            ?: parseLengthPrefixedPackets(raw, littleEndian = false)
            ?: parseLengthPrefixed1B(raw)
            ?: guessFixedSizePackets(raw)
        if (packets.isNullOrEmpty()) return raw to "raw-unwrapped"
        return try {
            buildOggOpusFromPackets(packets, PACKET_DURATION_MS) to "wrapped packets=${packets.size}"
        } catch (e: Exception) {
            PlatformLogger.w("DataDownload", "Failed to wrap opus into ogg: ${e.message}")
            raw to "raw-unwrapped"
        }
    }

    /** Repeated `[u16 len][len bytes]`; needs at least three packets to avoid misdetection. */
    fun parseLengthPrefixedPackets(raw: ByteArray, littleEndian: Boolean): List<ByteArray>? {
        var i = 0
        val out = ArrayList<ByteArray>()
        while (i + 2 <= raw.size) {
            val b0 = raw[i].toInt() and 0xFF
            val b1 = raw[i + 1].toInt() and 0xFF
            val len = if (littleEndian) (b0 or (b1 shl 8)) else ((b0 shl 8) or b1)
            i += 2
            if (len <= 0 || len > 2000 || i + len > raw.size) return null
            out.add(raw.copyOfRange(i, i + len))
            i += len
        }
        if (i != raw.size) return null
        return if (out.size >= 3) out else null
    }

    private fun parseLengthPrefixed1B(raw: ByteArray): List<ByteArray>? {
        var i = 0
        val out = ArrayList<ByteArray>()
        while (i + 1 <= raw.size) {
            val len = raw[i].toInt() and 0xFF
            i += 1
            if (len <= 0 || i + len > raw.size) return null
            out.add(raw.copyOfRange(i, i + len))
            i += len
        }
        if (i != raw.size) return null
        return if (out.size >= 3) out else null
    }

    private fun guessFixedSizePackets(raw: ByteArray): List<ByteArray>? {
        if (raw.isEmpty()) return null
        // 40 bytes matches the official app's packetSize.
        for (size in intArrayOf(40, 60, 80, 100, 120, 160, 200, 240, 320)) {
            if (raw.size % size != 0) continue
            val count = raw.size / size
            if (count < 5) continue
            return List(count) { index -> raw.copyOfRange(index * size, (index + 1) * size) }
        }
        return null
    }

    fun buildOggOpusFromPackets(
        packets: List<ByteArray>,
        packetDurationMs: Int,
        serial: Int = Random.nextInt(),
    ): ByteArray = OggOpusMuxer.buildOggOpusFromPackets(packets, packetDurationMs, serial)

    fun oggCrc(data: ByteArray): Int = OggOpusMuxer.oggCrc(data)
}
