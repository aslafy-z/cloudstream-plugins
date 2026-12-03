package fr.m6plus.cast

import fr.m6plus.diagnostics.M6Diagnostics
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local, TV-scoped manifest/license relay. Media segments are fetched directly from the CDN, unless
 * a session relays media: the TV then fetches them from the phone, which fetches them from the CDN.
 */
internal class M6CastRelay(
    private val bindAddress: InetAddress,
    private val peerAddress: InetAddress,
    private val now: () -> Long = System::nanoTime,
    private val ttlNanos: Long = TimeUnit.HOURS.toNanos(6),
    private val onEvent: (M6Diagnostics.Event) -> Unit = {},
    /** Receives the manifest URL of a session dropped to make room, so cached links to it can be invalidated. */
    private val onEvict: (String) -> Unit = {},
    /** Receives the HTTP status of each relayed session's first failed segment, or null for a network error. */
    private val onMediaError: (Int?) -> Unit = {},
    /** Sent with relayed segment requests, for a CDN that expects the client the manifest was fetched with. */
    private val mediaUserAgent: String? = null,
    private val media: OkHttpClient = defaultMediaClient,
) : Closeable {
    private class Session(
        val manifest: ByteArray,
        val license: (ByteArray) -> ByteArray,
        /** CDN directory segments are fetched from, or null when the TV fetches them itself. */
        val mediaBase: String?,
        @Volatile var touched: Long,
    ) {
        val mediaRelayed = AtomicBoolean()
        val mediaFailed = AtomicBoolean()
    }
    private val daemon = ThreadFactory { job -> Thread(job, "M6Cast").apply { isDaemon = true } }
    // Relayed media holds a worker for each segment download: audio, video, text, manifest and license overlap.
    private val workers = ThreadPoolExecutor(0, 8, 30, TimeUnit.SECONDS, ArrayBlockingQueue(16), daemon)
    private val expiry = Executors.newSingleThreadScheduledExecutor(daemon)
    private val sessions = ConcurrentHashMap<String, Session>()
    private val server = ServerSocket(0, 16, bindAddress)
    val isClosed: Boolean get() = server.isClosed
    private val base = "http://${bindAddress.hostAddress}:${server.localPort}"

    init {
        daemon.newThread {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                try { workers.execute { socket.use(::serve) } }
                catch (_: RejectedExecutionException) { socket.close() }
            }
        }.start()
        expiry.scheduleWithFixedDelay({
            val time = now()
            sessions.entries.removeAll { time - it.value.touched > ttlNanos }
            if (sessions.isEmpty()) close()
        }, 1, 1, TimeUnit.MINUTES)
    }

    @Synchronized fun add(xml: String, origin: String, relayMedia: Boolean = false, license: (ByteArray) -> ByteArray): String {
        check(!isClosed) { "The Chromecast session has ended." }
        val id = UUID.randomUUID().toString()
        val rewritten = M6CastManifest.rewrite(xml, origin, "$base/$id/license",
            if (relayMedia) "$base/$id/media/" else null)
        if (sessions.size >= 4) sessions.entries.minByOrNull { it.value.touched }?.let {
            sessions.remove(it.key)
            onEvict("$base/${it.key}/manifest.mpd")
        }
        sessions[id] = Session(rewritten.manifest, license,
            rewritten.mediaBase.toString().takeIf { relayMedia }, now())
        return "$base/$id/manifest.mpd"
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 10_000
        try {
            if (socket.inetAddress != peerAddress && socket.inetAddress != bindAddress) {
                onEvent(M6Diagnostics.Event.PEER_REJECTED)
                reply(socket, 403); return
            }
            val fromTV = socket.inetAddress == peerAddress
            val input = DataInputStream(socket.getInputStream())
            val first = line(input)?.split(' ') ?: return
            if (first.size != 3 || !first[2].startsWith("HTTP/1.")) { reply(socket, 400); return }
            val headers = HashMap<String, String>()
            var size = 0
            while (true) {
                val header = line(input) ?: return
                size += header.length + 2
                if (size > 16_384) { reply(socket, 431); return }
                if (header.isEmpty()) break
                val colon = header.indexOf(':')
                if (colon <= 0) { reply(socket, 400); return }
                val key = header.substring(0, colon).lowercase()
                if (headers.put(key, header.substring(colon + 1).trim()) != null && key == "content-length") {
                    reply(socket, 400); return
                }
            }
            if ("transfer-encoding" in headers) { reply(socket, 400); return }
            val target = first[1]
            val path = target.substringBefore('?').split('/')
            val session = path.getOrNull(1)?.let(sessions::get)
            if (path.size < 3 || session == null || now() - session.touched > ttlNanos) { reply(socket, 404); return }
            val resource = path[2]
            val isMedia = resource == "media" && path.size > 3 && session.mediaBase != null
            if (!isMedia && (path.size != 3 || (resource != "manifest.mpd" && resource != "license"))) {
                reply(socket, 404); return
            }
            session.touched = now()
            when {
                first[0] == "OPTIONS" -> reply(socket, 204)
                isMedia && first[0] in setOf("GET", "HEAD") ->
                    relayMedia(socket, session, target.substringAfter("/media/"), headers["range"], first[0] == "HEAD")
                resource == "manifest.mpd" && first[0] in setOf("GET", "HEAD") -> {
                    if (fromTV) onEvent(M6Diagnostics.Event.MANIFEST)
                    reply(socket, 200, session.manifest, "application/dash+xml", first[0] == "HEAD")
                }
                resource == "license" && first[0] == "POST" -> {
                    val length = headers["content-length"]?.toIntOrNull()
                    if (length == null || length <= 0 || length > 65_536) { reply(socket, 413); return }
                    val challenge = ByteArray(length).also(input::readFully)
                    if (fromTV) onEvent(M6Diagnostics.Event.LICENSE)
                    val license = try { session.license(challenge) } catch (_: Exception) {
                        if (fromTV) onEvent(M6Diagnostics.Event.LICENSE_FAILED)
                        reply(socket, 502); return
                    }
                    reply(socket, 200, license)
                    if (fromTV) onEvent(M6Diagnostics.Event.LICENSE_OK)
                }
                else -> reply(socket, 405)
            }
        } catch (_: Exception) { /* Closed, malformed or timed-out client; never log session data. */ }
    }

    /** Streams one segment from the session's CDN directory; nothing outside it is reachable. */
    private fun relayMedia(socket: Socket, session: Session, reference: String, range: String?, head: Boolean) {
        val mediaBase = session.mediaBase ?: return reply(socket, 404)
        if (reference.isEmpty() || reference.split('/', '?').any { it == ".." || it == "." } ||
            reference.startsWith("/") || '\\' in reference || reference.contains("%2e", ignoreCase = true) ||
            reference.contains("%2f", ignoreCase = true) || reference.contains("%5c", ignoreCase = true)) {
            return reply(socket, 400)
        }
        val upstream = try { URI(mediaBase).resolve(URI(reference)).normalize().toString() }
            catch (_: Exception) { return reply(socket, 400) }
        if (!upstream.startsWith(mediaBase)) return reply(socket, 400)
        val request = Request.Builder().url(upstream).apply {
            if (head) head()
            mediaUserAgent?.let { header("User-Agent", it) }
            if (range != null && RANGE.matches(range)) header("Range", range)
        }.build()
        val response = try { media.newCall(request).execute() } catch (_: IOException) {
            if (session.mediaFailed.compareAndSet(false, true)) onMediaError(null)
            return reply(socket, 502)
        }
        response.use {
            if (response.code !in setOf(200, 206)) {
                if (session.mediaFailed.compareAndSet(false, true)) onMediaError(response.code)
                return reply(socket, if (response.code in 400..599) response.code else 502)
            }
            val extra = buildString {
                response.header("Content-Range")?.takeIf { CONTENT_RANGE.matches(it) }?.let { append("Content-Range: $it\r\n") }
                append("Accept-Ranges: bytes\r\n")
            }
            val type = response.header("Content-Type")?.takeIf { MIME.matches(it) } ?: "application/octet-stream"
            val length = response.body?.contentLength()?.takeIf { it >= 0 }
            if (session.mediaRelayed.compareAndSet(false, true)) onEvent(M6Diagnostics.Event.MEDIA_RELAYED)
            val out = socket.getOutputStream()
            out.write(head(response.code, type, length, extra).toByteArray(Charsets.US_ASCII))
            if (!head) response.body?.byteStream()?.use { it.copyTo(out, 64 * 1024) }
            out.flush()
        }
    }

    private fun line(input: DataInputStream): String? {
        val bytes = ArrayList<Byte>()
        while (bytes.size < 4096) {
            val next = input.read()
            if (next == -1) return null
            if (next == 10) return bytes.toByteArray().toString(Charsets.US_ASCII).trimEnd('\r')
            bytes.add(next.toByte())
        }
        throw IOException("HTTP header too long")
    }

    /** Without a length, the body ends when the connection closes, which HTTP/1.1 allows. */
    private fun head(status: Int, type: String, length: Long?, extra: String = ""): String =
        "HTTP/1.1 $status Response\r\nContent-Type: $type\r\n" +
            (if (length != null) "Content-Length: $length\r\n" else "") + extra +
            "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, HEAD, POST, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: *\r\nAccess-Control-Allow-Private-Network: true\r\n" +
            "Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"

    private fun reply(socket: Socket, status: Int, body: ByteArray = byteArrayOf(), type: String = "application/octet-stream", head: Boolean = false) {
        socket.getOutputStream().apply {
            write(head(status, type, body.size.toLong()).toByteArray(Charsets.US_ASCII))
            if (!head) write(body)
            flush()
        }
    }

    override fun close() {
        sessions.clear()
        server.close()
        workers.shutdownNow()
        expiry.shutdownNow()
    }

    private companion object {
        val RANGE = Regex("bytes=\\d*-\\d*")
        val CONTENT_RANGE = Regex("bytes (\\d+-\\d+|\\*)/(\\d+|\\*)")
        val MIME = Regex("[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+(;[ A-Za-z0-9=.+\"-]*)?")

        /** Segments stay on HTTPS: a redirect may change host but never downgrade to HTTP. */
        val defaultMediaClient: OkHttpClient by lazy {
            OkHttpClient.Builder().followSslRedirects(false)
                .connectTimeout(12, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
        }
    }
}
