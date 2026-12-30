/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

/** Capabilities the host platform enables at startup. */
object PlaybackCapabilities {
    /** True when the platform can interleave Smart shuffle suggestions; iOS keeps plain shuffle. */
    var supportsSmartShuffle: Boolean = false
}
