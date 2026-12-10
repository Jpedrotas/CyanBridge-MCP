package com.fersaiyan.cyanbridge.heycyan

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordingAudioTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun storesOggBesideTheOriginalAndKeepsTheMeasuredDuration() {
        val root = temp.newFolder()
        val parent = File(root, "glasses/recording").apply { mkdirs() }
        val original = File(parent, "test.opus")
        val raw = ByteArray(34_880).apply {
            for (offset in indices step 40) this[offset] = 0x48
        }
        original.writeBytes(raw)

        val derivative = checkNotNull(RecordingAudio.derivative(original))
        val ogg = derivative.readBytes()
        assertArrayEquals(raw, original.readBytes())
        assertEquals(listOf(original), LocalMediaStore(root).entries())
        val header = ByteBuffer.wrap(ogg).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(16_000, header.getInt(40))
        var pos = 0
        var last = 0
        while (pos < ogg.size) {
            assertEquals("OggS", ogg.copyOfRange(pos, pos + 4).decodeToString())
            val segments = ogg[pos + 26].toInt() and 255
            last = pos
            pos += 27 + segments + (0 until segments).sumOf { ogg[last + 27 + it].toInt() and 255 }
        }
        assertEquals(837_120L, header.getLong(last + 6))
        assertEquals(ogg.size, pos)
        assertNull(RecordingAudio.normalize(ByteArray(80)))

        val catalogue = DeviceMcpCatalogue(LocalMediaStore(root))
        val id = DeviceMcpCatalogue.fileId(original, original.lastModified(), original.length())
        assertThrows(IllegalStateException::class.java) { catalogue.content(id, ogg = true) }
        catalogue.setMode(DeviceMcpMode.MANUAL)
        assertTrue(catalogue.approve(original))
        val content = catalogue.content(id, ogg = true)
        assertEquals("audio", content.getValue("type").jsonPrimitive.content)
        assertArrayEquals(ogg, Base64.getDecoder().decode(content.getValue("data").jsonPrimitive.content))
    }
}
