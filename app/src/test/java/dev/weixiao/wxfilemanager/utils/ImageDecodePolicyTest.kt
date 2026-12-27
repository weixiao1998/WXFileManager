package dev.weixiao.wxfilemanager.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageDecodePolicyTest {

    @Test
    fun targetsDoubleTapZoomSizeOnRegularScreens() {
        assertEquals(
            ImageDecodeSize(3200, 1800),
            ImageDecodePolicy.calculate(1280, 720, 256L * MIB)
        )
        assertEquals(
            ImageDecodeSize(1800, 3200),
            ImageDecodePolicy.calculate(720, 1280, 256L * MIB)
        )
    }

    @Test
    fun capsLongestEdgeAt4096AndKeepsAspectRatio() {
        val size = ImageDecodePolicy.calculate(1080, 2400, 256L * MIB)

        assertEquals(4096, size.height)
        assertEquals(1843, size.width)
        assertEquals(1080.0 / 2400.0, size.width.toDouble() / size.height, 0.001)
        assertTrue(size.width >= 1080 && size.height >= 2400)
    }

    @Test
    fun reducesTargetWhenMemoryBudgetIsTight() {
        val maxMemoryBytes = 64L * MIB
        val size = ImageDecodePolicy.calculate(720, 1280, maxMemoryBytes)

        assertTrue(size.width in 720 until 1800)
        assertTrue(size.height in 1280 until 3200)
        assertTrue(
            size.width.toLong() * size.height * ImageDecodePolicy.BYTES_PER_PIXEL <=
                maxMemoryBytes / 8
        )
    }

    @Test
    fun neverFallsBelowCurrentViewportSize() {
        assertEquals(
            ImageDecodeSize(720, 1280),
            ImageDecodePolicy.calculate(720, 1280, 1L)
        )
    }

    @Test
    fun oversizedViewportIsNotUpscaled() {
        assertEquals(
            ImageDecodeSize(5000, 3000),
            ImageDecodePolicy.calculate(5000, 3000, 512L * MIB)
        )
    }

    @Test
    fun rejectsInvalidInputs() {
        assertThrows(IllegalArgumentException::class.java) {
            ImageDecodePolicy.calculate(0, 720, 256L * MIB)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ImageDecodePolicy.calculate(1280, 720, 0L)
        }
    }

    private companion object {
        private const val MIB = 1024L * 1024L
    }
}
