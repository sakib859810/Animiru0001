package tachiyomi.domain.anime.interactor

import dev.zacsweers.metro.Inject
import tachiyomi.domain.anime.model.Anime
import tachiyomi.domain.anime.model.AnimeWithEpisodeCount
import tachiyomi.domain.anime.repository.AnimeRepository
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.track.repository.TrackRepository
import tachiyomi.domain.vault.VaultCategoryVisibility

/**
 * Result of the strict duplicate check: [visible] holds library duplicates that the user
 * is allowed to see (normal, unprotected entries), while [protectedCount] counts Vault-
 * protected duplicates that are deliberately masked so their titles never leak when the
 * Vault is locked.
 */
data class DuplicateMatch(
    val visible: List<AnimeWithEpisodeCount>,
    val protectedCount: Int = 0,
) {
    val hasMatches: Boolean get() = visible.isNotEmpty() || protectedCount > 0
}

@Inject
class GetDuplicateLibraryAnime(
    private val animeRepository: AnimeRepository,
    private val trackRepository: TrackRepository,
    private val categoryRepository: CategoryRepository,
) {

    suspend operator fun invoke(anime: Anime, candidateEpisodeCount: Long? = null): DuplicateMatch {
        val raw = animeRepository.getDuplicateLibraryAnime(anime.id, anime.title.lowercase())
        if (raw.isEmpty()) return DuplicateMatch(emptyList())

        val candidateTracks = trackRepository.getTracksByAnimeId(anime.id)
        val savedTracksByAnimeId = trackRepository.getTracksByAnimeIds(raw.map { it.anime.id })

        val strict = raw.filter { dupe ->
            if (StrictDuplicateMatcher.matches(
                    candidateTitle = anime.title,
                    savedTitle = dupe.anime.title,
                    candidateEpisodes = candidateEpisodeCount,
                    savedEpisodes = dupe.episodeCount,
                )) {
                true
            } else {
                // Tracker-ID match: same remote tracker record on both sides —
                // title similarity is irrelevant here.
                val savedTracks = savedTracksByAnimeId[dupe.anime.id].orEmpty()
                savedTracks.any { saved ->
                    saved.remoteId != 0L && candidateTracks.any { it.trackerId == saved.trackerId && it.remoteId == saved.remoteId }
                }
            }
        }
        if (strict.isEmpty()) return DuplicateMatch(emptyList())

        // Mask Vault-protected duplicates when the Vault is locked so nothing from them leaks.
        val hiddenCategoryIds = VaultCategoryVisibility.state.value.hiddenIds
        if (hiddenCategoryIds.isEmpty()) return DuplicateMatch(strict, 0)

        val categoriesByAnimeId = categoryRepository.getCategoriesByAnimeIds(strict.map { it.anime.id })
        val protectedIds = strict.filter { dupe ->
            categoriesByAnimeId[dupe.anime.id].orEmpty().any { category -> category.id in hiddenCategoryIds }
        }.map { it.anime.id }.toSet()

        val visible = strict.filter { it.anime.id !in protectedIds }
        return DuplicateMatch(visible, strict.size - visible.size)
    }
}
