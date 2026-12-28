# Fy1OTP Cross-End Protocol (v1 — Frozen)

Default port: `18492`.
Default local bind: `127.0.0.1:18492` (switchable to `0.0.0.0:18492` for LAN phone access).

## 1. Access & Authentication Contract

- All `/api/v1/otps*` and `/api/v1/ingest/*` responses include `Cache-Control: no-store`.
- **Host & Origin enforcement** (always active):
  - Reject untrusted `Host` headers and arbitrary third-party web `Origin` headers with `403 Forbidden`.
  - Allow empty `Origin` (native clients), same-origin/loopback/LAN/Wails/extension origins.
- **When `sharedSecret` is configured**:
  - Native clients (Android / CLI / Browser Extension): send `Authorization: Bearer <secret>` or `X-Fy1OTP-Token: <secret>`.
  - Browser Web UI: `POST /api/v1/auth/session` with `{"secret":"..."}` sets an `HttpOnly; SameSite=Strict; Path=/` opaque session cookie used by both REST and WebSocket `/ws`. `DELETE /api/v1/auth/session` logs out.
  - Long-lived `sharedSecret` is **never** passed in URL query strings and **never** echoed in REST config responses.

## 2. Core Data Models

### 2.1 `OTPEntry`
```json
{
  "id": "otp_...",
  "dedupeKey": "sms:iqoo-neo7:msg_9821",
  "code": "482910",
  "channel": "sms",
  "sourceLabel": "iQOO Neo 7 (SIM1)",
  "issuer": "Cloudflare",
  "domainHints": ["cloudflare.com"],
  "sender": "10690012345",
  "snippet": "【Cloudflare】您的验证码是 482910，5分钟内有效。",
  "redacted": false,
  "simulated": false,
  "sourceTimestamp": "2026-12-28T05:10:00Z",
  "receivedAt": "2026-12-28T05:10:01Z",
  "expiresAt": "2026-12-28T05:15:01Z",
  "usedAt": null,
  "matchConfidence": "high",
  "matchScore": 100
}
```
- **Time & Expiry**: Server computes `expiresAt = receivedAt + ttl - clampedAge` (always `expiresAt <= receivedAt + ttl`). Expiry predicate everywhere is `now >= expiresAt`. Retries never extend `expiresAt`.
- **Domain Matching (`?domain=...`)**: `GET /api/v1/otps?domain=dash.cloudflare.com` returns all active non-expired OTPs sorted by `(matchScore DESC, receivedAt DESC)` and annotates each item with `matchConfidence` (`"high"` | `"medium"` | `"none"`). Extensions only auto-fill on `"high"`.

## 3. REST Endpoints

### 3.1 Public Health, LAN Discovery & Auth Session
- `GET /api/v1/health` (always unauthenticated)
  `{"service":"fy1otp","status":"ok","version":"0.1.0","authRequired":false}`
- `POST /api/v1/discovery/lan` (strictly direct loopback caller + authenticated when `sharedSecret` set, coalesced singleflight)
  Triggers an RFC1918 UDP broadcast discovery (`18493/udp`, nonce-validated + HTTP `/api/v1/health` verified) and returns `{"items":[{"url":"http://192.168.1.10:18492","ip":"192.168.1.10","port":18492,"version":"0.1.0","authRequired":false,"source":"udp"}],"via":"udp"}`.
- UDP LAN Discovery (`18493/udp`, active only when HTTP is actually bound to a non-loopback LAN address):
  Request (`<= 256B`): `{"op":"discover","service":"fy1otp","v":1,"nonce":"<8..32 ASCII>"}`
  Unicast Reply (`<= 256B`, RFC1918-only, rate-limited): `{"op":"announce","service":"fy1otp","v":1,"nonce":"<echo>","port":18492,"version":"0.1.0","authRequired":false}`
- `POST /api/v1/auth/session` — Body `{"secret":"..."}`, sets HttpOnly session cookie.
- `DELETE /api/v1/auth/session` — Clears session cookie.
- `POST /api/v1/auth/ws-ticket` (authenticated when `sharedSecret` set, returns `Cache-Control: no-store` & `Pragma: no-cache`) — Mints a single-use, 30-second opaque WebSocket ticket (`{"authRequired":true,"ticket":"...","expiresIn":30}`) bound to the current auth epoch for browser extensions whose `WebSocket` API cannot send custom `Authorization` headers. Consumed once exclusively on `GET /ws?ticket=<ticket>` with an explicit WebSocket `Upgrade` handshake; invalidated immediately upon secret rotation. Reverse proxies logging full query strings should redact `ticket` on `/ws`.
- `GET /api/v1/info` (authenticated when `sharedSecret` set)
  `{"version":"0.1.0","listenAddr":"0.0.0.0:18492","lanEndpoints":["http://192.168.1.10:18492"],"otpTtlSeconds":300}`

### 3.2 OTP Feed & Atomic Lifecycle
- `GET /api/v1/otps?domain=<host>&includeUsed=false`
  Returns `{"seq": 42, "items": [OTPEntry...]}`.
- `POST /api/v1/otps/{id}/used`
  Atomically transitions `usedAt` from `null` to `now` (idempotent). Returns `{"changed": true|false, "seq": 43, "otp": OTPEntry}`. Only the first transition broadcasts `otp.used`, preventing duplicate cross-tab actions.
- `DELETE /api/v1/otps/{id}` — Deletes from memory, preserves dedupe tombstone until TTL expiry, broadcasts `otp.deleted`.
- `POST /api/v1/otps/clear` — Clears all OTPs, preserves dedupe tombstones until TTL expiry, broadcasts `otp.cleared`.

### 3.3 SMS Ingestion (Android & Webhook Compatible)
- `POST /api/v1/ingest/sms`
  ```json
  {
    "messageId": "msg_9821",
    "deviceId": "iqoo-neo7",
    "deviceName": "iQOO Neo 7",
    "simSlot": 1,
    "sender": "10690012345",
    "body": "【Cloudflare】您的验证码是 482910，5分钟内有效。",
    "code": "",
    "issuer": "",
    "redacted": false,
    "ageSeconds": 0,
    "receivedAt": "2026-12-28T05:10:00Z"
  }
  ```
  - **Idempotency**: Scoped to `sms:<deviceId>:<messageId>` (if `messageId` omitted, server hashes `deviceId + sender + body + 2-min-bucket`). Tombstones survive delete/clear until `max(ttl, 600s)` so retries never resurrect deleted OTPs.
  - **Clock skew protection**: Server uses optional monotonic `ageSeconds` (clamped `[0, ttl]`) rather than trusting skewed device wall clocks; if `ageSeconds >= ttl`, rejects with `{"accepted":false,"reason":"expired"}`.
  - **Strict `redacted` validation**: When `redacted: true`, non-empty `body` is rejected with `400 Bad Request`; `code` is required (3..16 ASCII alphanumeric/hyphen chars); `snippet` is forced to `""` in all responses and WS events.
- `POST /api/v1/ingest/simulate` (explicitly marks `simulated: true`, uses same extraction & push pipeline for GUI/extension testing).

### 3.4 Short-Lived Pairing Flow
- `POST /api/v1/pairing/session` (authenticated)
  Creates a 5-minute single-use pairing code (`pairId`, `endpoints`, `expiresAt`, optional `pairingToken`) for QR display; never exposes raw `sharedSecret` in passive `GET` endpoints.
- `POST /api/v1/pairing/claim`
  Android client scans QR and submits `pairingToken` + `deviceId`/`deviceName` to verify connectivity and receive device-scoped acknowledgement (or token exchange when auth is enabled).

### 3.5 Email Accounts, OAuth2 & Server Settings
- `GET /api/v1/accounts` — Accounts (masked secrets) + live worker status (`state`, `lastError`, `lastSyncAt`, `mode`).
- `POST /api/v1/accounts` / `PUT /api/v1/accounts/{id}` / `DELETE /api/v1/accounts/{id}`
- `POST /api/v1/accounts/{id}/test` — One-shot read-only connection & login test.
- `POST /api/v1/accounts/{id}/check-now` — Wakes worker immediately to sync newest messages.
- `GET /api/v1/settings` / `PUT /api/v1/settings` — Server-scoped settings (`listenAddr`, `lanEnabled`, `allowedHosts`, `otpTtlSeconds`, `globalProxy`, `authEnabled`, `newSharedSecret` write-only).
- `GET /api/v1/oauth/providers` — Reports supported OAuth flows for current deployment mode (Loopback vs Device Code).
- `POST /api/v1/oauth/start` / `GET /api/v1/oauth/callback` / `GET /api/v1/oauth/status/{flowId}`

## 4. WebSocket Protocol (`/ws`)

- Client connects to `ws://<host>:<port>/ws` (or `wss://`).
- Server registers client subscription atomically before taking snapshot, sending `{"type":"snapshot","seq":42,"data":{"otps":[...],"accounts":[...]}}` followed only by events with `seq > 42`.
- Client sends `{"type":"ping"}` every 20s (Chrome MV3 SW keepalive); server replies `{"type":"pong","serverTime":"..."}`.
- Slow clients whose outbound queue fills are disconnected cleanly and perform full state replacement from `snapshot` on reconnect.
- Server events (all carry monotonic `seq`):
  - `otp.new`, `otp.used`, `otp.deleted`, `otp.cleared`, `account.status`.
