package dev.weixiao.wxfilemanager.utils

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FileOperationsTest {

    @Test
    fun blankAndRelativeNamesAreRejected() {
        assertNotNull(FileOperations.validateName("", false))
        assertNotNull(FileOperations.validateName("   ", false))
        assertNotNull(FileOperations.validateName(".", false))
        assertNotNull(FileOperations.validateName("..", false))
    }

    @Test
    fun pathSeparatorsAndControlCharactersAreRejected() {
        assertNotNull(FileOperations.validateName("a/b", false))
        assertNotNull(FileOperations.validateName("a\\b", false))
        assertNotNull(FileOperations.validateName("a\u0000b", false))
        assertNotNull(FileOperations.validateName("a\nb", false))
    }

    @Test
    fun normalNamesAreAcceptedAndTrimmed() {
        assertNull(FileOperations.validateName("新建文件夹", false))
        assertNull(FileOperations.validateName("report 2026.pdf", true))
        assertNull(FileOperations.validateName("  trimmed.txt  ", false))
    }

    @Test
    fun smbReservedCharactersAndTrailingDotAreRejected() {
        for (char in ":*?\"<>|") {
            assertNotNull(
                "Expected '$char' to be rejected for SMB",
                FileOperations.validateName("name${char}suffix", true)
            )
        }
        assertNotNull(FileOperations.validateName("trailing.", true))
        assertNull(FileOperations.validateName("trailing.", false))
    }

    @Test
    fun overlyLongNamesAreRejected() {
        assertNotNull(FileOperations.validateName("a".repeat(256), false))
        assertNull(FileOperations.validateName("a".repeat(255), false))
    }
}
