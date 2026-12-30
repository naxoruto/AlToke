/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

/** Playback order exposed to every UI surface. SMART always implies shuffle is on. */
enum class ShuffleMode {
    NORMAL,
    SHUFFLE,
    SMART,
}
