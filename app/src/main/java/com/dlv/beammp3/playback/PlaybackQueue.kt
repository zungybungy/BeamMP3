package com.dlv.beammp3.playback

import kotlin.random.Random

enum class RepeatMode {
    OFF,
    ALL,
    ONE
}

/**
 * Pure-Kotlin queue navigation logic handling sequential order, Repeat (OFF / ALL / ONE),
 * single-pass Shuffle without repeats, and back-navigation history.
 */
class PlaybackQueue(
    private val random: Random = Random.Default,
    private val maxHistory: Int = 100
) {
    private val playHistory = ArrayDeque<String>()
    private val shuffledPlayedIds = HashSet<String>()

    fun onTrackStarted(previousTrackId: String?, newTrackId: String, recordHistory: Boolean = true) {
        if (recordHistory && previousTrackId != null && previousTrackId != newTrackId) {
            playHistory.addLast(previousTrackId)
            while (playHistory.size > maxHistory) {
                playHistory.removeFirst()
            }
        }
        shuffledPlayedIds.add(newTrackId)
    }

    fun onShuffleToggled(enabled: Boolean, currentTrackId: String?) {
        shuffledPlayedIds.clear()
        if (enabled && currentTrackId != null) {
            shuffledPlayedIds.add(currentTrackId)
        }
    }

    fun nextTrackId(
        trackIds: List<String>,
        currentTrackId: String?,
        isShuffleEnabled: Boolean,
        repeatMode: RepeatMode,
        fromCompletion: Boolean
    ): String? {
        if (trackIds.isEmpty()) return null

        if (fromCompletion &&
            repeatMode == RepeatMode.ONE &&
            currentTrackId != null &&
            currentTrackId in trackIds
        ) {
            return currentTrackId
        }

        if (isShuffleEnabled) {
            if (currentTrackId == null) {
                return trackIds[random.nextInt(trackIds.size)]
            }
            if (trackIds.size == 1) {
                return if (fromCompletion && repeatMode == RepeatMode.OFF) {
                    shuffledPlayedIds.clear()
                    null
                } else {
                    trackIds[0]
                }
            }
            var unplayed = trackIds.filter { it !in shuffledPlayedIds && it != currentTrackId }
            if (unplayed.isEmpty()) {
                // Reset the pass before returning null so playing any track afterward
                // starts a fresh shuffle pass instead of stopping after one song.
                shuffledPlayedIds.clear()
                if (fromCompletion && repeatMode == RepeatMode.OFF) {
                    return null
                }
                shuffledPlayedIds.add(currentTrackId)
                unplayed = trackIds.filter { it != currentTrackId }
            }
            return unplayed[random.nextInt(unplayed.size)]
        }

        val currentIdx = if (currentTrackId != null) trackIds.indexOf(currentTrackId) else -1
        if (currentIdx >= 0 && currentIdx + 1 < trackIds.size) {
            return trackIds[currentIdx + 1]
        }
        return if (!fromCompletion || repeatMode == RepeatMode.ALL) {
            trackIds[0]
        } else {
            null
        }
    }

    fun previousTrackId(
        trackIds: List<String>,
        currentTrackId: String?,
        isShuffleEnabled: Boolean
    ): String? {
        if (trackIds.isEmpty()) return null

        if (isShuffleEnabled) {
            while (playHistory.isNotEmpty()) {
                val prevId = playHistory.removeLast()
                if (prevId != currentTrackId && prevId in trackIds) {
                    // Mark current track unplayed again so stepping back from the final
                    // shuffled song allows playback to continue forward when prevId ends.
                    if (currentTrackId != null) {
                        shuffledPlayedIds.remove(currentTrackId)
                    }
                    return prevId
                }
            }
        }

        val currentIdx = if (currentTrackId != null) trackIds.indexOf(currentTrackId) else -1
        val prevIdx = if (currentIdx <= 0) trackIds.lastIndex else currentIdx - 1
        return trackIds[prevIdx]
    }
}
