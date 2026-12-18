# CRITICAL TASK: Clean-Slate Architecture & UI Rebuild (Delete Broken State Logic & Rebuild Cleanly)

The current codebase has accumulated conflicting layers of auth, pairing, key management, and UI patches that have broken core functionality (refreshing the web app wipes the session and spawns duplicate phantom devices, pairing only syncs one way, real-time WebSocket updates do not appear without manual refresh, the mobile header wraps into multiple ugly lines when session names are long, and the Copy button disappeared on mobile cards).

**DO NOT patch on top of the broken logic.** You must **strip out and delete** the convoluted auth/cookie/pairing/UI hacks and rebuild the **Auth & Device Lifecycle**, **Bidirectional Vault Merge**, **Real-Time WebSocket Engine**, and **Mobile/Web UI** cleanly from scratch using the exact, simplified specification below.

---

## PART 1: Clean-Slate Identity, Persistence & Device Lifecycle (No More Phantom Devices or Wipe-on-Refresh)

### 1. Why It Broke & What to Delete
- **Delete** any in-memory-only token logic or broken `HttpOnly` cookie experiments that cause the Web SPA to forget its token on page refresh.
- **Delete** any logic that blindly calls `POST /api/auth/account` on every page load without checking persistent storage first.

### 2. The Single Unbreakable Persistence Rule (Web & Android)
1. **Persistent Client Device ID (`clientDeviceId`) & Bearer Token:**
   - **Web SPA (`localStorage` + `IndexedDB`):** Store `teilen_token`, `teilen_user_id`, `teilen_device_id`, `teilen_client_fingerprint` (a permanent UUID generated once per browser profile), and `teilen_master_key` persistently in `localStorage` (and mirrored in `IndexedDB` `teilen_sec_db`).
   - **Android (`SharedPreferences` + `AndroidKeyStore`):** Store `token`, `userId`, `deviceId`, `clientFingerprint`, and `masterKey` persistently in `SharedPreferences`.
   - **Result:** Refreshing the browser (`F5`) or restarting the Android app MUST **100% preserve** the exact same account, token, devices, and feed items. It must NEVER unpair or wipe on refresh!
2. **Deduplicated Silent Provisioning (Prevents "6 Connected Devices"):**
   - Only call `POST /api/auth/account` if `teilen_token` is completely missing from storage.
   - Pass `clientFingerprint` (a persistent UUID per browser/phone install) in `CreateAccountRequest`, `LoginRequest`, and Pairing requests.
   - **Backend Deduplication (`devices` table):** If a device with the same `(user_id, name, device_type)` or `client_fingerprint` already exists when pairing or logging in, **update the existing `devices` row** (`token_hash`, `last_seen_at`) instead of inserting duplicate rows! This guarantees that 1 Phone + 1 Browser = **2 Devices total**, never 6.

---

## PART 2: One Clean Pairing Flow that Merges Both Feeds Symmetrically

### Delete Old Pairing Clutter
Delete the confusing split between `/approve` vs `/host-invite` vs `/claim-invite`. Replace it with **ONE single pairing flow** that always works in both directions and merges all active items.

### How the Single Pairing Flow Works:
1. **Generating a Pairing Code (`POST /api/auth/device/code` — Requires Bearer Token of Device A):**
   - Since every device (Phone and Web) silently provisions an account on first launch, **Device A always has a valid Bearer token and `userId_A`**.
   - When the user clicks `[ Pair ]` on Device A, Device A calls `POST /api/auth/device/code` (authenticated with Device A's Bearer token), passing `{ deviceName, deviceType, masterKeyPackage }`.
   - The backend stores `creator_user_id = userId_A` on the `pairing_requests` row and returns `{ userCode: "XXXX-XXXX", qrSvgUrl: "/api/auth/device/qr.svg?code=XXXX-XXXX" }`.
2. **Scanning or Entering the Code on Device B (`POST /api/auth/device/pair` — Requires Bearer Token of Device B):**
   - Device B (which also has its own Bearer token and `userId_B`) scans the QR code or types `XXXX-XXXX` and calls a single endpoint:
     `POST /api/auth/device/pair` with `{ userCode: "XXXX-XXXX", scannerMasterKey: "..." }`.
3. **Backend Atomic Merge (`@Transactional` in `AuthService.java`):**
   - The backend looks up `userId_A` (from the pairing request) and `userId_B` (from Device B's Bearer token).
   - If `userId_A != userId_B`:
     1. Move **all** `share_items` from `userId_B` to `userId_A`:
        `UPDATE share_items SET user_id = :userIdA, session_id = NULL WHERE user_id = :userIdB;`
     2. Move **all** `sessions` (Rooms) and `session_members` from `userId_B` to `userId_A`.
     3. Move **all** `devices` from `userId_B` to `userId_A` (and deduplicate any devices with the same name/type so no ghost devices exist).
     4. Delete the now-empty `userId_B` user record.
   - Return `200 OK` to Device B with `{ token: deviceB_CurrentOrNewToken, userId: userId_A, masterKey: mergedMasterKey }`.
   - **Crucial Encryption Simplification:** For `TEXT` and `LINK` items, store the text in `share_items.content` and for binary blobs (`IMAGE`, `FILE`, `PDF`, `AUDIO`), ensure both devices share the unified `masterKey` (and keep `scannerMasterKey` in a 2-key fallback list `[primaryMasterKey, scannerMasterKey]`).
   - **Result:** Whether you send messages on the Phone first and scan the Web QR, OR send messages on the Web first and scan with the Phone, **100% of messages from BOTH devices appear on BOTH screens immediately!**

---

## PART 3: Fix Real-Time Sync (`/ws` WebSocket) & Stop Premature Item Deletion

### 1. Why Real-Time Sync Is Failing
Currently, users have to manually refresh the page or app to see new messages or pairing updates.

### Required Real-Time WebSocket Architecture (`ShareItemWebSocketHandler` + Clients):
1. **Backend WebSocket Registry (`ShareItemWebSocketHandler.java`):**
   - Maintain a thread-safe `ConcurrentHashMap<UUID, Set<WebSocketSession>>` keyed by `userId`.
   - Whenever **any** of the following happens for `userId`:
     - A text/link/file item is created (`POST /api/items`) -> Broadcast `{"event": "created", "item": ShareItemResponse}` to ALL open WebSocket sessions for `userId` (and all members of `sessionId` if in a shared room).
     - An item's TTL is extended (`POST /api/v1/items/{id}/extend`) -> Broadcast `{"event": "extended", "item": ShareItemResponse}`.
     - An item is deleted or expires -> Broadcast `{"event": "deleted", "id": itemId}`.
     - A device pairs or unpairs (`POST /api/auth/device/pair` or `DELETE /api/devices/{id}`) -> Broadcast `{"event": "sync_all"}` so all connected screens immediately re-fetch `GET /api/items` and `GET /api/devices` without needing a manual refresh!
2. **Client WebSocket Auto-Reconnect & Instant UI Render (Android & Web):**
   - **Web (`app.js`):** Connect to `wss://${location.host}/ws?token=${token}`. On receiving `created`, immediately prepend the item card to the DOM without reloading the page. On receiving `sync_all`, immediately call `loadFeed()` and `loadDevices()`. If the socket closes, auto-reconnect every 2,000 ms, and whenever the socket reconnects (`onopen`), automatically call `loadFeed()` once to catch any messages sent while disconnected.
   - **Android (`MainActivity.kt`):** Maintain an active OkHttp `WebSocket` to `/ws?token=${token}` while the app is open. When `created`, `extended`, `deleted`, or `sync_all` arrives, switch to `runOnUiThread` / `Dispatchers.Main` and update the `Feed` list immediately in real time!

### 2. Stop Items from Deleting Themselves Prematurely
- Inspect the default TTL on Android, Web, and Backend (`ShareItemService.java`).
- Ensure the default TTL is **1 Hour (`3600` seconds)** (NOT 10 seconds or 60 seconds, and ensure `relay-max-ttl-seconds` in `application.yml` does NOT clamp standard items down to 10 minutes!). Set `relay-max-ttl-seconds: 86400` (24 hours) so items never vanish unexpectedly while the user is working.

---

## PART 4: Clean, Fixed Mobile & Web Header Layout (No Multi-Line Shifting or Clutter)

### Mobile Header Requirements (`MainActivity` XML / Compose)
The user wants a **clean, fixed, single-line header structure** that never shifts, wraps onto multiple lines, or looks cramped when a Session name is long:

+-------------------------------------------------------------------+
|  [Logo] TEILEN                                        [ Pair ]    |  <-- Row 1: Fixed Title + Pair Button ONLY
|  🔒 End-to-End Encrypted · [ Session: Personal Vault... ▾ ]       |  <-- Row 2: Encrypted Badge + Truncated Session Pill
+-------------------------------------------------------------------+


1. **Row 1 (Top Brand & Pair Bar):**
   - **Left:** Monochrome Teilen Logo icon + `"Teilen"` title (`singleLine="true"`, `textSize="20sp"`, bold).
   - **Right:** The **`[ Pair ]`** button ONLY.
   - **DO NOT** show the number of connected devices (`"2 Devices Connected"`, `"• 6"`, etc.) anywhere on the main screen or inside the `[ Pair ]` button!
2. **Row 2 (Compact Subtitle & Session Selector Bar):**
   - **Left:** Subtle monochrome lock icon + `"Encrypted"` status text (`singleLine="true"`).
   - **Right:** Session selector pill (`[ Personal ▾ ]` + `[ + ]`).
   - **Strict Truncation Rule:** Set `android:singleLine="true"`, `android:ellipsize="end"`, and `android:maxWidth="160dp"` (on Web: `max-width: 180px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis;`) on the Session name pill so even a 100-character session name NEVER wraps to a second line or pushes other elements off screen!

---

## PART 5: Manage & Disconnect Individual Devices Inside the `[ Pair ]` Modal Only

### Requirement
The number of connected devices and the device list must **only** appear when the user taps the **`[ Pair ]`** button (on both Android and Web).

### Inside the `[ Pair ]` Modal / Bottom Sheet:
1. **Top Section — Pair a New Device:**
   - **On Android:** `[ Scan QR Code ]` button + 8-character code display (`XXXX-XXXX`) + input field to enter a code from another device.
   - **On Web:** High-contrast QR code + 8-character code (`XXXX-XXXX`) + input field to enter a code from a phone.
2. **Bottom Section — Connected Devices (`Connected Devices (2)`):**
   - List each currently paired device cleanly:
     ```
     +-------------------------------------------------------------+
     | 📱 Pixel 8 Pro (This device)                                |
     | 💻 Mozilla Firefox (Linux)                   [ Disconnect ] |
     +-------------------------------------------------------------+
     ```
   - Every other device has its own individual **`[ Disconnect ]`** button (`DELETE /api/devices/{id}`) so the user can disconnect one specific device while leaving the others connected.
   - Also include a **`[ Disconnect All Other Devices ]`** button if more than 1 other device is connected.
   - When a device is disconnected (`DELETE /api/devices/{id}`), its token is invalidated immediately on the backend, and the backend sends a WebSocket close/kick signal to that specific device so it resets to an unpaired state.

---

## PART 6: Restore & Fix the Feed Card Action Bar (Always-Visible Copy Button!)

### Problem
On the mobile app, the **Copy** button disappeared from the Feed cards!

### Required Card Header Layout (Android & Web)
Every single card in the `[ Feed ]` MUST have a clean, non-wrapping top header bar where the primary buttons are **always visible**:

+-------------------------------------------------------------------+
| [TEXT]  ⏳ 58m                              [ Copy ]  [ +1h ] [ ✕ ]|
+-------------------------------------------------------------------+
| Selectable message text or link here...                           |
+-------------------------------------------------------------------+


1. **For `TEXT` and `LINK` Cards:**
   - **Always** display a visible, high-contrast **`[ Copy ]`** button right in the card header!
   - Tapping `[ Copy ]` copies the full text/URL to `ClipboardManager` (Android) / `navigator.clipboard.writeText` (Web), triggers haptic feedback, and temporarily changes the button text to **`✓ Copied`** for 1.5 seconds.
   - Also keep `android:textIsSelectable="true"` on the message `TextView` so the user can manually highlight substrings.
2. **For `IMAGE` Cards:**
   - Display **`[ Copy ]`** (copies image to clipboard via `FileProvider` URI on Android / `ClipboardItem` on Web) AND **`[ Save ]`** (downloads to device `Downloads` folder).
3. **For `FILE`, `PDF`, and `AUDIO` Cards:**
   - Display **`[ Save ]`** (downloads to `Downloads` folder).
4. **Compact Secondary Controls:**
   - Next to `[ Copy ]` / `[ Save ]`, show compact `[ +1h ]` (or timer edit) and `[ ✕ ]` (Delete item) buttons (or group `+1h` / `Share` / `Delete` in a clean `⋮` menu if screen width is narrow, ensuring **`[ Copy ]` / `[ Save ]` is NEVER hidden inside a menu**—it must always be a 1-tap button on the card face!).

---

## Execution & Verification Checklist
1. **Persistence Check:** Open the Web App, send a message, and press Refresh (`F5`) 5 times in a row. Verify the message stays on screen, the session stays logged in, and the Connected Devices count inside `[ Pair ]` remains `1` (never increasing to 2, 3, 4, 5, 6 on refresh!).
2. **Bidirectional Merge Check:**
   - Send `"Message from Phone"` on Android (unpaired).
   - Send `"Message from Web"` on Web (unpaired).
   - Tap `[ Pair ]` on Android and scan the Web QR code.
   - Verify **both** `"Message from Phone"` and `"Message from Web"` immediately appear on **both** the Phone and the Web App without refreshing!
3. **Real-Time WebSocket Check:** With Phone and Web side-by-side, send a message from Phone -> verify it pops up on Web in `< 200ms` without refreshing. Send a message from Web -> verify it pops up on Phone in `< 200ms` without refreshing.
4. **UI & Card Check:** Verify the Copy button is visibly rendered on the face of every Text, Link, and Image card on Android and Web, and long session names truncate cleanly with `...` without shifting the header onto multiple lines.
