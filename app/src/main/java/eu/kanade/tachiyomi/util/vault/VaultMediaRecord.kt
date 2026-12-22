package eu.kanade.tachiyomi.util.vault

data class VaultMediaRecord(
    val numericFileId: String,
    val animeId: Long,
    val episodeId: Long,
    val episodeTitle: String,
    val originalExtension: String,
    val fileSize: Long,
    val animeTitle: String = "",
)
