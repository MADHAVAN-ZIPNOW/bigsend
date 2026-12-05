# Phase 8B: service safety, cost and the paid-tier design

Status: design and drafts only; the limits below are enforced in the server code in `server/` (Phase 7/8). Free-tier numbers **must be re-checked on the provider's pricing page on the day you deploy**; I could not verify live prices from this machine.

## 1. Limits (defaults, all configurable)

| Service | Limit | Why |
|---|---|---|
| Signalling (introductions) | 20 introductions / IP / hour, 5 / code lifetime, body <= 2 KB, code lifetime <= 10 min | stops guessing and spam; the server never sees files or keys |
| Relay (TURN) | per device and day: 2 GB (visible counter in the app), 1 session at a time | relay bandwidth is the costly part |
| Store and forward | per device: 5 GB stored, 2 GB per file, 24-48 h expiry, 3 uploads in progress | storage quota and abuse containment |
| All | one-time codes single use; every limit returns a plain-language message ("You have used today's free relay data; it resets in 5 h. Nearby transfers are not limited.") | |

## 2. Cost counters and alerts
The server keeps three counters (stored bytes, relay bytes today, requests today) in its own small store and compares them with the free-tier ceilings in `server/limits.json`. At 70% it writes a warning to the server log and (if you set an email in `ALERT_EMAIL`) sends one mail through the provider's free mail API; at 90% new uploads and relay sessions are refused with the plain message above, so a free tier can never turn into a bill. No user identifiers are stored with these counters.

## 3. Abuse reporting and takedown
- Every stored file has a random id; the sender and receiver can press "Report" (it sends only the id, never keys or content, which the server cannot read anyway).
- Since content is end-to-end encrypted, the operator cannot inspect it: the takedown path is **delete by id** after a valid report (and automatic expiry). Document this honestly in the terms.
- Repeat abusers are rate-limited by device token and by IP range; there is no account system.
- An `abuse@` address in the terms and the app's About screen; response target 72 h (your decision).

## 4. Terms of use and privacy (draft for your lawyer)
See `docs/TERMS_DRAFT.md` and `docs/PRIVACY_DRAFT.md`. Both are written in plain language and are **drafts, not legal advice**.

## 5. Paid tier (design only, no payments built)
Principle: nearby transfer is free forever; money only pays for relay and storage that cost real bandwidth.

| | Free | Plus (suggested) |
|---|---|---|
| Relay per day | 2 GB | 50 GB |
| Stored (store and forward) | 5 GB, 24-48 h | 100 GB, 7 days |
| Max file | 2 GB | 20 GB |
| Price (placeholder) | 0 | cover cost + small margin; decide after one month of measured usage |

Design: a licence is a signed token (Ed25519 signature by the server, verified in the app) containing a random id, plan and expiry. No name or email is needed in the token; payment provider handles the purchase and webhooks the server, which issues the token to the buyer's device through a one-time redeem link. Limits are enforced by token id on the server. Refunds revoke the id. Not built; needs your decision on the payment provider, tax handling and legal entity.

## 6. Open decisions for you
1. Abuse response time and who monitors `abuse@`.
2. Whether to ask for any identifier (none by default).
3. Payment provider and legal entity for Plus.
