package com.dlv.beammp3.server

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class LocalAudioHttpServerTest {

    private val sampleMp3Bytes = ByteArray(1024) { index -> (index % 251).toByte() }
    private val sampleArtBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())

    private lateinit var server: LocalAudioHttpServer
    private var port: Int = -1

    @Before
    fun setUp() {
        server = LocalAudioHttpServer(
            audioResolver = { trackId ->
                when (trackId) {
                    "42" -> LocalAudioHttpServer.StreamResource(
                        contentLength = sampleMp3Bytes.size.toLong(),
                        mimeType = "audio/mpeg",
                        openStream = { ByteArrayInputStream(sampleMp3Bytes) }
                    )
                    "broken" -> LocalAudioHttpServer.StreamResource(
                        contentLength = 128L,
                        mimeType = "audio/mpeg",
                        openStream = { throw IllegalStateException("File unavailable") }
                    )
                    else -> null
                }
            },
            artworkResolver = { trackId ->
                if (trackId == "42") {
                    LocalAudioHttpServer.StreamResource(
                        contentLength = sampleArtBytes.size.toLong(),
                        mimeType = "image/jpeg",
                        openStream = { ByteArrayInputStream(sampleArtBytes) }
                    )
                } else {
                    null
                }
            }
        )
        port = server.start(bindAddress = "127.0.0.1", requestedPort = 0)
        assertTrue(port > 0)
        assertTrue(server.sessionToken.length == 32)
    }

    @After
    fun tearDown() {
        server.stop()
    }

    @Test
    fun getFullAudioReturns200WithCorsAndBytes() {
        val conn = open("http://127.0.0.1:$port${server.audioPath("42")}?g=1")
        assertEquals(200, conn.responseCode)
        assertEquals("audio/mpeg", conn.contentType)
        assertEquals("bytes", conn.getHeaderField("Accept-Ranges"))
        assertEquals("*", conn.getHeaderField("Access-Control-Allow-Origin"))
        assertTrue(conn.getHeaderField("Access-Control-Expose-Headers").orEmpty().contains("Content-Range"))
        assertEquals(sampleMp3Bytes.size, conn.contentLength)
        assertArrayEquals(sampleMp3Bytes, conn.inputStream.readBytes())
        conn.disconnect()
    }

    @Test
    fun getPartialRangeReturns206AndExactSlice() {
        val conn = open("http://127.0.0.1:$port${server.audioPath("42")}").apply {
            setRequestProperty("Range", "bytes=100-199")
        }
        assertEquals(206, conn.responseCode)
        assertEquals("bytes 100-199/1024", conn.getHeaderField("Content-Range"))
        assertEquals(100, conn.contentLength)
        assertArrayEquals(sampleMp3Bytes.copyOfRange(100, 200), conn.inputStream.readBytes())
        conn.disconnect()
    }

    @Test
    fun getOpenEndedRangeReturnsRemainder() {
        val conn = open("http://127.0.0.1:$port${server.audioPath("42")}").apply {
            setRequestProperty("Range", "bytes=900-")
        }
        assertEquals(206, conn.responseCode)
        assertEquals("bytes 900-1023/1024", conn.getHeaderField("Content-Range"))
        assertEquals(124, conn.contentLength)
        assertArrayEquals(sampleMp3Bytes.copyOfRange(900, 1024), conn.inputStream.readBytes())
        conn.disconnect()
    }

    @Test
    fun invalidRangeReturns416() {
        val conn = open("http://127.0.0.1:$port${server.audioPath("42")}").apply {
            setRequestProperty("Range", "bytes=5000-6000")
        }
        assertEquals(416, conn.responseCode)
        assertEquals("bytes */1024", conn.getHeaderField("Content-Range"))
        conn.disconnect()
    }

    @Test
    fun headRequestReturnsHeadersWithoutBody() {
        val conn = open("http://127.0.0.1:$port${server.audioPath("42")}", method = "HEAD")
        assertEquals(200, conn.responseCode)
        assertEquals(1024, conn.contentLength)
        assertEquals(0, conn.inputStream.readBytes().size)
        conn.disconnect()
    }

    @Test
    fun artworkEndpointReturnsImageBytes() {
        val conn = open("http://127.0.0.1:$port${server.artworkPath("42", "jpg")}")
        assertEquals(200, conn.responseCode)
        assertEquals("image/jpeg", conn.contentType)
        assertArrayEquals(sampleArtBytes, conn.inputStream.readBytes())
        conn.disconnect()
    }

    @Test
    fun unknownTrackReturns404() {
        val conn = open("http://127.0.0.1:$port${server.audioPath("999")}")
        assertEquals(404, conn.responseCode)
        conn.disconnect()
    }

    @Test
    fun missingOrWrongTokenReturns404() {
        val noToken = open("http://127.0.0.1:$port/audio/42.mp3")
        assertEquals(404, noToken.responseCode)
        noToken.disconnect()

        val wrongToken = open("http://127.0.0.1:$port/s/00000000000000000000000000000000/audio/42.mp3")
        assertEquals(404, wrongToken.responseCode)
        wrongToken.disconnect()
    }

    @Test
    fun brokenStreamReturns500() {
        val conn = open("http://127.0.0.1:$port${server.audioPath("broken")}")
        assertEquals(500, conn.responseCode)
        conn.disconnect()
    }

    @Test
    fun optionsPreflightReturns204WithCorsHeaders() {
        val conn = open("http://127.0.0.1:$port${server.audioPath("42")}", method = "OPTIONS")
        assertEquals(204, conn.responseCode)
        assertEquals("*", conn.getHeaderField("Access-Control-Allow-Origin"))
        assertTrue(conn.getHeaderField("Access-Control-Allow-Methods").orEmpty().contains("GET"))
        conn.disconnect()
    }

    @Test
    fun stopDuringIncomingConnectionsDoesNotThrowUncaught() {
        val uncaught = AtomicReference<Throwable?>(null)
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught.compareAndSet(null, e) }
        try {
            repeat(200) {
                val transientServer = LocalAudioHttpServer(audioResolver = { null })
                val p = transientServer.start(bindAddress = "127.0.0.1", requestedPort = 0)
                val keepConnecting = AtomicBoolean(true)
                val firstConnected = CountDownLatch(1)
                val connectors = List(2) {
                    Thread {
                        while (keepConnecting.get()) {
                            try {
                                Socket("127.0.0.1", p).use {
                                    firstConnected.countDown()
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }.apply { start() }
                }
                firstConnected.await(500, TimeUnit.MILLISECONDS)
                transientServer.stop()
                keepConnecting.set(false)
                connectors.forEach { it.join(1000) }
                if (uncaught.get() != null) return@repeat
            }
            assertNull("Expected no uncaught exception on server stop", uncaught.get())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    @Test
    fun excessiveHeadersReturn431() {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 3000
            val out = sock.getOutputStream()
            val req = buildString {
                append("GET ${server.audioPath("42")} HTTP/1.1\r\n")
                append("Host: 127.0.0.1\r\n")
                for (i in 1..80) {
                    append("X-Pad-$i: value\r\n")
                }
                append("\r\n")
            }
            out.write(req.toByteArray(StandardCharsets.US_ASCII))
            out.flush()
            val statusLine = sock.getInputStream().bufferedReader(StandardCharsets.US_ASCII).readLine().orEmpty()
            assertTrue("Expected HTTP 431, got: $statusLine", statusLine.contains("431"))
        }
    }

    @Test
    fun disallowedClientIpIsRejected() {
        val restrictedServer = LocalAudioHttpServer(
            audioResolver = {
                LocalAudioHttpServer.StreamResource(
                    contentLength = sampleMp3Bytes.size.toLong(),
                    mimeType = "audio/mpeg",
                    openStream = { ByteArrayInputStream(sampleMp3Bytes) }
                )
            }
        )
        try {
            val allowedOnly = InetAddress.getByName("192.0.2.1")
            val restrictedPort = restrictedServer.start(
                bindAddress = "127.0.0.1",
                requestedPort = 0,
                allowedClient = allowedOnly
            )
            Socket("127.0.0.1", restrictedPort).use { sock ->
                sock.soTimeout = 2000
                sock.getOutputStream().write(
                    "GET ${restrictedServer.audioPath("42")} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
                        .toByteArray(StandardCharsets.US_ASCII)
                )
                sock.getOutputStream().flush()
                val firstByte = try {
                    sock.getInputStream().read()
                } catch (_: Exception) {
                    -1
                }
                assertEquals("Expected immediate close for disallowed peer IP", -1, firstByte)
            }
        } finally {
            restrictedServer.stop()
        }
    }

    @Test
    fun serverBindsToRequestedAddressNotWildcard() {
        assertEquals("127.0.0.1", server.boundHostAddress)
        assertTrue(server.isRunning)
    }

    @Test
    fun slowHeaderSenderIsCutOffByDeadline() {
        val strictServer = LocalAudioHttpServer(
            audioResolver = {
                LocalAudioHttpServer.StreamResource(
                    contentLength = sampleMp3Bytes.size.toLong(),
                    mimeType = "audio/mpeg",
                    openStream = { ByteArrayInputStream(sampleMp3Bytes) }
                )
            },
            headerReadDeadlineMs = 300L
        )
        try {
            val strictPort = strictServer.start(bindAddress = "127.0.0.1", requestedPort = 0)
            Socket("127.0.0.1", strictPort).use { sock ->
                sock.soTimeout = 2000
                val out = sock.getOutputStream()
                val partial = "GET ${strictServer.audioPath("42")} HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                out.write(partial.toByteArray(StandardCharsets.US_ASCII))
                out.flush()
                // Drip one byte at a time without finishing headers; server must close past 300ms.
                var closed = false
                for (i in 0 until 10) {
                    Thread.sleep(100)
                    try {
                        out.write("X".toByteArray(StandardCharsets.US_ASCII))
                        out.flush()
                    } catch (_: Exception) {
                        closed = true
                        break
                    }
                    if (sock.getInputStream().available() > 0 || i >= 4) {
                        val b = try {
                            sock.getInputStream().read()
                        } catch (_: SocketTimeoutException) {
                            0
                        } catch (_: Exception) {
                            -1
                        }
                        if (b == -1) {
                            closed = true
                            break
                        }
                    }
                }
                assertTrue("Expected slow header sender to be cut off by deadline", closed)
            }
        } finally {
            strictServer.stop()
        }
    }

    @Test
    fun stopAbortsInProgressDownloadImmediately() {
        val firstChunkSent = CountDownLatch(1)
        val releaseBlockedStream = AtomicBoolean(false)
        val slowServer = LocalAudioHttpServer(
            audioResolver = {
                LocalAudioHttpServer.StreamResource(
                    contentLength = 10_000_000L,
                    mimeType = "audio/mpeg",
                    openStream = {
                        object : InputStream() {
                            private var sentFirst = false
                            override fun read(): Int = 0x42
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (!sentFirst) {
                                    sentFirst = true
                                    b[off] = 0x42
                                    firstChunkSent.countDown()
                                    return 1
                                }
                                // Ignore Thread.interrupt() so only closing the active client socket
                                // in stop() can abort the client's read.
                                while (!releaseBlockedStream.get()) {
                                    try {
                                        Thread.sleep(50)
                                    } catch (_: InterruptedException) {
                                    }
                                }
                                return -1
                            }
                        }
                    }
                )
            }
        )
        val slowPort = slowServer.start(bindAddress = "127.0.0.1", requestedPort = 0)
        val clientFinished = CountDownLatch(1)
        val reader = Thread {
            try {
                val conn = open("http://127.0.0.1:$slowPort${slowServer.audioPath("42")}")
                conn.inputStream.use { input ->
                    val buf = ByteArray(1024)
                    while (input.read(buf) >= 0) {
                        // Wait for server socket abort
                    }
                }
            } catch (_: Exception) {
                // Expected when stop() closes active socket
            } finally {
                clientFinished.countDown()
            }
        }.apply { start() }

        try {
            assertTrue("Expected stream to send initial bytes", firstChunkSent.await(2, TimeUnit.SECONDS))
            slowServer.stop()
            assertTrue(
                "Expected stop() to close active client socket immediately",
                clientFinished.await(1500, TimeUnit.MILLISECONDS)
            )
            assertFalse(slowServer.isRunning)
        } finally {
            releaseBlockedStream.set(true)
            reader.join(1000)
        }
    }

    @Test
    fun boundedConcurrencyCapsWorkersAndRejectsOverflow() {
        val idleSockets = mutableListOf<Socket>()
        var rejectedCount = 0
        try {
            // Fill all 8 worker slots with open idle connections.
            repeat(8) {
                val s = Socket("127.0.0.1", port)
                s.soTimeout = 2000
                idleSockets.add(s)
            }
            Thread.sleep(150)

            // Additional connections beyond the cap of 8 must be closed immediately.
            repeat(6) {
                Socket("127.0.0.1", port).use { overflow ->
                    overflow.soTimeout = 1000
                    try {
                        overflow.getOutputStream().write(
                            "GET ${server.audioPath("42")} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
                                .toByteArray(StandardCharsets.US_ASCII)
                        )
                        overflow.getOutputStream().flush()
                        if (overflow.getInputStream().read() == -1) {
                            rejectedCount++
                        }
                    } catch (_: Exception) {
                        rejectedCount++
                    }
                }
            }

            val workerThreads = Thread.getAllStackTraces().keys
                .count { it.name == "CastHttpWorker" && it.isAlive }
            assertTrue("Expected at most 8 CastHttpWorker threads, found $workerThreads", workerThreads <= 8)
            assertTrue("Expected overflow connections to be rejected, rejectedCount=$rejectedCount", rejectedCount > 0)
        } finally {
            idleSockets.forEach { try { it.close() } catch (_: Exception) {} }
        }
        // Allow worker threads to observe EOF and return to the pool before probing.
        Thread.sleep(150)
        // Server must still accept and serve valid requests after burst clears.
        val conn = open("http://127.0.0.1:$port${server.audioPath("42")}")
        assertEquals(200, conn.responseCode)
        conn.disconnect()
    }

    private fun open(url: String, method: String = "GET"): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 3000
            readTimeout = 3000
        }
    }
}
