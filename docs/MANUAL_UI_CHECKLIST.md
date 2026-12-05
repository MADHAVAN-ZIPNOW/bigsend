# BigSend manual UI checklist

Do this on a real phone with a debug or release build. Use two phones where a step needs a sender and a receiver. Tick each box. Write down the phone model and Android version at the top.

Phone: ____________  Android: ______  Build: ______  Date: ______

## 1. First run (fresh install or "Clear data")
- [ ] Onboarding page 1 shows: "Send big files. Keep the original quality."
- [ ] "Skip" is visible on every page and closes onboarding.
- [ ] Page 2 shows 3 numbered steps on one screen without scrolling (at normal font).
- [ ] Page 3 explains each permission BEFORE any system prompt appears.
- [ ] Android 12 or older: the card says Location, and says it is only for Wi-Fi.
- [ ] Android 13 or newer: cards say Nearby devices, Camera, Notifications.
- [ ] After finishing or skipping, restart the app: onboarding does not come back.

## 2. Permission denial paths
- [ ] Tap "Not now" on a card: it says it was skipped, nothing breaks.
- [ ] Tap "Allow", then deny once: a plain line says what will not work, "Allow" still works.
- [ ] Deny twice (or "Don't ask again"): "Open settings" appears and opens the app's settings page.
- [ ] Allow it in settings and come back: the card shows "Allowed".
- [ ] Skip everything, then open Send > "Show code and QR": the permission prompt appears there with an explanation.
- [ ] Skip camera, open Receive > "Scan QR": the prompt appears there; typing the code still works.
- [ ] Notifications denied: sending still works; no progress notification (expected).

## 3. TalkBack walk-through (Settings > Accessibility > TalkBack)
For every screen, swipe through all items and check that each is read in a sensible order with a clear name.
- [ ] Onboarding: headings are announced; each step reads as "Step 1: ..."; buttons read their names.
- [ ] Bottom tabs: Send, Receive, Progress, History, Settings, each says selected / not selected.
- [ ] Send: "Choose files", "Show code and QR", the QR image is described, the code is read out.
- [ ] Receive: "Scan QR", the code field and the address field have clear labels.
- [ ] Progress: each progress bar reads like "Sending, 42 percent".
- [ ] History: "Clear history" and "Try again" are reachable.
- [ ] Settings: each switch row reads its label and "on" or "off" as ONE item; double-tap anywhere on the row toggles it.
- [ ] Settings sliders: value is read, and can be changed with volume keys or swipe up/down.
- [ ] Dialogs (update, approve this phone, mobile data): the title is read first; buttons are reachable.
- [ ] No item is read as just "unlabeled" or "button".

## 4. Font size 200%
Settings > Display > Font size > largest (and Accessibility > "Display size and text" if present).
- [ ] No text is cut off or overlapping on any screen.
- [ ] Every button is fully visible and tappable; long labels wrap onto more lines.
- [ ] Settings rows still show the whole label and the switch.
- [ ] Bottom tab labels are readable (may wrap or shrink, but not vanish).
- [ ] Onboarding scrolls, and "Next" and "Skip" stay reachable.

## 5. Display size: large
- [ ] Repeat the checks of section 4 with Display size set to the largest.
- [ ] Both font 200% and display size large together: the app is still usable.

## 6. Hindi and Tamil
Use Settings > System > Languages (or on Android 13+: Settings > Apps > BigSend > Language).
- [ ] Hindi: onboarding, all 5 tabs, dialogs and error messages are in Hindi. "BigSend" and "Wi-Fi" stay in English letters.
- [ ] Tamil: same checks. Tamil letters show correctly (no empty boxes), nothing is cut off.
- [ ] No English sentence is left on screen (except app name, Wi-Fi, file names, and text coming from your files).
- [ ] Words are simple and make sense to a non-technical person (ask a native speaker; note anything odd).
- [ ] Switch back to English: everything is English again.

## 7. Dark theme
- [ ] Turn on dark theme. Text is easy to read on every screen, including cards and dialogs.
- [ ] Red error text is readable. Buttons and their labels have clear contrast.
- [ ] Switch back to light: same checks.

## 8. Rotation
- [ ] Rotate on onboarding page 3: the page and permission states stay the same.
- [ ] Rotate on Send while a QR code is shown: the QR and code stay; the connection is not lost.
- [ ] Rotate during a transfer: progress keeps going and the numbers still update.
- [ ] Rotate on Settings: scroll position and switch states are kept.
- [ ] Landscape: every button can be reached by scrolling.

## 9. Small, low-end phone (about 5-inch screen, 2 GB RAM or less)
- [ ] Nothing is cut off at normal font; at 200% everything can be reached by scrolling.
- [ ] Taps respond quickly; scrolling the Settings screen is smooth.
- [ ] Send a large file between two phones: the app does not freeze or close.
- [ ] Open onboarding on this phone: page 2 fits or scrolls; "Next" is always reachable.

## 10. Basic touch size
- [ ] Every button, tab and switch row is easy to hit with a thumb (at least about 9 mm).
- [ ] Tapping the label text of a switch row toggles the switch.

## Result
- [ ] All boxes ticked, or each failure written down with screen, phone and a photo.
