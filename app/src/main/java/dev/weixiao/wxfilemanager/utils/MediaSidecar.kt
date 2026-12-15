package dev.weixiao.wxfilemanager.utils

/**
 * 外挂字幕/音轨文件的扩展名与名字相关性判断，供 SMB 和本地文件共用。
 */
object MediaSidecar {

    val SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa", "sub", "idx", "smi", "scc")

    val AUDIO_TRACK_EXTENSIONS = setOf(
        "mp3", "aac", "ac3", "eac3", "dts", "dtshd", "flac", "m4a", "wav",
        "ogg", "opus", "mka", "alac", "ape", "wma"
    )

    /**
     * 返回候选文件名与视频名的相关度：完全同名最高，其次是前缀关系，再次是包含关系。
     */
    fun relevance(videoBaseName: String, candidateBaseName: String): Int {
        val video = videoBaseName.lowercase()
        val candidate = candidateBaseName.lowercase()
        return when {
            video == candidate -> 3
            candidate.startsWith(video) || video.startsWith(candidate) -> 2
            candidate.contains(video) || video.contains(candidate) -> 1
            else -> 0
        }
    }
}
