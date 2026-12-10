# Android Smart Shuffle Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Bring the desktop Smart shuffle to Android: three playback modes, radio recommendations interleaved in the queue, the same filters, and the adjustable frequency.

**Architecture:** The recommendation engine moves out of `desktopApp`'s `PlayerState` into a shared `SmartShuffleScheduler` that drives the shared `MusicQueue` through injected providers (radio, exclusions, blocking). Desktop keeps its current behaviour by delegating to that class; Android instantiates it from `ExoPlaybackPlayer`, which already owns a `MusicQueue`. The mobile player UI gains the three modes behind a capability flag so iOS keeps plain shuffle.

**Tech Stack:** Kotlin Multiplatform, Compose Multiplatform, Room (KSP), Media3/ExoPlayer, Gradle.

**Spec:** [docs/desktop.md](../../desktop.md#L3) describes the shipped desktop behaviour. The desktop implementation on `main` (`feat(desktop): add smart shuffle`) is the reference for queues, filters and persistence; this plan keeps that behaviour identical while making it shared.

## Global Constraints

- User-facing text lives only in `shared/src/commonMain/composeResources/values/strings.xml`, accessed with `stringResource(Res.string.<key>)`. Existing keys `smart_shuffle`, `playback_normal`, `smart_shuffle_frequency`, `smart_shuffle_frequency_desc`, `smart_shuffle_frequency_automatic`, `smart_shuffle_frequency_every_songs` and `smart_shuffle_recommendation` are reused; add no new ones in this plan.
- Never add keys to `values-*/strings.xml`; Weblate owns locale catalogs.
- Do not bump `appVersion`.
- Tests: the repo runs tests only for parsers, migrations, storage/crypto and protocol codecs. Queue and player behaviour must not gain tests; verification is a build plus the manual device checks listed per task.
- Desktop must not regress: `./gradlew :desktopApp:build` stays green after every task.
- Listen Together guests, Device Connect followers and cast receivers never schedule recommendations locally.
- Format changed Kotlin with `./gradlew :androidApp:ktlintCheck :desktopApp:ktlintCheck :shared:ktlintCheck` (run `ktlintFormat` variants first if needed).

## File Structure

| File | Responsibility |
| --- | --- |
| `shared/src/commonMain/kotlin/com/metrolist/shared/playback/SmartShuffleScheduler.kt` (create) | Queue-agnostic engine: cadence, radio fetch, filtering, insertion, seed bookkeeping |
| `shared/src/commonMain/kotlin/com/metrolist/shared/playback/SmartShuffleProviders.kt` (create) | Data class bundling the injected providers so both platforms construct the same object |
| `desktopApp/src/jvmMain/kotlin/com/metrolist/desktop/state/playback/PlayerState.kt` (modify) | Delegates its current `scheduleSmartShuffle` to the shared scheduler |
| `androidApp/src/main/kotlin/com/metrolist/android/playback/ExoPlaybackPlayer.kt` (modify) | Owns the scheduler, feeds providers, observes index changes, trims persisted queue |
| `androidApp/src/main/kotlin/com/metrolist/android/playback/AndroidPlaybackPlayer.kt` (modify) | Adds the three-mode entry point to the player interface |
| `androidApp/src/main/kotlin/com/metrolist/android/playback/MusicService.kt` (modify) | Media-session shuffle command keeps toggling plain shuffle only |
| `shared/src/commonMain/kotlin/com/metrolist/shared/ui/components/PlayerConnectedButtonGroup.kt` (modify) | Renders Normal / Shuffle / Smart controls when the platform supports them |
| `shared/src/commonMain/kotlin/com/metrolist/shared/ui/player/PlayerBottomControls.kt`, `PlayerLayout.kt`, `FullscreenPlayer.kt` (modify) | Pass the new callbacks and the capability flag down |
| `shared/src/commonMain/kotlin/com/metrolist/shared/ui/settings/PlaybackSettingsRegistration.kt` (modify) | Shows the frequency choice on Android too |

---

### Task 1: Shared scheduler, desktop delegated

**Files:**
- Create: `shared/src/commonMain/kotlin/com/metrolist/shared/playback/SmartShuffleProviders.kt`
- Create: `shared/src/commonMain/kotlin/com/metrolist/shared/playback/SmartShuffleScheduler.kt`
- Modify: `desktopApp/src/jvmMain/kotlin/com/metrolist/desktop/state/playback/PlayerState.kt:2828-2922`

**Interfaces:**
- Produces: `SmartShuffleProviders(radio: suspend (String) -> List<SongItem>, excludedSongIds: suspend () -> List<String>, isBlocked: (SongItem) -> Boolean)`
- Produces: `class SmartShuffleScheduler(scope, queue: MusicQueue, providers, onQueueChanged: () -> Unit)` with `fun schedule()`, `fun cancel()`, `fun resetSession()`, `fun pendingIndices(): Set<Int>`, `fun trimSnapshot(snapshot: MusicQueueSnapshot): MusicQueueSnapshot`
- Consumes: `MusicQueue`, `QUEUE_SOURCE_SMART_SHUFFLE`, `Settings.shared.smartShuffleFrequency`

- [ ] **Step 1: Add the providers holder**

```kotlin
package com.metrolist.shared.playback

import com.metrolist.shared.model.SongItem

/** Everything the scheduler needs from the host platform. */
class SmartShuffleProviders(
    val radio: suspend (seedId: String) -> List<SongItem>,
    val excludedSongIds: suspend () -> List<String>,
    val isBlocked: (SongItem) -> Boolean,
)
```

- [ ] **Step 2: Move the engine, keeping behaviour identical**

Copy the body of `PlayerState.scheduleSmartShuffle` into `SmartShuffleScheduler.schedule()`, replacing the inline dependencies with the providers and the settings lookup. Keep the exact constants and guards: interval `3 / 4 / 6` from `SmartShuffleFrequency.interval` with the queue-length fallback, `attempts < 4`, `upcomingSuggestions < 4`, the random pick from the filtered radio list, and the one-retry rule for failed seeds.

```kotlin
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
    var active: Boolean = false
        private set

    fun schedule() { /* moved loop, same order: exclusions, interval, walk, insert, queueChanged */ }

    fun cancel() { job?.cancel() }

    fun resetSession() { seen.clear(); attemptedSeeds.clear(); retriedSeeds.clear() }

    fun pendingIndices(): Set<Int> { /* indices > current with QUEUE_SOURCE_SMART_SHUFFLE */ }

    fun trimSnapshot(snapshot: MusicQueueSnapshot): MusicQueueSnapshot { /* moved persistence filter */ }
}
```

- [ ] **Step 3: Point desktop at it**

In `PlayerState`, build the scheduler once next to `private val queue = MusicQueue()`:

```kotlin
private val smartShuffle =
    SmartShuffleScheduler(
        scope = scope,
        queue = queue,
        providers =
            SmartShuffleProviders(
                radio = { seed -> GlobalYouTubeRepository.instance.startRadioQueue(seed).songs },
                excludedSongIds = {
                    SongLikeState.likedSongs.value.map { it.id } +
                        database.dao().recentlyPlayedSongIds(System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000)
                },
                isBlocked = ::isSongBlocked,
            ),
        onQueueChanged = ::queueChanged,
    )
```

`scheduleSmartShuffle()` becomes `if (smartShuffleEnabled) { smartShuffle.active = true; smartShuffle.schedule() }`, `setShuffleMode` removes `smartShuffle.pendingIndices()` and calls `smartShuffle.resetSession()`, and `persistPlaybackState` uses `smartShuffle.trimSnapshot(snapshot)`.

- [ ] **Step 4: Verify desktop did not change behaviour**

Run: `./gradlew :desktopApp:build`
Expected: BUILD SUCCESSFUL, the backup and ktlint suites included.

- [ ] **Step 5: Commit**

```bash
git add shared/src/commonMain/kotlin/com/metrolist/shared/playback/SmartShuffle*.kt \
  desktopApp/src/jvmMain/kotlin/com/metrolist/desktop/state/playback/PlayerState.kt
git commit -m "refactor(playback): move smart shuffle into shared code"
```

---

### Task 2: Android owns a scheduler

**Files:**
- Modify: `androidApp/src/main/kotlin/com/metrolist/android/playback/ExoPlaybackPlayer.kt` (queue at line 383, `addToQueue` at 1404)

**Interfaces:**
- Consumes: `SmartShuffleScheduler`, `SmartShuffleProviders`
- Produces: `ExoPlaybackPlayer.setSmartShuffleEnabled(enabled: Boolean)`, `val smartShuffleEnabled: StateFlow<Boolean>`

- [ ] **Step 1: Construct the scheduler beside the queue**

```kotlin
private val smartShuffle =
    SmartShuffleScheduler(
        scope = scope,
        queue = queue,
        providers =
            SmartShuffleProviders(
                radio = { seed -> GlobalYouTubeRepository.instance.startRadioQueue(seed).songs },
                excludedSongIds = { liked + recentSevenDays },
                isBlocked = { song -> Settings.shared.isSongBlocked(song.id) },
            ),
        onQueueChanged = ::onQueueChanged,
    )
```

Read the surrounding file for how it reaches `SongLikeState.likedSongs` and the history DAO; if it has no `MusicDatabase` reference, take it from the same source `MusicService` uses rather than adding a new dependency.

- [ ] **Step 2: Schedule on track change**

Add to the existing index observer (the flow that already updates the persisted position):

```kotlin
queue.currentIndex.collect { index ->
    if (index < lastIndex) smartShuffle.resetSession()
    lastIndex = index
    if (smartShuffle.active) smartShuffle.schedule()
}
```

- [ ] **Step 3: Enter and leave the mode**

```kotlin
fun setSmartShuffleEnabled(enabled: Boolean) {
    if (isListenTogetherGuest || deviceFollowing) return
    if (smartShuffle.active && !enabled) queue.removeAt(smartShuffle.pendingIndices())
    smartShuffle.active = enabled
    if (!enabled) smartShuffle.cancel() else smartShuffle.schedule()
}
```

- [ ] **Step 4: Keep the saved queue clean**

Wherever the Android player persists its queue snapshot, apply `smartShuffle.trimSnapshot(...)` first, mirroring `PlayerState.persistPlaybackState`.

- [ ] **Step 5: Verify**

Run: `./gradlew :androidApp:assembleDebug :androidApp:ktlintCheck`
Expected: BUILD SUCCESSFUL.

Manual, on a device: play an album with shuffle on, enable the mode through the API, confirm suggestions appear after the configured number of songs and carry `QUEUE_SOURCE_SMART_SHUFFLE`.

- [ ] **Step 6: Commit**

```bash
git add androidApp/src/main/kotlin/com/metrolist/android/playback/ExoPlaybackPlayer.kt
git commit -m "feat(android): schedule smart shuffle from the player"
```

---

### Task 3: Three modes on the Android player surface

**Files:**
- Modify: `androidApp/src/main/kotlin/com/metrolist/android/playback/AndroidPlaybackPlayer.kt:205`
- Modify: `androidApp/src/main/kotlin/com/metrolist/android/playback/MusicService.kt:3758`

**Interfaces:**
- Consumes: `ExoPlaybackPlayer.setSmartShuffleEnabled`
- Produces: `PlaybackController.setShuffleSelection(selection)`-style entry used by the UI layer

- [ ] **Step 1: Extend the player interface**

`AndroidPlaybackPlayer` already exposes `shuffleEnabled: StateFlow<Boolean>` and `toggleShuffle(preserveHistory)`. Add `fun setSmartShuffle(enabled: Boolean)` delegating to `ExoPlaybackPlayer.setSmartShuffleEnabled`, and keep `toggleShuffle` semantics: from smart it turns shuffle off entirely, exactly like desktop.

- [ ] **Step 2: Leave the media session alone**

`MusicService` handles `ACTION_TOGGLE_SHUFFLE` at line 3758. It must keep toggling plain shuffle; smart mode is a UI-only entry point, so notification, Bluetooth and Automotive behaviour stay unchanged. Add a comment only if the existing branch reads ambiguously.

- [ ] **Step 3: Verify**

Run: `./gradlew :androidApp:assembleDebug`
Expected: BUILD SUCCESSFUL.

Manual: toggle shuffle from the notification over a smart session and confirm it exits smart mode instead of leaving a half state.

- [ ] **Step 4: Commit**

```bash
git add androidApp/src/main/kotlin/com/metrolist/android/playback/AndroidPlaybackPlayer.kt
git commit -m "feat(android): expose smart shuffle on the player"
```

---

### Task 4: UI controls, settings gate and docs

**Files:**
- Modify: `shared/src/commonMain/kotlin/com/metrolist/shared/ui/components/PlayerConnectedButtonGroup.kt:64-115`
- Modify: `shared/src/commonMain/kotlin/com/metrolist/shared/ui/player/PlayerBottomControls.kt:200`, `shared/src/commonMain/kotlin/com/metrolist/shared/ui/player/PlayerLayout.kt:1068`, `shared/src/commonMain/kotlin/com/metrolist/shared/ui/player/FullscreenPlayer.kt:612`
- Modify: `shared/src/commonMain/kotlin/com/metrolist/shared/ui/settings/PlaybackSettingsRegistration.kt` (frequency item)
- Modify: `docs/desktop.md` or add `docs/android.md` note

**Interfaces:**
- Consumes: callbacks `onNormalClick`, `onShuffleClick`, `onSmartShuffleClick`, `isSmartShuffled`
- Produces: `supportsSmartShuffle: Boolean` capability threaded from the platform host

- [ ] **Step 1: Add the capability flag**

Thread a `supportsSmartShuffle: Boolean` from the host into `PlayerBottomControls`, `PlayerLayout` and `FullscreenPlayer`. Android passes `true`; the iOS host keeps `false`. Do not sniff the platform inside composables.

- [ ] **Step 2: Render three controls**

Mirror the desktop component: `Normal` with `MetrolistIcons.Default.MusicNote`, `Shuffle` with `MetrolistIcons.Rounded.Shuffle` selected when `isShuffled && !isSmartShuffled`, and `Smart shuffle` with `MetrolistIcons.Outlined.AutoAwesome` selected when `isSmartShuffled`, all shown only when `supportsSmartShuffle`.

- [ ] **Step 3: Enable the frequency setting on Android**

In `PlaybackSettingsRegistration`, change the gate from `host.platform == SettingsPlatform.DESKTOP` to `host.platform != SettingsPlatform.IOS` so the existing `smartShuffleFrequency` choice renders on Android.

- [ ] **Step 4: Document the Android behaviour**

Add a short paragraph to the smart shuffle documentation describing that Android shares the engine and that iOS keeps plain shuffle.

- [ ] **Step 5: Verify**

Run: `./gradlew :androidApp:assembleDebug :androidApp:lintDebug :androidApp:ktlintCheck :shared:ktlintCheck :desktopApp:build`
Expected: BUILD SUCCESSFUL.

Manual on device: the three controls appear in the player, fullscreen player and vintage controls; iOS build (macOS) shows plain shuffle only; the frequency setting appears in Ajustes › Reproducción › Cola.

- [ ] **Step 6: Commit**

```bash
git add shared/src/commonMain/kotlin/com/metrolist/shared/ui androidApp/src
git commit -m "feat(android): add smart shuffle controls"
```

---

## Self-review notes

- The scheduler keeps the desktop constants verbatim, so the two platforms cannot drift on cadence or filters.
- Nothing in this plan adds tests: the affected code is queue and UI behaviour, which the repo policy excludes.
- iOS is explicitly unsupported rather than silently broken; the capability flag is the only platform switch.
- Open risk to confirm while implementing: whether `ExoPlaybackPlayer` can reach the history DAO without new plumbing. If it cannot, pass the DAO through the constructor the same way `MusicService` receives it, and keep the provider lambda free of database calls.
