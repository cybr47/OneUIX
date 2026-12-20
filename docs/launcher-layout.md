# One UI Home layout options

Two Launcher settings that give the Home screen back the space the page indicator and the dock
reserve. Both act on the standard Home screen and, where noted, on HomeUp's DIY Home, which runs
from HomeUp's own APK with its own copies of One UI Home's classes. All of this comes from static
analysis of One UI Home 18.0.07.53 and HomeUp 18.0.00.42, not from device testing.

## HomeUp class loader (`hook/.../launcher/HomeUpLoaders.kt`)

`HomeUpLoaders.onLoader { loader -> ... }` hooks the launcher's
`com.honeyspace.common.plugin.PluginContextWrapper(base, homeAppContext, classLoader)` constructor
once. When `base` belongs to `com.samsung.android.app.homestar`, the loader is handed to every
registered feature, once per loader (a weak set). A loader seen before a feature registers is handed
over at registration. Nothing runs until the launcher loads HomeUp.

## Hide Home screen page indicator (`HomePageIndicator.kt`, new setting)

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

## Remove DIY Home bottom limit (`DiyHomeBottomLimit.kt`, new setting)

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

## Device checks still required

| Area | Checks |
|---|---|
| DIY Home bottom limit | Dock hidden: items reach just above the navigation bar. Dock shown: items stop above the dock. Edit mode toolbar. Existing item positions after enabling. Gesture and button navigation. |
| Page indicator | Standard home and DIY Home with no search bar: icons fill the old strip. With the Google bar, the Finder bar, or both: no change. Apps screen indicator still shown. Page edit mode. Rotation on tablets and foldables. |
