package dev.weixiao.wxfilemanager.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileModelTest {

    @Test
    fun directoriesSortBeforeFilesInEverySortMode() {
        val values = listOf(
            file("b.txt", size = 2, lastModified = 2),
            dir("folder"),
            file("a.txt", size = 1, lastModified = 1)
        )

        for (mode in FileModel.SortMode.entries) {
            val sorted = FileModel.filterAndSort(values, "", mode)
            assertTrue("Expected directory first for $mode", sorted.first().isDirectory)
            assertEquals("folder", sorted.first().name)
        }
    }

    @Test
    fun nameSortIsCaseInsensitive() {
        val sorted = FileModel.filterAndSort(
            listOf(file("b.txt"), file("A.txt")),
            "",
            FileModel.SortMode.NAME_ASC
        )

        assertEquals(listOf("A.txt", "b.txt"), sorted.map { it.name })
    }

    @Test
    fun filterMatchesNameIgnoringCase() {
        val values = listOf(file("Report.pdf"), file("notes.txt"))

        assertEquals(
            listOf("Report.pdf"),
            FileModel.filterAndSort(values, "report", FileModel.SortMode.NAME_ASC).map { it.name }
        )
        assertTrue(FileModel.filterAndSort(values, "missing", FileModel.SortMode.NAME_ASC).isEmpty())
    }

    @Test
    fun dateAndSizeSortsUseDescendingOrderAsRequested() {
        val values = listOf(
            file("older.txt", size = 10, lastModified = 1),
            file("newer.txt", size = 20, lastModified = 2)
        )

        assertEquals(
            listOf("newer.txt", "older.txt"),
            FileModel.filterAndSort(values, "", FileModel.SortMode.DATE_DESC).map { it.name }
        )
        assertEquals(
            listOf("newer.txt", "older.txt"),
            FileModel.filterAndSort(values, "", FileModel.SortMode.SIZE_DESC).map { it.name }
        )
    }

    @Test
    fun detectsPreviewableFileTypes() {
        assertTrue(file("clip.MKV").isVideo)
        assertTrue(file("clip.bin", mimeType = "video/mp4").isVideo)
        assertTrue(file("photo.JPG", mimeType = "image/jpeg").isImage)
        assertTrue(file("README").isText)
        assertTrue(file("config.json").isText)
        assertTrue(file("notes.txt").isText)
        assertFalse(dir("docs").isText)
    }

    @Test
    fun detectsAdditionalFileTypes() {
        assertTrue(file("song.FLAC").isAudio)
        assertTrue(file("voice.bin", mimeType = "audio/mpeg").isAudio)
        assertTrue(file("backup.7Z").isArchive)
        assertTrue(file("app.APK").isApk)
        assertFalse(file("app.apk.tmp").isApk)
        assertFalse(dir("music.mp3").isAudio)
        assertFalse(dir("backup.zip").isArchive)
        assertFalse(dir("app.apk").isApk)
    }

    @Test
    fun directoriesWithMediaSuffixesAreNotTreatedAsMediaFiles() {
        assertFalse(dir("clip.mp4").isVideo)
        assertFalse(dir("movie.MKV").isVideo)
        assertFalse(dir("photo.jpg", mimeType = "image/jpeg").isImage)
        assertTrue(file("clip.mp4").isVideo)
        assertTrue(file("photo.JPG", mimeType = "image/jpeg").isImage)
    }

    private fun file(
        name: String,
        size: Long = 0,
        lastModified: Long = 0,
        mimeType: String? = null
    ) = FileModel(
        name = name,
        path = "/tmp/$name",
        isDirectory = false,
        size = size,
        lastModified = lastModified,
        mimeType = mimeType
    )

    private fun dir(name: String, mimeType: String? = null) = FileModel(
        name = name,
        path = "/tmp/$name",
        isDirectory = true,
        size = 0,
        lastModified = 0,
        mimeType = mimeType
    )
}
