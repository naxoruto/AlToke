/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import com.metrolist.shared.settings.Settings
import com.metrolist.shared.utils.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Interleaves YouTube Music radio recommendations into a queue.
 *
 * Suggestions arrive after a configurable number of original songs, skip anything already queued,
 * liked, played in the last seven days or suggested in this session, and are tagged with
 * [QUEUE_SOURCE_SMART_SHUFFLE] so they can be removed when the mode is left.
 */
class SmartShuffleScheduler(
    private val scope: CoroutineScope,
    private val queue: MusicQueue,
    private val providers: SmartShuffleProviders,
    private val onQueueChanged: () -> Unit,
) {
    private var job: Job? = null
    private val seen = mutableSetOf<String>()
    private val attemptedSeeds = mutableSetOf<String>()
    private val retriedSeeds = mutableSetOf<String>()

    /** Whether recommendations should be scheduled for this queue. */
    var active: Boolean = false

    val isScheduling: Boolean get() = job?.isActive == true

    /** Call on every track change so the cadence and the wrap handling stay correct. */
    fun onIndexChanged(
        previousIndex: Int,
        index: Int,
    ) {
        // A wrap or a step back starts another pass, so seeds that already failed may be retried.
        if (index < previousIndex) resetSeedTracking()
        if (active) schedule()
    }

    /** Clears everything remembered about this queue, including suggestions already used. */
    fun resetSession() {
        seen.clear()
        resetSeedTracking()
    }

    fun cancel() {
        job?.cancel()
    }

    /** Indices of upcoming suggestions, used when leaving the mode. */
    fun pendingIndices(): Set<Int> {
        val currentIndex = queue.currentIndex.value
        return queue.items.value.indices.filterTo(mutableSetOf()) {
            it > currentIndex && queue.items.value[it].queueSourceTitle == QUEUE_SOURCE_SMART_SHUFFLE
        }
    }

    /** Copies a queue snapshot without upcoming suggestions, so they are never persisted. */
    fun trimSnapshot(snapshot: MusicQueueSnapshot): MusicQueueSnapshot {
        val retainedIndices =
            snapshot.displayedItems.indices.filter { index ->
                index <= snapshot.currentIndex ||
                    snapshot.displayedItems[index].queueSourceTitle != QUEUE_SOURCE_SMART_SHUFFLE
            }
        val retainedOriginalIndices = retainedIndices.map { snapshot.originalIndices[it] }.toSet()
        val originalOrder = snapshot.originalItems.indices.filter { it in retainedOriginalIndices }
        val newOriginalIndices = originalOrder.withIndex().associate { it.value to it.index }
        return snapshot.copy(
            displayedItems = retainedIndices.map(snapshot.displayedItems::get),
            originalItems = originalOrder.map(snapshot.originalItems::get),
            originalIndices = retainedIndices.map { newOriginalIndices.getValue(snapshot.originalIndices[it]) },
        )
    }

    fun schedule() {
        job?.cancel()
        job =
            scope.launch {
                val excluded = queue.items.value.mapTo(mutableSetOf()) { it.id }
                excluded += seen
                val externalExclusions =
                    try {
                        withContext(Dispatchers.IO) { providers.excludedSongIds() }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Logger.e(TAG, "Could not load smart shuffle exclusions", error)
                        return@launch
                    }
                excluded += externalExclusions
                val originals = queue.items.value.count { it.queueSourceTitle != QUEUE_SOURCE_SMART_SHUFFLE }
                val interval =
                    Settings.shared.smartShuffleFrequency.interval
                        ?: when {
                            originals >= 60 -> 6
                            originals >= 12 -> 4
                            else -> 3
                        }
                var sinceSuggestion =
                    queue.items.value
                        .take(queue.currentIndex.value + 1)
                        .takeLastWhile { it.queueSourceTitle != QUEUE_SOURCE_SMART_SHUFFLE }
                        .size % interval
                var inserted = 0
                var attempts = 0
                var index = queue.currentIndex.value + 1
                var upcomingSuggestions =
                    queue.items.value
                        .drop(index)
                        .count { it.queueSourceTitle == QUEUE_SOURCE_SMART_SHUFFLE }
                while (active && index < queue.items.value.size && attempts < 4 && upcomingSuggestions < 4) {
                    val song = queue.items.value[index]
                    if (song.queueSourceTitle == QUEUE_SOURCE_SMART_SHUFFLE) {
                        sinceSuggestion = 0
                        index++
                        continue
                    }
                    sinceSuggestion++
                    if (sinceSuggestion < interval) {
                        index++
                        continue
                    }
                    sinceSuggestion = 0
                    val seed = song.id
                    if (seed in attemptedSeeds) {
                        index++
                        continue
                    }
                    attempts++
                    val candidates =
                        try {
                            withContext(Dispatchers.IO) { providers.radio(seed) }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            emptyList()
                        }
                    // Pick a random valid candidate rather than the first: a radio's opening entry is usually the seed artist.
                    val suggestion =
                        candidates
                            .filter { !it.isUnavailable && !providers.isExcluded(it) && it.id !in excluded }
                            .randomOrNull()
                    if (suggestion == null) {
                        // A radio miss is usually transient, so allow one retry on a later pass before retiring the seed.
                        if (seed in retriedSeeds) {
                            attemptedSeeds += seed
                            retriedSeeds -= seed
                        } else {
                            retriedSeeds += seed
                        }
                    } else {
                        attemptedSeeds += seed
                        retriedSeeds -= seed
                    }
                    if (suggestion != null && active && queue.items.value
                            .getOrNull(index)
                            ?.id == seed &&
                        queue.items.value.none { it.id == suggestion.id } && !providers.isExcluded(suggestion)
                    ) {
                        val recommended = suggestion.copy(queueSourceTitle = QUEUE_SOURCE_SMART_SHUFFLE)
                        queue.addToQueue(recommended, insertIndex = index + 1)
                        excluded += suggestion.id
                        seen += suggestion.id
                        inserted++
                        upcomingSuggestions++
                        index++
                    }
                    index++
                }
                if (inserted > 0) onQueueChanged()
            }
    }

    private fun resetSeedTracking() {
        attemptedSeeds.clear()
        retriedSeeds.clear()
    }

    private companion object {
        const val TAG = "SmartShuffle"
    }
}
