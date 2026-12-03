package fr.tf1plus


import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URL

class TF1CastRelayTest {
    private val localhost = InetAddress.getByName("127.0.0.1")
    private fun request(url: String, method: String = "GET", body: ByteArray? = null, range: String? = null): Pair<Int, ByteArray> {
        val http = URL(url).openConnection() as HttpURLConnection
        if (range != null) http.setRequestProperty("Range", range)
        http.connectTimeout = 2000
        http.readTimeout = 2000
        http.requestMethod = method
        if (body != null) { http.doOutput = true; http.outputStream.use { it.write(body) } }
        return try {
            val code = http.responseCode
            code to ((if (code < 400) http.inputStream else http.errorStream)?.use { it.readBytes() } ?: byteArrayOf())
        } finally { http.disconnect() }
    }

    @Test fun `TV fetches modified manifest and receives opaque binary license`() {
        val challenge = byteArrayOf(0, 1, -1, 42)
        val license = byteArrayOf(-1, 0, 12)
        var calls = 0
        val events = java.util.concurrent.CopyOnWriteArrayList<TF1Diagnostics.Event>()
        val done = java.util.concurrent.CountDownLatch(1)
        val relay = TF1CastRelay(localhost, localhost, onEvent = {
            events += it
            if (it == TF1Diagnostics.Event.CAST_LICENSE_OK) done.countDown()
        })
        relay.use {
            val url = relay.add(castManifest, "https://cdn.test/dash.mpd") { incoming ->
                assertArrayEquals(challenge, incoming); calls++; license
            }
            val (status, manifest) = request(url)
            assertEquals(200, status)
            assertTrue(manifest.toString(Charsets.UTF_8).contains(url.replace("manifest.mpd", "license")))
            val (licenseStatus, received) = request(url.replace("manifest.mpd", "license"), "POST", challenge)
            assertEquals(200, licenseStatus)
            assertArrayEquals(license, received)
            assertEquals(1, calls)
            assertTrue(done.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(listOf(TF1Diagnostics.Event.MANIFEST, TF1Diagnostics.Event.LICENSE, TF1Diagnostics.Event.CAST_LICENSE_OK), events)
            assertEquals(404, request(url.replace("manifest.mpd", "missing"), "POST", challenge).first)
            assertEquals(1, calls)
            assertEquals(204, request(url.replace("manifest.mpd", "license"), "OPTIONS").first)
        }
        assertTrue(relay.isClosed)
    }

    @Test fun `evicting the oldest session reports its URL so cached links can be dropped`() {
        var time = 0L
        val evicted = mutableListOf<String>()
        TF1CastRelay(localhost, localhost, now = { time }, onEvict = { evicted += it }).use { relay ->
            val urls = (0 until 4).map { time++; relay.add(castManifest, "https://cdn.test/dash.mpd") { it } }
            assertTrue(evicted.isEmpty())
            time++
            val fifth = relay.add(castManifest, "https://cdn.test/dash.mpd") { it }
            assertEquals(listOf(urls.first()), evicted)
            assertEquals(404, request(urls.first()).first)
            assertEquals(200, request(fifth).first)
        }
    }

    @Test fun `license failure is observable without exposing upstream secrets`() {
        val events = java.util.concurrent.CopyOnWriteArrayList<TF1Diagnostics.Event>()
        TF1CastRelay(localhost, localhost, onEvent = { events += it }).use { relay ->
            val url = relay.add(castManifest, "https://cdn.test/dash.mpd") { error("sensitive upstream token") }
            val (status, body) = request(url.replace("manifest.mpd", "license"), "POST", byteArrayOf(1))
            assertEquals(502, status)
            assertTrue(body.isEmpty())
            assertEquals(listOf(TF1Diagnostics.Event.LICENSE, TF1Diagnostics.Event.LICENSE_FAILED), events)
        }
    }

    @Test fun `other network peers cannot use relay`() {
        TF1CastRelay(localhost, InetAddress.getByName("127.0.0.2")).use { relay ->
            val url = URL(relay.add(castManifest, "https://cdn.test/dash.mpd") { error("Unexpected license request") })
            Socket().use { socket ->
                socket.bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.3"), 0))
                socket.connect(java.net.InetSocketAddress(localhost, url.port))
                socket.soTimeout = 2000
                assertTrue(socket.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 403"))
            }
        }
    }

    @Test fun `expired sessions cannot request licenses`() {
        var time = 0L
        TF1CastRelay(localhost, localhost, { time }, 10).use { relay ->
            val url = relay.add(castManifest, "https://cdn.test/dash.mpd") { error("Unexpected license request") }
            time = 11
            assertEquals(404, request(url.replace("manifest.mpd", "license"), "POST", byteArrayOf(1)).first)
        }
    }

    @Test fun `oversized license requests are rejected before reading a body`() {
        TF1CastRelay(localhost, localhost).use { relay ->
            val url = URL(relay.add(castManifest, "https://cdn.test/dash.mpd") { error("Unexpected license request") })
            Socket(localhost, url.port).use { socket ->
                socket.soTimeout = 2000
                socket.getOutputStream().write("POST ${url.path.replace("manifest.mpd", "license")} HTTP/1.1\r\nHost: localhost\r\nContent-Length: 65537\r\n\r\n".toByteArray())
                assertTrue(socket.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 413"))
            }
        }
    }

    private fun rawStatus(url: URL, path: String): String = Socket(localhost, url.port).use { socket ->
        socket.soTimeout = 2000
        socket.getOutputStream().write("GET $path HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
        socket.getInputStream().bufferedReader().readLine()
    }

    @Test fun `relayed segments are streamed from the CDN directory with their range`() {
        MockWebServer().use { cdn ->
            val segment = ByteArray(200_000) { it.toByte() }
            cdn.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Type", "video/mp4")
                .setHeader("Content-Range", "bytes 0-199999/400000").setBody(Buffer().write(segment)))
            val events = java.util.concurrent.CopyOnWriteArrayList<TF1Diagnostics.Event>()
            TF1CastRelay(localhost, localhost, onEvent = { events += it }).use { relay ->
                val origin = cdn.url("/jwt-token/prod/vod/dash.mpd").toString()
                val url = relay.add(castManifest, origin, relayMedia = true) { it }
                val manifest = request(url).second.toString(Charsets.UTF_8)
                val media = url.replace("manifest.mpd", "media/")
                assertTrue(manifest.contains("<BaseURL>$media</BaseURL>"))
                assertFalse(manifest.contains("jwt-token"))
                val (status, body) = request(media + "track-7.m4s?v=1", range = "bytes=0-199999")
                assertEquals(206, status)
                assertArrayEquals(segment, body)
                val upstream = cdn.takeRequest()
                assertEquals("/jwt-token/prod/vod/track-7.m4s?v=1", upstream.path)
                assertEquals("bytes=0-199999", upstream.getHeader("Range"))
                assertTrue(events.contains(TF1Diagnostics.Event.MEDIA_RELAYED))
            }
        }
    }

    @Test fun `relayed segment paths cannot leave the CDN directory`() {
        MockWebServer().use { cdn ->
            TF1CastRelay(localhost, localhost).use { relay ->
                val url = URL(relay.add(castManifest, cdn.url("/token/vod/dash.mpd").toString(), relayMedia = true) { it })
                val media = url.path.replace("manifest.mpd", "media/")
                for (escape in listOf("../dash.mpd", "a/../../x", "%2e%2e/x", "/etc/passwd", "//other.test/x", "a\\..\\x")) {
                    assertTrue(escape, rawStatus(url, media + escape).startsWith("HTTP/1.1 400"))
                }
                assertEquals(0, cdn.requestCount)
            }
        }
    }

    @Test fun `refused segments keep their status and are reported once without the URL`() {
        MockWebServer().use { cdn ->
            repeat(2) { cdn.enqueue(MockResponse().setResponseCode(403)) }
            val errors = java.util.concurrent.CopyOnWriteArrayList<Exception>()
            TF1CastRelay(localhost, localhost, onMediaError = { errors += it }).use { relay ->
                val url = relay.add(castManifest, cdn.url("/token/vod/dash.mpd").toString(), relayMedia = true) { it }
                repeat(2) { assertEquals(403, request(url.replace("manifest.mpd", "media/init.mp4")).first) }
                assertEquals(1, errors.size)
                assertEquals(403, (errors.single() as TF1HttpException).status)
            }
        }
    }

    @Test fun `sessions that do not relay media expose no media path`() {
        TF1CastRelay(localhost, localhost).use { relay ->
            val url = relay.add(castManifest, "https://cdn.test/dash.mpd") { it }
            assertEquals(404, request(url.replace("manifest.mpd", "media/init.mp4")).first)
        }
    }
}
