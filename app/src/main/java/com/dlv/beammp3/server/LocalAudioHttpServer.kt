package com.dlv.beammp3.server

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, zero-dependency HTTP/1.1 streaming server with full Byte-Range (206) support.
 *
 * Chromecast devices cannot read Android content:// URIs directly; they stream media over HTTP
 * from the phone's Wi-Fi IP address. This server exposes tokenized endpoints per session:
 *   - GET/HEAD /s/<token>/audio/<trackId>.mp3   -> audio stream with byte-range seeking
 *   - GET/HEAD /s/<token>/artwork/<trackId>.jpg -> optional album artwork image
 *
 * Security hardening:
 *   - Binds only to the specified local Wi-Fi address (never 0.0.0.0).
 *   - Optionally restricts connections to the connected Chromecast's IP address.
 *   - Caps concurrent connections, header count, total header size, and header read duration.
 *   - Immediately closes active client sockets on stop().
 */
class LocalAudioHttpServer(
    private val audioResolver: (trackId: String) -> StreamResource?,
    private val artworkResolver: (trackId: String) -> StreamResource? = { null },
    private val headerReadDeadlineMs: Long = HEADER_READ_DEADLINE_MS
) {

    data class StreamResource(
        val contentLength: Long,
        val mimeType: String,
        val openStream: () -> InputStream
    )

    private val running = AtomicBoolean(false)
    private val secureRandom = SecureRandom()
    private val activeClients = ConcurrentHashMap.newKeySet<Socket>()

    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var acceptThread: Thread? = null
    @Volatile
    private var workerPool: ExecutorService? = null
    @Volatile
    private var boundAddress: String = ""
    @Volatile
    private var allowedClientAddress: InetAddress? = null
    @Volatile
    var sessionToken: String = ""
        private set

    val port: Int
        get() = serverSocket?.localPort ?: -1

    val boundHostAddress: String?
        get() = serverSocket?.inetAddress?.hostAddress

    val isRunning: Boolean
        get() = running.get() && serverSocket?.isClosed == false

    fun audioPath(trackId: String): String = "/s/$sessionToken/audio/$trackId.mp3"

    fun artworkPath(trackId: String, extension: String = "jpg"): String =
        "/s/$sessionToken/artwork/$trackId.$extension"

    @Synchronized
    fun start(
        bindAddress: String = "127.0.0.1",
        requestedPort: Int = 0,
        allowedClient: InetAddress? = null
    ): Int {
        if (isRunning) {
            if (boundAddress == bindAddress && allowedClientAddress == allowedClient) {
                return port
            }
            stop()
        }

        sessionToken = generateToken()
        boundAddress = bindAddress
        allowedClientAddress = allowedClient

        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName(bindAddress), requestedPort), 16)
        }
        serverSocket = socket

        val threadFactory = ThreadFactory { r ->
            Thread(r, "CastHttpWorker").apply { isDaemon = true }
        }
        val pool = ThreadPoolExecutor(
            2,
            MAX_CONCURRENT_CONNECTIONS,
            30L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            threadFactory
        )
        workerPool = pool
        running.set(true)

        val thread = Thread({
            try {
                while (running.get() && !socket.isClosed) {
                    try {
                        val client = socket.accept()
                        val expectedPeer = allowedClientAddress
                        if (expectedPeer != null && client.inetAddress != expectedPeer) {
                            closeQuietly(client)
                            continue
                        }
                        try {
                            pool.execute { handleClient(client) }
                        } catch (_: RejectedExecutionException) {
                            closeQuietly(client)
                            if (!running.get()) break
                        }
                    } catch (_: SocketException) {
                        // Expected when stop() closes the ServerSocket or Wi-Fi drops.
                        break
                    } catch (_: IOException) {
                        if (!running.get()) break
                    }
                }
            } finally {
                // Ensure abnormal exit (e.g. Wi-Fi drop tearing down the interface) marks
                // the server stopped so the next start() rebinds cleanly on reconnect.
                synchronized(this@LocalAudioHttpServer) {
                    if (serverSocket === socket) {
                        stop()
                    }
                }
            }
        }, "CastHttpAccept").apply { isDaemon = true }
        acceptThread = thread
        thread.start()

        return socket.localPort
    }

    @Synchronized
    fun stop() {
        running.set(false)
        sessionToken = ""
        boundAddress = ""
        allowedClientAddress = null
        try {
            serverSocket?.close()
        } catch (_: IOException) {
            // Ignore close errors.
        }
        serverSocket = null

        // Cut off any active client transfers immediately.
        for (client in activeClients) {
            closeQuietly(client)
        }
        activeClients.clear()

        workerPool?.shutdownNow()
        workerPool = null
        acceptThread = null
    }

    private fun handleClient(socket: Socket) {
        activeClients.add(socket)
        try {
            socket.use { client ->
                try {
                    client.soTimeout = SOCKET_READ_TIMEOUT_MS
                    client.tcpNoDelay = true
                    val input = BufferedInputStream(client.getInputStream())
                    val output = BufferedOutputStream(client.getOutputStream(), BUFFER_SIZE)

                    val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(headerReadDeadlineMs)
                    val requestLine = readAsciiLine(input, deadlineNanos) ?: return
                    if (requestLine.length >= MAX_HEADER_LINE_LENGTH) {
                        sendSimpleResponse(output, 431, "Request Header Fields Too Large")
                        return
                    }
                    val parts = requestLine.split(' ')
                    if (parts.size < 2) {
                        sendSimpleResponse(output, 400, "Bad Request")
                        return
                    }

                    val method = parts[0].uppercase(Locale.US)
                    val rawPath = parts[1].substringBefore('?')

                    val headers = mutableMapOf<String, String>()
                    var headerCount = 0
                    var totalHeaderBytes = requestLine.length
                    while (true) {
                        val line = readAsciiLine(input, deadlineNanos) ?: break
                        if (line.isEmpty()) break
                        headerCount++
                        totalHeaderBytes += line.length
                        if (headerCount > MAX_HEADERS || totalHeaderBytes > MAX_TOTAL_HEADER_BYTES) {
                            sendSimpleResponse(output, 431, "Request Header Fields Too Large")
                            return
                        }
                        val colonIndex = line.indexOf(':')
                        if (colonIndex > 0) {
                            val name = line.substring(0, colonIndex).trim().lowercase(Locale.US)
                            val value = line.substring(colonIndex + 1).trim()
                            headers[name] = value
                        }
                    }

                    if (method == "OPTIONS") {
                        sendCorsPreflight(output)
                        return
                    }

                    if (method != "GET" && method != "HEAD") {
                        sendSimpleResponse(output, 405, "Method Not Allowed")
                        return
                    }

                    val resource = resolveResource(rawPath)
                    if (resource == null) {
                        sendSimpleResponse(output, 404, "Not Found")
                        return
                    }

                    serveResource(
                        output = output,
                        resource = resource,
                        rangeHeader = headers["range"],
                        headOnly = (method == "HEAD")
                    )
                } catch (_: IOException) {
                    // Chromecast frequently aborts connections on seek/skip; ignore cleanly.
                } catch (_: Exception) {
                    // Prevent unexpected runtime exceptions from crashing worker threads.
                }
            }
        } finally {
            activeClients.remove(socket)
        }
    }

    private fun resolveResource(path: String): StreamResource? {
        val expectedToken = sessionToken
        if (expectedToken.isEmpty() || !path.startsWith("/s/")) return null

        val afterPrefix = path.removePrefix("/s/")
        val slashIndex = afterPrefix.indexOf('/')
        if (slashIndex <= 0) return null

        val providedToken = afterPrefix.substring(0, slashIndex)
        if (!MessageDigest.isEqual(
                providedToken.toByteArray(StandardCharsets.US_ASCII),
                expectedToken.toByteArray(StandardCharsets.US_ASCII)
            )
        ) {
            return null
        }

        val resourcePath = afterPrefix.substring(slashIndex)
        return when {
            resourcePath.startsWith("/audio/") -> {
                val trackId = resourcePath.removePrefix("/audio/").substringBefore('.')
                if (trackId.isBlank()) null else audioResolver(trackId)
            }
            resourcePath.startsWith("/artwork/") -> {
                val trackId = resourcePath.removePrefix("/artwork/").substringBefore('.')
                if (trackId.isBlank()) null else artworkResolver(trackId)
            }
            else -> null
        }
    }

    private fun generateToken(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        val hex = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            hex.append(String.format(Locale.US, "%02x", b))
        }
        return hex.toString()
    }

    private fun serveResource(
        output: OutputStream,
        resource: StreamResource,
        rangeHeader: String?,
        headOnly: Boolean
    ) {
        val safeMimeType = sanitizeHeaderValue(resource.mimeType).ifBlank { "application/octet-stream" }
        val totalLength = resource.contentLength

        // If length is unknown, stream full response without range framing.
        if (totalLength < 0L) {
            val stream = if (headOnly) {
                null
            } else {
                try {
                    resource.openStream()
                } catch (_: Exception) {
                    sendSimpleResponse(output, 500, "Internal Server Error")
                    return
                }
            }
            val headerBlock = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: $safeMimeType\r\n")
                append("Accept-Ranges: none\r\n")
                appendCorsHeaders()
                append("Connection: close\r\n\r\n")
            }
            try {
                output.write(headerBlock.toByteArray(StandardCharsets.US_ASCII))
                output.flush()
                stream?.use { it.copyTo(output, BUFFER_SIZE) }
                output.flush()
            } finally {
                try {
                    stream?.close()
                } catch (_: IOException) {
                }
            }
            return
        }

        val byteRange = if (rangeHeader != null) {
            parseRangeHeader(rangeHeader, totalLength)
        } else {
            null
        }

        if (rangeHeader != null && byteRange == null) {
            val headerBlock = buildString {
                append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                append("Content-Range: bytes */$totalLength\r\n")
                appendCorsHeaders()
                append("Content-Length: 0\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(headerBlock.toByteArray(StandardCharsets.US_ASCII))
            output.flush()
            return
        }

        val start = byteRange?.first ?: 0L
        val end = byteRange?.last ?: (totalLength - 1L).coerceAtLeast(0L)
        val contentLength = if (totalLength == 0L) 0L else (end - start + 1L)

        val stream = if (!headOnly && contentLength > 0L) {
            try {
                resource.openStream().also { seekStream(it, start) }
            } catch (_: Exception) {
                sendSimpleResponse(output, 500, "Internal Server Error")
                return
            }
        } else {
            null
        }

        val headerBlock = buildString {
            if (byteRange != null) {
                append("HTTP/1.1 206 Partial Content\r\n")
                append("Content-Range: bytes $start-$end/$totalLength\r\n")
            } else {
                append("HTTP/1.1 200 OK\r\n")
            }
            append("Content-Type: $safeMimeType\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: $contentLength\r\n")
            appendCorsHeaders()
            append("Connection: close\r\n\r\n")
        }
        try {
            output.write(headerBlock.toByteArray(StandardCharsets.US_ASCII))
            output.flush()
            stream?.use { copyRange(it, output, contentLength) }
            output.flush()
        } finally {
            try {
                stream?.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun sendCorsPreflight(output: OutputStream) {
        val headerBlock = buildString {
            append("HTTP/1.1 204 No Content\r\n")
            appendCorsHeaders()
            append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Range, Content-Type, Origin, Accept\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headerBlock.toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    private fun sendSimpleResponse(output: OutputStream, statusCode: Int, reason: String) {
        val body = "$statusCode $reason\n".toByteArray(StandardCharsets.UTF_8)
        val headerBlock = buildString {
            append("HTTP/1.1 $statusCode $reason\r\n")
            append("Content-Type: text/plain; charset=utf-8\r\n")
            append("Content-Length: ${body.size}\r\n")
            appendCorsHeaders()
            append("Connection: close\r\n\r\n")
        }
        output.write(headerBlock.toByteArray(StandardCharsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun StringBuilder.appendCorsHeaders() {
        append("Access-Control-Allow-Origin: *\r\n")
        append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n")
    }

    private fun sanitizeHeaderValue(value: String): String {
        return value.replace("\r", "").replace("\n", "").trim()
    }

    private fun seekStream(input: InputStream, offset: Long) {
        if (offset <= 0L) return
        var remaining = offset
        val skipBuffer = ByteArray(8192)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = input.read(skipBuffer, 0, minOf(remaining, skipBuffer.size.toLong()).toInt())
                if (read < 0) throw EOFException("Unexpected EOF while seeking to $offset")
                remaining -= read
            }
        }
    }

    private fun copyRange(input: InputStream, output: OutputStream, bytesToCopy: Long) {
        val buffer = ByteArray(BUFFER_SIZE)
        var remaining = bytesToCopy
        while (remaining > 0L && running.get()) {
            val chunk = minOf(remaining, buffer.size.toLong()).toInt()
            val read = input.read(buffer, 0, chunk)
            if (read < 0) break
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun readAsciiLine(input: InputStream, deadlineNanos: Long): String? {
        val sb = StringBuilder(128)
        while (true) {
            if (System.nanoTime() > deadlineNanos) {
                throw IOException("Header read deadline exceeded")
            }
            val ch = input.read()
            if (ch == -1) {
                return if (sb.isEmpty()) null else sb.toString()
            }
            if (ch == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            if (sb.length >= MAX_HEADER_LINE_LENGTH) {
                throw IOException("Header line exceeds maximum length")
            }
            sb.append(ch.toChar())
        }
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    companion object {
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_HEADER_LINE_LENGTH = 4096
        private const val MAX_HEADERS = 64
        private const val MAX_TOTAL_HEADER_BYTES = 16 * 1024
        private const val MAX_CONCURRENT_CONNECTIONS = 8
        private const val SOCKET_READ_TIMEOUT_MS = 10_000
        private const val HEADER_READ_DEADLINE_MS = 5_000L

        internal fun parseRangeHeader(header: String, totalLength: Long): LongRange? {
            if (totalLength <= 0L) return null
            val trimmed = header.trim()
            if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null

            val spec = trimmed.substring(6).substringBefore(',').trim()
            val dashIndex = spec.indexOf('-')
            if (dashIndex < 0) return null

            val startPart = spec.substring(0, dashIndex).trim()
            val endPart = spec.substring(dashIndex + 1).trim()

            return if (startPart.isEmpty()) {
                // Suffix range: bytes=-500
                val suffixLength = endPart.toLongOrNull() ?: return null
                if (suffixLength <= 0L) return null
                val start = (totalLength - suffixLength).coerceAtLeast(0L)
                start..(totalLength - 1L)
            } else {
                val start = startPart.toLongOrNull() ?: return null
                if (start < 0L || start >= totalLength) return null
                val end = if (endPart.isEmpty()) {
                    totalLength - 1L
                } else {
                    val parsedEnd = endPart.toLongOrNull() ?: return null
                    parsedEnd.coerceAtMost(totalLength - 1L)
                }
                if (end < start) return null
                start..end
            }
        }
    }
}
