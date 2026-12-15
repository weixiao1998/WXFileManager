package dev.weixiao.wxfilemanager.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSidecarTest {

    @Test
    fun exactMatchScoresHighest() {
        assertEquals(3, MediaSidecar.relevance("Movie.2020", "movie.2020"))
    }

    @Test
    fun prefixRelationshipScoresSecond() {
        assertEquals(2, MediaSidecar.relevance("Movie.2020", "Movie.2020.chs"))
        assertEquals(2, MediaSidecar.relevance("Movie.2020.1080p", "Movie.2020"))
    }

    @Test
    fun containsRelationshipScoresThird() {
        assertEquals(1, MediaSidecar.relevance("movie", "my.movie.chs"))
    }

    @Test
    fun unrelatedNamesScoreZero() {
        assertEquals(0, MediaSidecar.relevance("movie", "other"))
    }

    @Test
    fun coversCommonSubtitleAndAudioExtensions() {
        assertTrue("ass" in MediaSidecar.SUBTITLE_EXTENSIONS)
        assertTrue("srt" in MediaSidecar.SUBTITLE_EXTENSIONS)
        assertTrue("mka" in MediaSidecar.AUDIO_TRACK_EXTENSIONS)
        assertFalse("mkv" in MediaSidecar.AUDIO_TRACK_EXTENSIONS)
    }
}
