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
| Paged drawer load collector: static `ApplistViewModel` method `(ApplistViewModel, Outcome, LoadType, Continuation)`, single match by signature; a folder arrives as `Outcome.Progress(h8.c)` | Verified |
| `VerticalApplistViewModel` `(Outcome.Success)` method, single match by signature | Verified |
| Paged `resetSearchResult` (clears and reloads the page items), found by DexKit through its log string | Verified that it exists. Experimental as a reload after Hide/Unhide folder |
| Vertical list removal `(List, Function1)` and add `(hh.d)`, single matches by signature | Verified. Experimental as a live hide/unhide of a folder |
| `FolderItem.FolderEvent.hideApps` (`MutableSharedFlow<HideApps>`), `HideApps(HiddenType, List)` | Verified. Its collector (`vb.c0`) only exists while the folder is open |
| Hidden Space folder tiles and folder popup | Own implementation, styled to match One UI |
| `AppscreenPot.onPlayEnded(HoneyState, long)` and `changeState(HoneyState, boolean, float, boolean, Function3)`, `com.honeyspace.sdk.HomeScreen` | Verified. Resets Hidden Space when the drawer is left for the home screen |
| `WorkspaceViewModel` / `HotseatViewModel` constructors with `HoneySpaceInfo.isHomeOnlySpace()` | Verified. Home-only filter |
| `WorkspaceViewModel` / `HotseatViewModel` `(HiddenType, List)` hide, DexKit by `hideList` | Verified (workspace: top-level apps only). Live hide on the home screen |
| `HomeView.dispatchTouchEvent`, `getHoneyScreenManager()`, `getQuickOptionController()`, `HoneyScreenManager.isNormalHomescreen()` | Verified. Home-only panel |
| `WorkspaceFastRecyclerView.getMinusOnePageOn()` / `getMinusOnePagePolicy()` | Verified. Media page replaced while Hidden Space is shown |
| `Launcher.onStop()` / `onNewIntent(Intent)` | Verified. Home-only panel reset and close |
| Workspace re-adding an unhidden app through `handlePackageChanged` in home-only mode | Experimental; checked after 2 s, restart fallback |

## Folders

* **Hide folder** (long-press a drawer folder). The folder row, its title, children and rank stay in
  One UI Home's database exactly as they are. The two load paths above stop *displaying* it; Hidden
  Space shows it as a folder tile and opens it in its own One UI-style folder popup. Unhide folder
  (long-press the tile, or the settings) displays it again where it was. Locked folders are not
  offered, since Hidden Space would bypass the lock. If a load hook is missing, the folder simply
  stays in the drawer.
* **Hide app** inside a drawer folder. The app goes to Hidden Space as a single app. The open
  folder is asked to let go of it through its own `hideApps` event, which ends in the native
  `handleHidden`; Hidden Space turns that into a plain removal. Empty and one-app folders are then
  handled by One UI Home itself. If the event cannot be delivered, the change applies after the next
  screen-off restart of One UI Home. Unhiding returns the app to the drawer's top level, not into
  the folder.
* The settings keep a snapshot (title, member list) of each hidden folder. The snapshot is shown in
  "Manage hidden folders" and used before the drawer has loaded.

## "Home screen only" layout

With **Settings > Home screen > Home screen layout > Home screen only** there is no drawer: every
app lives on the home screen. Hidden Space then moves to the home screen and takes the media
page's place, left of the first page.

* **Separate space.** One UI Home builds this layout as its own space (`HoneySpaceInfo` named for
  the home-only space, `isHomeOnlySpace()`), with its own view models and database rows. Hidden
  Space only filters the workspace and the dock of that space. In the normal layout the home screen
  is never filtered: its loader deletes rows of "hidden" apps ("Duplicated hidden item in
  workspace"), which would delete the user's own shortcuts.
* **Filter.** `WorkspaceViewModel` and `HotseatViewModel` constructors get the same package-source
  proxy as the drawer (source, `PackageEventOperator`, the workspace repository; the hotseat
  repository is a member). A Hidden Space app is reported as hidden, so the workspace does not add
  it back.
* **Hide app** is offered in the long-press menu of home screen and dock apps (not on home
  folders). It calls the view model's own hide method (`hideList`, found with DexKit; config file
  `OneUIX_HiddenSpaceHookConfig_v3.json`), whose native `handleHidden` is turned into a plain
  removal of the row as in the drawer. Samsung's own hidden flag is never set. An app on more than
  one row (dock, page, folder) has every row removed. An app inside a home folder leaves the folder
  at the next screen-off restart of One UI Home.
* **Unhide** uses the same launcher package callback as the drawer. Two seconds later Hidden Space
  checks that the app is back on the home screen; if not, One UI Home restarts at the next screen
  off. If an app stays on the home screen after a live hide, the same restart is requested, at most
  once a day for the same apps, so a failing case cannot restart Home at every screen off.
* **Media page.** The panel is attached to `HomeView` and opens with the same swipe and resistance
  as in the drawer, from the first home page in the normal home state. While it is shown there,
  `WorkspaceFastRecyclerView.getMinusOnePageOn()` answers false (the workspace no longer scrolls
  into the media page) and the workspace's `getMinusOnePagePolicy()` reports no media page support
  (no "Add media page" card in edit mode). The media page setting itself is not changed: turn Hidden
  Space off, or switch the layout, and the media page is back as it was. The module's own "embed
  app in media page" option is not reachable in this layout while Hidden Space is on.
* **Closing.** Back closes the panel. It is reset when One UI Home stops (`Launcher.onStop`), and
  closed with an animation when Home is pressed on the home screen (`Launcher.onNewIntent`).
* If any of the home hooks is missing, Hidden Space stays drawer-only, and in this layout hidden
  apps stay on the home screen as before. Nothing is removed without a place to find it.

## Search bar colours

Two tabs, Google (`WidgetSearchBar`, `google_qsb`) and Finder (`HomeSearchBar`, `finder_qsb`), each
with its own colour (spectrum picker, hex input) and alpha. Blur on/off and the radius are shared.

* The launcher blurs the two bars differently (a pre-blurred captured image versus a real-time blur
  preset), which is why the same setting looked stronger on the Google bar. Both bars now get
  their blur from one place: the home wallpaper laid out as the system draws it, downscaled 4x and
  blurred with a three-pass box blur that approximates a Gaussian. The radius uses Android's
  radius-to-sigma convention (sigma = 0.57735 * r + 0.5), in dp, so a radius looks the same on
  both bars.
* Order, bottom to top: blurred wallpaper, then the colour at the tab's alpha. With blur off the
  colour sits directly over the wallpaper; at alpha 0 with blur off, a thin outline keeps the bar
  visible. The launcher's blur and dim layers are hidden.
* Google: microphone and Lens turn black or white, whichever contrasts better (WCAG) with the
  colour composited over the average wallpaper behind the bar. The Google logo keeps its colours.
* Live wallpapers have no still image: the bars then keep the launcher's own blur with the colour
  over it, and the radius cannot be normalised.
* Existing settings migrate: the old grey level and transparency become both tabs' colour and alpha.

### Rim, Google content size, position

| Option | How | Verified target |
|---|---|---|
| Show rim (Finder, on by default) | One UI's Finder rim is the bar's foreground, built by `HomeSearchBar.createOutlineDrawable(fill, stroke)`: a `GradientDrawable` stroked `homescreen_search_bar_outline_width` wide in `QSBBackgroundInfo.outlineColor`. Off: the factory is asked for no stroke, which its own code skips; nothing is drawn over the bar. | `HomeSearchBar.createOutlineDrawable(int, int)` |
| Show rim (Google, off by default) | The same width and the native outline colour (recorded from that factory and from `QSBHostViewContainer.updateBorder`), drawn by the bar's background with the bar's corner radius. Off: the previous look. | `QSBHostViewContainer.updateBorder(float)` |
| Content size (Google, 100-150 %) | `LayoutStyle.getGoogleQSBStyle()` gives the bar a taller height; `QSBHostViewContainer.updateWidget(Size, Bundle)` then lays the widget out at that size divided by the scale (with matching widget options) and scales it, which is how One UI scales widget content. One UI sizes the bar's blur, dim and border layers from the widget's background without the host's scale (`RoundedCornerEnforcement.computeRoundedRectangle` sums offsets and sizes), so `getBackgroundBoundary` is scaled to match; the module's own background is a pill taken from the bar's final bounds on every draw. Home Up's widget content size does not apply to the search widget, so the two never multiply. The Finder bar is unchanged. | `LayoutStyle.getGoogleQSBStyle()`, `QSBHostViewContainer.updateWidget`, `onLayoutAppWidget`, `getBackgroundBoundary` |
| Below the Favourite apps (restart) | The hotseat (`HotseatContainer`, root of `hotseat_pot_view`; the first version wrongly watched its cell layout, so nothing moved) and the search bar container are placed by data binding through `BindingAdapters.setLayoutMarginTop/Bottom`. The hotseat moves up so that its icons start where the bars started; the bars end where the icons ended. Total height, gaps and the navigation clearance stay as One UI computed them; the workspace grid is not touched. The blur capture area (`createPositionInfo`) and folder blur in the hotseat (`getCellLayoutPosition`) follow. A vertical (landscape) or taskbar hotseat is left alone. | `BindingAdapters.setLayoutMarginTop/Bottom(View, int)`, `QSBLayoutStyle.createLayoutStyle/createPositionInfo/update/setSupported`, `HotseatCellLayout.getCellLayoutPosition`; callers of the private methods and the two bindings run uninlined |

All of these hook the launcher's layout computation (run when it lays out or restyles the home
screen), not drawing or layout callbacks. Like the colours, they are read when One UI Home starts.

## Needs testing on a physical device

The code compiles, and the debug and release APKs build. Everything below still has to be checked
on a device:

* Gesture feel at 120 Hz, the first swipe, and absence of wallpaper or blur artefacts while the
  drawer children are translated.
* Switching between paged and vertical modes, rotation, theme or wallpaper colour changes, font
  scale, and the dark and white-background drawers.
* Hidden folders after switching the drawer between horizontal and vertical in Home Up: the
  vertical drawer's per-item load path (`Outcome.Progress`) is now filtered too, and a folder whose
  id differs is matched by its members (logged once). Whether folder ids stay the same across
  modes is not verified.
* Opening Hidden Space: the swipe must pass 2.5x touch slop and then pulls with resistance (96 dp
  ramp); a fling opens only once the pull has passed the ramp. Closing is unchanged.
* Hide folder / Unhide folder in both drawer modes: the paged reload and the vertical list
  add/remove, rank gaps left on a page, and a folder hidden on a page that is later tidied up.
* Hide app inside an open drawer folder, including the folder's last two apps.
* Hidden Space title placement with the search bar at the top and at the bottom of the drawer,
  and labels with large fonts.
* Search bar blur: same radius on both bars, behaviour while the home screen pages and the drawer
  animate, wallpaper changes, rotation, and whether One UI Home may read the wallpaper at all
  (otherwise the launcher's blur is kept).
* Hidden Space reset: leave Hidden Space with back, home, an app launch or the recents gesture,
  then reopen the drawer (paged and vertical): it must open on the normal drawer.
* Search bars below the Favourite apps: tapping both bars, the hotseat's drag and drop, the
  navigation bar and gesture area, Home Up hotseat settings, and the app-close animation.
* Google content size at 100, 110, 125, 140 and 150 %, blur and rim on and off: background,
  blur, rim and the widget's touch area must line up.
* Google content size at 150 %: icon sharpness, the bar against the bottom workspace row in the
  original position, and the widget after Google app updates.
* Rims in light and dark mode, and the Finder rim turned off.
* Search: drawer search uses its own source, so hidden apps still appear in search results.
* Work profile apps, installing, updating and uninstalling hidden apps, and large hidden lists.
* "Home screen only" layout: swipe from the first page, the "Add media page" card gone from edit
  mode, Hide app on page, dock and folder apps, Unhide (live re-add or restart), switching the
  layout both ways with apps hidden, the home button and app launches from the panel, and the
  panel's scrim over light and dark wallpapers. The media page must come back unchanged once
  Hidden Space is off.
* TalkBack: the panel hides the drawer from accessibility while open. There is no custom
  accessibility action yet to open Hidden Space without the swipe.
