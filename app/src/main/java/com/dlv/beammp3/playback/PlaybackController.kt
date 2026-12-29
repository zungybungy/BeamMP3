package com.dlv.beammp3.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import android.util.LruCache
import androidx.core.content.ContextCompat
import com.dlv.beammp3.model.AudioTrack
import com.dlv.beammp3.server.LocalAudioHttpServer
import com.dlv.beammp3.server.NetworkUtils
import com.google.android.gms.cast.Cast
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

data class PlaybackState(
    val tracks: List<AudioTrack> = emptyList(),
    val currentTrack: AudioTrack? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val isCasting: Boolean = false,
    val castDeviceName: String? = null,
    val castVolume: Double = 1.0,
    val isShuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val errorMessage: String? = null
)

/**
 * Coordinates local MediaPlayer playback and Chromecast RemoteMediaClient playback,
 * including automatic handoff when connecting/disconnecting a Chromecast device.
 */
class PlaybackController(private val appContext: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private val tracksById = ConcurrentHashMap<String, AudioTrack>()
    private val artworkCache = object : LruCache<String, ByteArray>(MAX_ARTWORK_CACHE_BYTES) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }

    private val httpServer = LocalAudioHttpServer(
        audioResolver = ::resolveAudioStream,
        artworkResolver = ::resolveArtworkStream
    )

    private var mediaPlayer: MediaPlayer? = null
    private var localPrepared = false
    private var castContext: CastContext? = null
    private var castSession: CastSession? = null
    private var progressJob: Job? = null
    private var castLoadJob: Job? = null

    private val castLoadGeneration = AtomicLong(0L)
    @Volatile
    private var activeCastTrackId: String? = null
    private var activeCastContentUrl: String? = null
    private var lastHandledFinishGeneration = -1L
    private var hasSeenCastPlayingForGeneration = false
    private var userStoppedCast = false
    private var castInitialized = false

    private var audioFocusRequest: AudioFocusRequest? = null
    private var resumeOnFocusGain = false
    private var noisyReceiverRegistered = false

    private val queue = PlaybackQueue()
    private var lastLocalVolumeChangeMs = 0L
    private var lastCastStatusPollMs = 0L
    private var volumeResyncRunnable: Runnable? = null

    private val castVolumeListener = object : Cast.Listener() {
        override fun onVolumeChanged() {
            if (SystemClock.elapsedRealtime() - lastLocalVolumeChangeMs < VOLUME_SYNC_DEBOUNCE_MS) {
                return
            }
            syncCastVolumeFromSession()
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                if (!_state.value.isCasting && _state.value.isPlaying) {
                    pauseLocal(abandonFocus = true)
                }
            }
        }
    }

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if (_state.value.isCasting) return@OnAudioFocusChangeListener
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnFocusGain = false
                pauseLocal(abandonFocus = true)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                resumeOnFocusGain = _state.value.isPlaying
                pauseLocal(abandonFocus = false)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                try {
                    mediaPlayer?.setVolume(0.25f, 0.25f)
                } catch (_: IllegalStateException) {
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                try {
                    mediaPlayer?.setVolume(1.0f, 1.0f)
                } catch (_: IllegalStateException) {
                }
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    resumeLocal()
                }
            }
        }
    }

    private val remoteMediaCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            syncCastStatus()
        }

        override fun onMetadataUpdated() {
            syncCastStatus()
        }
    }

    private val sessionManagerListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) = Unit

        override fun onSessionStarted(session: CastSession, sessionId: String) {
            onCastConnected(session, isResume = false)
        }

        override fun onSessionStartFailed(session: CastSession, error: Int) {
            setError("Could not connect to Chromecast (code $error).")
        }

        override fun onSessionEnding(session: CastSession) {
            captureCastPositionBeforeDisconnect(session)
        }

        override fun onSessionEnded(session: CastSession, error: Int) {
            onCastDisconnected()
        }

        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit

        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            onCastConnected(session, isResume = true)
        }

        override fun onSessionResumeFailed(session: CastSession, error: Int) {
            onCastDisconnected()
        }

        override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
    }

    fun initCast() {
        if (castInitialized) return
        castInitialized = true
        try {
            val executor = Executors.newSingleThreadExecutor()
            CastContext.getSharedInstance(appContext, executor)
                .addOnSuccessListener { ctx ->
                    mainHandler.post {
                        castContext = ctx
                        ctx.sessionManager.addSessionManagerListener(
                            sessionManagerListener,
                            CastSession::class.java
                        )
                        ctx.sessionManager.currentCastSession?.let { activeSession ->
                            if (activeSession.isConnected) {
                                onCastConnected(activeSession, isResume = true)
                            }
                        }
                    }
                }
                .addOnFailureListener { ex ->
                    Log.w(TAG, "Google Cast unavailable on this device: ${ex.message}")
                }
                .addOnCompleteListener {
                    executor.shutdown()
                }
        } catch (ex: Exception) {
            Log.w(TAG, "Failed to initialize CastContext: ${ex.message}")
        }
    }

    fun setTracks(tracks: List<AudioTrack>) {
        // Preserve picked files and the active track across library reloads/screen rotations
        // without clearing tracksById while the HTTP server may still be serving ranges.
        val existingTracks = _state.value.tracks
        val pickedTracks = existingTracks.filter { it.id.startsWith("picked_") }
        val newIds = tracks.mapTo(HashSet(tracks.size)) { it.id }
        val merged = pickedTracks.filter { it.id !in newIds } + tracks

        val retainedIds = merged.mapTo(HashSet(merged.size + 1)) { it.id }
        merged.forEach { tracksById[it.id] = it }
        _state.value.currentTrack?.let { active ->
            tracksById[active.id] = active
            retainedIds.add(active.id)
        }
        tracksById.keys.retainAll(retainedIds)

        _state.update { current ->
            current.copy(tracks = merged)
        }
    }

    fun addOrSelectTrack(track: AudioTrack) {
        tracksById[track.id] = track
        _state.update { current ->
            val updated = if (current.tracks.any { it.id == track.id }) {
                current.tracks
            } else {
                listOf(track) + current.tracks
            }
            current.copy(tracks = updated)
        }
        playTrack(track, 0L)
    }

    fun playTrack(track: AudioTrack, startPositionMs: Long = 0L, recordHistory: Boolean = true) {
        userStoppedCast = false
        tracksById[track.id] = track
        queue.onTrackStarted(
            previousTrackId = _state.value.currentTrack?.id,
            newTrackId = track.id,
            recordHistory = recordHistory
        )

        _state.update {
            it.copy(
                currentTrack = track,
                positionMs = startPositionMs,
                durationMs = track.durationMs.coerceAtLeast(0L),
                isBuffering = true,
                errorMessage = null
            )
        }

        PlaybackService.startOrUpdate(appContext)

        if (_state.value.isCasting && castSession?.remoteMediaClient != null) {
            castTrack(track, startPositionMs, autoplay = true)
        } else {
            playLocally(track, startPositionMs)
        }
    }

    fun toggleShuffle() {
        val nextEnabled = !_state.value.isShuffleEnabled
        queue.onShuffleToggled(nextEnabled, _state.value.currentTrack?.id)
        _state.update { it.copy(isShuffleEnabled = nextEnabled) }
    }

    fun cycleRepeatMode() {
        val nextMode = when (_state.value.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        _state.update { it.copy(repeatMode = nextMode) }
    }

    fun adjustCastVolume(delta: Double) {
        if (castSession == null) return
        setCastVolume(_state.value.castVolume + delta, unmute = delta > 0.0)
    }

    fun setCastVolume(volume: Double, unmute: Boolean = volume > _state.value.castVolume) {
        val session = castSession ?: return
        val clamped = volume.coerceIn(0.0, 1.0)
        try {
            if (unmute && clamped > 0.0 && session.isMute) {
                session.setMute(false)
            }
            lastLocalVolumeChangeMs = SystemClock.elapsedRealtime()
            session.setVolume(clamped)
            _state.update { it.copy(castVolume = clamped) }
            PlaybackService.updateIfRunning(appContext)
            scheduleVolumeResync()
        } catch (ex: Exception) {
            Log.w(TAG, "Failed to set Chromecast volume: ${ex.message}")
        }
    }

    private fun scheduleVolumeResync() {
        volumeResyncRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            volumeResyncRunnable = null
            syncCastVolumeFromSession()
        }
        volumeResyncRunnable = runnable
        mainHandler.postDelayed(runnable, VOLUME_SYNC_DEBOUNCE_MS + 100L)
    }

    private fun syncCastVolumeFromSession() {
        val vol = try {
            castSession?.volume
        } catch (_: Exception) {
            null
        } ?: return
        if (vol in 0.0..1.0 && vol != _state.value.castVolume) {
            _state.update { it.copy(castVolume = vol) }
            PlaybackService.updateIfRunning(appContext)
        }
    }

    fun togglePlayPause() {
        val current = _state.value
        if (current.isPlaying) {
            pause()
        } else {
            play()
        }
    }

    fun play() {
        val current = _state.value
        val track = current.currentTrack ?: resolveNextTrack(fromCompletion = false) ?: return

        if (current.currentTrack == null) {
            playTrack(track, 0L)
            return
        }

        if (current.isCasting) {
            userStoppedCast = false
            val remote = castSession?.remoteMediaClient ?: return
            val playerState = remote.mediaStatus?.playerState
            if (playerState == MediaStatus.PLAYER_STATE_PAUSED) {
                remote.play()
            } else if (playerState != MediaStatus.PLAYER_STATE_PLAYING &&
                playerState != MediaStatus.PLAYER_STATE_BUFFERING &&
                playerState != MediaStatus.PLAYER_STATE_LOADING
            ) {
                castTrack(track, current.positionMs, autoplay = true)
            }
        } else {
            val mp = mediaPlayer
            if (mp != null && localPrepared) {
                if (!mp.isPlaying) {
                    resumeLocal()
                }
            } else {
                playLocally(track, current.positionMs)
            }
        }
    }

    fun pause() {
        val current = _state.value
        if (current.isCasting) {
            castSession?.remoteMediaClient?.pause()
        } else {
            pauseLocal(abandonFocus = true)
        }
    }

    fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        _state.update { it.copy(positionMs = clamped) }

        if (_state.value.isCasting) {
            val options = MediaSeekOptions.Builder().setPosition(clamped).build()
            castSession?.remoteMediaClient?.seek(options)
        } else {
            val mp = mediaPlayer
            if (mp != null && localPrepared) {
                mp.seekTo(clamped.toInt())
                PlaybackService.updateIfRunning(appContext)
            }
        }
    }

    fun skipNext() {
        val nextTrack = resolveNextTrack(fromCompletion = false) ?: return
        playTrack(nextTrack, 0L)
    }

    fun skipPrevious() {
        val current = _state.value
        val list = current.tracks
        if (list.isEmpty()) return
        if (current.positionMs > 3_500L) {
            seekTo(0L)
            return
        }
        val prevId = queue.previousTrackId(
            trackIds = list.map { it.id },
            currentTrackId = current.currentTrack?.id,
            isShuffleEnabled = current.isShuffleEnabled
        ) ?: return
        val prevTrack = list.firstOrNull { it.id == prevId } ?: return
        playTrack(prevTrack, 0L, recordHistory = false)
    }

    private fun resolveNextTrack(fromCompletion: Boolean): AudioTrack? {
        val current = _state.value
        val list = current.tracks
        if (list.isEmpty()) return null
        val nextId = queue.nextTrackId(
            trackIds = list.map { it.id },
            currentTrackId = current.currentTrack?.id,
            isShuffleEnabled = current.isShuffleEnabled,
            repeatMode = current.repeatMode,
            fromCompletion = fromCompletion
        ) ?: return null
        return list.firstOrNull { it.id == nextId }
    }

    fun stopPlayback() {
        val wasCasting = _state.value.isCasting
        if (wasCasting) {
            userStoppedCast = true
        }
        castLoadGeneration.incrementAndGet()
        castLoadJob?.cancel()
        castLoadJob = null
        activeCastTrackId = null
        activeCastContentUrl = null
        stopProgressTicker()
        releaseLocalPlayer()
        if (wasCasting) {
            castSession?.remoteMediaClient?.stop()
        }
        httpServer.stop()
        _state.update {
            it.copy(
                isPlaying = false,
                isBuffering = false,
                positionMs = 0L
            )
        }
        PlaybackService.stop(appContext)
    }

    fun clearError() {
        _state.update { it.copy(errorMessage = null) }
    }

    private fun playLocally(track: AudioTrack, startPositionMs: Long) {
        releaseLocalPlayer()
        resumeOnFocusGain = false
        try {
            val audioAttrs = AudioAttributes.Builder()
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .build()
            val mp = MediaPlayer().apply {
                setAudioAttributes(audioAttrs)
                setDataSource(appContext, track.contentUri)
                setOnPreparedListener { player ->
                    localPrepared = true
                    val duration = player.duration.toLong().coerceAtLeast(track.durationMs)
                    if (startPositionMs > 0L && startPositionMs < duration) {
                        player.seekTo(startPositionMs.toInt())
                    }
                    if (!requestLocalAudioFocus(audioAttrs)) {
                        _state.update {
                            it.copy(
                                isPlaying = false,
                                isBuffering = false,
                                durationMs = duration,
                                positionMs = startPositionMs
                            )
                        }
                        PlaybackService.startOrUpdate(appContext)
                        return@setOnPreparedListener
                    }
                    registerNoisyReceiver()
                    player.start()
                    _state.update {
                        it.copy(
                            isPlaying = true,
                            isBuffering = false,
                            durationMs = duration,
                            positionMs = startPositionMs
                        )
                    }
                    startProgressTicker()
                    PlaybackService.startOrUpdate(appContext)
                }
                setOnCompletionListener {
                    stopProgressTicker()
                    unregisterNoisyReceiver()
                    val nextTrack = resolveNextTrack(fromCompletion = true)
                    if (nextTrack != null) {
                        playTrack(nextTrack, 0L)
                    } else {
                        abandonLocalAudioFocus()
                        _state.update { it.copy(isPlaying = false, positionMs = 0L) }
                        PlaybackService.updateIfRunning(appContext)
                    }
                }
                setOnErrorListener { _, what, extra ->
                    Log.e(TAG, "Local MediaPlayer error: what=$what extra=$extra")
                    releaseLocalPlayer()
                    failPlayback("Unable to play \"${track.title}\" on this device.")
                    true
                }
                prepareAsync()
            }
            mediaPlayer = mp
        } catch (ex: Exception) {
            Log.e(TAG, "Failed to start local playback", ex)
            releaseLocalPlayer()
            failPlayback("Could not open \"${track.title}\": ${ex.localizedMessage ?: "read error"}")
        }
    }

    private fun pauseLocal(abandonFocus: Boolean) {
        val mp = mediaPlayer ?: return
        if (!localPrepared) return
        try {
            if (mp.isPlaying) {
                mp.pause()
            }
            val pos = mp.currentPosition.toLong().coerceAtLeast(0L)
            _state.update { it.copy(isPlaying = false, positionMs = pos) }
        } catch (_: IllegalStateException) {
            _state.update { it.copy(isPlaying = false) }
        }
        stopProgressTicker()
        unregisterNoisyReceiver()
        if (abandonFocus) {
            abandonLocalAudioFocus()
        }
        PlaybackService.startOrUpdate(appContext)
    }

    private fun resumeLocal() {
        val mp = mediaPlayer ?: return
        if (!localPrepared) return
        val audioAttrs = AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .build()
        if (!requestLocalAudioFocus(audioAttrs)) return
        try {
            registerNoisyReceiver()
            mp.start()
            _state.update { it.copy(isPlaying = true) }
            startProgressTicker()
            PlaybackService.startOrUpdate(appContext)
        } catch (_: IllegalStateException) {
            unregisterNoisyReceiver()
        }
    }

    private fun castTrack(track: AudioTrack, startPositionMs: Long, autoplay: Boolean = true) {
        userStoppedCast = false
        val remote = castSession?.remoteMediaClient
        if (remote == null) {
            failPlayback("Chromecast session is not ready.")
            return
        }

        val ipAddress = NetworkUtils.getLocalWifiIpv4Address(appContext)
        if (ipAddress == null) {
            failPlayback("Connect your phone to the same Wi-Fi network as your Chromecast.")
            return
        }

        val castPeerIpv4 = castSession?.castDevice?.inetAddress as? Inet4Address
        val serverPort = try {
            httpServer.start(bindAddress = ipAddress, allowedClient = castPeerIpv4)
        } catch (ex: Exception) {
            Log.e(TAG, "Failed to start local HTTP server", ex)
            failPlayback("Could not start local streaming server: ${ex.localizedMessage}")
            return
        }

        val generation = castLoadGeneration.incrementAndGet()
        hasSeenCastPlayingForGeneration = false
        activeCastTrackId = track.id
        val audioUrl = "http://$ipAddress:$serverPort${httpServer.audioPath(track.id)}?g=$generation"
        activeCastContentUrl = audioUrl

        castLoadJob?.cancel()
        castLoadJob = scope.launch {
            val artworkBytes = artworkCache.get(track.id) ?: run {
                val loadDeferred = scope.async(Dispatchers.IO) {
                    loadArtworkBytes(track)
                }
                withTimeoutOrNull(ARTWORK_LOAD_TIMEOUT_MS) {
                    loadDeferred.await()
                }
            }
            if (castLoadGeneration.get() != generation || !_state.value.isCasting) {
                return@launch
            }
            val activeRemote = castSession?.remoteMediaClient
            if (activeRemote == null) {
                failPlayback("Chromecast session is no longer connected.")
                return@launch
            }

            val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
                putString(MediaMetadata.KEY_TITLE, track.title)
                if (track.artist.isNotBlank()) {
                    putString(MediaMetadata.KEY_ARTIST, track.artist)
                }
                if (track.album.isNotBlank()) {
                    putString(MediaMetadata.KEY_ALBUM_TITLE, track.album)
                }
                if (artworkBytes != null) {
                    val ext = if (detectImageMimeType(artworkBytes) == "image/png") "png" else "jpg"
                    val artUrl = "http://$ipAddress:$serverPort${httpServer.artworkPath(track.id, ext)}?g=$generation"
                    addImage(WebImage(Uri.parse(artUrl)))
                }
            }

            val mediaInfoBuilder = MediaInfo.Builder(audioUrl)
                .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                .setContentType(track.mimeType.ifBlank { "audio/mpeg" })
                .setMetadata(metadata)

            if (track.durationMs > 0L) {
                mediaInfoBuilder.setStreamDuration(track.durationMs)
            }

            val request = MediaLoadRequestData.Builder()
                .setMediaInfo(mediaInfoBuilder.build())
                .setAutoplay(autoplay)
                .setCurrentTime(startPositionMs)
                .build()

            activeRemote.load(request).setResultCallback { result ->
                if (castLoadGeneration.get() != generation) return@setResultCallback
                if (result.status.isSuccess) {
                    if (autoplay) {
                        hasSeenCastPlayingForGeneration = true
                    }
                } else {
                    failPlayback(
                        "Chromecast couldn't load \"${track.title}\". Ensure both devices are on the same Wi-Fi without client isolation."
                    )
                }
            }
            if (autoplay) {
                startProgressTicker()
                PlaybackService.startOrUpdate(appContext)
            } else {
                PlaybackService.updateIfRunning(appContext)
            }
        }
    }

    private fun onCastConnected(session: CastSession, isResume: Boolean) {
        val current = _state.value
        val wasPlaying = current.isPlaying
        val resumePos = if (localPrepared && mediaPlayer != null) {
            try {
                mediaPlayer?.currentPosition?.toLong() ?: current.positionMs
            } catch (_: IllegalStateException) {
                current.positionMs
            }
        } else {
            current.positionMs
        }

        releaseLocalPlayer()
        userStoppedCast = false
        castSession?.remoteMediaClient?.unregisterCallback(remoteMediaCallback)
        castSession?.removeCastListener(castVolumeListener)
        castSession = session
        session.remoteMediaClient?.registerCallback(remoteMediaCallback)
        session.addCastListener(castVolumeListener)

        val deviceName = session.castDevice?.friendlyName ?: "Chromecast"
        val initialVolume = try {
            session.volume.coerceIn(0.0, 1.0)
        } catch (_: Exception) {
            1.0
        }
        _state.update {
            it.copy(
                isCasting = true,
                castDeviceName = deviceName,
                castVolume = initialVolume,
                errorMessage = null
            )
        }

        // On session resume (e.g. after a brief Wi-Fi blip), keep the receiver's active stream
        // only if it is still playing/paused/buffering our own stream URL.
        if (isResume) {
            val remote = session.remoteMediaClient
            val remoteState = remote?.mediaStatus?.playerState
            val reportedUrl = remote?.mediaStatus?.mediaInfo?.contentId ?: remote?.mediaInfo?.contentId
            val isOurStream = activeCastContentUrl != null && reportedUrl == activeCastContentUrl
            if (isOurStream &&
                httpServer.isRunning &&
                (remoteState == MediaStatus.PLAYER_STATE_PLAYING ||
                    remoteState == MediaStatus.PLAYER_STATE_PAUSED ||
                    remoteState == MediaStatus.PLAYER_STATE_BUFFERING ||
                    remoteState == MediaStatus.PLAYER_STATE_LOADING)
            ) {
                syncCastStatus()
                return
            }
        }

        val activeTrack = current.currentTrack
        if (activeTrack != null) {
            _state.update { it.copy(isBuffering = true) }
            castTrack(activeTrack, resumePos, autoplay = wasPlaying)
        } else {
            PlaybackService.updateIfRunning(appContext)
        }
    }

    private fun captureCastPositionBeforeDisconnect(session: CastSession) {
        val remote = session.remoteMediaClient ?: return
        val pos = remote.approximateStreamPosition
        if (pos > 0L) {
            _state.update { it.copy(positionMs = pos) }
        }
    }

    private fun onCastDisconnected() {
        // Ignore failed background session resumes when the user is not casting (e.g. playing locally).
        if (!_state.value.isCasting && castSession == null) {
            return
        }

        userStoppedCast = false
        volumeResyncRunnable?.let { mainHandler.removeCallbacks(it) }
        volumeResyncRunnable = null
        castLoadGeneration.incrementAndGet()
        castLoadJob?.cancel()
        castLoadJob = null
        activeCastTrackId = null
        activeCastContentUrl = null
        castSession?.remoteMediaClient?.unregisterCallback(remoteMediaCallback)
        castSession?.removeCastListener(castVolumeListener)
        castSession = null
        stopProgressTicker()
        httpServer.stop()

        _state.update {
            it.copy(
                isCasting = false,
                castDeviceName = null,
                isPlaying = false,
                isBuffering = false
            )
        }
        PlaybackService.stop(appContext)
    }

    private fun syncCastStatus() {
        if (userStoppedCast) {
            // Ignore late receiver status updates after an explicit Stop until a new play/load starts.
            return
        }
        val remote = castSession?.remoteMediaClient ?: return
        val status = remote.mediaStatus
        if (status == null) {
            val currentGen = castLoadGeneration.get()
            val cur = _state.value
            if (hasSeenCastPlayingForGeneration &&
                lastHandledFinishGeneration != currentGen &&
                cur.durationMs > 0L &&
                cur.positionMs >= cur.durationMs - 2_000L
            ) {
                lastHandledFinishGeneration = currentGen
                val nextTrack = resolveNextTrack(fromCompletion = true)
                if (nextTrack != null) {
                    playTrack(nextTrack, 0L)
                } else {
                    stopProgressTicker()
                    _state.update { it.copy(isPlaying = false, isBuffering = false, positionMs = 0L) }
                    PlaybackService.updateIfRunning(appContext)
                }
                return
            }
            return
        }
        val expectedUrl = activeCastContentUrl
        val reportedUrl = status.mediaInfo?.contentId ?: remote.mediaInfo?.contentId
        if (expectedUrl != null && reportedUrl != null && reportedUrl != expectedUrl) {
            // Ignore stale status callbacks belonging to an earlier track load.
            return
        }

        val playerState = status.playerState
        val currentGen = castLoadGeneration.get()

        // Handle normal track completion BEFORE releasing wake/Wi-Fi locks so auto-advance
        // stays awake and starts loading immediately.
        if (playerState == MediaStatus.PLAYER_STATE_IDLE &&
            status.idleReason == MediaStatus.IDLE_REASON_FINISHED &&
            hasSeenCastPlayingForGeneration &&
            lastHandledFinishGeneration != currentGen
        ) {
            lastHandledFinishGeneration = currentGen
            val nextTrack = resolveNextTrack(fromCompletion = true)
            if (nextTrack != null) {
                playTrack(nextTrack, 0L)
                return
            }
        }

        val duration = remote.streamDuration.takeIf { it > 0L } ?: _state.value.durationMs
        val position = remote.approximateStreamPosition.coerceAtLeast(0L)

        val isPlaying = playerState == MediaStatus.PLAYER_STATE_PLAYING
        val isBuffering = playerState == MediaStatus.PLAYER_STATE_BUFFERING ||
            playerState == MediaStatus.PLAYER_STATE_LOADING
        if (isPlaying || isBuffering) {
            hasSeenCastPlayingForGeneration = true
        }

        _state.update {
            it.copy(
                isPlaying = isPlaying,
                isBuffering = isBuffering,
                durationMs = duration,
                positionMs = position
            )
        }

        if (isPlaying) {
            startProgressTicker()
        } else if (!isBuffering) {
            stopProgressTicker()
        }

        if (playerState == MediaStatus.PLAYER_STATE_IDLE &&
            status.idleReason == MediaStatus.IDLE_REASON_ERROR
        ) {
            val title = _state.value.currentTrack?.title ?: "audio"
            failPlayback("Chromecast playback error while streaming \"$title\".")
            return
        }

        if (isPlaying || isBuffering) {
            PlaybackService.startOrUpdate(appContext)
        } else if (playerState == MediaStatus.PLAYER_STATE_IDLE &&
            status.idleReason == MediaStatus.IDLE_REASON_CANCELED
        ) {
            // Keep the service stopped after cancellation instead of resurrecting the notification.
            PlaybackService.stop(appContext)
        } else {
            PlaybackService.updateIfRunning(appContext)
        }
    }

    private fun resolveAudioStream(trackId: String): LocalAudioHttpServer.StreamResource? {
        if (trackId != activeCastTrackId) return null
        val track = tracksById[trackId] ?: return null
        val contentLength = resolveContentLength(track)
        return LocalAudioHttpServer.StreamResource(
            contentLength = contentLength,
            mimeType = track.mimeType.ifBlank { "audio/mpeg" },
            openStream = {
                appContext.contentResolver.openInputStream(track.contentUri)
                    ?: throw IllegalStateException("Cannot open audio URI: ${track.contentUri}")
            }
        )
    }

    private fun resolveArtworkStream(trackId: String): LocalAudioHttpServer.StreamResource? {
        if (trackId != activeCastTrackId) return null
        val track = tracksById[trackId] ?: return null
        val bytes = loadArtworkBytes(track) ?: return null
        return LocalAudioHttpServer.StreamResource(
            contentLength = bytes.size.toLong(),
            mimeType = detectImageMimeType(bytes),
            openStream = { ByteArrayInputStream(bytes) }
        )
    }

    private fun detectImageMimeType(bytes: ByteArray): String {
        return if (bytes.size >= 4 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte()
        ) {
            "image/png"
        } else {
            "image/jpeg"
        }
    }

    private fun resolveContentLength(track: AudioTrack): Long {
        if (track.sizeBytes > 0L) return track.sizeBytes
        try {
            appContext.contentResolver.openAssetFileDescriptor(track.contentUri, "r")?.use { afd ->
                if (afd.length >= 0L) return afd.length
            }
        } catch (_: Exception) {
            // Fall through to OpenableColumns query.
        }
        try {
            appContext.contentResolver.query(
                track.contentUri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !cursor.isNull(idx)) {
                        val size = cursor.getLong(idx)
                        if (size >= 0L) return size
                    }
                }
            }
        } catch (_: Exception) {
            // Ignore and return -1.
        }
        return -1L
    }

    private fun loadArtworkBytes(track: AudioTrack): ByteArray? {
        artworkCache.get(track.id)?.let { return it }

        // 1) Try embedded ID3 album art inside the MP3 file.
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(appContext, track.contentUri)
            val embedded = retriever.embeddedPicture
            if (embedded != null && embedded.isNotEmpty()) {
                cacheArtwork(track.id, embedded)
                return embedded
            }
        } catch (_: Exception) {
            // Ignore metadata retrieval failures.
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }

        // 2) Try MediaStore album art URI if available.
        val artUri = track.albumArtUri ?: return null
        return try {
            appContext.contentResolver.openInputStream(artUri)?.use { stream ->
                val bytes = stream.readBytes()
                if (bytes.isNotEmpty()) {
                    cacheArtwork(track.id, bytes)
                    bytes
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun cacheArtwork(trackId: String, bytes: ByteArray) {
        if (bytes.size <= MAX_ARTWORK_CACHE_BYTES / 2) {
            artworkCache.put(trackId, bytes)
        }
    }

    private fun startProgressTicker() {
        if (progressJob?.isActive == true) return
        progressJob = scope.launch {
            while (isActive) {
                val current = _state.value
                val updatedPosition = if (current.isCasting) {
                    castSession?.remoteMediaClient?.approximateStreamPosition
                } else if (localPrepared) {
                    try {
                        mediaPlayer?.currentPosition?.toLong()
                    } catch (_: IllegalStateException) {
                        null
                    }
                } else {
                    null
                }

                if (updatedPosition != null && updatedPosition >= 0L) {
                    _state.update { it.copy(positionMs = updatedPosition) }
                    // If Chromecast reached the end of the track without pushing an IDLE update,
                    // actively poll status so auto-advance isn't delayed or missed.
                    if (current.isCasting &&
                        current.isPlaying &&
                        current.durationMs > 0L &&
                        updatedPosition >= current.durationMs
                    ) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastCastStatusPollMs >= CAST_END_POLL_INTERVAL_MS) {
                            lastCastStatusPollMs = now
                            castSession?.remoteMediaClient?.requestStatus()
                        }
                    }
                }
                delay(500L)
            }
        }
    }

    private fun stopProgressTicker() {
        progressJob?.cancel()
        progressJob = null
    }

    private fun releaseLocalPlayer() {
        localPrepared = false
        resumeOnFocusGain = false
        unregisterNoisyReceiver()
        abandonLocalAudioFocus()
        try {
            mediaPlayer?.stop()
        } catch (_: IllegalStateException) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    private fun requestLocalAudioFocus(audioAttrs: AudioAttributes): Boolean {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(audioAttrs)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(audioFocusChangeListener, mainHandler)
            .build()
        audioFocusRequest = request
        return audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonLocalAudioFocus() {
        audioFocusRequest?.let { req ->
            audioManager.abandonAudioFocusRequest(req)
        }
        audioFocusRequest = null
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered) return
        try {
            ContextCompat.registerReceiver(
                appContext,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            noisyReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) return
        try {
            appContext.unregisterReceiver(noisyReceiver)
        } catch (_: IllegalArgumentException) {
        }
        noisyReceiverRegistered = false
    }

    private fun setError(message: String) {
        _state.update { it.copy(errorMessage = message, isBuffering = false) }
    }

    private fun failPlayback(message: String) {
        stopProgressTicker()
        _state.update {
            it.copy(
                isPlaying = false,
                isBuffering = false,
                errorMessage = message
            )
        }
        PlaybackService.updateIfRunning(appContext)
    }

    companion object {
        private const val TAG = "PlaybackController"
        private const val MAX_ARTWORK_CACHE_BYTES = 8 * 1024 * 1024
        private const val VOLUME_SYNC_DEBOUNCE_MS = 750L
        private const val ARTWORK_LOAD_TIMEOUT_MS = 200L
        private const val CAST_END_POLL_INTERVAL_MS = 2_000L
    }
}
