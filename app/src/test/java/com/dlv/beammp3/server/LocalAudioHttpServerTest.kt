package com.dlv.beammp3.server

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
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
        port = server.start(0)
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
                val p = transientServer.start(0)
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

    private fun open(url: String, method: String = "GET"): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 3000
            readTimeout = 3000
        }
    }
}
