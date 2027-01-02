package dev.weixiao.wxfilemanager.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Mp4TailMoovStagerTest {

    @Test
    fun stagesHeadAndTailMoovIntoParseableMp4() {
        val ftyp = box("ftyp", 28)
        val mdat = box("mdat", 5000)
        val head = concat(ftyp, mdat.copyOf(1024 - ftyp.size))

        val moov = box("moov", 100)
        val tailStart = 4900L
        val tail = ByteArray(228) { 0xAB.toByte() }
        moov.copyInto(tail, 128)
        val fileSize = 5128L

        val plan = Mp4TailMoovStager.createStagedPlan(head, tail, tailStart, fileSize)
        assertNotNull(plan)
        plan!!
        assertEquals(28, plan.mdatOffset)
        assertFalse(plan.mdatSizeField64)
        assertEquals(996L, plan.newMdatSize)
        assertEquals(128, plan.moovStartInTail)
        assertEquals(100, plan.moovSize)

        val patched = Mp4TailMoovStager.patchHead(head, plan)
        assertEquals(996L, readUInt32(patched, 28))
        assertEquals("mdat", String(patched, 32, 4, Charsets.ISO_8859_1))
        assertTrue(patched.copyOfRange(0, 28).contentEquals(ftyp))

        val output = File.createTempFile("staged_mp4_", ".mp4")
        try {
            Mp4TailMoovStager.writeStagedFile(output, head, tail, plan)
            val bytes = output.readBytes()
            assertEquals(1124, bytes.size)
            assertTopLevelAtom(bytes, 0, 28, "ftyp")
            assertTopLevelAtom(bytes, 28, 996, "mdat")
            assertTopLevelAtom(bytes, 1024, 100, "moov")
        } finally {
            output.delete()
        }
    }

    @Test
    fun patchesExtended64BitMdatSize() {
        val ftyp = box("ftyp", 28)
        val mdatHeader = ByteArray(16)
        writeUInt32(mdatHeader, 0, 1L)
        "mdat".toByteArray(Charsets.ISO_8859_1).copyInto(mdatHeader, 4)
        writeUInt64(mdatHeader, 8, 5_000_000_000L)
        val head = concat(ftyp, mdatHeader, ByteArray(1024 - 28 - 16))

        val fileSize = 5_000_000_148L
        val tailStart = fileSize - 512
        val tail = ByteArray(512)
        box("moov", 120).copyInto(tail, 392)

        assertTrue(Mp4TailMoovStager.containsCompleteMoovInHead(box("moov", 100)))
        assertFalse(Mp4TailMoovStager.containsCompleteMoovInHead(head))

        val plan = Mp4TailMoovStager.createStagedPlan(head, tail, tailStart, fileSize)
        assertNotNull(plan)
        plan!!
        assertTrue(plan.mdatSizeField64)
        assertEquals(28, plan.mdatOffset)
        assertEquals(996L, plan.newMdatSize)
        assertEquals(392, plan.moovStartInTail)
        assertEquals(120, plan.moovSize)

        val patched = Mp4TailMoovStager.patchHead(head, plan)
        assertEquals(1L, readUInt32(patched, 28))
        assertEquals(996L, readUInt64(patched, 36))
    }

    @Test
    fun allowsTrailingAtomsAfterMoovInTail() {
        val ftyp = box("ftyp", 28)
        val head = concat(ftyp, box("mdat", 5000).copyOf(1024 - 28))

        val fileSize = 4096L
        val tailStart = 3800L
        val tail = ByteArray(296)
        box("moov", 120).copyInto(tail, 100)
        box("free", 76).copyInto(tail, 220)

        val plan = Mp4TailMoovStager.createStagedPlan(head, tail, tailStart, fileSize)
        assertNotNull(plan)
        assertEquals(120, plan!!.moovSize)
        assertEquals(100, plan.moovStartInTail)
    }

    @Test
    fun rejectsFalseMoovInsideTailPayload() {
        val ftyp = box("ftyp", 28)
        val head = concat(ftyp, box("mdat", 5000).copyOf(1024 - 28))
        val tail = ByteArray(1024) { 0x11.toByte() }
        writeUInt32(tail, 96, 50L)
        "moov".toByteArray(Charsets.ISO_8859_1).copyInto(tail, 100)

        assertNull(Mp4TailMoovStager.findMoovInTail(tail, 3072L, 4096L))
        assertNull(Mp4TailMoovStager.createStagedPlan(head, tail, 3072L, 4096L))
    }

    @Test
    fun rejectsHeadWithoutTruncatedMdat() {
        val ftyp = box("ftyp", 28)
        val head = concat(ftyp, box("moov", 200))
        val tail = ByteArray(256)
        box("moov", 120).copyInto(tail, 136)

        assertTrue(Mp4TailMoovStager.containsCompleteMoovInHead(head))
        assertNull(Mp4TailMoovStager.createStagedPlan(head, tail, 3000L, 3256L))
    }

    private fun assertTopLevelAtom(bytes: ByteArray, offset: Int, size: Int, type: String) {
        assertEquals(size.toLong(), readUInt32(bytes, offset))
        assertEquals(type, String(bytes, offset + 4, 4, Charsets.ISO_8859_1))
    }

    private fun box(type: String, size: Int): ByteArray {
        require(size >= 8)
        val bytes = ByteArray(size)
        writeUInt32(bytes, 0, size.toLong())
        type.toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 4)
        return bytes
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val result = ByteArray(parts.sumOf { it.size })
        var offset = 0
        for (part in parts) {
            part.copyInto(result, offset)
            offset += part.size
        }
        return result
    }

    private fun readUInt32(bytes: ByteArray, offset: Int): Long {
        return ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)
    }

    private fun readUInt64(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 0 until 8) {
            value = (value shl 8) or (bytes[offset + index].toLong() and 0xFF)
        }
        return value
    }

    private fun writeUInt32(bytes: ByteArray, offset: Int, value: Long) {
        bytes[offset] = (value ushr 24).toByte()
        bytes[offset + 1] = (value ushr 16).toByte()
        bytes[offset + 2] = (value ushr 8).toByte()
        bytes[offset + 3] = value.toByte()
    }

    private fun writeUInt64(bytes: ByteArray, offset: Int, value: Long) {
        for (index in 0 until 8) {
            bytes[offset + index] = (value ushr (56 - index * 8)).toByte()
        }
    }
}
