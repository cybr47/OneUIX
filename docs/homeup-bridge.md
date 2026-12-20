# HomeUp ↔ One UI Home bridge map

Sources: One UI Home 18.0.07.53 and HomeUp (`com.samsung.android.app.homestar`) 18.0.00.42, both from the
ref_files releases and decompiled with jadx outside the repository. OneUI-Mods prior art: OneUIHomeTweaks and
GalaxyGlassTools. These are static-analysis findings. Nothing here was verified on a device.

## 0. Overview

```
 HomeUp process (com.samsung.android.app.homestar)          Launcher process (com.sec.android.app.launcher)
 ┌──────────────────────────────────────┐                   ┌────────────────────────────────────────────────┐
 │ Settings UI                           │                   │ PluginManagerImpl / PluginInstanceManager       │
 │   └─ SharedPreferences                │                   │   ├─ V2 loader: PathClassLoader(HomeUp.apk,     │
 │      v2.preferences                   │                   │   │    filter = com.sec...launcher.plugins.*)   │
 │      (PlugInPropertyDataSource)       │  notifyChange     │   │   └─ HomePlugInService, MasterPlugIn…,       │
 │        │                              │──────────────────►│   │      Gesture/Taskbar/TaskChanger/Backup/    │
 │        ▼                              │  ContentObserver  │   │      EdgePanel  (HomeUp code, launcher proc) │
 │ HomestarProvider (exported,           │◄──────────────────│   │        │ register(Property, Consumer)       │
 │  perm HOMESTAR_DATA)                  │  resolver.call()  │   │        ▼                                    │
 │  call(): BULK_LOAD, version_info,     │  BULK_LOAD        │   │   h5.* controllers (h5.k0 = Home)            │
 │  backup file, FILE_PERMISSION         │                   │   │        ▼                                    │
 └──────────────────────────────────────┘                   │   │   HomeUpDataSourceImpl StateFlows           │
                                                             │   │   (freeGrid, hotseat, widget, iconView,     │
                                                             │   │    backgroundBlur, popupFolder, …)          │
                                                             │   │        ▼                                    │
                                                             │   │   stock launcher UI reads flows             │
                                                             │   │                                             │
                                                             │   └─ Honey loader (core.repository.e2):         │
                                                             │        PathClassLoader(HomeUp.apk, d2 filter)  │
                                                             │        └─ HoneyPluginService → PluginHoneyFactory│
                                                             │           "workspace"  FreeGridWorkspacePot    │
                                                             │           "stackedwidget", "stickerlist",       │
                                                             │           "availableapplist", "appsedge"        │
                                                             │        HomescreenPot.setUpHomeView(): if         │
                                                             │        FreeGrid.enabled → DIY workspace instead  │
                                                             │        of stock workspace                       │
                                                             └────────────────────────────────────────────────┘
```

## 1. Channel A: V2 launcher plugins (settings and properties)

The launcher uses Samsung's port of the AOSP SystemUI plugin framework.

| Item | Value |
|---|---|
| Launcher side | `com.sec.android.app.launcher.plugins.PluginManagerImpl`, `PluginInstanceManager` (+ `PluginContextWrapper`) |
| Discovery | Services with actions `com.sec.android.app.launcher.action.v2.{master,home,backup,gesture,taskchanger,taskbar,edgepanel}` |
| Gate | The plugin package must hold `com.sec.android.app.launcher.permission.PLUGIN` **and** be allowlisted, or the build must be debuggable |
| Class loader | `PathClassLoader(HomeUp sourceDir, ClassLoaderFilter(launcher, "com.sec.android.app.launcher.plugins"))`, one per package. Only the plugin interfaces are shared. |
| Instance | `Class.forName(cls).newInstance()`, version checked via `@ProvidesInterface`. The service code then **runs inside the launcher process**. |
| HomeUp classes | `com.samsung.android.app.homestar.v2.service.{Master,Home,Backup,Gesture,TaskChanger,Taskbar,EdgePanel}PlugInService` (base `AbsPlugInService`) |
| Interfaces | `plugins.v2.{V2Plugin, HomePlugin, MasterPlugin, GesturePlugin, TaskbarPlugin, TaskChangerPlugin, BackupPlugin, EdgePanelPlugin, HomeUpPropertyOperator}` |

### How settings data moves

1. A HomeUp setting is changed in the HomeUp process. It is written to SharedPreferences
   `com.samsung.android.app.homestar.v2.preferences` (`PlugInPropertyDataSource`), and
   `notifyChange(content://com.samsung.android.app.homestar.provider/<key>)` is called.
2. In the launcher process, `AbsPlugInService` has a `ContentObserver` on that URI. When it fires, it calls
   `contentResolver.call(uri, "", BULK_LOAD, bundle)` against `HomestarProvider`, which is exported and
   protected by `com.samsung.android.app.homestar.permission.HOMESTAR_DATA`.
3. The plugin builds a `HomePlugin.Property` object and hands it to the `Consumer` the launcher passed in
   `register(Property, Consumer)`.
4. The launcher's `h5.*` controllers (base `h5.b` implements `PluginListener`; `h5.k0` =
   "HomeUp_PlugIn HomePlugInController") push the value into `HomeUpDataSourceImpl` StateFlows.
5. The stock launcher UI collects those flows: grids, hotseat, widget scale, blur, folders, page looping,
   finder access, the free grid toggle, and so on.

`HomePlugin.Property` keys include:
- `HomeMasterEnabled`
- `BgBlur` (`bg-blur`, `bg-blur_value`, `bg-blur_disable-all`)
- `IconView`, `HomeGrid`, `HomeCoverGrid`
- `Widget` (`CommonScale`, `CustomContentSizeEnabled`, `RemoveBlur`)
- `HomePageLooping`, `HomeFinderAccess`, `HomeHidePageIndicator`, `HomeMode`, `CoverSynced`
- `FreeGridEnabled` (`AlignGuideLine`, `LaunchVi`), `FreeGridReset`
- `HotseatMaxCount`, `HotseatShow` (`Background`, `BackgroundConfig`, `Blur`)
- `MovableAppsButton`, `AppsGrid`, `AppsKeepScroll`, `AppsPageLooping`, `AppsFinderAccess`, `AppsSortType`
- `PopupFolderStyle`, `LargeFolderStyle`, `FolderGrid`, `FolderIconGridCols`, `FolderBgColorEnabled`,
  `ThemeParkFolderIconColorEnabled`

**Hook points that are stable for us:**
- `HomeUpDataSourceImpl`. Launcher-loader class with named flows. Use it to read the HomeUp state, e.g.
  "is DIY Home on", from inside the launcher without IPC.
- Optional: `HomestarProvider` warm-up, as OneUIHomeTweaks does in `LauncherHomeUpProviderWarmup`.

## 2. Channel B: HoneySpace "honey" plugin (UI surfaces, including DIY Home)

| Item | Value |
|---|---|
| Service | `com.samsung.android.app.homestar.HoneyPluginService`. Action `com.samsung.android.app.honeyspace.action.PLUGIN_HONEY`, permission `com.honeyspace.permission.PLUGIN_HONEY`. Implements `com.honeyspace.sdk.HoneyPlugin`. |
| Loader | `com.honeyspace.core.repository.e2.a(pkg)` ("PluginManager"): `PathClassLoader(apk, d2)` |
| Shared packages (d2) | Only these: `com.honeyspace.sdk`, `com.honeyspace.common`, `androidx.core.util.Supplier`, `androidx.lifecycle`, `dagger.hilt`, `javax.inject`, `kotlin.`, `kotlinx.`, material snackbar, `GroupedTaskInfo`, `ActivityResult` |
| Context | `createApplicationContext(HomeUp)` → `com.honeyspace.common.plugin.PluginContextWrapper(ctx, launcherCtx, loader)`; `Resources.mClassLoader` is patched |
| Lifecycle | `onCreate(appCtx, pluginCtx, honeyFactory, dataSource, systemSource, systemController, sharedData)` → `setUiContext` → `createHoney(type)` |
| Honeys | `workspace` → `FreeGridWorkspacePot` (DIY Home), `stackedwidget` → `StackedWidgetPot`, `stickerlist` → `StickerListPot`, `availableapplist` → `UnityAvailableListPot`, `appsedge` → `UnityPanelPot` |
| Selection | `HomescreenPot.setUpHomeView()`: if `Rune.SUPPORT_HOME_UP && HomeUpDataSource.freeGrid.enabled`, `initFreeGridWorkspaceIfNeeded` lays out the WORKSPACE item group with `refPackageName = com.samsung.android.app.homestar`. That is a separate DB item group, so DIY items do not mix with stock workspace items. |

**Key consequence:** everything outside the d2 list is resolved from **HomeUp's own dex**. HomeUp bundles its
own copies of `com.honeyspace.ui.common.*`, including all of `qsb/*` and `widget/QSB*`. The DIY Home
therefore runs a *second, independent copy* of the search bar classes.

## 3. The search bar paths

| | Stock workspace (DIY off) | DIY Home (HomeUp free grid on) |
|---|---|---|
| Host | Launcher `HomescreenPot` / workspace (launcher loader) | `FreeGridWorkspacePot implements QSBContainerHost` (HomeUp loader) |
| Inflation | Launcher `QSBContainerHost.inflateQSB` → launcher `R.layout.qsb_container` | HomeUp's default `QSBContainerHost.inflateQSB` → `DataBindingUtil.inflate(LayoutInflater.from(qsbParent.context), R.layout.qsb_container)`. The context is the plugin context, so the inflater resolves names with HomeUp's loader. |
| Tree | `QSBContainer` › `WidgetSearchBar`(`google_qsb`) › `QSBHostViewContainer` › `QSBAppWidgetHostView`; `HomeSearchBar`(`finder_qsb`) › `QSBDimBackground`, `QSBBlurBackground` | Same class **names**, but **different `Class` objects** (HomeUp's copies) |
| Resource ids | e.g. `google_qsb` = 0x7f0a02f9, `qsb_container` = 0x7f0a055d (launcher) | `google_qsb` = 0x7f0a0254, `qsb_container` = 0x7f0a0407 (HomeUp's table) |
| Layout | Launcher `QSBLayoutStyle` | `freeGridViewModel.getQsbLayoutStyle()` (HomeUp's `QSBLayoutStyle`), `updateLayoutStyleByQSB()` |
| Blur repaint | Launcher `QSBContainer.requestBackgroundBlurUpdate` (mode, dark mode, wallpaper broadcast), `applyCapturedBlur` | HomeUp's own copy of the same logic, driven by HomeUp's `QSBViewModel` |

## 4. Why the previous search bar colour hooks conflicted

1. **Wrong class.** `param.classLoader.loadClass("com.honeyspace.ui.common.qsb.WidgetSearchBar")` and the
   `QSBHostViewContainer` hooks resolve to the *launcher's* copy. Hooking those methods does nothing for DIY
   Home, whose bars are HomeUp's classes.
2. **Compensating with heuristics.** To reach DIY Home anyway, `HomeSearchBarStyle` matches class-name
   suffixes on every attached view, tracks standalone `QSBHostViewContainer`s, and scans windows on resume.
   It then restyles on every pre-draw.
3. **Fighting HomeUp's own painter (probable, not device-verified).** HomeUp's
   `QSBContainer` / `HomeSearchBar` / `QSBHostViewContainer` copies reapply their blur and background on
   these triggers:
   - mode changes;
   - dark mode changes;
   - wallpaper broadcasts;
   - captured-blur updates.

   Our pre-draw restyle and their async repaint write the same layers, which can cause flicker, missed
   restyles and extra redraws.
4. **Resource and id assumptions.** DIY views carry HomeUp's resource table. Any id or dimen lookup that uses
   launcher ids or names is wrong for them. `view.resources` / `view.context.packageName` happen to point at
   HomeUp's package there, which is fine for name lookups but not for hard-coded launcher ids.
5. **Two layout owners.** In DIY Home, the QSB size and position come from HomeUp's `QSBLayoutStyle` and the
   free grid cell layout. Changing padding or size from outside fights `updateLayoutStyleByQSB`.

## 5. Recommended approach for a redo (no code written yet)

- **Get HomeUp's class loader deterministically** instead of matching names:
  - Hook the constructor of `com.honeyspace.common.plugin.PluginContextWrapper` (launcher loader;
    `com.honeyspace.common` is shared) and capture its loader argument when the package is
    `com.samsung.android.app.homestar`.
  - OneUIHomeTweaks `PageBridge.kt` uses the same pattern, plus `getClassLoader()` as a fallback.
- **Hook the same method set twice**, once per loader:
  - `WidgetSearchBar` / `QSBHostViewContainer` / `QSBBlurBackground` *after* their own background update;
  - for example, after the `updateBackgroundInfo` / `applyCapturedBlur` paths.

  Paint once, at the end of their pipeline, rather than per pre-draw. Then the module's colour is applied
  after their own background updates, not in competition with them.
- **Dedupe** with a `WeakHashMap<ClassLoader, Unit>` so each loader is hooked once. A new loader can appear if
  HomeUp is updated or reloaded.
- **Drop the global window scans and suffix matching** once both loaders are hooked.
- **Gate DIY-specific behaviour** on `HomeUpDataSourceImpl.freeGrid` (launcher loader) rather than guessing
  from the view tree.
- **Resolve ids per view:** `view.resources.getIdentifier(name, "id", view.context.packageName)`. Never reuse
  launcher ids.
- **Do not touch layout** in DIY Home. Colours and alpha only; HomeUp owns size and position.
- **Leave channel A alone.** It is IPC plus permission-guarded state, so there is no reason to hook the
  provider or `register`.

## 6. Prior art (OneUI-Mods)

| Repo | Useful bits |
|---|---|
| OneUIHomeTweaks | `PageBridge.kt` (HomeUp loader via `PluginContextWrapper`, `FreeGridFastRecyclerView`), `LauncherHomeUpProviderWarmup.kt`, `DiyGridBridge.kt` (`FreeGridViewModel.getItemPositionData`, `FreeGridCellLayout`), `docs/hooks.md` (Japanese; notes that Home Up uses another loader and advises narrowing by view type, id or ancestor) |
| GalaxyGlassTools | Explicitly excludes `com.samsung.android.app.homestar` from its DexKit targets. The useful pattern is its SystemUI `SPluginInstanceManager$PluginContextWrapper` discovery for Sound Assistant, which is the same capture-the-plugin-loader technique. |

## 7. Open questions (need a device)

- Is the honey loader created again when HomeUp updates or the free grid is toggled? This decides whether the
  dedupe set needs weak keys.
- Exact method to paint after: `QSBHostViewContainer.updateBackgroundInfo`, `applyCapturedBlur`, or
  `QSBContainer.requestBackgroundBlurUpdate`. Confirm the last writer on a device.
- How `Widget.RemoveBlur` and `BgBlur.disable-all` change which QSB layers are visible.

## 8. Implementation in OneUIX

### HomeUp class loader (`hook/.../launcher/HomeUpLoaders.kt`)

`HomeUpLoaders.onLoader { loader -> ... }` hooks the launcher's
`com.honeyspace.common.plugin.PluginContextWrapper(base, homeAppContext, classLoader)` constructor
once. When `base` belongs to `com.samsung.android.app.homestar`, the loader is handed to every
registered feature, once per loader (a weak set). A loader seen before a feature registers is handed
over at registration. Nothing runs until the launcher loads HomeUp.

### Search bar colors (`HomeSearchBarStyle.kt`, `SearchBarConfig`)

Settings, per bar (Google and Finder tabs): colour (colour picker with saturation/value square, hue
strip and hex field), alpha, and rim. Shared: blur on/off, blur radius (0 = One UI default) and
"below Favourite apps". Stored as `Preference.other.searchBar`; older settings (single colour level
and transparency) are migrated by `SearchBarConfig.fromLegacy`, and every value is clamped by
`sanitized()` before it reaches a view.

`hook` is installed on the launcher's loader and, through `HomeUpLoaders`, on HomeUp's. Each colour
hook runs after the original method has finished:

| Hook | Effect |
|---|---|
| `QSBHostViewContainer.updateBorder(float)` (end of `updateBlur`) | Google: the blur layer's foreground becomes the coloured pill at the launcher's radius, with a rim in One UI's outline colour when the rim is on. |
| `HomeSearchBar.updateBackgroundView(boolean, boolean)` | Finder: the blur layer's foreground becomes the coloured pill (`homescreen_search_bar_bg_radius`). |
| `HomeSearchBar.createOutlineDrawable(int, int)` (rim off only) | Finder: One UI's outline is asked for with no stroke. |
| `QSBDimBackground.updateColor(boolean, boolean, Integer)` | Dim layer transparent. |
| `QSBHostViewContainer.onLayoutAppWidget()` (light, mostly opaque Google colour only) | Microphone and Lens icons dark. |
| `QSBBlurBackground.setImageBitmap(Bitmap)` | Captured blur image: dropped with blur off; blurred further once (`BitmapBlur`, downscaled box blur) with a radius. |

`hookSharedBlur` is installed once, on the launcher's loader, because
`com.honeyspace.sdk.SemBlurInfoWrapper` is shared with HomeUp. Only when blur is off or a radius is
set, and only for views of class `QSBBlurBackground` or `HomeSearchBar`, it changes the real-time
blur call: progress 0 (the wrapper clears the blur) with blur off, or the radius in pixels.

Limits: a radius can only add blur to a captured image, not remove One UI's own. Whether Samsung's
real-time blur uses the radius together with its colour-curve preset is not verified. Finder text and
icon colours are One UI's own.

### Search bars below Favourite apps (`SearchBarLayout.kt`, part of the search bar settings)

Installed per loader when "below Favourite apps" is on. The launcher places the hotseat
(`HotseatContainer`, data binding `rc.b`) and the search bar container (`QSBContainer`) with
`BindingAdapters.setLayoutMarginTop/Bottom`; DIY Home places HomeUp's own `QSBContainer` with
HomeUp's copy of `BindingAdapters` (`QsbContainerBindingImpl`).

| Hook | Effect |
|---|---|
| `QSBLayoutStyle.createLayoutStyle(Context, QSBLayoutFactor)` | Records the bar row's height (container, or the Google bar if taller) plus its margin, per loader, for the `BAR` layout type only. |
| `QSBLayoutStyle.setSupported(false)` / `update(...)` | Row removed: the loader's record is dropped; layouts re-applied on the main thread. `update` is deoptimized so the private calls above are not inlined. |
| `BindingAdapters.setLayoutMarginTop/Bottom` | Hotseat moves up by the row's height plus its top padding; the search bar container ends where the hotseat's icons ended. |
| `QSBLayoutStyle.createPositionInfo(Context, QSBLayoutType)` | The blur capture area follows the bars. |
| `HotseatCellLayout.getCellLayoutPosition()` | Folder icon blur in the hotseat follows the shift. |

The hotseat exists only in the launcher's loader; HomeUp's bar row is placed against it through the
shared state, and the taller row of the two decides the shift. A vertical or taskbar hotseat (top
margin 0) is left alone. The binding `executeBindings` methods are deoptimized after their class is
checked to hold the expected view.

### Hide Home screen page indicator (`HomePageIndicator.kt`, new setting)

Installed on both loaders.

- **Space:** every `*CellLayoutInfo.getPageIndicatorHeightResource()` and
  `getPageIndicatorBottomPaddingResource()` returns -1. `CellLayoutInfoImpl.getFractionValue` maps -1
  to 0, so `getBottomPadding` no longer reserves the indicator strip and the grid grows down to the
  dock. With the Google or Finder bar enabled, that area is the bar's height instead and does not
  change.
- **Indicator:** `PageIndicatorView.setViewModelAssigner` marks the indicator when its view model is
  `WorkspacePageIndicatorViewModel` (standard home) or `FreeGridPageIndicatorViewModel` (DIY Home).
  The Apps screen indicator is not touched. A marked indicator is kept invisible:
  - `setAlpha` is held at 0;
  - when `onVisibilityChanged` reports it visible, it is set back to INVISIBLE on the next frame;
  - its descendants are hidden from accessibility.
- **DIY Home:** its page is sized by HomeUp's own `freegrid.domain.layout.LayoutInfo`, not by
  `CellLayoutInfoImpl`, so on DIY Home this setting only hides the indicator. The space is handled
  by the next setting.
- **Known limits (static analysis):**
  - the Finder button that can sit inside the indicator is hidden with it;
  - Flip's extra indicator padding (`getAdditionalIndicatorBottomPadding`) is not removed;
  - edit mode scaling uses separate layout-style values and may still leave room for the indicator.

### Remove DIY Home bottom limit (`DiyHomeBottomLimit.kt`, new setting)

Installed on HomeUp's loader only, because these classes exist only in HomeUp's APK.

DIY Home computes its page height in `LayoutInfo.workspaceCellLayoutSize`:

```
page height = screen height − top padding − getFastRecyclerViewPaddingBottom() − getWorkspaceMarginBottom()
```

| Value | What it reserves | Hook |
|---|---|---|
| `LayoutInfo.getFastRecyclerViewPaddingBottom()` | Page indicator height, even when the indicator is hidden | Returns 0. |
| `getWorkspaceMarginBottom()` (`LayoutInfo`, `PhoneLayoutStyle`) | Dock area (`HomeMarginCalculator.getWorkspaceMargin`), even when HomeUp hides the dock | When the dock is hidden and not vertical, returns the navigation bar inset. When the dock is shown, left unchanged. |

The foldable and tablet styles inherit these methods. The tablet DeX style (`TabletInternalDexLayoutStyle`) has its own padding and is not changed.

Limits (static analysis):
- In DIY Home edit mode, the edit toolbar is placed inside `workspaceMarginBottom`. With a smaller margin it can overlap the lowest items while editing.
- Item positions may be stored relative to the page size, so existing items could shift once after enabling the setting.

### Device checks still required

| Area | Checks |
|---|---|
| Search bar | Standard home and DIY Home. Google and Finder each with their own colour, alpha 0 / 50 / 100 %, rim on/off. Hex entry and picker. Light and dark wallpaper. Captured and real-time blur: off, default, 10 dp, 60 dp. Wallpaper change. Dark mode switch. HomeUp update while the launcher runs. Settings migrated from the older single-colour version. |
| Below Favourite apps | Standard home and DIY Home with the Google bar, the Finder bar, and both. Icons and bars do not overlap; gap kept above the navigation area. Dock hidden in DIY Home. Folder blur in the dock. Search bars turned off and on. Rotation, tablets and foldables (vertical hotseat untouched). |
| DIY Home bottom limit | Dock hidden: items reach just above the navigation bar. Dock shown: items stop above the dock. Edit mode toolbar. Existing item positions after enabling. Gesture and button navigation. |
| Page indicator | Standard home and DIY Home with no search bar: icons fill the old strip. With the Google bar, the Finder bar, or both: no change. Apps screen indicator still shown. Page edit mode. Rotation on tablets and foldables. |
