package com.dlv.beammp3.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.VolumeProviderCompat
import androidx.media.app.NotificationCompat.MediaStyle
import com.dlv.beammp3.BeamMp3Application
import com.dlv.beammp3.MainActivity
import com.dlv.beammp3.R

/**
 * Foreground media service that keeps both local playback and the embedded Chromecast HTTP server
 * alive while the screen is locked or the app is in the background.
 */
class PlaybackService : Service() {

    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var mediaSession: MediaSessionCompat
    private var castVolumeProvider: VolumeProviderCompat? = null
    private var isRemoteVolumeActive = false
    private var isForeground = false

    private val controller: PlaybackController
        get() = (application as BeamMp3Application).playbackController

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        mediaSession = MediaSessionCompat(this, "BeamMP3").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    this@PlaybackService.controller.play()
                }

                override fun onPause() {
                    this@PlaybackService.controller.pause()
                }

                override fun onSkipToNext() {
                    this@PlaybackService.controller.skipNext()
                }

                override fun onSkipToPrevious() {
                    this@PlaybackService.controller.skipPrevious()
                }

                override fun onSeekTo(pos: Long) {
                    this@PlaybackService.controller.seekTo(pos)
                }

                override fun onStop() {
                    this@PlaybackService.controller.stopPlayback()
                }
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> controller.togglePlayPause()
            ACTION_NEXT -> controller.skipNext()
            ACTION_PREV -> controller.skipPrevious()
            ACTION_STOP -> {
                controller.stopPlayback()
                return START_NOT_STICKY
            }
        }

        val state = controller.state.value
        updateLocks(state)
        updateMediaSession(state)

        val notification = buildNotification(state)
        if (!isForeground) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForeground = true
            activeInstance = this
        } else {
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(NOTIFICATION_ID, notification)
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        isForeground = false
        releaseLocks()
        if (::mediaSession.isInitialized) {
            mediaSession.isActive = false
            mediaSession.release()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun refreshFromController() {
        if (!isForeground) return
        val state = controller.state.value
        updateLocks(state)
        updateMediaSession(state)
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(state))
    }

    private fun updateMediaSession(state: PlaybackState) {
        val track = state.currentTrack
        val metadataBuilder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, track?.title ?: getString(R.string.app_name))
            .putString(
                MediaMetadataCompat.METADATA_KEY_ARTIST,
                when {
                    state.isCasting -> getString(
                        R.string.casting_to_format,
                        state.castDeviceName ?: getString(R.string.chromecast_default_name)
                    )
                    track != null -> track.artist.ifBlank { getString(R.string.unknown_artist) }
                    else -> getString(R.string.ready_to_play)
                }
            )
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, state.durationMs.coerceAtLeast(0L))

        if (track != null && track.album.isNotBlank()) {
            metadataBuilder.putString(MediaMetadataCompat.METADATA_KEY_ALBUM, track.album)
        }
        mediaSession.setMetadata(metadataBuilder.build())

        val playbackState = when {
            state.isBuffering -> PlaybackStateCompat.STATE_BUFFERING
            state.isPlaying -> PlaybackStateCompat.STATE_PLAYING
            state.currentTrack != null -> PlaybackStateCompat.STATE_PAUSED
            else -> PlaybackStateCompat.STATE_STOPPED
        }
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_SEEK_TO or
            PlaybackStateCompat.ACTION_STOP

        mediaSession.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(
                    playbackState,
                    state.positionMs.coerceAtLeast(0L),
                    if (state.isPlaying) 1.0f else 0.0f
                )
                .build()
        )

        updateRemoteVolumeControl(state)
    }

    private fun updateRemoteVolumeControl(state: PlaybackState) {
        if (state.isCasting) {
            val step = Math.round(state.castVolume * CAST_VOLUME_STEPS).toInt().coerceIn(0, CAST_VOLUME_STEPS)
            val existing = castVolumeProvider
            if (!isRemoteVolumeActive || existing == null) {
                val provider = object : VolumeProviderCompat(
                    VOLUME_CONTROL_ABSOLUTE,
                    CAST_VOLUME_STEPS,
                    step
                ) {
                    override fun onSetVolumeTo(volume: Int) {
                        val clamped = volume.coerceIn(0, CAST_VOLUME_STEPS)
                        currentVolume = clamped
                        this@PlaybackService.controller.setCastVolume(
                            clamped.toDouble() / CAST_VOLUME_STEPS
                        )
                    }

                    override fun onAdjustVolume(direction: Int) {
                        val delta = when (direction) {
                            AudioManager.ADJUST_RAISE -> 1.0 / CAST_VOLUME_STEPS
                            AudioManager.ADJUST_LOWER -> -1.0 / CAST_VOLUME_STEPS
                            else -> return
                        }
                        this@PlaybackService.controller.adjustCastVolume(delta)
                    }
                }
                castVolumeProvider = provider
                isRemoteVolumeActive = true
                mediaSession.setPlaybackToRemote(provider)
            } else if (existing.currentVolume != step) {
                existing.currentVolume = step
            }
        } else if (isRemoteVolumeActive) {
            isRemoteVolumeActive = false
            castVolumeProvider = null
            mediaSession.setPlaybackToLocal(AudioManager.STREAM_MUSIC)
        }
    }

    private fun buildNotification(state: PlaybackState): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = state.currentTrack?.title ?: getString(R.string.app_name)
        val subtitle = when {
            state.isCasting -> getString(
                R.string.casting_to_format,
                state.castDeviceName ?: getString(R.string.chromecast_default_name)
            )
            state.currentTrack != null -> state.currentTrack.artist.ifBlank { getString(R.string.unknown_artist) }
            else -> getString(R.string.ready_to_play)
        }

        val playPauseIcon = if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        val playPauseLabel = if (state.isPlaying) getString(R.string.pause) else getString(R.string.play)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(if (state.isCasting) R.drawable.ic_cast_connected else R.drawable.ic_music_note)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(openAppIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(state.isPlaying || state.isCasting)
            .setOnlyAlertOnce(true)
            .addAction(
                R.drawable.ic_skip_previous,
                getString(R.string.previous),
                servicePendingIntent(ACTION_PREV, 1)
            )
            .addAction(
                playPauseIcon,
                playPauseLabel,
                servicePendingIntent(ACTION_PLAY_PAUSE, 2)
            )
            .addAction(
                R.drawable.ic_skip_next,
                getString(R.string.next),
                servicePendingIntent(ACTION_NEXT, 3)
            )
            .addAction(
                R.drawable.ic_close,
                getString(R.string.stop),
                servicePendingIntent(ACTION_STOP, 4)
            )
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, PlaybackService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun updateLocks(state: PlaybackState) {
        val isActivePlayback = state.isPlaying || state.isBuffering
        updateWifiLock(state.isCasting && isActivePlayback)
        updateWakeLock(isActivePlayback)
    }

    private fun updateWifiLock(shouldHold: Boolean) {
        if (shouldHold) {
            if (wifiLock == null) {
                val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                // HIGH_PERF keeps Wi-Fi active with the screen off on Android 8–13 (LOW_LATENCY
                // only applies screen-on/foreground; Android 14+ maps HIGH_PERF internally).
                @Suppress("DEPRECATION")
                wifiLock = wifiManager?.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    "BeamMP3:WifiCastLock"
                )?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } else {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        }
    }

    private fun updateWakeLock(shouldHold: Boolean) {
        if (shouldHold) {
            if (wakeLock == null) {
                val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "BeamMP3:PlaybackWakeLock"
                )?.apply {
                    setReferenceCounted(false)
                }
            }
            // Refresh with a 6-hour safety timeout so the CPU stays awake while casting or playing.
            wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        } else {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
    }

    private fun releaseLocks() {
        if (wifiLock?.isHeld == true) {
            wifiLock?.release()
        }
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
    }

    companion object {
        private const val CHANNEL_ID = "beam_mp3_playback"
        private const val NOTIFICATION_ID = 1001
        private const val WAKE_LOCK_TIMEOUT_MS = 6L * 60L * 60L * 1000L
        private const val CAST_VOLUME_STEPS = 20

        private const val ACTION_UPDATE = "com.dlv.beammp3.action.UPDATE"
        private const val ACTION_PLAY_PAUSE = "com.dlv.beammp3.action.PLAY_PAUSE"
        private const val ACTION_NEXT = "com.dlv.beammp3.action.NEXT"
        private const val ACTION_PREV = "com.dlv.beammp3.action.PREV"
        private const val ACTION_STOP = "com.dlv.beammp3.action.STOP"

        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var activeInstance: PlaybackService? = null

        fun startOrUpdate(context: Context) {
            val running = activeInstance
            if (running != null) {
                mainHandler.post { running.refreshFromController() }
                return
            }
            try {
                val intent = Intent(context, PlaybackService::class.java).apply {
                    action = ACTION_UPDATE
                }
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
                // Ignore if OS blocks background foreground-service start while app is backgrounded.
            }
        }

        fun updateIfRunning(context: Context) {
            val running = activeInstance ?: return
            mainHandler.post { running.refreshFromController() }
        }

        fun stop(context: Context) {
            activeInstance = null
            context.stopService(Intent(context, PlaybackService::class.java))
        }
    }
}
