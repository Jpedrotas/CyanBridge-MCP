package com.fersaiyan.cyanbridge.shared.media

internal object OggOpusMuxer {
    /** Ogg/Opus stream: OpusHead and OpusTags header pages, then audio pages of up to 255 segments. */
    fun buildOggOpusFromPackets(
        packets: List<ByteArray>,
        packetDurationMs: Int,
        serial: Int,
        inputSampleRate: Int = 48_000,
    ): ByteArray {
        var sequence = 0
        var granulePosition = 0L
        val out = ByteBuilder()

        writePage(out, serial, sequence++, 0L, headerType = 0x02, packets = listOf(opusHead(inputSampleRate)))
        writePage(out, serial, sequence++, 0L, headerType = 0x00, packets = listOf(opusTags("CyanBridge")))

        val samplesPerPacket = packetDurationMs * 48_000L / 1000L
        var index = 0
        while (index < packets.size) {
            val pagePackets = ArrayList<ByteArray>()
            var segmentCount = 0
            while (index < packets.size) {
                val packet = packets[index]
                var needed = (packet.size + 254) / 255
                if (packet.size % 255 == 0) needed += 1
                if (segmentCount + needed > 255) break
                pagePackets.add(packet)
                segmentCount += needed
                granulePosition += samplesPerPacket
                index++
            }
            val headerType = if (index >= packets.size) 0x04 else 0x00
            writePage(out, serial, sequence++, granulePosition, headerType, pagePackets)
        }
        return out.toByteArray()
    }

    private fun opusHead(inputSampleRate: Int): ByteArray = ByteBuilder().apply {
        ascii("OpusHead")
        byte(1) // version
        byte(1) // mono
        le16(0) // pre-skip
        le32(inputSampleRate)
        le16(0) // output gain
        byte(0) // channel mapping family
    }.toByteArray()

    private fun opusTags(vendor: String): ByteArray = ByteBuilder().apply {
        val vendorBytes = vendor.encodeToByteArray()
        ascii("OpusTags")
        le32(vendorBytes.size)
        bytes(vendorBytes)
        le32(0)
    }.toByteArray()

    private fun writePage(
        out: ByteBuilder,
        serial: Int,
        sequence: Int,
        granulePosition: Long,
        headerType: Int,
        packets: List<ByteArray>,
    ) {
        val segments = ByteBuilder()
        val payload = ByteBuilder()
        for (packet in packets) {
            var offset = 0
            var remaining = packet.size
            while (remaining > 0) {
                val segment = minOf(255, remaining)
                segments.byte(segment)
                payload.bytes(packet, offset, segment)
                offset += segment
                remaining -= segment
            }
            // A packet ending exactly on a 255 boundary needs a terminating zero lace.
            if (packet.size % 255 == 0) segments.byte(0)
        }
        val segmentTable = segments.toByteArray()
        check(segmentTable.size <= 255) { "Ogg page has too many segments: ${segmentTable.size}" }

        val page = ByteBuilder().apply {
            ascii("OggS")
            byte(0)
            byte(headerType)
            le64(granulePosition)
            le32(serial)
            le32(sequence)
            le32(0) // checksum placeholder
            byte(segmentTable.size)
            bytes(segmentTable)
            bytes(payload.toByteArray())
        }.toByteArray()
        val crc = oggCrc(page)
        page[22] = (crc and 0xFF).toByte()
        page[23] = ((crc shr 8) and 0xFF).toByte()
        page[24] = ((crc shr 16) and 0xFF).toByte()
        page[25] = ((crc shr 24) and 0xFF).toByte()
        out.bytes(page)
    }

    private val crcTable: IntArray = IntArray(256) { i ->
        var r = i shl 24
        repeat(8) { r = if (r and 0x80000000.toInt() != 0) (r shl 1) xor 0x04C11DB7 else r shl 1 }
        r
    }

    /** Ogg's CRC-32: polynomial 0x04C11DB7, not reflected, no final XOR. */
    fun oggCrc(data: ByteArray): Int {
        var crc = 0
        for (b in data) {
            crc = (crc shl 8) xor crcTable[((crc ushr 24) xor (b.toInt() and 0xFF)) and 0xFF]
        }
        return crc
    }

    private class ByteBuilder {
        private var buffer = ByteArray(256)
        private var size = 0

        private fun ensure(extra: Int) {
            if (size + extra <= buffer.size) return
            var capacity = buffer.size * 2
            while (capacity < size + extra) capacity *= 2
            buffer = buffer.copyOf(capacity)
        }

        fun byte(value: Int) {
            ensure(1)
            buffer[size++] = value.toByte()
        }

        fun bytes(value: ByteArray, offset: Int = 0, length: Int = value.size) {
            ensure(length)
            value.copyInto(buffer, size, offset, offset + length)
            size += length
        }

        fun ascii(value: String) = bytes(value.encodeToByteArray())

        fun le16(value: Int) {
            byte(value and 0xFF)
            byte((value shr 8) and 0xFF)
        }

        fun le32(value: Int) {
            le16(value and 0xFFFF)
            le16((value ushr 16) and 0xFFFF)
        }

        fun le64(value: Long) {
            le32((value and 0xFFFFFFFFL).toInt())
            le32((value ushr 32).toInt())
        }

        fun toByteArray(): ByteArray = buffer.copyOf(size)
    }
}
