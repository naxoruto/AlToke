# Smart Shuffle 2.0 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Fix the broken Android wiring and raise Smart Shuffle to a coherent, persistent feature on desktop and Android, with one shuffle model, a simpler UI and better recommendations.

**Architecture:** A single `ShuffleMode` (NORMAL / SHUFFLE / SMART) becomes the only source of truth, owned by the player, persisted in settings and mirrored to every UI surface. The shared scheduler gains dislike filtering, radio paging, a bounded per-seed cache, a per-queue cap and simplified seed bookkeeping. The dedicated Normal button disappears; the frequency setting collapses to Automatic plus a 2–8 slider.

**Tech Stack:** Kotlin Multiplatform, Compose Multiplatform, Media3/ExoPlayer, Room, Gradle.

**Spec:** This plan supersedes the Android section of [2026-12-08-android-smart-shuffle.md](2026-12-08-android-smart-shuffle.md) and keeps the desktop behaviour described in [docs/desktop.md](../../desktop.md#L3). The audit findings that motivate Tasks 1–4 were read from `MusicQueue`, `ExoPlaybackPlayer`, `MusicService`, `PlayerConnection` and `QueueScreen` in the current branch.

## Global Constraints

- User-facing text lives only in `shared/src/commonMain/composeResources/values/strings.xml`, accessed with `stringResource(Res.string.<key>)`. Reuse `smart_shuffle`, `playback_normal`, `smart_shuffle_frequency*`. Add no keys to `values-*/`.
- Do not bump `appVersion`.
- No new tests: queue, player and UI behaviour are outside the repo's allowed test categories. Verification is a build plus the manual device checks per task.
- Desktop must stay green: `./gradlew :desktopApp:build` after every task.
- Listen Together guests, Device Connect followers and cast receivers never enable Smart Shuffle locally.
- `ShuffleMode.SMART` always implies shuffle is on, and turning shuffle off always clears SMART, no matter which surface did it.
- Format changed Kotlin with the module `ktlintFormat` tasks, then review the diff.

---

### Task 1: Shared model, scheduler improvements

**Files:**
- Create: `shared/src/commonMain/kotlin/com/metrolist/shared/playback/ShuffleMode.kt`
- Modify: `shared/src/commonMain/kotlin/com/metrolist/shared/playback/SmartShuffleProviders.kt`
- Modify: `shared/src/commonMain/kotlin/com/metrolist/shared/playback/SmartShuffleScheduler.kt`
- Modify: `shared/src/commonMain/kotlin/com/metrolist/shared/settings/SettingEnums.kt`
- Modify: `shared/src/commonMain/kotlin/com/metrolist/shared/settings/Settings.kt`

**Interfaces:**
- Produces: `enum class ShuffleMode { NORMAL, SHUFFLE, SMART }`
- Produces: `SmartShuffleRadio(songs: List<SongItem>, next: (suspend () -> SmartShuffleRadio?)?)`
- Produces: `SmartShuffleProviders(radio: suspend (String) -> SmartShuffleRadio, excludedSongIds: suspend () -> List<String>, isExcluded: (SongItem) -> Boolean, insert: (MusicQueue, SongItem, Int) -> Unit)`
- Produces: `Settings.shared.smartShuffleAutomatic: Boolean`, `Settings.shared.smartShuffleInterval: Int`
- Scheduler keeps: `schedule()`, `cancel()`, `resetSession()`, `onIndexChanged()`, `pendingIndices()`, `trimSnapshot()`

- [ ] **Step 1: Add the shared mode enum**

```kotlin
enum class ShuffleMode { NORMAL, SHUFFLE, SMART }
```

- [ ] **Step 2: Replace the frequency enum with two settings**

Delete `SmartShuffleFrequency` from `SettingEnums.kt` and its preference. Add:

```kotlin
var smartShuffleAutomatic by preference(true)
var smartShuffleInterval by preference(4)
```

- [ ] **Step 3: Introduce a pageable radio result**

```kotlin
class SmartShuffleRadio(
    val songs: List<SongItem>,
    val next: (suspend () -> SmartShuffleRadio?)? = null,
)
```

Change the provider signature so `radio` returns `SmartShuffleRadio`. Callers wrap the existing repository call:

```kotlin
radio = { seed ->
    val page = GlobalYouTubeRepository.instance.startRadioQueue(seed)
    SmartShuffleRadio(page.songs)
}
```

- [ ] **Step 4: Rewrite the scheduler with cache, paging, cap and simple bookkeeping**

Replace the three seed sets with one map and add the cache and the cap:

```kotlin
private class SeedState(var attempts: Int = 0, var cached: CachedRadio? = null)
private class CachedRadio(val songs: List<SongItem>, val next: (suspend () -> SmartShuffleRadio?)?, val at: Long)

private val seeds = mutableMapOf<String, SeedState>()
private var insertedThisQueue = 0
```

Rules to implement exactly:

- `interval` = `if (Settings.shared.smartShuffleAutomatic) adaptive(originals) else Settings.shared.smartShuffleInterval.coerceIn(2, 8)` where `adaptive` keeps 3 / 4 / 6.
- Cache: on first radio call for a seed store `CachedRadio` with `Clock.System.now().toEpochMilliseconds()`, TTL 5 minutes, evict entries beyond 32, and never retry a cached seed within the TTL.
- If the filtered candidate list is empty and the cached page has `next != null`, fetch exactly one more page and retry once.
- Stop the loop when `insertedThisQueue >= MAX_SUGGESTIONS_PER_QUEUE` (20) in addition to the existing caps.
- Failed radio calls still allow one retry after the TTL, which replaces `smartShuffleRetriedSeeds`.

- [ ] **Step 5: Verify the shared module**

Run: `./gradlew :shared:ktlintCheck :desktopApp:compileKotlinJvm`
Expected: BUILD FAILED only on the desktop call sites that still pass the old provider shape. Fix them in Task 2 before continuing; if the failure lists any other symbol, stop and report it.

- [ ] **Step 6: Commit**

```bash
git add shared/src/commonMain/kotlin/com/metrolist/shared/playback shared/src/commonMain/kotlin/com/metrolist/shared/settings
git commit -m "refactor(playback): simplify smart shuffle scheduling"
```

---

### Task 2: Desktop adapts to the new model

**Files:**
- Modify: `desktopApp/src/jvmMain/kotlin/com/metrolist/desktop/state/playback/PlayerState.kt`
- Modify: `shared/src/desktopMain/kotlin/com/metrolist/shared/ui/components/DesktopPlayerConnectedButtonGroup.kt`
- Modify: `desktopApp/src/jvmMain/kotlin/com/metrolist/desktop/ui/components/TopBar.kt`

**Interfaces:**
- Consumes: `ShuffleMode`, `SmartShuffleRadio`, the new provider shape
- Produces: `PlayerState.setShuffleMode(ShuffleMode)` replacing `ShuffleSelection`

- [ ] **Step 1: Delete the local `ShuffleSelection` enum** and use `ShuffleMode` in `setShuffleMode`, `toggleShuffle` and `shuffleSelectionAction`.

- [ ] **Step 2: Wrap the radio provider and add the dislike filter**

```kotlin
radio = { seed ->
    val page = GlobalYouTubeRepository.instance.startRadioQueue(seed)
    SmartShuffleRadio(
        songs = page.songs,
        next = { GlobalYouTubeRepository.instance.continueRadioQueue(page.continuation)?.let { SmartShuffleRadio(it.songs) } },
    )
},
isExcluded = { song -> isSongBlocked(song) || SongLikeState.isLiked(song.id) || SongLikeState.isDisliked(song.id) },
```

Read `RadioQueuePage` first and use its real continuation field instead of the placeholder above.

- [ ] **Step 3: Drop the dedicated Normal button**

In `DesktopPlayerConnectedButtonGroup` remove the `onNormalClick` parameter and its `PlayerControlAction`, and stop passing it from `Player.kt`, `PlayerContentComponents.kt`, `VideoFullscreenOverlay.kt`. Shuffle keeps its toggle behaviour and from SMART switches to plain shuffle; a second press turns shuffle off.

- [ ] **Step 4: Keep the top bar menu as the explicit three-state control**

`TopBar` keeps its three-entry dropdown, now calling `setShuffleMode(ShuffleMode.NORMAL/SHUFFLE/SMART)`.

- [ ] **Step 5: Verify**

Run: `./gradlew :desktopApp:build`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 6: Commit**

```bash
git add desktopApp shared/src/desktopMain
git commit -m "refactor(desktop): use the shared shuffle mode"
```

---

### Task 3: Android single owner and persistence

**Files:**
- Modify: `androidApp/src/main/kotlin/com/metrolist/android/playback/AndroidPlaybackPlayer.kt`
- Modify: `androidApp/src/main/kotlin/com/metrolist/android/playback/ExoPlaybackPlayer.kt`
- Modify: `androidApp/src/main/kotlin/com/metrolist/android/playback/PlayerConnection.kt`
- Modify: `androidApp/src/main/kotlin/com/metrolist/android/playback/MusicService.kt`
- Modify: `androidApp/src/main/kotlin/com/metrolist/android/playback/AndroidQueueCoordinator.kt`

**Interfaces:**
- Consumes: `ShuffleMode`, `SmartShuffleRadio`
- Produces: `AndroidPlaybackPlayer.setShuffleMode(mode: ShuffleMode)`, `val shuffleMode: StateFlow<ShuffleMode>`

- [ ] **Step 1: Decide which layer owns playback order**

Read `ExoPlaybackPlayer.prepareEnqueuedCurrent`, `peekNext` usage and `MusicService`'s playlist construction. The plan assumes the shared `MusicQueue` decides order and Media3 only mirrors the session flag. Record the answer in the commit message; if playback order actually comes from Media3's shuffle, invert the mirroring instead of setting both.

- [ ] **Step 2: Implement one entry point**

```kotlin
override fun setShuffleMode(mode: ShuffleMode) {
    val shuffled = mode != ShuffleMode.NORMAL
    if (queue.isShuffled != shuffled) {
        queue.toggleShuffle(legacyShuffle = Settings.shared.useLegacyShuffle)
        cancelNextIfQueueTargetChanged()
    }
    if (mode != ShuffleMode.SMART && smartShuffle.active) {
        val pending = smartShuffle.pendingIndices()
        smartShuffle.cancel()
        smartShuffle.active = false
        if (pending.isNotEmpty()) {
            queue.removeAt(pending)
            cancelNextIfQueueTargetChanged()
            prepareEnqueuedCurrent(queue) { song, resume -> request(song, resumePlayback = resume) }
        }
    }
    if (mode == ShuffleMode.SMART && !smartShuffle.active) {
        smartShuffle.active = true
        smartShuffle.resetSession()
        smartShuffle.schedule()
    }
    shuffleEnabled.value = queue.isShuffled
    _shuffleMode.value = mode
}
```

- [ ] **Step 3: Route every Android shuffle toggle through it**

`PlayerConnection.toggleShuffle` becomes `setShuffleMode(if (mode == NORMAL) SHUFFLE else NORMAL)`; `PlayerConnection.setSmartShuffle(enabled)` becomes `setShuffleMode(if (enabled) SMART else SHUFFLE)`; `MusicService`'s `ACTION_TOGGLE_SHUFFLE` branch calls the same method so the notification and Bluetooth stay plain-shuffle.

- [ ] **Step 4: Persist and restore**

On every mode change write `Settings.shared.shuffleEnabled = mode != NORMAL` and `Settings.shared.smartShuffleEnabled = mode == SMART`. In `AndroidQueueCoordinator.restoreShuffleMode()`, restore SMART when the preference is set, so a restart keeps the mode.

- [ ] **Step 5: Verify**

Run: `./gradlew :androidApp:compileDebugKotlin :androidApp:ktlintCheck`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 6: Commit**

```bash
git add androidApp/src/main/kotlin/com/metrolist/android/playback
git commit -m "fix(android): make shuffle mode the single source of truth"
```

---

### Task 4: Shared state for the UI

**Files:**
- Modify: `shared/src/commonMain/kotlin/com/metrolist/shared/playback/PlayerSession.kt`
- Modify: `shared/src/commonMain/kotlin/com/metrolist/shared/ui/playback/PlaybackController.kt`
- Modify: `shared/src/commonMain/kotlin/com/metrolist/shared/ui/playback/PlaybackControllerPlayerSession.kt`
- Modify: `shared/src/commonMain/kotlin/com/metrolist/shared/viewmodels/PlayerViewModel.kt`

**Interfaces:**
- Produces: `PlayerSession.shuffleMode: StateFlow<ShuffleMode>`, `setShuffleMode(mode: ShuffleMode)`
- Produces: `UiState.shuffleMode: ShuffleMode` replacing `isShuffleOn` and `isSmartShuffleOn`

- [ ] **Step 1: Expose the mode on both abstractions** with defaults so iOS and other sessions keep compiling:

```kotlin
fun setShuffleMode(mode: ShuffleMode) = Unit
val shuffleMode: StateFlow<ShuffleMode>? get() = null
```

- [ ] **Step 2: Implement in the Android session** (`PlayerConnection`): return the flow created in Task 3 and delegate `setShuffleMode`. Remove `setSmartShuffle` and `_smartShuffleEnabled`.

- [ ] **Step 3: Collect it in `PlayerViewModel`** into `uiState.shuffleMode`, deleting the local flag writes in `setSmartShuffle`. Keep thin helpers `toggleShuffle()` and `toggleSmartShuffle()` that read the current mode from `uiState`.

- [ ] **Step 4: Verify**

Run: `./gradlew :desktopApp:build :androidApp:compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 5: Commit**

```bash
git add shared/src/commonMain androidApp/src/main
git commit -m "refactor(playback): share the shuffle mode with the ui"
```

---

### Task 5: Buttons in the queue and the mini player

**Files:**
- Modify: `shared/src/commonMain/kotlin/com/metrolist/shared/ui/player/QueueScreen.kt`
- Modify: `shared/src/commonMain/kotlin/com/metrolist/shared/ui/player/PlayerBottomControls.kt` (remove the Normal wiring)
- Modify: `androidApp/src/main/kotlin/com/metrolist/android/ui/components/MiniPlayer.kt`
- Modify: `androidApp/src/main/kotlin/com/metrolist/android/ui/components/DesktopMiniPlayerContent.kt`
- Modify: `desktopApp/src/jvmMain/kotlin/com/metrolist/desktop/ui/components/QueueSideSheet.kt`

**Interfaces:**
- Consumes: `shuffleMode`, capability flag
- Produces: `QueueEvent.SelectShuffleMode(mode)`, `QueueEvent.ToggleSmartShuffle`

- [ ] **Step 1: Add the queue event and the button**

Extend the `QueueEvent` sealed class with `ToggleSmartShuffle`, render a `MetrolistIcons.Outlined.AutoAwesome` button next to the shuffle one in `QueueScreen`'s control bar (only when `PlaybackCapabilities.supportsSmartShuffle`), tinted by `shuffleMode == SMART`, and handle it in the Android host and in the desktop `QueueSideSheet` by calling `setShuffleMode(SMART or SHUFFLE)`.

- [ ] **Step 2: Add the mini player button** in the Android mini player row, next to shuffle, with the same gating and tint.

- [ ] **Step 3: Show the mode in the queue header** with a subtle `smart_shuffle` chip next to the queue title, visible only when `shuffleMode == SMART`, so the mode reads without opening the player.

- [ ] **Step 4: Remove the Normal control from the mobile controls** (`PlayerConnectedButtonGroup` call sites in `PlayerBottomControls`, `PlayerLayout`, `FullscreenPlayer`), keeping Shuffle and Smart.

- [ ] **Step 5: Verify**

Run: `./gradlew :androidApp:compileDebugKotlin :desktopApp:build`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 6: Commit**

```bash
git add shared/src/commonMain androidApp/src/main desktopApp/src/jvmMain
git commit -m "feat(ui): expose smart shuffle in queue and mini player"
```

---

### Task 6: Frequency setting and preload

**Files:**
- Modify: `shared/src/commonMain/kotlin/com/metrolist/shared/ui/settings/PlaybackSettingsRegistration.kt`
- Modify: `shared/src/commonMain/composeResources/values/strings.xml` (reuse existing keys where possible)
- Modify: `desktopApp/src/jvmMain/kotlin/com/metrolist/desktop/state/playback/PlayerState.kt` (desktop preload provider)

**Interfaces:**
- Consumes: `smartShuffleAutomatic`, `smartShuffleInterval`
- Produces: `SmartShuffleProviders.preload: (SongItem) -> Unit` default no-op

- [ ] **Step 1: Replace the five-choice list** with a switch for Automatic plus, when it is off, the existing slider component bound to 2..8 with a value label like `Every %1$d songs`:

```kotlin
switch(
    id = "smartShuffleAutomatic",
    title = stringResource(Res.string.smart_shuffle_frequency_automatic),
    description = stringResource(Res.string.smart_shuffle_frequency_desc),
    checked = settings.smartShuffleAutomatic,
) { settings.smartShuffleAutomatic = it }

if (!settings.smartShuffleAutomatic) {
    slider(
        id = "smartShuffleInterval",
        title = stringResource(Res.string.smart_shuffle_frequency),
        valueLabel = stringResource(Res.string.smart_shuffle_frequency_every_songs, settings.smartShuffleInterval),
        value = settings.smartShuffleInterval.toFloat(),
        defaultValue = 4f,
        range = 2f..8f,
        steps = 5,
    ) { settings.smartShuffleInterval = it.roundToInt() }
}
```

Confirm the DSL's real `slider` signature in that file before writing this.

- [ ] **Step 2: Add the preload provider** to the scheduler call site in `PlayerState`, using the desktop's existing stream prefetch path; leave the default no-op for Android because `prepareEnqueuedCurrent` already prepares the next item.

- [ ] **Step 3: Verify**

Run: `./gradlew :desktopApp:build`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 4: Commit**

```bash
git add shared/src/commonMain desktopApp/src/jvmMain
git commit -m "feat(settings): simplify smart shuffle frequency"
```

---

### Task 7: Verification and documentation

**Files:**
- Modify: `docs/desktop.md`
- Modify: `README.md`

- [ ] **Step 1: Update the documentation** to describe the two-state control (Shuffle / Smart), the Automatic-plus-slider frequency, the dislike filter, radio paging and the per-queue cap, and remove the mention of the retired Normal control.

- [ ] **Step 2: Run the checks**

```bash
./gradlew :desktopApp:build :shared:ktlintCheck :androidApp:ktlintCheck :androidApp:compileDebugKotlin
./gradlew :androidApp:assembleDebug -x :opusDecoder:buildOpusJni
```

Expected: BUILD SUCCESSFUL. `:opusDecoder:buildOpusJni` still fails on this machine with a clang temporary-file permission error; skipping it is the documented workaround until the environment is fixed.

- [ ] **Step 3: Manual matrix on the device**

1. Enable smart from the player with shuffle off: shuffle turns on and suggestions appear.
2. Enable smart with shuffle already on: no toggle, suggestions appear.
3. Turn shuffle off from the queue bar: smart turns off and pending suggestions disappear.
4. Turn shuffle off from the notification: same result.
5. Disliked song never suggested; a song played today never suggested.
6. Long queue: suggestions stop at the per-queue cap.
7. Restart the app in smart mode: mode and frequency persist.
8. Adapt frequency from the settings and confirm the next suggestion follows the new spacing.

- [ ] **Step 4: Commit**

```bash
git add docs README.md
git commit -m "docs: describe the smart shuffle rework"
```

---

## Self-review notes

- The retired `smartShuffleFrequency` enum is referenced by the desktop player and the settings UI; both are updated in Tasks 1, 2 and 6, so no reader is left behind.
- iOS keeps compiling through default implementations in Task 4; it never enables the mode.
- Remaining risk to confirm while implementing: which layer owns playback order (Task 3, Step 1). The plan states the assumption explicitly instead of hiding it.
- The per-queue cap of 20 and the 5-minute cache TTL are starting values; both are constants in the scheduler so they can be tuned after the first listening session.
