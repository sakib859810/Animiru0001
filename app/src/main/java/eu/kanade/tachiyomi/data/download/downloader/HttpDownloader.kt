package eu.kanade.tachiyomi.data.download.downloader

import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.ProgressListener
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.newCachelessCallWithProgress
import eu.kanade.tachiyomi.util.storage.renameOrCopyTo
import eu.kanade.tachiyomi.util.storage.saveTo
import eu.kanade.tachiyomi.util.storage.size
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import okhttp3.Headers
import okhttp3.OkHttpClient
import okio.Throttler
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.nio.file.FileSystemException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

data class DownloadFragment(
    val name: String,
    val url: String,
    val start: Long? = null,
    val end: Long? = null,
)

@Inject
@SingleIn(AppScope::class)
class HttpDownloader {
    suspend fun downloadFragment(
        headers: Headers?,
        client: OkHttpClient,
        fragment: DownloadFragment,
        listener: ProgressListener,
        throttler: Throttler?,
        destDir: UniFile,
        speedSink: ((bytesRead: Long, elapsedMs: Long) -> Unit)? = null,
    ): UniFile {
        return downloadFile(
            speedSink = speedSink,
            url = fragment.url,
            headersBuilder = { file ->
                val headersBuilder = (headers ?: Headers.EMPTY).newBuilder()
                if (fragment.start != null) {
                    val range = buildString {
                        append(fragment.start + file.length())
                        append('-')
                        fragment.end?.let {
                            append(it)
                        }
                    }

                    headersBuilder.set("Range", "bytes=$range")
                }
                headersBuilder.build()
            },
            client = client,
            listener = listener,
            throttler = throttler,
            destDir = destDir,
            fileName = fragment.name,
        )
    }

    suspend fun downloadFile(
        url: String,
        headersBuilder: (UniFile) -> Headers,
        client: OkHttpClient,
        listener: ProgressListener,
        throttler: Throttler?,
        destDir: UniFile,
        fileName: String,
        speedSink: ((bytesRead: Long, elapsedMs: Long) -> Unit)? = null,
    ): UniFile {
        val existingFile = destDir.findFile(fileName)
        if (existingFile?.exists() == true) {
            val fileSize = existingFile.size()
            listener.update(fileSize, fileSize, true)
            return existingFile
        }

        var lastBytes = 0L
        var lastTimeMs = System.currentTimeMillis()

        val speedAwareListener = object : ProgressListener {
            override fun update(bytesRead: Long, contentLength: Long, done: Boolean) {
                listener.update(bytesRead, contentLength, done)
                if (speedSink != null && bytesRead > lastBytes) {
                    val now = System.currentTimeMillis()
                    val elapsed = now - lastTimeMs
                    if (elapsed > 0) {
                        speedSink(bytesRead - lastBytes, elapsed)
                        lastBytes = bytesRead
                        lastTimeMs = now
                    }
                }
            }
        }

        return flow {
            val file = destDir.findFile("$fileName.tmp")
                ?: destDir.createFile("$fileName.tmp")!!
            // Avoid a first-sample spike for resumed downloads
            lastBytes = file.length()
            lastTimeMs = System.currentTimeMillis()

            val headers = headersBuilder(file)

            // Clone the client with a per-chunk read timeout so a stalled socket is detected
            // and auto-retried instead of hanging until the call timeout.
            val downloadClient = client.newBuilder()
                .readTimeout(READ_TIMEOUT_SECONDS.seconds)
                .build()

            try {
                downloadClient.newCachelessCallWithProgress(
                    request = GET(url, headers),
                    listener = speedAwareListener,
                    existingSize = file.length(),
                    throttler = throttler,
                )
                    .awaitSuccess()
                    .use { response ->
                        response.body.source().saveTo(
                            // If the server supports partial downloads (HTTP 206),
                            // append to the existing file.
                            // Otherwise, start from scratch and overwrite the file.
                            stream = file.openOutputStream(response.code == 206),
                        )
                        // The stream is flushed and closed in saveTo() above, so the
                        // partial file can be renamed atomically from here on.
                        if (!renameOrCopyTo(file, fileName)) {
                            throw IOException("Failed to finalize ${file.name}")
                        }
                    }
            } catch (e: HttpException) {
                if (e.code == 416 && file.exists() && file.length() != 0L) {
                    // Range not satisfiable with a non-empty partial file means the file
                    // already covers the requested range (e.g. a resume that finished
                    // before the attempt started). Treat it as complete — do NOT delete it.
                    renameOrCopyTo(file, fileName)
                    emit(destDir.findFile(fileName) ?: file)
                    return@flow
                }
                throw e
            }
            // Re-resolve the final file: the emitted UniFile must not point at a stale .tmp path.
            emit(destDir.findFile(fileName) ?: file)
        }
            // Retry up to 5 times with exponential backoff (3, 6, 12, 24 and 48 seconds) on
            // transient failures only: socket timeouts, connection resets or transient HTTP errors.
            // Resume is automatic: the Range header is recomputed from the partial file size on each attempt.
            .retryWhen { cause, attempt ->
                if (!isTransientFailure(cause)) return@retryWhen false
                if (attempt > MAX_RETRY_ATTEMPTS) return@retryWhen false
                delay((3L shl (attempt.toInt() - 1)).seconds)
                true
            }
            .first()
    }

    suspend fun downloadPlaylist(
        headers: Headers,
        client: OkHttpClient,
        playlist: String,
        fragments: List<DownloadFragment>,
        progress: ItemProgress,
        throttler: Throttler?,
        threadCount: Int,
        destDir: UniFile,
        name: String,
        ffmpegName: String,
        ffmpegType: String,
        speedSink: ((bytesRead: Long, elapsedMs: Long) -> Unit)? = null,
    ): String {
        val downloaded = destDir.listFiles().orEmpty().mapNotNull { it.name }.toHashSet()
        val fragmentQueue = ConcurrentLinkedQueue(fragments.filter { it.name !in downloaded })

        val totalItems = fragments.size
        val threadCount = threadCount.coerceIn(1, fragmentQueue.size.coerceAtLeast(1))

        val finished = AtomicInteger(totalItems - fragmentQueue.size)
        val downloading = ConcurrentHashMap<String, Float>()

        fun report() {
            if (totalItems == 0) {
                progress.report(1f)
                return
            }
            val prog = (finished.get() + downloading.values.sum()) / totalItems
            progress.report(prog)
        }

        report()

        coroutineScope {
            List(threadCount) {
                launch {
                    val job = currentCoroutineContext().job
                    while (isActive) {
                        val fragment = fragmentQueue.poll() ?: break
                        downloadFragment(
                            headers = headers,
                            client = client,
                            fragment = fragment,
                            speedSink = speedSink,
                            listener = object : ProgressListener {
                                override fun update(bytesRead: Long, contentLength: Long, done: Boolean) {
                                    job.ensureActive()
                                    if (contentLength > 0) {
                                        val progress = (bytesRead.toFloat() / contentLength).coerceIn(0f, 1f)
                                        downloading[fragment.name] = progress
                                        report()
                                    }
                                }
                            },
                            throttler = throttler,
                            destDir = destDir,
                        )
                        downloading[fragment.name] = 1f
                    }
                }
            }.joinAll()
        }

        destDir.findFile("$name-$ffmpegName")?.delete()
        val index = destDir.createFile("$name-$ffmpegName")!!
        index.openOutputStream().use { output ->
            output.write(playlist.toByteArray())
        }

        progress.report(1f)

        return listOf(
            "-extension_picky 0",
            "-allowed_extensions ALL",
            "-f",
            ffmpegType,
            "-i",
            "\"${index.filePath!!}\"",
        )
            .filter(String::isNotEmpty)
            .joinToString(" ")
    }
}

private fun isTransientFailure(cause: Throwable): Boolean {
    if (cause is CancellationException) return false
    var failure: Throwable? = cause
    while (failure != null) {
        when (failure) {
            is HttpException -> return failure.code in 500..599 || failure.code == 408 || failure.code == 429
            is SocketTimeoutException -> return true
            is ConnectException -> return true
            is SSLException -> return true
            is FileNotFoundException -> return false
            is FileSystemException -> return false
            is IOException -> return true
        }
        failure = failure.cause
    }
    return false
}

private const val READ_TIMEOUT_SECONDS = 25L
private const val MAX_RETRY_ATTEMPTS = 5
