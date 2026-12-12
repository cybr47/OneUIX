# Hidden Space for One UI Home

This is an OxygenOS 11-style Hidden Space inside One UI Home's app drawer, plus an independent
"Hide app drawer scrollbar" option. Both are launcher-level only. Apps are never disabled,
suspended, uninstalled or changed in the package manager. Home screen shortcuts and Samsung's own
"Hide apps" list are not touched.

The reference build is TouchWizHome 18.0.07.53 (versionCode 1800705053, targetSdk 37,
`com.sec.android.app.launcher`) for One UI 9 / Android 17 (SM-S931B). The APK was decompiled with
JADX 1.5.3 for analysis only. It is not part of this repository.

## One UI Home architecture

One UI Home is built on Samsung's "HoneySpace" framework. Pots (`HoneyPot`) are composed by Hilt
and use ViewModels. Many classes are obfuscated by R8, but the SDK interfaces and entities, and
most of `ui.common`, keep their names.

| Concern | Implementation (verified in the APK) |
|---|---|
| App drawer root | `com.honeyspace.ui.honeypots.appscreen.presentation.AppscreenContainerView` (FrameLayout via `DragAnimatableFrameLayout`, layout `appscreen.xml`). It overrides `dispatchTouchEvent` (quick option, S Pen and finder checks), `onInterceptTouchEvent` (TouchControllers) and `onTouchEvent`. |
| Drawer state | `AppscreenContainerView.getHoneyScreenManager()` → `HoneyScreenManager.isAppsNormalState()` (implemented in `t5.h` as `AppScreen.Normal`). |
| Paged drawer | `ApplistFastRecyclerView` extends `com.honeyspace.ui.common.FastRecyclerView` (a `ViewGroup` pager), with `getCurrentPage()`. Page indicator: `applist_page_indicator`. |
| Vertical drawer | `vertical_applist_container.xml`: `VerticalApplistContainer` (FrameLayout), `VerticalApplistRecyclerView` (RecyclerView with `android:scrollbars="vertical"`), `VerticalApplistFastScroller` (A-Z thumb) and `vertical_applist_scroller_popup`. |
| Fast-scroll touch area | `VerticalApplistContainer.onInterceptTouchEvent` sends touches to the scroller only while it is VISIBLE and the touch is inside its `TouchDelegate` (`kh.a`). `kh.g` sets the scroller to VISIBLE or GONE. |
| ViewModels | `ApplistViewModel` and `VerticalApplistViewModel`. Their constructors take `HoneySpacePackageSource`, `PackageEventOperator`, `HoneySystemSource` and a repository that extends `HoneySpaceRepositoryBase`. |
| App data source | `com.honeyspace.sdk.source.HoneySpacePackageSource` (`getActiveItems`, `getHiddenItems`, ...), implemented by `core.repository.j1`. |
| Reconciliation | `PackageEventOperator.handlePackageChanged` adds launcher activities that are not in the drawer and not "hidden". Repository `f8.n` deletes drawer rows of "hidden" components, and `f8.m` re-adds active components that are missing. |
| Hide pipeline | `ApplistViewModel` hide(HiddenType, List<ComponentKey>) (the method that checks `"hideList"`) and `VerticalApplistViewModel.T(HiddenType, List)`. Both call `HoneySpaceRepositoryBase.updateHidden`, then `HiddenEventOperator.handleHidden(id, type, remove)`. `remove=true` deletes only the drawer row. `remove=false` sets Samsung's hidden flag. |
| Package events | `core.repository.t1` (a `LauncherApps.Callback`) emits `PackageOperation.Changed`. |
| Icons | `IconSource.getAppIconAndLabel(ComponentKey, usePackageIcon, runOnMainDispatcher, useLowResIcon, useDefaultTheme, Continuation)` is a suspend function that returns `IconAndLabel(Bitmap, CharSequence)`. Badges come from `BadgeDataSource.get(ComponentKey)`. Drawer icons are `ui.common.iconview.IconViewImpl` (a TextView with `getItemStyle()`). |
| Grid | `ui.common.util.GridController.getUiGridX()`. |
| Long-press menu | `ui.common.quickoption.GlobalOptionView.getSupportedGlobalOptions(): Stream<GlobalOption.Factory>` (private). Each option is a `GlobalOption(iconRes, labelRes, PopupAnchorInfo, Context, HoneyPot)` with `setIconAndLabel`, `onClick` and `getClose`. Drawer anchors (`h8.d`, `hh.d`) return `isAppListItem() == true`. |

## How Hidden Space works

* **Identity.** Each entry is `"<user serial>|<package>/<activity>"` (`HiddenAppKey`). It uses the
  profile's serial number, which stays stable and is never reused, so the personal and work-profile
  copies of an app are independent.
* **Filtering.** The drawer's own instances of `HoneySpacePackageSource` are swapped for a proxy:
  the ViewModel constructor arguments, the source inside the drawer's `PackageEventOperator`, and
  the repository's source. The proxy reports Hidden Space apps as "hidden", so the drawer's own
  reconciliation removes their rows, reclaims the empty cells, and never adds them back.
  Workspace, search and every other pot keep the original object.
* **Live hide.** The drawer's native hide method is called with the real `ComponentKey`s.
  `HiddenEventOperator.handleHidden` is forced to `remove=true` only for those pending keys, which
  are matched by component and profile through `HoneyDataSource.getHoneyData(id)`. This means no
  native hidden flag is ever written.
* **Live unhide, or Hidden Space turned off.** The launcher's own
  `LauncherApps.Callback.onPackageChanged(pkg, user)` is invoked. The drawer then re-adds the
  activity because the proxy no longer reports it as hidden.
* **Fallback.** If a live path is missing, One UI Home restarts the next time the screen turns off.
  Until then the app stays visible in the drawer. This is the safe direction: an app is never
  missing from both the drawer and Hidden Space. The drawer is filtered only while the gesture and
  panel hooks are installed and Hidden Space is enabled.
* **Surface.** `HiddenSpacePanel` is an ordinary child view of `AppscreenContainerView`. It is
  added and laid out in advance and kept INVISIBLE, so the first swipe builds nothing.
  * The swipe is detected in the hooked `dispatchTouchEvent`. It requires the normal drawer state,
    no quick option, and a touch outside the system gesture insets, so edge-back keeps working.
  * It is claimed once |dx| > touch slop and |dx| > 2·|dy| in the reveal direction, mirrored for
    RTL. Vertical movement or a long press first releases it.
  * The paged drawer also requires `getCurrentPage() == 0`.
  * On claim the drawer receives `ACTION_CANCEL`. The drawer's children and the panel are then
    translated with the finger.
  * The settle uses velocity and a non-overshooting curve.
  * Back is handled by an `OnBackInvokedCallback` at `PRIORITY_OVERLAY`, registered only while
    the panel is open.
  * Home, leaving the drawer, or a size change resets the panel without animation.
  * The drawer's scroll position and current page are never changed.
* **Look.** On each layout pass, never during touch, the panel copies from a live drawer icon:
  the icon size and drawable padding (`ItemStyle`), the label size, colour, typeface, shadow and
  line count, plus the column count (`GridController`) and the drawer's side padding. Icons come
  from the launcher's own `IconSource`, so icon packs, themed icons and adaptive icons match. If
  that fails, LauncherApps' badged icon is used. The title aligns with the search bar row.
* **Persistence and sync.**
  * Settings to launcher: `preference.json` (remote file), plus a package-targeted broadcast. The
    launcher only accepts it from a sender that holds the signature permission and whose
    framework-reported identity is OneUIX. The launcher then re-reads the file itself.
  * Launcher to settings: the launcher keeps a mirror in device-protected storage and sends a
    broadcast with its shared identity. `HiddenSpaceSyncReceiver` accepts it only from One UI
    Home's UID.
  * In both directions the higher `revision` wins.
  * Turning Hidden Space off keeps the selection.
* **Package events.** Removed apps are pruned from the list, but updates are not. Profile add and
  remove events re-resolve the keys.

## Hook targets: verified and experimental

"Verified" means the class or member exists with this signature in the reference APK and its
behaviour was read from the decompiled code. None of the targets have been run on a device yet.

| Target | Status |
|---|---|
| `AppscreenContainerView` constructor and `dispatchTouchEvent` | Verified |
| `HoneyScreenManager.isAppsNormalState`, `QuickOptionController.isShowQuickOption/isDragging` | Verified |
| `FastRecyclerView.getCurrentPage` | Verified |
| `ApplistViewModel` / `VerticalApplistViewModel` constructors (argument wrapping) | Verified |
| `PackageEventOperator.honeySpacePackageSource`, `HoneySpaceRepositoryBase.set/getHoneySpacePackageSource` | Verified |
| Paged hide method, found by DexKit (`usingStrings("hideList")`, cached per versionCode) | Verified that it exists; the method name is resolved at runtime |
| `VerticalApplistViewModel` hide `(HiddenType, List)` (single match by signature) | Verified |
| `HiddenEventOperator.handleHidden(int, HiddenType, boolean)` | Verified |
| `LauncherApps.registerCallback` capture and `onPackageChanged` replay | Verified (framework API plus `t1`) |
| `IconSource.getAppIconAndLabel` through a `Continuation` bridge | Verified signature. Experimental: suspending from a worker thread with `EmptyCoroutineContext` |
| `GlobalOptionView.getSupportedGlobalOptions`, `GlobalOption` constructor, `setIconAndLabel`, `onClick` | Verified. Experimental: where a third-party option is placed in the menu |
| `VerticalApplistFastScroller` constructor and `onTouchEvent`, `VerticalApplistContainer.onInterceptTouchEvent` | Verified |
| Translating the drawer's children during the swipe | Experimental: assumes the drawer background, blur and dim are not separate child views |
| Panel badge drawing and the long-press popup (`PopupWindow`) | Own implementation, styled to match One UI. Not native components |

## Needs testing on a physical device

The code compiles, and the debug and release APKs build. Everything below still has to be checked
on a device:

* Gesture feel at 120 Hz, the first swipe, and absence of wallpaper or blur artefacts while the
  drawer children are translated.
* Switching between paged and vertical modes, rotation, theme or wallpaper colour changes, font
  scale, and the dark and white-background drawers.
* Hiding an app that is inside a drawer folder: it is shown in Hidden Space. It may stay in the
  folder until One UI Home rebuilds the folder.
* Search: drawer search uses its own source, so hidden apps still appear in search results.
* Work profile apps, installing, updating and uninstalling hidden apps, and large hidden lists.
* TalkBack: the panel hides the drawer from accessibility while open. There is no custom
  accessibility action yet to open Hidden Space without the swipe.
