# Phase 9 status: what is built, what is not

Honest list. "Logic + tests" means the decision code exists and has JVM unit tests; it has **not** been run on a phone.

| Feature | State | Where |
|---|---|---|
| Optional lossy video (default OFF, presets Original/Balanced/Small, skip HEVC/AV1/VP9, AV1 only on strong devices, original never changed, size preview) | **Decision logic + tests only.** The MediaCodec transcoder is **not built**, so nothing is shrunk yet and the toggle must stay hidden in the UI until it is. | `shared/.../extras/VideoPolicy.kt`, `ExtrasTest` |
| Scheduled send | Logic + tests (time, unmetered Wi-Fi, charging, low battery, missed schedules). The WorkManager wiring and the "receiver must be there and approve" flow are **not built**. | `Scheduling.kt` |
| Delta send for edited files | Plan + tests (which chunks changed, honest 0% after an insertion at the start). **Not wired** into the receiver: it still needs "seed the receiver's bitmap from the old copy". | `DeltaPlan.kt` |
| Share sheet (Share → BigSend) | Built and compiles: SEND / SEND_MULTIPLE handled, only `content://` accepted. **Untested on a device.** Known gap: the temporary permission Android grants lasts while the app task lives; a share that is sent much later may need to be picked again. | `ShareIntents.kt`, `MainActivity.kt` |
| History | Local store + tests (cap 500, hostile names cannot forge lines, damaged lines skipped). The Android app still shows its existing Room-based history; this store is for the desktop app and is not yet shown in a screen. | `History.kt` |
| Wi-Fi Direct failure guide | Text + test that every problem has steps and a fallback. Not yet shown in a screen. | `WifiDirectGuide.kt` |
| Shareable feedback log | Redaction + tests (IPs, codes, keys, names, paths, Wi-Fi names). Nothing is ever uploaded. Not yet wired to a "Share log" button. | `FeedbackLog.kt` |
| Multipath | **Not built, by design.** See below. | `docs/MULTIPATH.md` |

## Multipath, honest limits
See [MULTIPATH.md](MULTIPATH.md).
