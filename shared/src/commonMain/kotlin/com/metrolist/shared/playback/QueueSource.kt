package com.metrolist.shared.playback

import com.metrolist.shared.model.SongItem

const val QUEUE_SOURCE_ADDED_MANUALLY = "metrolist:queue-source:added-manually"
const val QUEUE_SOURCE_AUTO_MIX = "metrolist:queue-source:auto-mix"
const val QUEUE_SOURCE_RECOMMENDED = "metrolist:queue-source:recommended"
const val QUEUE_SOURCE_SMART_SHUFFLE = "metrolist:queue-source:smart-shuffle"

fun String?.isRecommendedQueueSource(): Boolean =
    this == QUEUE_SOURCE_RECOMMENDED || this == QUEUE_SOURCE_SMART_SHUFFLE || this == "Recommended"

/**
 * Sources whose upcoming entries belong to the queue's separate suggestions section and jump to
 * the current position when tapped. Smart shuffle suggestions stay inline in the queue list at
 * their real playback position, marked with the sparkle, so they are deliberately excluded here
 * even though [isRecommendedQueueSource] still counts them as reusable pending entries.
 */
fun String?.isRadioSuggestionQueueSource(): Boolean = this == QUEUE_SOURCE_RECOMMENDED || this == "Recommended"

fun String?.isAutoMixQueueSource(): Boolean = this == QUEUE_SOURCE_AUTO_MIX

fun String?.isRecommendationGeneratedQueueSource(): Boolean = isRecommendedQueueSource() || isAutoMixQueueSource()

fun SongItem.asManuallyAddedQueueItem(): SongItem =
    copy(
        queueSourceTitle =
            queueSourceTitle
                ?.takeUnless(String::isRecommendationGeneratedQueueSource)
                ?: QUEUE_SOURCE_ADDED_MANUALLY,
    )
