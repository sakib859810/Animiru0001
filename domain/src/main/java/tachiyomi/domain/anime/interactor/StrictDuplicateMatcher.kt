package tachiyomi.domain.anime.interactor

/**
 * Conservative cross-extension duplicate matcher used in addition to tracker-ID lookup.
 *
 * The guard is deliberately strict: a match only counts on an exact normalized title
 * equality, a synonym for a well-known retitled franchise, or a >75% token Jaccard
 * similarity, and once again only when the episode counts of both sides are plausibly
 * the same show (counts that diverge by more than 2x are considered different).
 */
object StrictDuplicateMatcher {

    private val seasonTag = Regex(
        "\\b(?:season\\s*\\d+|s\\d{1,2}|\\d+(?:st|nd|rd|th)\\s+season)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val releaseTag = Regex(
        "\\b(?:dub|dubbed|sub|subbed|subtitle|uncensored|intl|hindi|english|japanese|vietsub|vietdub|" +
            "romanized|latinized|vietnamese|4k|uhd|1080p?|720p?|480p?|1080|720|480|hdr)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val parentheticals = Regex("\\([^)]*\\)")
    private val punctuation = Regex("[^\\p{L}\\p{N}]+")
    private val whitespace = Regex("\\s+")

    private const val SIMILARITY_THRESHOLD = 0.75
    private const val MAX_EPISODE_COUNT_RATIO = 2.0

    /**
     * Curated synonym groups (lower-case, punctuation-stripped, space-joined) for common
     * retitled franchises. Deliberately small and only contains well-established pairs.
     */
    private val synonymGroups: List<List<String>> = listOf(
        listOf("attack on titan", "shingeki no kyojin"),
        listOf("death note", "tono"),
        listOf("your name", "kimi no na wa"),
        listOf("demon slayer", "kimetsu no yaiba"),
        listOf("fullmetal alchemist", "fullmetal alchemist brotherhood"),
    )

    private val synonymMap: Map<String, List<String>> = synonymGroups
        .flatMap { group -> group.flatMap { canonical -> group.filter { it != canonical }.map { alias -> canonical to alias } } }
        .toMap()

    /**
     * Normalizes a title to a stable, comparison-friendly string: lower case, with
     * release/language/collection tags, parenthetical groups (e.g. "(Hindi Dub)") and
     * punctuation removed.
     */
    fun normalize(title: String): String {
        val noParens = parentheticals.replace(title, " ")
        val noTags = releaseTag.replace(noParens, " ")
        val noSeasons = seasonTag.replace(noTags, " ")
        return punctuation.replace(noSeasons, " ").lowercase().replace(whitespace, " ").trim()
    }

    private fun tokens(normalized: String): Set<String> =
        normalized.split(whitespace).filter { it.length > 1 }.toSet()

    /** Token Jaccard similarity between two titles (0.0 when either title is unusable). */
    fun titleSimilarity(first: String, second: String): Double {
        val a = tokens(normalize(first))
        val b = tokens(normalize(second))
        if (a.isEmpty() || b.isEmpty()) return 0.0
        return a.intersect(b).size.toDouble() / a.union(b).size
    }

    /**
     * Whether [candidateTitle] and [savedTitle] are the same show/anime.
     *
     * @param candidateEpisodes episode count of the incoming anime, if known.
     * @param savedEpisodes episode count of the library entry, if known.
     */
    fun matches(
        candidateTitle: String,
        savedTitle: String,
        candidateEpisodes: Long? = null,
        savedEpisodes: Long? = null,
    ): Boolean {
        val normalizedCandidate = normalize(candidateTitle)
        val normalizedSaved = normalize(savedTitle)
        if (normalizedCandidate.isEmpty() || normalizedSaved.isEmpty()) return false

        if (normalizedCandidate == normalizedSaved) return true

        if (synonymMap[normalizedCandidate]?.contains(normalizedSaved) == true) return true
        if (synonymMap[normalizedSaved]?.contains(normalizedCandidate) == true) return true

        val similarity = titleSimilarity(candidateTitle, savedTitle)
        if (similarity <= SIMILARITY_THRESHOLD) return false

        // Episode-count guard: if both sides report a non-trivial count and diverge by
        // more than 2x, they are different shows sharing words, not duplicates.
        if (candidateEpisodes != null && savedEpisodes != null && candidateEpisodes > 0 && savedEpisodes > 0) {
            val (smaller, bigger) = if (candidateEpisodes < savedEpisodes) {
                candidateEpisodes to savedEpisodes
            } else {
                savedEpisodes to candidateEpisodes
            }
            if (bigger.toDouble() / smaller.toDouble() > MAX_EPISODE_COUNT_RATIO) return false
        }
        return true
    }
}
