package tachiyomi.data.history

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.Database
import tachiyomi.data.subscribeToList
import tachiyomi.domain.history.model.History
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.history.model.HistoryWithRelations
import tachiyomi.domain.history.repository.HistoryRepository
import tachiyomi.domain.vault.VaultCategoryVisibility

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class HistoryRepositoryImpl(
    private val database: Database,
) : HistoryRepository {

    override fun getHistory(query: String): Flow<List<HistoryWithRelations>> {
        val rows = database.historyViewQueries.history(query, HistoryMapper::mapHistoryWithRelations).subscribeToList()
        return combine(rows, VaultCategoryVisibility.state) { values, visibility -> values to visibility.hiddenIds }
            .mapLatest { (values, hiddenIds) ->
                val protectedAnime = protectedAnimeIds(values.map { it.animeId }.distinct(), hiddenIds)
                values.filterNot { it.animeId in protectedAnime }
            }
    }

    override suspend fun getLastHistory(): HistoryWithRelations? {
        val row = database.historyViewQueries.getLatestHistory(HistoryMapper::mapHistoryWithRelations).awaitAsOneOrNull()
            ?: return null
        return row.takeUnless { row.animeId in protectedAnimeIds(listOf(row.animeId), VaultCategoryVisibility.state.value.hiddenIds) }
    }

    private suspend fun protectedAnimeIds(animeIds: List<Long>, protectedCategories: Set<Long>): Set<Long> {
        if (animeIds.isEmpty() || protectedCategories.isEmpty()) return emptySet()
        return database.categoryQueries.getCategoriesByAnimeIds(animeIds) { animeId, id, _, _, _, _ ->
            animeId to id
        }.awaitAsList().filter { (_, categoryId) -> categoryId in protectedCategories }.mapTo(mutableSetOf()) { it.first }
    }

    override suspend fun getHistoryByAnimeId(animeId: Long): List<History> {
        return database.historyQueries.getHistoryByAnimeId(animeId, HistoryMapper::mapHistory).awaitAsList()
    }

    override suspend fun getHistoryByAnimeIds(animeIds: List<Long>): Map<Long, List<History>> {
        return database.historyQueries
            .getHistoryByAnimeIds(animeIds) { animeId, id, episodeId, seenAt ->
                animeId to HistoryMapper.mapHistory(id, episodeId, seenAt)
            }
            .awaitAsList()
            .groupBy({ it.first }, { it.second })
    }

    override suspend fun resetHistory(historyId: Long) {
        try {
            database.historyQueries.resetHistoryById(historyId)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
        }
    }

    override suspend fun resetHistoryByAnimeId(animeId: Long) {
        try {
            database.historyQueries.resetHistoryByAnimeId(animeId)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
        }
    }

    override suspend fun deleteAllHistory(): Boolean {
        return try {
            database.historyQueries.removeAllHistory()
            true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
            false
        }
    }

    override suspend fun deleteResetHistory() {
        database.historyQueries.removeResettedHistory()
    }

    override suspend fun upsertHistory(historyUpdate: HistoryUpdate) {
        try {
            database.historyQueries.upsert(
                episodeId = historyUpdate.episodeId,
                seenAt = historyUpdate.seenAt,
            )
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
        }
    }
}
