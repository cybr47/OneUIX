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
- **Known limits (static analysis):**
  - the Finder button that can sit inside the indicator is hidden with it;
  - Flip's extra indicator padding (`getAdditionalIndicatorBottomPadding`) is not removed;
  - edit mode scaling uses separate layout-style values and may still leave room for the indicator.

## Device checks still required

| Area | Checks |
|---|---|
| Page indicator | Standard home and DIY Home with no search bar: icons fill the old strip. With the Google bar, the Finder bar, or both: no change. Apps screen indicator still shown. Page edit mode. Rotation on tablets and foldables. |
