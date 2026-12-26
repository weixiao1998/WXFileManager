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
        assertEquals(FileKind.VIDEO, file("clip.MKV").kind)
        assertEquals(FileKind.VIDEO, file("clip.bin", mimeType = "video/mp4").kind)
        assertEquals(FileKind.IMAGE, file("photo.JPG", mimeType = "image/jpeg").kind)
        assertEquals(FileKind.TEXT, file("README").kind)
        assertEquals(FileKind.TEXT, file("config.json").kind)
        assertEquals(FileKind.TEXT, file("notes.txt").kind)
        assertEquals(FileKind.DIRECTORY, dir("docs").kind)
    }

    @Test
    fun detectsAdditionalFileTypes() {
        assertEquals(FileKind.AUDIO, file("song.FLAC").kind)
        assertEquals(FileKind.AUDIO, file("voice.bin", mimeType = "audio/mpeg").kind)
        assertEquals(FileKind.ARCHIVE, file("backup.7Z").kind)
        assertEquals(FileKind.APK, file("app.APK").kind)
        assertEquals(FileKind.OTHER, file("app.apk.tmp").kind)
        assertEquals(FileKind.DIRECTORY, dir("music.mp3").kind)
        assertEquals(FileKind.DIRECTORY, dir("backup.zip").kind)
        assertEquals(FileKind.DIRECTORY, dir("app.apk").kind)
    }

    @Test
    fun directoriesAlwaysWinOverSuffixOrMimeType() {
        assertEquals(FileKind.DIRECTORY, dir("clip.mp4").kind)
        assertEquals(FileKind.DIRECTORY, dir("movie.MKV").kind)
        assertEquals(FileKind.DIRECTORY, dir("photo.jpg", mimeType = "image/jpeg").kind)
        assertEquals(FileKind.VIDEO, file("clip.mp4").kind)
        assertEquals(FileKind.IMAGE, file("photo.JPG", mimeType = "image/jpeg").kind)
    }

    @Test
    fun classificationIsCaseInsensitiveAndUsesOnePrimaryKind() {
        assertEquals(FileKind.VIDEO, file("clip.bin", mimeType = "VIDEO/MP4").kind)
        assertEquals(
            FileKind.IMAGE,
            file("photo.txt", mimeType = "image/jpeg").kind
        )
        assertEquals(
            FileKind.VIDEO,
            file("clip.txt", mimeType = "video/mp4").kind
        )
        assertEquals(
            FileKind.VIDEO,
            file("song.mp3", mimeType = "video/mp4").kind
        )
        assertEquals(
            FileKind.ARCHIVE,
            file("app.zip", mimeType = "application/vnd.android.package-archive").kind
        )
        assertEquals(FileKind.OTHER, file("README.bin").kind)
        assertEquals(FileKind.TEXT, file("data", mimeType = "application/json").kind)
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
