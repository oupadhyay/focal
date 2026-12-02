# Focal Sync Relay (`sync-relay/`)

Zero-knowledge, stateless End-to-End Encrypted (E2EE) WebSocket relay built on **Cloudflare Workers + Durable Objects** (Hibernation API).

- **Zero accounts / zero plaintext**: All open tabs, Spaces/Bookmarks snapshots, and Tab Handoffs are encrypted client-side with `AES-256-GCM` (`HKDF-SHA256` derived keys) before leaving your devices. The relay sees only opaque base64url ciphertext frames (`<= 64 KB`) and authenticates rooms via Sync Relay v2 `HMAC-SHA256` tokens.
- **Offline catch-up**: Each room's Durable Object buffers up to the last `100` encrypted frames with a strict `7-day` TTL alarm (`storage.deleteAll()`), so when Phone B wakes up it immediately receives Phone A's latest live tabs and bookmarks.
- **Zero idle billing**: Uses Durable Objects WebSocket Hibernation (`acceptWebSocket`), so idle connections cost zero compute duration.

---

## 1-Command Self-Hosted Deployment (Free Cloudflare Account)

### Prerequisites
- Node.js 20+
- A free [Cloudflare](https://dash.cloudflare.com) account (Durable Objects with `new_sqlite_classes` are supported on Cloudflare's Workers Free plan).

### Deploy Steps

```bash
cd sync-relay
npm install
npx wrangler login
npx wrangler deploy
```

Wrangler prints your live Worker URL, for example:

```text
https://focal-sync-relay.<your-subdomain>.workers.dev
```

Convert `https://` to `wss://`:

```text
wss://focal-sync-relay.<your-subdomain>.workers.dev
```

---

## Pair Your Android Devices (Phone ↔ Phone / Tablet / Desktop)

1. **On Phone A**:
   - Open **Page Menu (`⋯`) → Settings → Sync & Devices**.
   - Under **Device & Relay Server**, paste your Worker URL (`wss://focal-sync-relay.<your-subdomain>.workers.dev`) and tap **Save Relay**.
   - Optionally set **This device name** (e.g., `Pixel 9 Pro`).
   - Tap **Start New Sync Room**, then tap **Share** (or **Copy Link**). Your `focal-pair://v1?secret=...&relay=...` link automatically embeds your custom relay URL.
2. **On Phone B** (or Tablet):
   - Open **Page Menu (`⋯`) → Settings → Sync & Devices**.
   - Under **Join existing sync room**, tap **Paste** → **Join Room**.
   - Verify the 4 optical **Verification words** match Phone A and tap **Confirm & Pair**.
3. **Use Live Synced Tabs**:
   - Open the **Tab Switcher** → tap **`Devices (N)`** to open any live tab from your other Android devices (also available in the collapsible **Other Devices** section of the unfolded Foldable/Tablet sidebar and in **Bookmarks → Synced Devices**).
   - Tap **Page Menu (`⋯`) → Send Tab to Devices** to push the current tab directly to your other devices' continuity banner.
   - **Privacy guarantee**: Private Aperture (`◎`) tabs are strictly isolated in RAM and never broadcast or sent over sync.

---

## Run Tests Locally

```bash
cd sync-relay
npm test
```
