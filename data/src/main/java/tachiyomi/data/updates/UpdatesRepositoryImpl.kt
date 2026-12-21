package tachiyomi.data.updates

import app.cash.sqldelight.Query
import app.cash.sqldelight.async.coroutines.awaitAsList
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import tachiyomi.core.common.util.lang.toLong
import tachiyomi.data.Database
import tachiyomi.data.subscribeToList
import tachiyomi.domain.anime.model.AnimeCover
import tachiyomi.domain.updates.model.UpdatesWithRelations
import tachiyomi.domain.updates.repository.UpdatesRepository
import tachiyomi.domain.vault.VaultCategoryVisibility
import kotlin.time.Instant

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class UpdatesRepositoryImpl(
    private val database: Database,
) : UpdatesRepository {

    override suspend fun awaitWithSeen(
        seen: Boolean,
        after: Instant,
        limit: Long,
    ): List<UpdatesWithRelations> {
        val rows = getUpdatesBySeenStatus(seen = seen, after = after, limit = limit).awaitAsList()
        val hidden = protectedAnimeIds(rows.map { it.animeId }.distinct(), VaultCategoryVisibility.state.value.hiddenIds)
        return rows.filterNot { it.animeId in hidden }
    }

    override fun subscribeAll(
        after: Instant,
        limit: Long,
        unseen: Boolean?,
        started: Boolean?,
        bookmarked: Boolean?,
        fillermarked: Boolean?,
        hideExcludedScanlators: Boolean,
        includedCategories: List<Long>,
        excludedCategories: List<Long>,
    ): Flow<List<UpdatesWithRelations>> {
        val rows = database.updatesViewQueries.getRecentUpdatesWithFilters(
            after = after,
            limit = limit,
            // invert because unseen in Kotlin -> seen column in SQL
            seen = unseen?.let { !it },
            started = started?.toLong(),
            bookmarked = bookmarked,
            fillermarked = fillermarked,
            hideExcludedScanlators = hideExcludedScanlators.toLong(),
            includedEmpty = includedCategories.isEmpty(),
            excludedEmpty = excludedCategories.isEmpty(),
            includedCategories = includedCategories,
            excludedCategories = excludedCategories,
            mapper = ::mapUpdatesWithRelations,
        ).subscribeToList()
        return combine(rows, VaultCategoryVisibility.state) { values, visibility -> values to visibility.hiddenIds }
            .mapLatest { (values, hiddenIds) ->
                val hiddenAnime = protectedAnimeIds(values.map { it.animeId }.distinct(), hiddenIds)
                values.filterNot { it.animeId in hiddenAnime }
            }
    }

    override fun subscribeWithSeen(
        seen: Boolean,
        after: Instant,
        limit: Long,
    ): Flow<List<UpdatesWithRelations>> {
        val rows = getUpdatesBySeenStatus(seen = seen, after = after, limit = limit).subscribeToList()
        return combine(rows, VaultCategoryVisibility.state) { values, visibility -> values to visibility.hiddenIds }
            .mapLatest { (values, hiddenIds) ->
                val hiddenAnime = protectedAnimeIds(values.map { it.animeId }.distinct(), hiddenIds)
                values.filterNot { it.animeId in hiddenAnime }
            }
    }

    private suspend fun protectedAnimeIds(animeIds: List<Long>, protectedCategories: Set<Long>): Set<Long> {
        if (animeIds.isEmpty() || protectedCategories.isEmpty()) return emptySet()
        return database.categoryQueries.getCategoriesByAnimeIds(animeIds) { animeId, id, _, _, _, _ ->
            animeId to id
        }.awaitAsList().filter { (_, categoryId) -> categoryId in protectedCategories }.mapTo(mutableSetOf()) { it.first }
    }

    private fun getUpdatesBySeenStatus(seen: Boolean, after: Instant, limit: Long): Query<UpdatesWithRelations> {
        return if (seen) {
            database.updatesViewQueries.getSeenUpdates(
                after = after,
                limit = limit,
                mapper = ::mapUpdatesWithRelations,
            )
        } else {
            database.updatesViewQueries.getUnseenUpdates(
                after = after,
                limit = limit,
                mapper = ::mapUpdatesWithRelations,
            )
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun mapUpdatesWithRelations(
        animeId: Long,
        // AM -->
        customAnimeTitle: String?,
        // <-- AM
        animeTitle: String,
        episodeId: Long,
        episodeName: String,
        scanlator: String?,
        episodeUrl: String,
        seen: Boolean,
        bookmark: Boolean,
        // AY -->
        fillermark: Boolean,
        // <-- AY
        lastSecondSeen: Int,
        // AY -->
        totalSeconds: Int,
        // <-- AY
        sourceId: Long,
        favorite: Boolean,
        thumbnailUrl: String?,
        coverLastModified: Instant?,
        dateUpload: Instant?,
        dateFetch: Instant,
        excludedScanlator: String?,
    ): UpdatesWithRelations = UpdatesWithRelations(
        animeId = animeId,
        // AM (CUSTOM_INFORMATION) -->
        customAnimeTitle = customAnimeTitle,
        ogAnimeTitle = animeTitle,
        // <-- AM (CUSTOM_INFORMATION)
        episodeId = episodeId,
        episodeName = episodeName,
        scanlator = scanlator,
        episodeUrl = episodeUrl,
        seen = seen,
        bookmark = bookmark,
        // AY -->
        fillermark = fillermark,
        // <-- AY
        lastSecondSeen = lastSecondSeen,
        // AY -->
        totalSeconds = totalSeconds,
        // <-- AY
        sourceId = sourceId,
        // AM -->
        dateUpload = dateUpload,
        // <-- AM
        dateFetch = dateFetch,
        coverData = AnimeCover(
            animeId = animeId,
            sourceId = sourceId,
            isAnimeFavorite = favorite,
            url = thumbnailUrl,
            lastModified = coverLastModified,
        ),
    )
}
