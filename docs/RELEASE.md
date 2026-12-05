# BigSend release guide (Phase 10)

Everything here is free: no paid signing service, no paid store beyond Google's one-time Play developer fee (optional: the APK can also be sent directly or hosted on GitHub Releases).

## 1. Regression run (before every release)

```
export JAVA_HOME=/d/jdk17
./gradlew :shared:test :desktopApp:test :app:testDebugUnitTest --continue     # all JVM tests, includes the fault harness (throttled link, drops, handover, loss model)
BIGSEND_BIG=1 ./gradlew :shared:test --tests "*FaultTest*"                     # adds the 2 GB / 3 forced drops run (slow, run overnight)
cd server && node --test test/*.test.js                                        # helper server (13 tests)
./gradlew :app:connectedDebugAndroidTest                                       # emulator/device tests (needs a running emulator or phone)
```
The throttled-network part is `FaultTest` (bandwidth cap, latency, modelled loss, disconnects, silent handover). It is a **model**, not a real bad network: the real-device run in section 4 is still required.

## 2. Build the minified release

```
./gradlew :app:assembleRelease                      # per-ABI APKs in app/build/outputs/apk/release/
./gradlew :app:assembleRelease -PwithV7=true        # also include the 32-bit ARM build
```
Check after each build: APK size per ABI, and that R8 kept (a) the JPEG XL native entry points (`JxlNative`), (b) the BouncyCastle `ECJPAKE` classes used by reflection, (c) zstd-jni natives. A quick check: install the release APK and run a nearby transfer with a photo (JXL) and a folder (zstd); pairing must succeed (that exercises J-PAKE).

## 3. Signing (do this once, keep the keystore safe)

Create the key (keep `bigsend-release.jks` and its passwords **out of the project folder and out of git**; losing it means you can never update the app under the same identity):
```
keytool -genkeypair -v -keystore bigsend-release.jks -alias bigsend -keyalg RSA -keysize 4096 -validity 10000
```
Sign and verify the APKs from `assembleRelease` (unsigned release APKs are aligned already by AGP; sign with apksigner from Android build-tools):
```
apksigner sign --ks bigsend-release.jks --ks-key-alias bigsend --out BigSend-arm64-v8a-signed.apk app-arm64-v8a-release-unsigned.apk
apksigner verify --verbose BigSend-arm64-v8a-signed.apk
```
For the Play Store use an App Bundle: `./gradlew :app:bundleRelease`, then enrol in Play App Signing (Google holds the final key; your key becomes the upload key).
Print the certificate fingerprint to publish next to the download so people can verify it:
```
keytool -list -v -keystore bigsend-release.jks -alias bigsend | grep SHA256
```

## 4. Windows installer

```
./gradlew :desktopApp:packageMsi        # needs the WiX Toolset 3.x on PATH (free)
./gradlew :desktopApp:packageExe
./gradlew :desktopApp:packageDistributionForCurrentOS   # unsigned app image folder, no WiX needed
```
Not done here: WiX is not installed on the build machine, so no MSI/EXE has been produced or installed. An unsigned installer shows a Windows SmartScreen warning ("unknown publisher"). A code-signing certificate costs money; the free alternative is to publish the SHA-256 of the installer and tell people to expect the warning. Windows asks to allow BigSend through the firewall on the first receive: the app shows the instructions (Private networks only).

## 5. Hand-test matrix (nothing below has been done yet)

Minimum: **3 phone brands, 2 Android versions, Windows 10 and 11.** Suggested: one Samsung, one Xiaomi/Redmi or Realme (aggressive battery managers), one Pixel or Motorola; Android 8 or 9 (oldest supported is 8.0) and Android 14 or 15; a Windows 10 and a Windows 11 PC.

For each: [MANUAL_UI_CHECKLIST.md](MANUAL_UI_CHECKLIST.md) plus
- [ ] phone → phone same Wi-Fi: 1 GB video; screen off during transfer; transfer continues
- [ ] phone → phone hotspot (each direction), Wi-Fi Direct, and the failure guide text
- [ ] 2 GB file with 3 forced drops (airplane mode on and off): only in-flight data re-sent (product target A)
- [ ] phone ↔ Windows both directions; folder with long and odd names; hostile `../` names (use the test files in the checklist)
- [ ] app killed by the system mid-transfer, then auto-resume within 5 minutes
- [ ] low-end phone (2–3 GB RAM): no out-of-memory, battery saver on
- [ ] pairing time with a stopwatch (target under 30 s)
- [ ] speed against Quick Share on the same pair of phones and the same file (target B: not slower)
- [ ] "done" appears within a few seconds after the last chunk (target G)
- [ ] long distance (Phase 7) only once the WebRTC adapter exists; today the internet paths are: direct connect, temporary storage

## 6. Play Store checklist

- [ ] Developer account (one-time fee, paid by you; not part of this build)
- [ ] App name, short + full description (plain words, no "unlimited" claims), screenshots (phone, 7" and 10" optional), 512 px icon, 1024×500 feature graphic
- [ ] Privacy policy URL (use [PRIVACY_DRAFT.md](PRIVACY_DRAFT.md) after a legal read) and Terms ([TERMS_DRAFT.md](TERMS_DRAFT.md))
- [ ] Data safety form: **no data collected, no data shared**. If the helper server is switched on, state that file parts are stored end-to-end encrypted for up to 48 h and that a random device token is used for quotas
- [ ] Permissions explained: Nearby/Location (finding devices, not location), notifications, foreground service (data sync) with the in-app reason text, battery optimisation exemption is **not** requested
- [ ] Target API level current at submission; content rating questionnaire; ads: none
- [ ] Release notes; internal test track first, then closed test, then production
- [ ] Android 14+ foreground-service type declaration (`dataSync`) and its video/justification if asked
- [ ] Hindi and Tamil strings reviewed by a native speaker (they are machine translations today)

## 7. First 50–100 users

1. Week 1, 5 people you know: install by APK link, run the hand-test list on their phones, watch one transfer in person. Fix what confuses them.
2. Week 2, 20 people: a closed Play test or a GitHub release with the signing fingerprint. One-page "how to send a big file" with screenshots. A single feedback route: the app's **Share log** (redacted, you send it yourself) by email or a chat message.
3. Week 3–4, 50–100: post where large-file pain is real (photographers, video editors, students sharing recordings, small offices): include the honest limits (nearby is unlimited; internet relay and storage have free daily caps).
4. Track only what people tell you. There is no analytics in the app; that is a feature. Ask three questions: did it finish, how long did it feel, what confused you.
5. Before each wider step: re-check the helper server's free-tier limits and counters (see [SERVICE_SAFETY_AND_COST.md](SERVICE_SAFETY_AND_COST.md)).
