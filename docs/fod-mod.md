# Lock screen FOD visibility (One UI 9)

The **Hide FOD icon** switch hides Samsung's lock screen fingerprint glyph and
its fingerprint-specific hints. Turning the switch off lets Samsung show the
native glyph again. Fingerprint authentication and PIN validation remain native.

## How it works

OneUIX waits for SystemUI to submit its first native lock screen frame before
installing the FOD hooks. Samsung's fingerprint show and listening calls run
normally. When hiding is enabled, OneUIX then queues the paired native hide
request. The first frame can show Samsung's glyph. Fingerprint-specific help,
failure, and guide presentation continue to use the existing SystemUI hooks.

The FOD feature runs in **System UI only**. OneUIX does not need LSPosed scope
for the Biometrics app, and it does not modify biometric authentication
callbacks, sensor results, enrollment, or lockout behavior. Custom icon import
and replacement are not part of this option.

## Device checks

After enabling the module in LSPosed, enable System UI in scope and reboot once.
Check the switch both ways, then verify fingerprint unlock, PIN entry,
screen-off/AOD behavior, wake/sleep, and repeated lock/unlock. Test full reboot
and soft reboot separately. Native visibility behavior can vary by One UI
version, so these device checks are required for the target firmware.
