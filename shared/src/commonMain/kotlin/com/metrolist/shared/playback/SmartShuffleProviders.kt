/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import com.metrolist.shared.model.RadioQueuePage
import com.metrolist.shared.model.SongItem

/** One radio page for a seed track, with a way to ask for the next one. */
class SmartShuffleRadio(
    val songs: List<SongItem>,
    val next: (suspend () -> SmartShuffleRadio?)? = null,
)

/** Builds a lazily paged radio result from the first page and a continuation loader. */
fun smartShuffleRadio(
    page: RadioQueuePage,
    loadNext: suspend (String) -> RadioQueuePage,
): SmartShuffleRadio =
    SmartShuffleRadio(
        songs = page.songs,
        next =
            page.continuation?.let { token ->
                { smartShuffleRadio(loadNext(token), loadNext) }
            },
    )

/** Everything Smart shuffle needs from the host platform. */
class SmartShuffleProviders(
    /** Loads the radio songs for a seed track. */
    val radio: suspend (seedId: String) -> SmartShuffleRadio,
    /** Song ids that must never be suggested: liked songs and recent plays. */
    val excludedSongIds: suspend () -> List<String>,
    /** True for songs the user blocked, liked or disliked. */
    val isExcluded: (SongItem) -> Boolean,
    /**
     * Adds [song] right after displayed index [afterIndex]. Defaults to the shared queue; hosts whose
     * playback playlist is a separate structure replace it with their own insertion path.
     */
    val insert: (queue: MusicQueue, song: SongItem, afterIndex: Int) -> Unit = { queue, song, afterIndex ->
        queue.addToQueue(song, insertIndex = afterIndex + 1)
    },
)
