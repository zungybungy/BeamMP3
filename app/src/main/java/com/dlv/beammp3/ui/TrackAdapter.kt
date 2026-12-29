package com.dlv.beammp3.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.dlv.beammp3.R
import com.dlv.beammp3.databinding.ItemTrackBinding
import com.dlv.beammp3.model.AudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale

class TrackAdapter(
    private val scope: CoroutineScope,
    private val artLoader: AlbumArtLoader,
    private val onTrackClick: (AudioTrack) -> Unit
) : ListAdapter<AudioTrack, TrackAdapter.TrackViewHolder>(DiffCallback) {

    private var activeTrackId: String? = null

    fun setActiveTrackId(trackId: String?) {
        if (activeTrackId == trackId) return
        val previousId = activeTrackId
        activeTrackId = trackId
        currentList.forEachIndexed { index, track ->
            if (track.id == previousId || track.id == trackId) {
                notifyItemChanged(index)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TrackViewHolder {
        val binding = ItemTrackBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return TrackViewHolder(binding)
    }

    override fun onBindViewHolder(holder: TrackViewHolder, position: Int) {
        val track = getItem(position)
        holder.bind(track, track.id == activeTrackId)
    }

    override fun onViewRecycled(holder: TrackViewHolder) {
        holder.cancelPendingArt()
        super.onViewRecycled(holder)
    }

    inner class TrackViewHolder(
        private val binding: ItemTrackBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundTrackId: String? = null
        private var artJob: Job? = null

        fun cancelPendingArt() {
            artJob?.cancel()
            artJob = null
        }

        fun bind(track: AudioTrack, isActive: Boolean) {
            val ctx = binding.root.context
            boundTrackId = track.id
            cancelPendingArt()

            binding.trackTitle.text = track.title
            binding.trackSubtitle.text = formatSubtitle(track, ctx.getString(R.string.unknown_artist))
            binding.trackDuration.text = formatDuration(track.durationMs)

            if (isActive) {
                binding.rowRoot.setBackgroundResource(R.drawable.bg_track_active)
                val accent = ContextCompat.getColor(ctx, R.color.brand_primary)
                binding.trackTitle.setTextColor(accent)
                binding.trackIcon.setColorFilter(accent)
                binding.activeIndicator.visibility = View.VISIBLE
            } else {
                binding.rowRoot.background = null
                binding.trackTitle.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                binding.trackIcon.setColorFilter(ContextCompat.getColor(ctx, R.color.artwork_tint))
                binding.activeIndicator.visibility = View.GONE
            }

            val cached = artLoader.getCached(track.id)
            if (cached != null) {
                binding.trackArt.setImageBitmap(cached)
                binding.trackArt.visibility = View.VISIBLE
                binding.trackIcon.visibility = View.GONE
            } else {
                binding.trackArt.setImageDrawable(null)
                binding.trackArt.visibility = View.GONE
                binding.trackIcon.visibility = View.VISIBLE
                if (!artLoader.isKnownMissing(track.id)) {
                    artJob = scope.launch {
                        val loaded = artLoader.load(track)
                        if (loaded != null && boundTrackId == track.id) {
                            binding.trackArt.setImageBitmap(loaded)
                            binding.trackArt.visibility = View.VISIBLE
                            binding.trackIcon.visibility = View.GONE
                        }
                    }
                }
            }

            binding.root.setOnClickListener { onTrackClick(track) }
        }
    }

    companion object {
        fun formatSubtitle(track: AudioTrack, unknownArtist: String): String {
            val artist = track.artist.trim()
            val album = track.album.trim()
            return when {
                artist.isNotEmpty() && album.isNotEmpty() -> "$artist \u2022 $album"
                artist.isNotEmpty() -> artist
                album.isNotEmpty() -> album
                else -> unknownArtist
            }
        }

        fun formatDuration(durationMs: Long): String {
            if (durationMs <= 0L) return "0:00"
            val totalSeconds = durationMs / 1000L
            val hours = totalSeconds / 3600L
            val minutes = (totalSeconds % 3600L) / 60L
            val seconds = totalSeconds % 60L
            return if (hours > 0L) {
                String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format(Locale.US, "%d:%02d", minutes, seconds)
            }
        }

        private val DiffCallback = object : DiffUtil.ItemCallback<AudioTrack>() {
            override fun areItemsTheSame(oldItem: AudioTrack, newItem: AudioTrack): Boolean {
                return oldItem.id == newItem.id
            }

            override fun areContentsTheSame(oldItem: AudioTrack, newItem: AudioTrack): Boolean {
                return oldItem == newItem
            }
        }
    }
}
