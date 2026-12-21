# Fork features (migrated from `vunfix`)

These options come from this fork's former `vunfix` branch. They were rebuilt on the current
upstream code; behaviour is kept, and the implementation was reviewed for cost, lifecycle and
failure handling. Every option is off by default, except the lock screen shade fade (see below).
FOD, the Compose battery path, the Wi-Fi digit, Smart connectivity, the shade fade and the Audio
eraser tile are **One UI 9 only**: on older versions they are hidden, not installed, or upstream's
implementation is used. Lock screen status bar customisation, real-time blur and search bar colors
are offered on every version, but they were written against One UI 9 and One UI Home 18 and are
unverified elsewhere; where a hook target is missing, the failure is logged and the stock
behaviour is kept.

None of these features is device-verified by CI. CI compiles the module, runs unit tests for the
pure logic (setting validation, state transitions), lint and the FOD security guards.

| Option | Where | Process | Notes |
|---|---|---|---|
| Hide FOD icon | System UI → Lock screen | SystemUI | See [fod-mod.md](fod-mod.md). Live reload through a signature-protected broadcast. |
| Show battery level text, hide icon, icon scale | System UI → Status bar | SystemUI | One UI 9 draws the battery with Compose: the layout state is adjusted where it is built; older versions keep upstream's view hooks. |
| Hide Wi-Fi generation number | System UI → Status bar | SystemUI | The Wi-Fi model is constructed with type NONE, so Samsung's own code picks the plain icon. |
| Smart connectivity | System UI → Status bar | SystemUI | Hides the **cellular** signal icons (Home and lock screen status bar, not Quick Settings) while a validated Wi-Fi network is available. |
| Customize lock screen status bar | System UI → Status bar | SystemUI | Carrier name, notification icons, connectivity icons and battery, each separately. |
| Lock screen shade close fade | always on | SystemUI | Fades the clock, widgets, Now Bar and shortcuts back in when the shade closes on the lock screen. |
| Audio eraser QS tile, hide banner | System UI → Quick settings | SystemUI + app tile | See [audio-eraser-tile.md](audio-eraser-tile.md). |
| Real-time panel blur | System UI → Quick settings | SystemUI | Reports Samsung's 3D surface transition feature flag as supported. Experimental; requires ROM graphics support. |
| Search bar colors | One UI Home | Launcher | Per bar (Google, Finder): any colour (picker or hex), alpha and rim. Blur on/off and radius. Optionally moves both bars below the Favourite apps. Standard Home and HomeUp DIY Home. |

## Lifecycle

* **Startup.** Lock screen work (FOD hooks, shade fade) waits for SystemUI's first committed
  keyguard frame and then runs one task per idle main loop, so it never delays the first lock
  screen after a boot or soft reboot. If that signal cannot be hooked on a firmware, the queued
  work runs on the next idle main loop instead of never.
* **Smart connectivity** keeps no state outside SystemUI. Its ConnectivityManager callback is
  registered by SystemUI, so boot, soft reboot and SystemUI restarts rebuild the state from the
  system. Connecting (not yet validated) and captive portals keep the cellular icons; switching
  between access points does not flash them, because the new network validates before the old
  one is lost; Wi-Fi off, airplane mode with Wi-Fi off and loss of validation restore them.
* **Lock screen status bar** finds its views after each layout pass of its window and only checks
  the cached views before a draw. There are no timers and no polling.
* **Search bar colors** paint once at the end of the launcher's own search bar pipeline
  (`QSBHostViewContainer.updateBorder`, `HomeSearchBar.updateBackgroundView`,
  `QSBDimBackground.updateColor`, `onLayoutAppWidget`), on the launcher's classes and on HomeUp's
  copies used by DIY Home. A captured blur image is blurred further once when it arrives, never per
  frame. Moving the bars below Favourite apps changes the margins the launcher's data binding sets. See
  [homeup-bridge.md](homeup-bridge.md#8-implementation-in-oneuix).

## Device checks still required

* FOD: see [fod-mod.md](fod-mod.md).
* Battery: level text with and without the icon, while charging, RTL layout, both scale options.
* Wi-Fi digit on Wi-Fi 5/6/6E/7 networks; activity arrows and the no-internet mark still update.
* Smart connectivity: connect, captive portal, switch networks, Wi-Fi off, airplane mode on/off,
  reboot, soft reboot, SystemUI restart, dual SIM.
* Lock screen status bar: each switch on its own, unlock to Home (everything comes back), AOD.
* Shade fade: close the shade on the lock screen, with notifications, Now Bar and complications.
* Search bar colors: standard and HomeUp DIY home screen, both bars, light and dark wallpaper, blur
  off/default/custom radius, rim on/off, below Favourite apps.
