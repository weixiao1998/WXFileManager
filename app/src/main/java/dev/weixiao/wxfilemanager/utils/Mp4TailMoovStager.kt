package dev.weixiao.wxfilemanager.utils

import java.io.File
import java.io.FileOutputStream

/**
 * Builds a truncated but structurally valid MP4 for SMB files whose `moov` atom sits
 * at the end of a huge `mdat`. Only the head prefix and the tail metadata are staged;
 * `mdat` is shortened so FFmpeg parses the appended `moov` without downloading the
 * whole file. Chunk offsets that point into the copied prefix stay valid.
 */
object Mp4TailMoovStager {
    const val TAIL_PROBE_BYTES = 16L * 1024L * 1024L

    private const val MIN_ATOM_HEADER = 8
    private const val EXTENDED_ATOM_HEADER = 16
    private const val MAX_CHAIN_ATOMS = 64
    private const val FOURCC_MOOV = "moov"
    private const val FOURCC_MDAT = "mdat"

    data class AtomRange(
        val type: String,
        val offset: Long,
        val headerSize: Int,
        val totalSize: Long
    ) {
        val endOffset: Long get() = offset + totalSize
        val sizeField64: Boolean get() = headerSize == EXTENDED_ATOM_HEADER
    }

    data class StagedPlan(
        val mdatOffset: Int,
        val mdatSizeField64: Boolean,
        val newMdatSize: Long,
        val moovStartInTail: Int,
        val moovSize: Int
    )

    fun containsCompleteMoovInHead(head: ByteArray): Boolean {
        var offset = 0
        while (offset + MIN_ATOM_HEADER <= head.size) {
            val header = parseHeader(head, offset, offset.toLong(), Long.MAX_VALUE)
                ?: return false
            val remaining = head.size.toLong() - offset
            if (header.type == FOURCC_MOOV) {
                return header.totalSize <= remaining
            }
            if (header.totalSize <= 0L || header.totalSize > remaining) return false
            offset += header.totalSize.toInt()
        }
        return false
    }

    fun findMoovInTail(tail: ByteArray, tailStartOffset: Long, fileSize: Long): AtomRange? {
        if (tail.size < MIN_ATOM_HEADER || tailStartOffset < 0L || fileSize <= 0L) return null
        if (tailStartOffset + tail.size.toLong() > fileSize) return null

        var index = indexOfMoov(tail, 0)
        while (index >= 0) {
            val relOffset = index - 4
            if (relOffset >= 0) {
                val absOffset = tailStartOffset + relOffset
                val header = parseHeader(tail, relOffset, absOffset, fileSize)
                if (header != null &&
                    header.type == FOURCC_MOOV &&
                    header.totalSize <= Int.MAX_VALUE &&
                    chainReachesEof(tail, relOffset, absOffset, fileSize)
                ) {
                    return AtomRange(
                        header.type,
                        absOffset,
                        header.headerSize,
                        header.totalSize
                    )
                }
            }
            index = indexOfMoov(tail, index + 1)
        }
        return null
    }

    fun createStagedPlan(
        head: ByteArray,
        tail: ByteArray,
        tailStartOffset: Long,
        fileSize: Long
    ): StagedPlan? {
        if (head.isEmpty() || tail.isEmpty()) return null
        val moov = findMoovInTail(tail, tailStartOffset, fileSize) ?: return null
        val moovRelStart = moov.offset - tailStartOffset
        if (moovRelStart < 0L || moovRelStart > Int.MAX_VALUE - moov.totalSize) return null
        val moovSize = moov.totalSize.toInt()
        if (moovSize <= 0 || moovRelStart.toInt() + moovSize > tail.size) return null

        val mdat = findTruncatedMdatInHead(head) ?: return null
        val mdatOffset = mdat.offset.toInt()
        val newMdatSize = head.size.toLong() - mdatOffset
        if (newMdatSize < mdat.headerSize) return null
        if (!mdat.sizeField64 && newMdatSize > 0xFFFFFFFFL) return null

        return StagedPlan(
            mdatOffset = mdatOffset,
            mdatSizeField64 = mdat.sizeField64,
            newMdatSize = newMdatSize,
            moovStartInTail = moovRelStart.toInt(),
            moovSize = moovSize
        )
    }

    fun patchHead(head: ByteArray, plan: StagedPlan): ByteArray {
        require(plan.mdatOffset >= 0 && plan.mdatOffset + MIN_ATOM_HEADER <= head.size)
        val patched = head.copyOf()
        if (plan.mdatSizeField64) {
            require(plan.mdatOffset + EXTENDED_ATOM_HEADER <= patched.size)
            writeUInt64(patched, plan.mdatOffset + 8, plan.newMdatSize)
        } else {
            require(plan.newMdatSize <= 0xFFFFFFFFL)
            writeUInt32(patched, plan.mdatOffset, plan.newMdatSize)
        }
        return patched
    }

    fun writeStagedFile(
        destination: File,
        head: ByteArray,
        tail: ByteArray,
        plan: StagedPlan
    ) {
        val patched = patchHead(head, plan)
        FileOutputStream(destination).use { output ->
            output.write(patched)
            output.write(tail, plan.moovStartInTail, plan.moovSize)
        }
    }

    private data class AtomHeader(
        val type: String,
        val headerSize: Int,
        val totalSize: Long
    )

    private fun findTruncatedMdatInHead(head: ByteArray): AtomRange? {
        var offset = 0
        while (offset + MIN_ATOM_HEADER <= head.size) {
            val header = parseHeader(head, offset, offset.toLong(), Long.MAX_VALUE)
                ?: return null
            val remaining = head.size.toLong() - offset
            if (header.type == FOURCC_MDAT) {
                if (header.totalSize > remaining) {
                    return AtomRange(
                        header.type,
                        offset.toLong(),
                        header.headerSize,
                        header.totalSize
                    )
                }
                return null
            }
            if (header.totalSize <= 0L || header.totalSize > remaining) return null
            offset += header.totalSize.toInt()
        }
        return null
    }

    private fun parseHeader(
        bytes: ByteArray,
        relOffset: Int,
        absOffset: Long,
        fileSize: Long
    ): AtomHeader? {
        if (relOffset < 0 || relOffset + MIN_ATOM_HEADER > bytes.size) return null
        val size32 = readUInt32(bytes, relOffset)
        val type = String(bytes, relOffset + 4, 4, Charsets.ISO_8859_1)
        var headerSize = MIN_ATOM_HEADER
        val totalSize: Long
        when {
            size32 == 1L -> {
                if (relOffset + EXTENDED_ATOM_HEADER > bytes.size) return null
                val size64 = readUInt64(bytes, relOffset + 8) ?: return null
                if (size64 < EXTENDED_ATOM_HEADER) return null
                headerSize = EXTENDED_ATOM_HEADER
                totalSize = size64
            }
            size32 == 0L -> {
                totalSize = if (fileSize == Long.MAX_VALUE) {
                    Long.MAX_VALUE
                } else {
                    fileSize - absOffset
                }
            }
            size32 < MIN_ATOM_HEADER -> return null
            else -> totalSize = size32
        }
        if (totalSize < headerSize) return null
        if (fileSize != Long.MAX_VALUE) {
            if (absOffset < 0L || totalSize > fileSize - absOffset) return null
        }
        return AtomHeader(type, headerSize, totalSize)
    }

    private fun chainReachesEof(
        tail: ByteArray,
        startRel: Int,
        startAbs: Long,
        fileSize: Long
    ): Boolean {
        var rel = startRel
        var abs = startAbs
        var atoms = 0
        while (abs < fileSize && atoms < MAX_CHAIN_ATOMS) {
            val header = parseHeader(tail, rel, abs, fileSize) ?: return false
            if (header.totalSize <= 0L || header.totalSize > tail.size.toLong() - rel) {
                return false
            }
            val nextRel = rel + header.totalSize.toInt()
            val nextAbs = abs + header.totalSize
            if (nextRel <= rel || nextAbs <= abs || nextAbs > fileSize) return false
            rel = nextRel
            abs = nextAbs
            atoms++
        }
        return abs == fileSize && rel == tail.size
    }

    private fun indexOfMoov(bytes: ByteArray, from: Int): Int {
        var index = from.coerceAtLeast(0)
        val limit = bytes.size - 4
        while (index <= limit) {
            if (bytes[index] == 'm'.code.toByte() &&
                bytes[index + 1] == 'o'.code.toByte() &&
                bytes[index + 2] == 'o'.code.toByte() &&
                bytes[index + 3] == 'v'.code.toByte()
            ) {
                return index
            }
            index++
        }
        return -1
    }

    private fun readUInt32(bytes: ByteArray, offset: Int): Long {
        return ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)
    }

    private fun readUInt64(bytes: ByteArray, offset: Int): Long? {
        if (offset + 8 > bytes.size) return null
        if (bytes[offset].toInt() and 0x80 != 0) return null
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
