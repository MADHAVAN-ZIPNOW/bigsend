# Phase 9B: iPhone and Mac decision (evaluation only, nothing built)

Status: **no code written.** This is an analysis so you can decide. Numbers marked "estimate" are my judgement, not measurements.

## What we must not lose
J-PAKE pairing with the one-time code, HKDF per-purpose keys, ChaCha20-Poly1305 (or another standard AEAD), per-chunk and whole-file SHA-256, resume bitmap, no accounts/ads/analytics, no custom crypto.

## The three options

### A. Browser page (no install): receive first, send second
How it works: the sender (Android/Windows) shows a code/QR; the iPhone/Mac user opens a web page, types the code, and the file arrives over WebRTC (Phase 7 transport) or, on the same Wi-Fi, over a local WebSocket.

| | |
|---|---|
| Effort (estimate) | Receive-only: 3-4 weeks. Send too: +2 weeks (iOS Safari cannot read files in the background, so large sends need the page kept open). |
| Reach | Every iPhone, iPad, Mac, Chromebook, Linux. Nothing to install; no App Store review. |
| Weaknesses | Safari kills background tabs, so a 2 GB receive needs the screen on. Browsers can only save big files by streaming to disk (File System Access API is not in Safari; fallback is memory or Service-Worker streaming, which is fragile above ~1-2 GB on iOS). Resume after a closed tab is hard (no durable file handle). |
| Security impact | **The blocker is the PAKE.** Browsers have no J-PAKE. WebCrypto has AES-GCM, HKDF, SHA-256, ECDH, but no ChaCha20-Poly1305 and no PAKE. Writing J-PAKE in JavaScript by hand would be custom crypto (forbidden). It needs an audited PAKE library (SPAKE2/CPace/J-PAKE) compiled to WASM, and the Android/Windows side must speak the same PAKE. AES-GCM would be a second cipher suite (acceptable, standard, but it widens the protocol). Until a vetted PAKE library is chosen, this option weakens or changes the pairing design, so it is **not safe to build yet**. |

### B. Kotlin Multiplatform iOS client
| | |
|---|---|
| Effort (estimate) | 8-12 weeks for a polished iOS app: shared protocol code runs as Kotlin/Native, but BouncyCastle (JVM) does not, so crypto (J-PAKE, ChaCha20-Poly1305, HKDF) must be re-based on a multiplatform library (e.g. an audited KMP crypto lib) or CryptoKit (has ChaCha20-Poly1305, HKDF, SHA-256, no J-PAKE). Plus iOS local-network permission, background URLSession limits, App Store review ($99/year Apple developer fee, which conflicts with "free only" for distribution). |
| Reach | iPhone/iPad (Mac via Catalyst / "iPad app on Mac"). |
| Security impact | Same design retained, but two crypto stacks must be proven byte-compatible (needs cross-platform test vectors). J-PAKE on iOS is the open item. |
| Cost | Needs a Mac for builds and the paid Apple developer account for real distribution. |

### C. Separate native Swift app
Highest effort (12+ weeks), duplicate protocol logic, two codebases to keep in sync. Not recommended.

## Recommendation
1. **Do not build iOS now.** The two real blockers are a vetted browser/iOS PAKE and the Apple fee (the project rule is free only).
2. **Cheapest honest iPhone path today: ask the iPhone user to use the Windows/Android app on the other side, or use the Phase 8 link route** (the sender uploads end-to-end encrypted chunks; the iPhone opens a link in Safari and decrypts in the page with a key in the URL fragment, which the server never sees). This needs only AES-GCM + HKDF + SHA-256 from WebCrypto and **no PAKE at all**, because the key is delivered in the link fragment instead of derived from a short code. Limits: needs internet, 24-48 h expiry, files up to the free-tier storage limit, Safari memory limits above ~1-2 GB.
3. Revisit option A (browser pairing with the code) only after a PAKE library for the browser has been chosen and reviewed; revisit B if there is demand and a free way to distribute.

## What I need from you
A yes/no on recommendation 2 (link-based Safari download as the interim iPhone answer), and whether the $99/year Apple fee is acceptable (it would make option B possible).
