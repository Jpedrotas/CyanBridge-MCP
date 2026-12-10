package com.fersaiyan.cyanbridge.heycyan

/** Bounded reassembly of the vendor 0xBC/0x41 media reply, including its little-endian CRC. */
internal class HotspotAnnouncementFrames {
    private var pending = byteArrayOf()

    fun reset() { pending = byteArrayOf() }

    fun accept(chunk: ByteArray): ByteArray? {
        if (chunk.isEmpty() || chunk.size > 109) return null
        if (chunk[0] == 0xbc.toByte()) {
            reset()
            if (chunk.size < 2 || chunk[1] != 0x41.toByte()) return null
        } else if (pending.isEmpty()) return null
        pending += chunk
        if (pending.size < 6) return null
        val length = littleEndian(2)
        if (length !in 1..103 || pending.size > length + 6) {
            reset()
            return null
        }
        if (pending.size < length + 6) return null
        val payload = pending.copyOfRange(6, pending.size)
        val expected = littleEndian(4)
        reset()
        var crc = 0xffff
        for (byte in payload) {
            crc = crc xor (byte.toInt() and 0xff)
            repeat(8) { crc = (crc ushr 1) xor if (crc and 1 == 1) 0xa001 else 0 }
        }
        return payload.takeIf { crc == expected }
    }

    private fun littleEndian(index: Int): Int =
        (pending[index].toInt() and 0xff) or ((pending[index + 1].toInt() and 0xff) shl 8)
}
