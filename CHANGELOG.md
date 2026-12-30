# Changelog — POSRouter Android SDK

Newest first. Version numbers are given by Arik at release time; "Unreleased" = on `main`, not published
(GitHub Packages / JitPack tag / mavenLocal). Older releases: see docs/VERSIONING.md.

## 1.7.0 (2026-12-31, number given by Arik — 1.6.21 / 1.6.22 skipped; 1.6.21 sits in mavenLocal from the abandoned `usb-link` branch)

Everything on `main` since 1.6.20 (a506d60), plus:

### TickTap prepaid card handed back by the acquirer (NZPOS-TTCARD-001, 2026-12-31)
- **Opt-in:** `PaymentRequest.metadata["acceptTicktapCard"] = "1"` (`TicktapCardTap.META_ACCEPT`; `1`/`true`/`yes`).
  The SDK then adds `acceptTicktapCard=1` to the kiosk charge link (`posrouter-kiosk://charge`), the acquirer pay
  deep link (`ezypos://pay`) and the explicit-intent lens data. Without it nothing changes — no caller that does
  not send the flag can ever see the new result.
- **Result:** acquirer callback `status=TICKTAP_CARD&nfcUrl=…&uid=…` → `PaymentResult` with
  `status = ERROR` (nothing was charged; the enum is unchanged so no exhaustive `when` breaks),
  `metadata.acquirerStatus = TICKTAP_CARD`, `metadata.ticktapUidLast4`, and the new field
  **`PaymentResult.ticktapCard: TicktapCardTap?`** (`nfcUrl`, `uidLast4`).
  The link must be `https://pay.aiic.nz/ztag?uid&picc_data&enc&cmac` (same strict rule as the acquirer), else
  `ticktapCard = null` and `metadata.failureReason = TICKTAP_CARD_LINK_INVALID`.
- **The signed link is a single-use bearer credential:** it is NOT in `metadata`, NOT written by
  `PaymentResult.toJsonString()` (so it never goes over NATS, into the result outbox, the terminal result store or
  the CRM), and `TicktapCardTap.toString()` prints only its length and the UID's last 4.
  `TicktapCardTap.maskForLog(link)` masks `nfcUrl` / `uid` in a callback link for logging.
- Constants for terminals / initiators: `TicktapCardTap.FAILURE_REMOTE_UNSUPPORTED`
  (`TICKTAP_CARD_REMOTE_UNSUPPORTED`) + `MESSAGE_REMOTE_UNSUPPORTED`
  ("TickTap card can't be used on a remote terminal yet") — what posrouter-kiosk answers over NATS.
- `PaymentResult` gained a trailing constructor parameter (`ticktapCard`, default null): source compatible,
  callers must recompile (data class `copy`/`componentN` signatures changed).
- Tests: `TicktapCardTapTest` (11).
