# Optimization audit

Scope: the whole hook module (launcher, SystemUI, framework, FOD), the shared preferences, and the
settings app. Everything here is **inferred from reading the code**. Nothing was measured on a
device, so no battery or frame-time figures are claimed. No profiling code was added.

## Changes

| # | Where | Original inefficiency | Change | Why behaviour is unchanged | Device test |
|---|---|---|---|---|---|
| 1 | `WallpaperBlur.blurred` | While a search bar moved (home page swipe, drawer transition), each frame (up to 120/s) queued one more delayed "settle" redraw. Each fired 120 ms later and invalidated the bar, so the home window kept drawing for about 120 ms after the motion ended, with about 15 queued messages per bar. | One settle runnable per bar (held weakly), re-armed on each request with `removeCallbacks` + `postDelayed`. | The last redraw still happens exactly 120 ms after the last request, which is the only one that computes the final blur. The dropped redraws fired while the bar was moving, so a frame was drawn anyway. The callback only ever invalidated the bar. | Swipe home pages and open or close the drawer: the blur under both bars must update after the motion stops, as before. |
| 2 | `WallpaperBlur.averageBehind` | With blur off, the Google icon contrast check averaged the wallpaper pixels behind the bar on every pre-draw. | The result is kept per bar for the same screen rectangle and wallpaper generation. It is cleared when the wallpaper changes. | Same inputs give the same average. Any move or wallpaper change recomputes it. | Blur off: move the home page and change the wallpaper; the microphone and Lens icons still switch between black and white. |
| 3 | `HomeSearchBarStyle` (pre-draw) | The listener runs on every frame of the launcher window. It did `Resources.getIdentifier` string lookups (corner radius, outline width) and allocated two `IntArray`s for the icon tint, also while the bars were not on screen. | Bars that are not shown are skipped. Dimension resource ids are cached by name. Location arrays are reused (main thread only). | A view that is not shown is not drawn. Pre-draw runs again before the first frame that shows it, so it is styled before it is visible. Resource ids do not change while a process runs, and the dimension value itself is still read every time. | Open the drawer and return home, app launch and close, folder open, rotation: bars are styled on the first visible frame, without a flash of the stock look. |
| 4 | `Launcher.modifyHomeSearchBar` (`onResume`) | Every resume queued four walks of the whole launcher view tree (0.3, 2, 5 and 10 s). Resuming again within 10 s stacked further walks. | Walks still queued from an earlier resume are replaced. A walk is skipped while a Google and a Finder bar of that window are already tracked and attached. The queued runnables hold the window only weakly. | The walk is a fallback that finds bars no hook reached. When both bars are already tracked it can only find bars that are already styled (`track` ignores them). With one bar turned off, every walk runs as before. | Turn each bar on and off in One UI Home's settings and return home: both bars stay styled. |
| 5 | `IconLoader` | A redundant `!!` (compiler warning). | Removed. | Same value: the compiler already proved it non-null. | None. |

## Reviewed, left unchanged

* **Unused code:** no unused private functions or properties in hook, common or app (scanned for
  members never referenced in their file). Public and internal members are reached through hooks,
  reflection and serialization, so nothing was removed without proof.
* **Hidden Space drawer layout listener** (`HiddenSpacePanelHost`): every container layout re-arms
  one delayed `prepare`. It is already coalesced (`removeCallbacks` before `postDelayed`), and
  `prepare` itself is throttled to once every 1.5 s. It has to follow layouts, because apps that
  appear after an install or a reload are re-hidden there.
* **SystemUI pre-draw listeners** (`StatusBar.keepHidden`, `LockscreenStatusBarParts`,
  `DrawerScrollbar`): visibility checks only. The lockscreen view search is throttled to 300 ms and
  `isKeyguardLocked` to 250 ms.
* **Threads and receivers:** three single-thread daemon executors (Hidden Space store, icon
  loading, search bar blur), idle unless there is work. The broadcast receivers listen to rare
  events (wallpaper, package and settings changes, FOD configuration). No polling, timers or
  wake-ups were found.
* **Logging:** errors and one rare restart notice only; debug dumps are behind `BuildConfig.DEBUG`.
* **New hooks of this release** (`SearchBarLayout`, Hidden Space reset): all of them sit on the
  launcher's layout computation or state changes, never on draw or layout callbacks. The state
  hooks return at once while Hidden Space is closed.
* The `FodSystemUi` nullable warning and a redundant cast in `StatusBar` were left: changing either
  is not needed for performance, and both are in code unrelated to this work.
