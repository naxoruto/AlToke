/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import com.metrolist.shared.model.SongItem

/** Everything Smart shuffle needs from the host platform. */
class SmartShuffleProviders(
    /** Loads the radio songs for a seed track. */
    val radio: suspend (seedId: String) -> List<SongItem>,
    /** Song ids that must never be suggested: liked songs and recent plays. */
    val excludedSongIds: suspend () -> List<String>,
    /** True for songs the user blocked or liked. */
    val isExcluded: (SongItem) -> Boolean,
    /**
     * Adds [song] right after displayed index [afterIndex]. Defaults to the shared queue; hosts whose
     * playback playlist is a separate structure replace it with their own insertion path.
     */
    val insert: (queue: MusicQueue, song: SongItem, afterIndex: Int) -> Unit = { queue, song, afterIndex ->
        queue.addToQueue(song, insertIndex = afterIndex + 1)
    },
)
