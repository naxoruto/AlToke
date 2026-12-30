/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.utils.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Whether this queue is an edited version of [previous] and not a replacement for it. Smart shuffle
 * stays on when a linked device skips, adds or removes songs, and ends when it plays something else
 * or turns shuffle off.
 */
fun MusicQueueSnapshot.continuesSmartShuffleFrom(previous: MusicQueueSnapshot): Boolean {
    if (!isShuffled || previous.originalItems.isEmpty()) return false
    val ids = originalItems.mapTo(mutableSetOf()) { it.id }
    return previous.originalItems.count { it.id in ids } * 2 >= previous.originalItems.size
}

/**
 * Interleaves YouTube Music radio recommendations into a queue.
 *
 * Suggestions arrive after a configurable number of original songs, skip anything already queued,
 * liked, disliked, played in the last seven days or suggested in this session, and are tagged with
 * [QUEUE_SOURCE_SMART_SHUFFLE] so they can be removed when the mode is left.
 *
 * Radio pages are cached per seed while the queue lives, so re-entering the mode or rewinding the
 * queue does not hit the network again, and a failing seed is retried after [RETRY_DELAY_MS]
 * instead of being dropped for the whole session.
 */
class SmartShuffleScheduler(
    private val scope: CoroutineScope,
    private val queue: MusicQueue,
    private val providers: SmartShuffleProviders,
    private val onQueueChanged: () -> Unit,
) {
    private class SeedState {
        var attempts: Int = 0
        var lastFetchAt: Long = 0L
        var cached: List<SongItem>? = null
        var cachedAt: Long = 0L
        var nextPage: (suspend () -> SmartShuffleRadio?)? = null
    }

    private var job: Job? = null
    private val seen = mutableSetOf<String>()
    private val seeds = mutableMapOf<String, SeedState>()
    private var insertedInQueue = 0

    /** Whether recommendations should be scheduled for this queue. */
    var active: Boolean = false

    val isScheduling: Boolean get() = job?.isActive == true

    /** Call on every track change so the cadence and the wrap handling stay correct. */
    fun onIndexChanged(
        previousIndex: Int,
        index: Int,
    ) {
        // A wrap or a step back starts another pass, so cached seeds can be reused.
        if (index < previousIndex) seeds.clear()
        if (active) schedule(settleMs = SKIP_SETTLE_MS)
    }

    /** Clears everything remembered about this queue, including suggestions already used. */
    fun resetSession() {
        seen.clear()
        seeds.clear()
        insertedInQueue = 0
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

    /** Starts a new pass after [settleMs], so skipping through several songs does not request a radio for each one. */
    fun schedule(settleMs: Long = 0L) {
        job?.cancel()
        job =
            scope.launch {
                delay(settleMs)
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
                val interval = resolveInterval(originals)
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
                Logger.i(
                    TAG,
                    "Pass start: size=${queue.items.value.size} index=${queue.currentIndex.value} " +
                        "originals=$originals interval=$interval excluded=${excluded.size}",
                )
                while (
                    active &&
                    index < queue.items.value.size &&
                    attempts < MAX_ATTEMPTS_PER_PASS &&
                    upcomingSuggestions < MAX_UPCOMING &&
                    insertedInQueue < MAX_PER_QUEUE
                ) {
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
                    // Earlier passes may already have placed a suggestion ahead. Adding another one closer than
                    // the interval would stack them, so continue counting from the existing one.
                    val nextSuggestion = nextSuggestionIndex(index)
                    if (nextSuggestion != null && nextSuggestion - index - 1 < interval) {
                        index = nextSuggestion
                        continue
                    }
                    sinceSuggestion = 0
                    val seed = song.id
                    val state = seeds.getOrPut(seed) { SeedState() }
                    if (!state.canFetch()) {
                        index++
                        continue
                    }
                    attempts++
                    val suggestion = fetchCandidates(seed, state, excluded).randomOrNull()
                    val queuedSeed =
                        queue.items.value
                            .getOrNull(index)
                            ?.id
                    if (suggestion != null &&
                        active &&
                        queuedSeed == seed &&
                        queue.items.value.none { it.id == suggestion.id } &&
                        !providers.isExcluded(suggestion)
                    ) {
                        providers.insert(
                            queue,
                            suggestion.copy(queueSourceTitle = QUEUE_SOURCE_SMART_SHUFFLE),
                            index,
                        )
                        excluded += suggestion.id
                        seen += suggestion.id
                        inserted++
                        insertedInQueue++
                        upcomingSuggestions++
                        Logger.i(TAG, "Inserted ${suggestion.id} after index $index")
                        // A later fetch in this pass can be cancelled, so report each insertion right away.
                        onQueueChanged()
                        index++
                    }
                    index++
                }
                Logger.i(TAG, "Pass done: inserted=$inserted attempts=$attempts")
            }
    }

    private fun nextSuggestionIndex(afterIndex: Int): Int? {
        val items = queue.items.value
        return (afterIndex + 1..items.lastIndex).firstOrNull { items[it].queueSourceTitle == QUEUE_SOURCE_SMART_SHUFFLE }
    }

    private fun resolveInterval(originals: Int): Int =
        if (Settings.shared.smartShuffleAutomatic) {
            when {
                originals >= 60 -> 6
                originals >= 12 -> 4
                else -> 3
            }
        } else {
            Settings.shared.smartShuffleInterval.coerceIn(MIN_INTERVAL, MAX_INTERVAL)
        }

    private fun SeedState.canFetch(): Boolean = attempts < MAX_SEED_ATTEMPTS && currentTime() - lastFetchAt >= RETRY_DELAY_MS

    private suspend fun fetchCandidates(
        seed: String,
        state: SeedState,
        excluded: Set<String>,
    ): List<SongItem> {
        val now = currentTime()
        val cached = state.cached
        if (cached != null && now - state.cachedAt < CACHE_TTL_MS) {
            return cached.filter { isValid(it, excluded) }
        }
        val page =
            try {
                withContext(Dispatchers.IO) { providers.radio(seed) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Logger.w(TAG, "Radio failed for $seed (${error::class.simpleName})")
                null
            }
        // Counted once the request ends, so a track change that cancels it does not use up a retry.
        state.attempts++
        state.lastFetchAt = now
        if (page == null) return emptyList()
        state.nextPage = page.next
        var songs = page.songs
        state.cached = songs
        state.cachedAt = now
        var valid = songs.filter { isValid(it, excluded) }
        var next = page.next
        var pages = 1
        // Continuation pages do not consume the retry budget; only first-page fetches do.
        while (valid.isEmpty() && next != null && pages < MAX_PAGES_PER_SEED) {
            val pageNext = next
            val more =
                try {
                    withContext(Dispatchers.IO) { pageNext?.invoke() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Logger.w(TAG, "Radio page $pages failed for $seed (${error::class.simpleName})")
                    null
                } ?: break
            pages++
            songs = songs + more.songs
            state.cached = songs
            state.nextPage = more.next
            next = more.next
            valid = songs.filter { isValid(it, excluded) }
        }
        if (valid.isEmpty()) {
            Logger.i(
                TAG,
                "Seed $seed: no usable candidate from $pages page(s), ${songs.size} songs, " +
                    rejectionBreakdown(songs, excluded),
            )
        } else {
            Logger.i(TAG, "Seed $seed: ${valid.size} candidate(s) from $pages page(s), ${songs.size} songs")
        }
        return valid
    }

    private fun isValid(
        song: SongItem,
        excluded: Set<String>,
    ): Boolean = !song.isUnavailable && !providers.isExcluded(song) && song.id !in excluded

    private fun rejectionBreakdown(
        songs: List<SongItem>,
        excluded: Set<String>,
    ): String {
        var unavailable = 0
        var blockedOrRated = 0
        var duplicate = 0
        for (song in songs) {
            when {
                song.isUnavailable -> unavailable++
                providers.isExcluded(song) -> blockedOrRated++
                song.id in excluded -> duplicate++
            }
        }
        return "rejected: unavailable=$unavailable blockedOrRated=$blockedOrRated duplicate=$duplicate"
    }

    private fun currentTime(): Long = System.currentTimeMillis()

    private companion object {
        const val TAG = "SmartShuffle"
        const val MAX_ATTEMPTS_PER_PASS = 4
        const val MAX_UPCOMING = 4
        const val MAX_PER_QUEUE = 20
        const val MAX_SEED_ATTEMPTS = 3
        const val MAX_PAGES_PER_SEED = 3
        const val MIN_INTERVAL = 2
        const val MAX_INTERVAL = 8
        const val CACHE_TTL_MS = 5L * 60L * 1000L
        const val RETRY_DELAY_MS = 30L * 1000L
        const val SKIP_SETTLE_MS = 400L
    }
}
