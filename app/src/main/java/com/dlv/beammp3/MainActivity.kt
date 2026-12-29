package com.dlv.beammp3

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.RenderEffect
import android.graphics.Shader
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.SeekBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.dlv.beammp3.data.LocalAudioRepository
import com.dlv.beammp3.databinding.ActivityMainBinding
import com.dlv.beammp3.model.AudioTrack
import com.dlv.beammp3.playback.PlaybackController
import com.dlv.beammp3.playback.PlaybackState
import com.dlv.beammp3.playback.RepeatMode
import com.dlv.beammp3.ui.AlbumArtLoader
import com.dlv.beammp3.ui.TrackAdapter
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: LocalAudioRepository
    private lateinit var artLoader: AlbumArtLoader
    private lateinit var adapter: TrackAdapter

    private val controller: PlaybackController
        get() = (application as BeamMp3Application).playbackController

    private var allTracks: List<AudioTrack> = emptyList()
    private var searchQuery: String = ""
    private var isUserSeeking = false
    private var lastDurationMs = 0L
    private var lastRenderedArtTrackId: String? = null
    private var nowPlayingArtJob: Job? = null
    private var openedSettingsForPermission = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasAudioPermission()) {
            loadTracks()
        } else {
            updateEmptyState()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // No library reload needed after notification permission response.
    }

    private val openDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: SecurityException) {
            // Temporary read permission from the picker is still valid for this session.
        }

        lifecycleScope.launch {
            val track = repository.resolvePickedUri(uri)
            controller.addOrSelectTrack(track)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            binding.ambientOrbs.setRenderEffect(
                RenderEffect.createBlurEffect(96f, 96f, Shader.TileMode.CLAMP)
            )
        }

        setSupportActionBar(binding.toolbar)

        repository = LocalAudioRepository(applicationContext)
        artLoader = AlbumArtLoader(applicationContext)
        controller.initCast()

        setupTrackList()
        setupControls()
        observePlaybackState()

        if (hasAudioPermission()) {
            if (controller.state.value.tracks.isEmpty()) {
                loadTracks()
            }
            requestNotificationPermissionIfNeeded()
        } else {
            requestRequiredPermissions(fromUserAction = false)
        }
    }

    override fun onResume() {
        super.onResume()
        if (openedSettingsForPermission) {
            openedSettingsForPermission = false
            if (hasAudioPermission()) {
                loadTracks()
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (controller.state.value.isCasting) {
            if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
            ) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val delta = if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) 0.05 else -0.05
                    controller.adjustCastVolume(delta)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        try {
            CastButtonFactory.setUpMediaRouteButton(
                applicationContext,
                menu,
                R.id.media_route_menu_item
            )
        } catch (_: Exception) {
            // Hide Cast icon gracefully if Play Services Cast is unavailable.
            menu.findItem(R.id.media_route_menu_item)?.isVisible = false
        }
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_open_file -> {
                openAudioPicker()
                true
            }
            R.id.action_refresh -> {
                if (hasAudioPermission()) loadTracks() else requestRequiredPermissions(fromUserAction = true)
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun setupTrackList() {
        adapter = TrackAdapter(lifecycleScope, artLoader) { track ->
            controller.playTrack(track)
        }
        binding.trackList.layoutManager = LinearLayoutManager(this)
        binding.trackList.adapter = adapter

        binding.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty().trim()
                applyFilter()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.grantPermissionButton.setOnClickListener {
            requestRequiredPermissions(fromUserAction = true)
        }
        binding.pickFileButton.setOnClickListener {
            openAudioPicker()
        }
    }

    private fun setupControls() {
        binding.playPauseButton.setOnClickListener { controller.togglePlayPause() }
        binding.nextButton.setOnClickListener { controller.skipNext() }
        binding.prevButton.setOnClickListener { controller.skipPrevious() }
        binding.stopButton.setOnClickListener { controller.stopPlayback() }
        binding.shuffleButton.setOnClickListener { controller.toggleShuffle() }
        binding.repeatButton.setOnClickListener { controller.cycleRepeatMode() }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && lastDurationMs > 0L) {
                    val targetMs = (progress.toLong() * lastDurationMs) / SEEK_MAX
                    binding.elapsedTime.text = TrackAdapter.formatDuration(targetMs)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = false
                if (lastDurationMs > 0L && seekBar != null) {
                    val targetMs = (seekBar.progress.toLong() * lastDurationMs) / SEEK_MAX
                    controller.seekTo(targetMs)
                }
            }
        })
    }

    private fun observePlaybackState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                controller.state.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    private fun renderState(state: PlaybackState) {
        adapter.setActiveTrackId(state.currentTrack?.id)

        if (state.tracks != allTracks) {
            allTracks = state.tracks
            updateToolbarSubtitle()
            applyFilter()
        }

        // Cast banner & hardware volume stream routing
        volumeControlStream = if (state.isCasting) {
            AudioManager.USE_DEFAULT_STREAM_TYPE
        } else {
            AudioManager.STREAM_MUSIC
        }
        if (state.isCasting) {
            binding.castBanner.visibility = View.VISIBLE
            binding.castBannerText.text = getString(
                R.string.casting_to_format,
                state.castDeviceName ?: getString(R.string.chromecast_default_name)
            )
        } else {
            binding.castBanner.visibility = View.GONE
        }

        // Shuffle & Repeat state
        val activeTint = ContextCompat.getColorStateList(this, R.color.brand_primary)
        val inactiveTint = ContextCompat.getColorStateList(this, R.color.text_secondary)
        ImageViewCompat.setImageTintList(
            binding.shuffleButton,
            if (state.isShuffleEnabled) activeTint else inactiveTint
        )
        binding.shuffleButton.contentDescription =
            getString(if (state.isShuffleEnabled) R.string.shuffle_on else R.string.shuffle_off)
        binding.shuffleButton.alpha = if (state.isShuffleEnabled) 1.0f else 0.7f

        val (repeatIcon, repeatDesc, repeatTint) = when (state.repeatMode) {
            RepeatMode.OFF -> Triple(R.drawable.ic_repeat, R.string.repeat_off, inactiveTint)
            RepeatMode.ALL -> Triple(R.drawable.ic_repeat, R.string.repeat_all, activeTint)
            RepeatMode.ONE -> Triple(R.drawable.ic_repeat_one, R.string.repeat_one, activeTint)
        }
        binding.repeatButton.setImageResource(repeatIcon)
        binding.repeatButton.contentDescription = getString(repeatDesc)
        ImageViewCompat.setImageTintList(binding.repeatButton, repeatTint)
        binding.repeatButton.alpha = if (state.repeatMode == RepeatMode.OFF) 0.7f else 1.0f

        // Now playing details
        val track = state.currentTrack
        if (track != null) {
            binding.nowPlayingTitle.text = track.title
            binding.nowPlayingArtist.text = TrackAdapter.formatSubtitle(
                track,
                getString(R.string.unknown_artist)
            )
        } else {
            binding.nowPlayingTitle.text = getString(R.string.no_track_selected)
            binding.nowPlayingArtist.text = getString(R.string.tap_cast_hint)
        }
        updateNowPlayingArt(track)
        binding.stopButton.visibility =
            if (state.isPlaying || state.isBuffering || state.isCasting) View.VISIBLE else View.GONE

        // Play/pause & buffering
        if (state.isBuffering) {
            binding.playPauseButton.setImageDrawable(null)
            binding.bufferingIndicator.visibility = View.VISIBLE
        } else {
            binding.playPauseButton.setImageResource(
                if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            )
            binding.bufferingIndicator.visibility = View.GONE
        }
        binding.playPauseButton.contentDescription =
            getString(if (state.isPlaying) R.string.pause else R.string.play)

        // Progress bar
        lastDurationMs = state.durationMs
        binding.totalTime.text = TrackAdapter.formatDuration(state.durationMs)
        if (!isUserSeeking) {
            binding.elapsedTime.text = TrackAdapter.formatDuration(state.positionMs)
            val progress = if (state.durationMs > 0L) {
                ((state.positionMs * SEEK_MAX) / state.durationMs).toInt().coerceIn(0, SEEK_MAX)
            } else {
                0
            }
            binding.seekBar.progress = progress
        }

        // Error feedback
        state.errorMessage?.let { msg ->
            Snackbar.make(binding.root, msg, Snackbar.LENGTH_LONG).show()
            controller.clearError()
        }
    }

    private fun updateToolbarSubtitle() {
        binding.toolbar.subtitle = when (val count = allTracks.size) {
            0 -> null
            1 -> getString(R.string.track_count_single)
            else -> getString(R.string.track_count_plural, count)
        }
    }

    private fun updateNowPlayingArt(track: AudioTrack?) {
        val targetId = track?.id
        if (targetId == lastRenderedArtTrackId) return
        lastRenderedArtTrackId = targetId
        nowPlayingArtJob?.cancel()

        if (track == null) {
            binding.nowPlayingArt.setImageDrawable(null)
            binding.nowPlayingArt.visibility = View.GONE
            binding.nowPlayingArtPlaceholder.visibility = View.VISIBLE
            return
        }

        val cached = artLoader.getCached(track.id)
        if (cached != null) {
            binding.nowPlayingArt.setImageBitmap(cached)
            binding.nowPlayingArt.visibility = View.VISIBLE
            binding.nowPlayingArtPlaceholder.visibility = View.GONE
            return
        }

        binding.nowPlayingArt.setImageDrawable(null)
        binding.nowPlayingArt.visibility = View.GONE
        binding.nowPlayingArtPlaceholder.visibility = View.VISIBLE

        if (!artLoader.isKnownMissing(track.id)) {
            nowPlayingArtJob = lifecycleScope.launch {
                val loaded = artLoader.load(track, targetPx = 240)
                if (loaded != null && lastRenderedArtTrackId == track.id) {
                    binding.nowPlayingArt.setImageBitmap(loaded)
                    binding.nowPlayingArt.visibility = View.VISIBLE
                    binding.nowPlayingArtPlaceholder.visibility = View.GONE
                }
            }
        }
    }

    private fun loadTracks() {
        lifecycleScope.launch {
            val loaded = repository.loadDeviceMp3s()
            controller.setTracks(loaded)
            applyFilter()
        }
    }

    private fun applyFilter() {
        val filtered = if (searchQuery.isEmpty()) {
            allTracks
        } else {
            allTracks.filter { track ->
                track.title.contains(searchQuery, ignoreCase = true) ||
                    track.artist.contains(searchQuery, ignoreCase = true) ||
                    track.album.contains(searchQuery, ignoreCase = true)
            }
        }
        adapter.submitList(filtered)
        updateEmptyState(filtered.isEmpty())
    }

    private fun updateEmptyState(listIsEmpty: Boolean = allTracks.isEmpty()) {
        val hasPerm = hasAudioPermission()
        if (listIsEmpty) {
            binding.emptyContainer.visibility = View.VISIBLE
            binding.trackList.visibility = View.GONE
            if (!hasPerm && allTracks.isEmpty()) {
                binding.emptyMessage.text = getString(R.string.empty_permission_needed)
                binding.grantPermissionButton.visibility = View.VISIBLE
                binding.pickFileButton.visibility = View.VISIBLE
            } else if (searchQuery.isNotEmpty() && allTracks.isNotEmpty()) {
                binding.emptyMessage.text = getString(R.string.empty_no_search_results)
                binding.grantPermissionButton.visibility = View.GONE
                binding.pickFileButton.visibility = View.GONE
            } else {
                binding.emptyMessage.text = getString(R.string.empty_no_mp3s)
                binding.grantPermissionButton.visibility = View.GONE
                binding.pickFileButton.visibility = View.VISIBLE
            }
        } else {
            binding.emptyContainer.visibility = View.GONE
            binding.trackList.visibility = View.VISIBLE
        }
    }

    private fun openAudioPicker() {
        openDocumentLauncher.launch(arrayOf("audio/mpeg", "audio/*"))
    }

    private fun audioPermission(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
    }

    private fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            audioPermission()
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestRequiredPermissions(fromUserAction: Boolean) {
        val audioPerm = audioPermission()
        val prefs = getPreferences(MODE_PRIVATE)
        val askedBefore = prefs.getBoolean(PREF_ASKED_AUDIO_PERMISSION, false)

        if (fromUserAction &&
            !hasAudioPermission() &&
            askedBefore &&
            !shouldShowRequestPermissionRationale(audioPerm)
        ) {
            openedSettingsForPermission = true
            val settingsIntent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null)
            )
            startActivity(settingsIntent)
            return
        }

        prefs.edit().putBoolean(PREF_ASKED_AUDIO_PERMISSION, true).apply()
        val perms = mutableListOf(audioPerm)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    companion object {
        private const val SEEK_MAX = 1000
        private const val PREF_ASKED_AUDIO_PERMISSION = "asked_audio_permission"
    }
}
