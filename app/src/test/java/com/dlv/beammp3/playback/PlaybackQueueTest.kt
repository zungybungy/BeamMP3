package com.dlv.beammp3.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class PlaybackQueueTest {

    private val library = (1..10).map { "t$it" }

    @Test
    fun shuffleWithRepeatOffPlaysEveryTrackOnceThenResetsForNextPass() {
        val queue = PlaybackQueue(random = Random(42))

        // First full pass
        var current: String? = library.first()
        queue.onTrackStarted(null, current!!)
        val played = mutableListOf(current)

        while (true) {
            val next = queue.nextTrackId(library, current, isShuffleEnabled = true, RepeatMode.OFF, fromCompletion = true)
                ?: break
            queue.onTrackStarted(current, next)
            current = next
            played.add(next)
        }

        assertEquals(library.size, played.size)
        assertEquals(library.toSet(), played.toSet())

        // After the pass completes, tapping any track must start a fresh pass (not stop after 1 song)
        val restarted = "t5"
        queue.onTrackStarted(current, restarted)
        val secondPassNext = queue.nextTrackId(library, restarted, isShuffleEnabled = true, RepeatMode.OFF, fromCompletion = true)
        assertNotNull("Expected shuffle to continue after starting a track post-pass", secondPassNext)
        assertNotEquals(restarted, secondPassNext)
    }

    @Test
    fun previousOnLastShuffledTrackContinuesWhenEarlierSongEnds() {
        val queue = PlaybackQueue(random = Random(7))
        var current = library.first()
        queue.onTrackStarted(null, current)

        // Advance to the very last song of the shuffle pass
        repeat(library.size - 1) {
            val next = queue.nextTrackId(library, current, isShuffleEnabled = true, RepeatMode.OFF, fromCompletion = true)
            assertNotNull(next)
            queue.onTrackStarted(current, next!!)
            current = next
        }

        // Step back to the previous song
        val prev = queue.previousTrackId(library, current, isShuffleEnabled = true)
        assertNotNull(prev)
        assertNotEquals(current, prev)
        queue.onTrackStarted(current, prev!!, recordHistory = false)

        // When that earlier song completes, it should continue to the track we stepped back from
        val afterPrev = queue.nextTrackId(library, prev, isShuffleEnabled = true, RepeatMode.OFF, fromCompletion = true)
        assertEquals(current, afterPrev)
    }

    @Test
    fun shuffleWithRepeatAllNeverRepeatsSameTrackConsecutively() {
        val queue = PlaybackQueue(random = Random(99))
        var current = library.first()
        queue.onTrackStarted(null, current)

        repeat(50) {
            val next = queue.nextTrackId(library, current, isShuffleEnabled = true, RepeatMode.ALL, fromCompletion = true)
            assertNotNull(next)
            assertNotEquals(current, next)
            queue.onTrackStarted(current, next!!)
            current = next
        }
    }

    @Test
    fun repeatOneLoopsOnCompletionButManualSkipAdvances() {
        val queue = PlaybackQueue(random = Random(1))
        val current = "t3"
        queue.onTrackStarted(null, current)

        assertEquals(
            "t3",
            queue.nextTrackId(library, current, isShuffleEnabled = false, RepeatMode.ONE, fromCompletion = true)
        )
        assertEquals(
            "t4",
            queue.nextTrackId(library, current, isShuffleEnabled = false, RepeatMode.ONE, fromCompletion = false)
        )
    }

    @Test
    fun previousSkipsStaleHistoryMatchingCurrentTrack() {
        val queue = PlaybackQueue(random = Random(5))
        // Play sequentially: t1 -> t2 -> t3, then go back sequentially to t1
        queue.onTrackStarted(null, "t1")
        queue.onTrackStarted("t1", "t2")
        queue.onTrackStarted("t2", "t3")
        // History now has [t1, t2]; stepping back with shuffle off leaves history intact
        val backTo2 = queue.previousTrackId(library, "t3", isShuffleEnabled = false)
        assertEquals("t2", backTo2)
        queue.onTrackStarted("t3", "t2", recordHistory = false)

        // Now turn shuffle on and press Previous while on t2: stale "t2" entry must be skipped
        queue.onShuffleToggled(enabled = true, currentTrackId = "t2")
        val prev = queue.previousTrackId(library, "t2", isShuffleEnabled = true)
        assertEquals("t1", prev)
    }

    @Test
    fun startingWithNoCurrentTrackAndShufflePicksRandomly() {
        val picks = (1..20).map { seed ->
            val queue = PlaybackQueue(random = Random(seed))
            queue.nextTrackId(library, currentTrackId = null, isShuffleEnabled = true, RepeatMode.OFF, fromCompletion = false)
        }.toSet()
        assertTrue("Expected shuffle start to pick varied tracks, got $picks", picks.size > 1)
    }

    @Test
    fun sequentialStopsAtEndWhenRepeatOffAndWrapsWhenRepeatAll() {
        val queue = PlaybackQueue()
        val last = library.last()
        assertNull(queue.nextTrackId(library, last, isShuffleEnabled = false, RepeatMode.OFF, fromCompletion = true))
        assertEquals(library.first(), queue.nextTrackId(library, last, isShuffleEnabled = false, RepeatMode.ALL, fromCompletion = true))
        assertEquals(library.first(), queue.nextTrackId(library, last, isShuffleEnabled = false, RepeatMode.OFF, fromCompletion = false))
    }
}
