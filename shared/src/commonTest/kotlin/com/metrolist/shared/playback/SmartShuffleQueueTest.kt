package com.metrolist.shared.playback

import com.metrolist.shared.model.SongItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SmartShuffleQueueTest {
    private fun song(
        id: String,
        source: String? = null,
    ) = SongItem(id = id, title = id, thumbnail = null, artists = emptyList(), album = null, queueSourceTitle = source)

    private fun queueOf(
        ids: List<String>,
        shuffled: Boolean = true,
    ): MusicQueue =
        MusicQueue().apply {
            setQueue(ids.map { song(it) }, 0)
            if (shuffled) toggleShuffle()
        }

    private val ids = (1..8).map { "song-$it" }

    @Test
    fun skippingAndEditingTheQueueKeepsSmartShuffle() {
        val queue = queueOf(ids)
        val previous = queue.snapshot()

        queue.skipTo(3)
        assertTrue(queue.snapshot().continuesSmartShuffleFrom(previous))

        queue.addToQueue(song("added"), insertIndex = 5)
        queue.removeQueueItem(7)
        assertTrue(queue.snapshot().continuesSmartShuffleFrom(previous))
    }

    @Test
    fun turningShuffleOffOrPlayingSomethingElseEndsSmartShuffle() {
        val queue = queueOf(ids)
        val previous = queue.snapshot()

        queue.toggleShuffle()
        assertFalse(queue.snapshot().continuesSmartShuffleFrom(previous))
        assertFalse(queueOf((1..8).map { "other-$it" }).snapshot().continuesSmartShuffleFrom(previous))
        assertFalse(previous.continuesSmartShuffleFrom(MusicQueueSnapshot()))
    }
}
