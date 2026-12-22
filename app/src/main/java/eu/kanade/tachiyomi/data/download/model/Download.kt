package eu.kanade.tachiyomi.data.download.model

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import tachiyomi.domain.anime.model.Anime
import tachiyomi.domain.episode.model.Episode
import kotlin.time.Duration.Companion.milliseconds

data class Download(
    val source: AnimeHttpSource,
    val anime: Anime,
    val episode: Episode,
    // AM -->
    val changeDownloader: Boolean = false,
    var video: Video? = null,
    var isUsingHttpServer: Boolean = false,
    // <-- AM
) {

    @Transient
    private val _statusFlow = MutableStateFlow(State.NOT_DOWNLOADED)

    @Transient
    val statusFlow = _statusFlow.asStateFlow()
    var status: State
        get() = _statusFlow.value
        set(status) {
            _statusFlow.value = status
            if (status == State.DOWNLOADING) {
                startedAtMs = System.currentTimeMillis()
                _speedFlow.value = 0L
                _etaSeconds.value = -1L
            }
        }

    // AY -->
    @Transient
    private val _progressFlow = MutableStateFlow(0)

    @Transient
    val progressFlow = _progressFlow.asStateFlow()
        .debounce(50.milliseconds)
    var progress: Int
        get() = _progressFlow.value
        set(value) {
            _progressFlow.value = value
            recordProgress(value)
        }
    // <-- AY

    /**
     * Lightweight smoothed download speed in bytes/second, fed by [recordByteSample].
     * -1 means no sample has been recorded yet (e.g. ffmpeg fallback, cache hit).
     */
    @Transient
    private val _speedFlow = MutableStateFlow(0L)
    val speedFlow = _speedFlow.asStateFlow()

    /** Estimated seconds remaining, -1 when unknown. */
    @Transient
    private val _etaSeconds = MutableStateFlow(-1L)
    val etaFlow = _etaSeconds.asStateFlow()

    private var lastSpeedSampleAtMs = 0L
    private var startedAtMs = 0L

    fun recordByteSample(bytes: Long, elapsedMs: Long) {
        if (startedAtMs == 0L) startedAtMs = System.currentTimeMillis()
        if (elapsedMs <= 0 || bytes <= 0) return
        val now = System.currentTimeMillis()
        // Throttle the EMA updates to ~5 Hz: keeps this cheap on low-end 2GB devices.
        if (now - lastSpeedSampleAtMs < 200L) return
        lastSpeedSampleAtMs = now
        val instant = (bytes * 1000L / elapsedMs)
        val current = _speedFlow.value
        // EMA with alpha 0.3: smooth, responsive enough for a live queue display.
        _speedFlow.value = if (current <= 0L) instant else (current * 0.7 + instant * 0.3).toLong()
        updateEtaEstimate()
    }

    private fun recordProgress(p: Int) {
        updateEtaEstimate()
    }

    private fun updateEtaEstimate() {
        val speed = _speedFlow.value
        val progress = progress
        if (speed <= 0L || progress <= 0 || startedAtMs == 0L) {
            _etaSeconds.value = -1L
            return
        }
        val elapsedSec = (System.currentTimeMillis() - startedAtMs) / 1000.0
        if (elapsedSec < 1.0) {
            _etaSeconds.value = -1L
            return
        }
        // Average-rate estimate: remaining progress fraction of the whole job.
        val progressFraction = progress.toFloat() / 100f
        // Too early for a trustworthy estimate — hide it instead of showing a wild number.
        if (progressFraction < 0.05f) {
            _etaSeconds.value = -1L
            return
        }
        val remaining = elapsedSec * (1.0 - progressFraction) / progressFraction
        _etaSeconds.value = remaining.toLong().coerceAtLeast(1L)
    }

    var totalSize: Long = -1L

    enum class State(val value: Int) {
        NOT_DOWNLOADED(0),
        QUEUE(1),
        DOWNLOADING(2),
        DOWNLOADED(3),
        ERROR(4),
    }
}
