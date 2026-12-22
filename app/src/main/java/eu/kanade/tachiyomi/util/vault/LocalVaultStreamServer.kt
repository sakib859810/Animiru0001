package eu.kanade.tachiyomi.util.vault

import android.content.Context
import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.min

/**
 * Single-process localhost-only HTTP server used to stream a `.avlt` Vault file to mpv.
 *
 * The clear media bytes exist only in bounded in-memory buffers; nothing is written to disk.
 * Every request reverses the 4096-byte XOR header obfuscation on the fly. Tokens are one-time
 * capabilities that are invalidated when the Vault locks.
 */
object LocalVaultStreamServer {
    private val lock = Any()
    private val tokens = ConcurrentHashMap<String, VaultMediaRecord>()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workers = newWorkers()
    private var appContext: Context? = null
    private var port: Int = 0

    fun urlForEpisode(context: Context, episodeId: Long): String {
        val security = VaultSecurity(context.applicationContext)
        check(security.isUnlocked) { "Vault is locked" }
        val record = security.vaultRecordForEpisode(episodeId) ?: error("No Vault copy exists for this episode")
        val tokenBytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        val token = Base64.encodeToString(tokenBytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        tokenBytes.fill(0)
        synchronized(lock) {
            tokens[token] = record
            ensureServer(context.applicationContext)
        }
        return "http://127.0.0.1:$port/v/$token"
    }

    private fun newWorkers() = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "vault-stream-worker").apply { isDaemon = true }
    }

    private fun ensureServer(context: Context) {
        if (server?.isClosed == false) return
        appContext = context
        workers.shutdownNow()
        workers = newWorkers()
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8)
        }
        server = socket
        port = socket.localPort
        acceptThread = Thread({
            while (!socket.isClosed) {
                try {
                    val client = socket.accept()
                    if (client.inetAddress.isLoopbackAddress) {
                        sockets += client
                        workers.execute { handle(client) }
                    } else {
                        client.close()
                    }
                } catch (_: Exception) {
                    if (!socket.isClosed) stopAll()
                }
            }
        }, "vault-stream-accept").apply { isDaemon = true }.also(Thread::start)
    }

    private fun handle(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = 15_000
                val input = BufferedInputStream(client.getInputStream())
                val output = BufferedOutputStream(client.getOutputStream())
                val request = readHeaders(input) ?: return
                val requestLine = request.firstOrNull().orEmpty()
                val path = requestLine.split(' ').getOrNull(1).orEmpty()
                val token = path.substringAfterLast('/')
                val record = tokens[token] ?: run { respond(output, 404, "Not Found"); return }
                val context = appContext ?: run { respond(output, 503, "Unavailable"); return }
                val security = VaultSecurity(context)
                if (!security.isUnlocked) { respond(output, 403, "Locked"); return }
                val file = runCatching { security.getVaultMediaFile(record) }.getOrElse {
                    respond(output, 404, "Not Found")
                    return
                }
                val total = file.length()
                if (total <= 0L) { respond(output, 404, "Not Found"); return }
                val rangeHeader = request.drop(1).firstOrNull { it.startsWith("range:", ignoreCase = true) }
                    ?.substringAfter(':')?.trim()
                val range = parseRange(rangeHeader, total)
                if (rangeHeader != null && range == null) {
                    output.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    output.flush()
                    return
                }
                val (start, end) = range ?: (0L to total - 1)
                val length = end - start + 1
                val mime = mimeType(record.originalExtension)
                val status = if (range == null) "200 OK" else "206 Partial Content"
                val headers = buildString {
                    append("HTTP/1.1 $status\r\n")
                    append("Content-Type: $mime\r\nAccept-Ranges: bytes\r\nContent-Length: $length\r\n")
                    if (range != null) append("Content-Range: bytes $start-$end/$total\r\n")
                    append("Cache-Control: no-store\r\nConnection: close\r\n\r\n")
                }
                output.write(headers.toByteArray(Charsets.US_ASCII))
                output.flush()
                if (requestLine.startsWith("HEAD ")) return

                val key = security.createStreamXorKey()
                try {
                    RandomAccessFile(file, "r").use { media ->
                        media.seek(start)
                        val buffer = ByteArray(32 * 1024)
                        var position = start
                        var remaining = length
                        while (remaining > 0L) {
                            check(security.isUnlocked && tokens.containsKey(token)) { "Vault session expired" }
                            val read = media.read(buffer, 0, min(buffer.size.toLong(), remaining).toInt())
                            if (read < 0) break
                            val xorCount = min(read.toLong(), (VaultSecurity.HEADER_BYTES - position).coerceAtLeast(0L)).toInt()
                            for (i in 0 until xorCount) buffer[i] = (buffer[i].toInt() xor key[((position + i) % key.size).toInt()].toInt()).toByte()
                            output.write(buffer, 0, read)
                            buffer.fill(0, 0, read)
                            position += read
                            remaining -= read
                        }
                        output.flush()
                    }
                } finally { key.fill(0) }
            } catch (_: Exception) {
                // A seek, disconnect, or Vault lock terminates only this response.
            } finally { sockets.remove(client) }
        }
    }

    private fun readHeaders(input: BufferedInputStream): List<String>? {
        val lines = ArrayList<String>(16)
        var current = StringBuilder()
        while (lines.size < 100) {
            val byte = input.read()
            if (byte < 0) return null
            if (byte == '\n'.code) {
                val line = current.toString().trimEnd('\r')
                current = StringBuilder()
                if (line.isEmpty()) return lines
                lines += line
            } else if (current.length < 8192) current.append(byte.toChar())
        }
        return null
    }

    private fun parseRange(header: String?, length: Long): Pair<Long, Long>? {
        if (header == null) return null
        if (!header.startsWith("bytes=")) return null
        val value = header.substringAfter('=').substringBefore(',').trim()
        val startText = value.substringBefore('-', "")
        val endText = value.substringAfter('-', "")
        if (startText.isEmpty()) {
            val suffix = endText.toLongOrNull()?.takeIf { it > 0 } ?: return null
            return (length - suffix).coerceAtLeast(0L) to length - 1
        }
        val start = startText.toLongOrNull()?.takeIf { it >= 0 && it < length } ?: return null
        val end = endText.toLongOrNull()?.coerceAtMost(length - 1) ?: (length - 1)
        if (end < start) return null
        return start to end
    }

    private fun respond(output: BufferedOutputStream, code: Int, message: String) {
        val body = message.toByteArray(Charsets.UTF_8)
        output.write("HTTP/1.1 $code $message\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun mimeType(extension: String): String = when (extension.lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        else -> "application/octet-stream"
    }

    /** Invalidates every token and every in-flight stream; called on Vault auto-lock. */
    fun stopAll() = synchronized(lock) {
        tokens.clear()
        sockets.toList().forEach { runCatching { it.close() } }
        sockets.clear()
        runCatching { server?.close() }
        server = null
        port = 0
        acceptThread = null
        workers.shutdownNow()
        appContext = null
    }
}
