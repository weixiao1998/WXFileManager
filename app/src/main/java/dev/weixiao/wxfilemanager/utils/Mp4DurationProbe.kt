package dev.weixiao.wxfilemanager.utils

import java.io.File
import java.io.RandomAccessFile

/**
 * Lightweight MP4 duration probe for files whose tail-`moov` makes
 * MediaMetadataRetriever report duration 0. Walks top-level atom headers with
 * tiny reads, then reads only the first ~64KB of `moov` to parse `mvhd`.
 */
object Mp4DurationProbe {
    const val ATOM_HEADER_BYTES = 32
    const val MOOV_READ_BYTES = 64 * 1024

    private const val MAX_TOP_LEVEL_ATOMS = 64
    private const val MVHD_MIN_BYTES = 24
    private val MP4_TOP_LEVEL_TYPES = setOf(
        "ftyp", "moov", "mdat", "free", "wide", "skip", "uuid", "meta", "moof", "sidx"
    )

    fun interface RangeReader {
        fun read(offset: Long, length: Int): ByteArray
    }

    data class ProbeResult(
        val isMp4: Boolean,
        val durationUs: Long
    )

    fun probe(fileSize: Long, reader: RangeReader): ProbeResult {
        if (fileSize < 8L) return ProbeResult(false, 0L)
        var offset = 0L
        var atoms = 0
        var isMp4 = false
        while (offset + 8L <= fileSize && atoms < MAX_TOP_LEVEL_ATOMS) {
            val headerLength = minOf(ATOM_HEADER_BYTES.toLong(), fileSize - offset).toInt()
            val header = reader.read(offset, headerLength)
            if (header.size < 8) return ProbeResult(isMp4, 0L)
            val size32 = readUInt32(header, 0)
            val type = String(header, 4, 4, Charsets.ISO_8859_1)
            if (type in MP4_TOP_LEVEL_TYPES) {
                isMp4 = true
            } else if (!isMp4) {
                return ProbeResult(false, 0L)
            }

            var headerSize = 8
            val totalSize: Long
            when {
                size32 == 1L -> {
                    if (header.size < 16) return ProbeResult(isMp4, 0L)
                    val largeSize = readUInt64(header, 8) ?: return ProbeResult(isMp4, 0L)
                    headerSize = 16
                    totalSize = largeSize
                }
                size32 == 0L -> totalSize = fileSize - offset
                size32 < 8L -> return ProbeResult(isMp4, 0L)
                else -> totalSize = size32
            }
            if (totalSize < headerSize.toLong() || totalSize > fileSize - offset) {
                return ProbeResult(isMp4, 0L)
            }
            if (type == "moov") {
                val moovLength =
                    minOf(MOOV_READ_BYTES.toLong(), totalSize, fileSize - offset).toInt()
                val moov = reader.read(offset, moovLength)
                return ProbeResult(true, parseMvhdDurationUs(moov))
            }
            val next = offset + totalSize
            if (next <= offset) return ProbeResult(isMp4, 0L)
            offset = next
            atoms++
        }
        return ProbeResult(isMp4, 0L)
    }

    fun probeFile(path: String): ProbeResult {
        val file = File(path)
        val size = file.length()
        if (size < 8L) return ProbeResult(false, 0L)
        return try {
            probe(
                size,
                RangeReader { offset, length -> readFileRange(file, offset, length) }
            )
        } catch (_: Exception) {
            ProbeResult(false, 0L)
        }
    }

    private fun parseMvhdDurationUs(bytes: ByteArray): Long {
        var index = 4
        while (index + MVHD_MIN_BYTES <= bytes.size) {
            if (bytes[index] == 'm'.code.toByte() &&
                bytes[index + 1] == 'v'.code.toByte() &&
                bytes[index + 2] == 'h'.code.toByte() &&
                bytes[index + 3] == 'd'.code.toByte()
            ) {
                val boxSize = readUInt32(bytes, index - 4)
                if (boxSize < 8L) {
                    index++
                    continue
                }
                val version = bytes[index + 4].toInt() and 0xFF
                val timescale: Long
                val duration: Long
                if (version == 1) {
                    if (index + 36 > bytes.size) return 0L
                    timescale = readUInt32(bytes, index + 24)
                    duration = readUInt64(bytes, index + 28) ?: return 0L
                } else {
                    if (index + 24 > bytes.size) return 0L
                    timescale = readUInt32(bytes, index + 16)
                    duration = readUInt32(bytes, index + 20)
                    if (duration == 0xFFFFFFFFL) return 0L
                }
                if (timescale <= 0L || duration <= 0L) return 0L
                if (duration > Long.MAX_VALUE / 1_000_000L) return 0L
                return (duration * 1_000_000L) / timescale
            }
            index++
        }
        return 0L
    }

    private fun readFileRange(file: File, offset: Long, length: Int): ByteArray {
        RandomAccessFile(file, "r").use { randomAccess ->
            randomAccess.seek(offset)
            val buffer = ByteArray(length)
            var totalRead = 0
            while (totalRead < length) {
                val read = randomAccess.read(buffer, totalRead, length - totalRead)
                if (read <= 0) break
                totalRead += read
            }
            return if (totalRead == length) buffer else buffer.copyOf(totalRead)
        }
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
        for (i in 0 until 8) {
            value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
        }
        return value
    }
}
