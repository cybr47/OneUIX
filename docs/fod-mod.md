# Lock screen FOD visibility (One UI 9)

Two independent switches:

* **Hide FOD icon** hides Samsung's lock screen fingerprint glyph.
* **Hide fingerprint messages** hides the fingerprint help, failure and error
  text, such as "Keep your finger on the sensor a little longer": the lock
  screen indication line, the fingerprint guide popup and the biometric toast.

Turning a switch off lets Samsung show that part again. Fingerprint
authentication and PIN validation remain native.

Settings saved before the two were separate had one switch that hid both. Until
either switch is changed, the messages keep following the icon switch
(`FodConfig.hideHints` is unset). Changing the icon switch keeps the message
switch where it was.

## How it works

OneUIX waits for SystemUI to submit its first native lock screen frame before
installing the FOD hooks. Samsung's fingerprint show and listening calls run
normally. When hiding is enabled, OneUIX then queues the paired native hide
request. The first frame can show Samsung's glyph. Fingerprint-specific help,
failure, and guide presentation use their own SystemUI hooks, controlled by the
message switch.

The FOD feature runs in **System UI only**. OneUIX does not need LSPosed scope
for the Biometrics app, and it does not modify biometric authentication
callbacks, sensor results, enrollment, or lockout behavior. Custom icon import
and replacement are not part of this option.

## Device checks

After enabling the module in LSPosed, enable System UI in scope and reboot once.
Check each switch both ways and the four combinations (icon hidden with messages
shown shows the text above an empty sensor area), then verify fingerprint unlock, PIN entry,
screen-off/AOD behavior, wake/sleep, and repeated lock/unlock. Test full reboot
and soft reboot separately. Native visibility behavior can vary by One UI
version, so these device checks are required for the target firmware.
