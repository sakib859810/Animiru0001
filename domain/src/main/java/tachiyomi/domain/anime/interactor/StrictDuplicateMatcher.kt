package tachiyomi.domain.anime.interactor

import tachiyomi.domain.anime.model.Anime

/** Conservative cross-extension duplicate matcher used in addition to tracker-ID lookup. */
object StrictDuplicateMatcher {
    private val season = Regex("\\b(?:season\\s*\\d+|s\\d{1,2}|\\d+(?:st|nd|rd|th)\\s+season)\\b", RegexOption.IGNORE_CASE)
    private val releaseTag = Regex("\\b(?:dub|sub|uncensored|1080p|720p|480p)\\b", RegexOption.IGNORE_CASE)
    private val punctuation = Regex("[^\\p{L}\\p{N}]+")

    fun normalize(title: String): Set<String> = title.lowercase()
        .replace(season, " ").replace(releaseTag, " ").replace(punctuation, " ")
        .trim().split(Regex("\\s+")).filter { it.length > 1 }.toSet()

    /** Token Jaccard similarity. A match requires strict >75%, never title equality alone on empty input. */
    fun titleSimilarity(first: String, second: String): Double {
        val a = normalize(first)
        val b = normalize(second)
        if (a.isEmpty() || b.isEmpty()) return 0.0
        return a.intersect(b).size.toDouble() / a.union(b).size
    }

    fun matches(candidate: Anime, saved: Anime): Boolean {
        if (candidate.id == saved.id) return true
        if (candidate.title.equals(saved.title, ignoreCase = true)) return true
        return titleSimilarity(candidate.title, saved.title) > 0.75
    }
}
