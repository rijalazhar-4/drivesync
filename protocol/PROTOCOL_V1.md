# DriveSync Wire Protocol v1 (`PROTOCOL_V1.md`)

> Single source of truth for **DriveSync Wire Protocol v1** (Phase 1 MVP). Shared by the Windows 11 Rust client (`desktop/`) and Android 14 Kotlin server (`android/`). Cross-language binary fixtures live in [`test-vectors/`](test-vectors/).

---

## 1. Transport & Framing

- **Transport:** TCP + TLS 1.3 mTLS (`needClientAuth = true`), default port **`47832`**.
  - Android acts as the sole TCP server. Windows connects **outbound only** (no inbound Windows Firewall rules).
- **Multiplexing:** Up to **32 concurrent in-flight requests** per TLS connection.
- **Timeouts & Heartbeat:**
  - Heartbeat: Windows sends `PING` (`0x0002`) every **5 seconds**.
  - Disconnect timeout: **15 seconds** without any received frame (or failed `PING`) → close socket & unmount cleanly.
  - VFS RPC timeout: **10 seconds**.
  - `PAIR_REQUEST` RPC timeout: **180 seconds** (waits for user confirmation on Android).

### 1.1 Fixed 16-Byte Header (Big-Endian)

| Offset | Size | Type | Field | Description |
| :--- | :--- | :--- | :--- | :--- |
| `0..2` | 2 B | `[u8; 2]` | `magic` | Constant `0x44 0x53` (`"DS"`) |
| `2` | 1 B | `u8` | `version` | Protocol version (`0x01`) |
| `3` | 1 B | `u8` | `flags` | Bit 0 (`0x01`): `0=Request`, `1=Response`; Bit 1 (`0x02`): `1=ServerPushEvent`; Bits `2..7` **MUST** be `0` |
| `4..6` | 2 B | `u16` BE | `opcode` | Operation code |
| `6..10` | 4 B | `u32` BE | `req_id` | Correlation ID: `0` for `ServerPushEvent`; odd (`1, 3, 5, ...`) for Windows requests; even non-zero (`2, 4, 6, ...`) for Android requests; Response echoes Request's `req_id` |
| `10..12` | 2 B | `u16` BE | `status` | `0` on Request/Push; `0=OK`, `1..10=Error` on Response |
| `12..16` | 4 B | `u32` BE | `payload_len` | Payload byte length, max **`4_194_304`** (4 MiB) |
| `16..16+N` | `N` B | `[u8]` | `payload` | UTF-8 JSON or raw binary payload |

### 1.2 Framing Validation & Error Payloads

- Receivers **MUST** immediately close the connection on:
  - `magic != [0x44, 0x53]`
  - `version != 0x01`
  - `(flags & 0xFC) != 0` (unknown reserved bits set)
  - `payload_len > 4_194_304`
- On error responses (`status != 0`), `payload` is either empty (`0` bytes) or UTF-8 JSON (`{"message":"..."}`, or pairing error `{"reason":"...","attempts_left":N}`). Clients **MUST** accept both.

---

## 2. Status Codes & WinFsp Mapping

| Code | Name | WinFsp / NTSTATUS |
| :--- | :--- | :--- |
| `0` | `OK` | `STATUS_SUCCESS` |
| `1` | `NOT_FOUND` | `STATUS_OBJECT_NAME_NOT_FOUND` |
| `2` | `ALREADY_EXISTS` | `STATUS_OBJECT_NAME_COLLISION` |
| `3` | `ACCESS_DENIED` | `STATUS_ACCESS_DENIED` |
| `4` | `NOT_EMPTY` | `STATUS_DIRECTORY_NOT_EMPTY` |
| `5` | `IS_DIRECTORY` | `STATUS_FILE_IS_A_DIRECTORY` |
| `6` | `NOT_DIRECTORY` | `STATUS_NOT_A_DIRECTORY` |
| `7` | `NO_SPACE` | `STATUS_DISK_FULL` |
| `8` | `READ_ONLY` | `STATUS_MEDIA_WRITE_PROTECTED` |
| `9` | `INVALID_HANDLE` | `STATUS_INVALID_HANDLE` |
| `10` | `IO_ERROR` | `STATUS_IO_DEVICE_ERROR` |

---

## 3. Path & Metadata Conventions

- **Wire Paths:** UTF-8 POSIX paths rooted at `/` (representing `/storage/emulated/0`).
  - Root is `"/"`. Non-root paths have a leading `/` and no trailing `/` (e.g. `"/DCIM/Camera/IMG_001.jpg"`).
  - Paths containing `..`, `\`, or NUL (`\0`) **MUST** be rejected with `ACCESS_DENIED` (`3`).
  - Android canonicalizes every resolved path and verifies it stays within `/storage/emulated/0`.
- **Blocked/Hidden Folders:** `/Android/data` and `/Android/obb` (plus user-configured hidden paths) are filtered out of `READDIR` and return `ACCESS_DENIED` (`3`) on direct access.
- **Timestamps:** Unix epoch milliseconds (`i64`).
- **`FileMeta` JSON object** (used by `STAT`, `READDIR`, `OPEN`, `MKDIR`):
  ```json
  {
    "name": "IMG_001.jpg",
    "size": 1048576,
    "allocation_size": 1048576,
    "is_dir": false,
    "mtime_ms": 1700000000000,
    "ctime_ms": 1700000000000,
    "atime_ms": 1700000000000,
    "readonly": false
  }
  ```
  - `allocation_size`: file size rounded up to a 4096-byte boundary (`((size + 4095) / 4096) * 4096`); `0` or `4096` for directories.

---

## 4. Opcodes

### `0x0001` `HELLO` (JSON)
- **Request (Windows → Android):**
  ```json
  {
    "protocol_version": 1,
    "device_uuid": "uuid-v4",
    "device_name": "My-PC",
    "app_version": "0.1.0",
    "client_readonly": false
  }
  ```
- **Response (Android → Windows):**
  ```json
  {
    "protocol_version": 1,
    "device_uuid": "uuid-v4",
    "device_name": "Pixel 8",
    "app_version": "0.1.0",
    "readonly": false,
    "capabilities": ["vfs_v1"],
    "battery_pct": 85,
    "is_charging": true,
    "storage_total": 128000000000,
    "storage_available": 45000000000
  }
  ```
  Windows mounts read-only if `client_readonly || response.readonly`.

### `0x0002` `PING` (Empty)
- **Request:** empty (`0` bytes).
- **Response:** empty (`0` bytes).

### `0x0003` `PAIR_REQUEST` (JSON — Pairing-Only TLS Mode)
A first PAIR_REQUEST selects pairing-only mode even for a previously trusted PC. A normal connection must start with HELLO from a trusted PC. Pairing is allowed **only** when the Android pairing window (180 seconds) is open on a Pairing-Only TLS connection. Any other opcode on a Pairing-Only connection immediately closes the socket.
- **Request (Windows → Android):**
  ```json
  {
    "device_uuid": "uuid-v4",
    "device_name": "My-PC",
    "pin": "123456"
  }
  ```
- **Server Flow:**
  1. Verify pairing window is open and failed attempts `< 3`.
  2. Constant-time compare `pin`. On mismatch: increment failed attempts; if `>= 3`, reset/close pairing window and reply `status=3` (`ACCESS_DENIED`) with `{"reason":"locked","attempts_left":0}`; otherwise reply `status=3` with `{"reason":"invalid_pin","attempts_left":N}`.
  3. On PIN match: compute SAS 6-digit (§5) and prompt the Android user with **Confirm / Reject** (holding the RPC open up to 180s). Windows computes and displays the same SAS immediately from the TLS peer certificates + `pin`.
  4. On **Confirm**: Android saves `(windows_uuid, windows_name, windows_cert_sha256)` to Trusted Peers, closes the pairing window, and replies `status=0` (`OK`):
     ```json
     {
       "device_uuid": "android-uuid-v4",
       "device_name": "Pixel 8",
       "sas": "042819"
     }
     ```
     Windows verifies `sas` matches its local calculation, saves `(android_uuid, android_name, android_cert_sha256)`, closes the Pairing-Only socket, and reconnects normally as an Authenticated peer.
  5. On **Reject**, expiry, or closed window: reply `status=3` (`ACCESS_DENIED`) with `{"reason":"rejected"|"timeout"|"pairing_closed"}` and close socket.

### `0x0101` `STATFS` (JSON)
- **Request:** empty (`0` bytes).
- **Response:** `{"total_bytes": u64, "available_bytes": u64, "used_bytes": u64}`.

### `0x0102` `STAT` (JSON)
- **Request:** `{"path": "/DCIM/Camera"}`.
- **Response:** `FileMeta`.

### `0x0103` `READDIR` (JSON, Paginated)
- **Request:** `{"path": "/DCIM/Camera", "cursor": 0, "limit": 1000}` (`limit` defaults to `1000`, clamped `1..=2000`).
- **Sorting:** Entries **MUST** be sorted ascending by raw UTF-8 byte order of `name` so pagination and case-collision disambiguation are deterministic.
- **Response:** `{"entries": [FileMeta], "has_more": bool, "next_cursor": u64}`.

### `0x0104` `OPEN` (JSON — Regular Files Only)
- **Request:** `{"path": "/a.bin", "read": true, "write": false, "create": false, "create_new": false, "truncate": false}`.
- **Response:** `{"handle_id": u32, "meta": FileMeta}`.
- Opening an existing directory returns `IS_DIRECTORY` (`5`).

### `0x0105` `CLOSE` (JSON)
- **Request:** `{"handle_id": u32, "abort": false}`. The optional `abort` field defaults to false.
- When HELLO advertises `staged_close_v1`, writes use a private file in the destination directory. STAT in the writing session reflects staged bytes. FLUSH syncs those bytes without publishing them. Successful CLOSE atomically publishes the file. Abort, a failed write, or session teardown before CLOSE discards pending changes. Only one writer per path is allowed.
- **Response:** empty (`0` bytes). **MUST NOT** call `fsync`.

### `0x0106` `READ` (Binary Zero-Copy)
- **Request (16 bytes BE):** `handle_id (u32 BE)` + `offset (u64 BE)` + `length (u32 BE, <= 4_194_304)`.
- **Response:** raw file bytes (`0..=length` bytes; `0` bytes indicates EOF).

### `0x0107` `WRITE` (Binary Zero-Copy)
- **Request (`12 + N` bytes, `12 + N <= 4_194_304`):** `handle_id (u32 BE)` + `offset (u64 BE)` + raw bytes (`N` bytes).
- **Response (4 bytes BE):** `bytes_written (u32 BE)`.

### `0x0108` `TRUNCATE` (JSON)
- **Request:** `{"handle_id": u32?, "path": string?, "new_size": u64}` (at least one of `handle_id` or `path`).
- **Response:** empty (`0` bytes).

### `0x0109` `MKDIR` (JSON)
- **Request:** `{"path": "/Documents/NewFolder"}`.
- **Response:** `FileMeta`.

### `0x010A` `DELETE` (JSON)
- **Request:** `{"path": "/Documents/old.txt", "recursive": false}`.
- **Response:** empty (`0` bytes). Non-empty directory with `recursive: false` returns `NOT_EMPTY` (`4`).

### `0x010B` `RENAME` (JSON)
- **Request:** `{"from": "/a.txt", "to": "/b.txt", "replace_if_exists": true}`.
- **Response:** empty (`0` bytes). Existing destination with `replace_if_exists: false` returns `ALREADY_EXISTS` (`2`).

### `0x010C` `SET_TIMES` (JSON)
- **Request:** `{"path": "/a.txt", "mtime_ms": i64?, "atime_ms": i64?}` (`null` or omitted preserves existing timestamp).
- **Response:** empty (`0` bytes).

### `0x010D` `FLUSH` (JSON)
- **Request:** `{"handle_id": u32}`.
- **Response:** empty (`0` bytes). Executes `FileChannel.force(true)`.

### `0x0301` `EVENT_PUSH` (JSON, `flags=0x02`, `req_id=0`, Android → Windows)
- **Payload:**
  ```json
  {
    "event": "status_update | readonly_changed | server_stopping | permission_revoked",
    "battery_pct": 84,
    "is_charging": false,
    "storage_total": 128000000000,
    "storage_available": 44900000000,
    "readonly": false
  }
  ```
  Fields other than `event` are optional depending on event type.

### Clipboard Sync (`0x0302 CLIPBOARD_SEND`)

Windows uses this opcode after an authenticated `HELLO` whose response lists `clipboard_v1`. Older builds keep the file protocol unchanged. Windows initiates every clipboard request on the existing connection.

| Action | Request bytes | OK response |
| --- | --- | --- |
| Upload (1) | Action `u8`, kind `u8`, total `u32`, offset `u32`, data | Empty |
| Poll (2) | Action `u8`, offset `u32` | Empty when there is no item, otherwise kind `u8`, total `u32`, offset `u32`, data |

Integers are big-endian. Kind 1 is UTF-8 text without NUL (maximum 1,000,000 bytes). Kind 2 is PNG and kind 3 is JPEG (maximum 10,000,000 bytes). Each data chunk is 1 to 262,144 bytes. An upload starts at offset zero and continues in order on the same session. A new upload at zero replaces any incomplete item. Android applies the item only after receiving all bytes and checking the receive setting. A disabled receive direction returns `ACCESS_DENIED`. Android drops an incomplete upload on disconnect and rejects a continuation following more than 10 seconds of inactivity.

Offset zero starts polling the latest available item. Subsequent polls use the number of bytes assembled so far. Android queues an item only for a single eligible Windows session that polled within the preceding three seconds, with both devices opted into that direction. Windows validates each offset, kind, and total before applying the item. No clipboard payloads are stored in the Windows configuration or logged.

---

## 5. SAS 6-Digit Verification Algorithm

Both peers compute the 6-digit Short Authentication String (SAS) independently:

```text
digest = SHA-256(android_cert_der || windows_cert_der || UTF8(pin))
num    = u32_be(digest[0..4])          # UNSIGNED 32-bit big-endian integer
sas    = format("%06u", num % 1_000_000)
```

- `android_cert_der`: raw X.509 DER bytes of Android's leaf certificate.
- `windows_cert_der`: raw X.509 DER bytes of Windows's leaf certificate.
- `pin`: exact 6-byte ASCII UTF-8 PIN string (e.g. `"482910"`).
- **JVM/Kotlin Pitfall:** `Byte` and `Int` are signed on JVM. Always mask into `Long` before modulo:
  `((b0.toLong() and 0xFF) shl 24) or ((b1.toLong() and 0xFF) shl 16) or ((b2.toLong() and 0xFF) shl 8) or (b3.toLong() and 0xFF)`.

---

## 6. Discovery Wire Format

- **mDNS (Primary):** Service type `_drivesync._tcp.local.`, port = active TCP port (default `47832`), TXT records: `id=<device_uuid>`, `name=<device_name>`, `ver=1`.
- **UDP Probe (Fallback 1, Port `47833`):**
  - Windows sends the same probe from an ephemeral port to the limited broadcast address, the broadcast address for each subnet, and any on-link IPv4 gateway or DHCP server. All destinations use port `47833`. The unicast probe can reach the Android hotspot host when it suppresses discovery broadcasts.
    ```json
    {"magic":"DRIVESYNC_PROBE","ver":1}
    ```
  - Android listens on UDP `47833` and replies **unicast** to the sender's IP:port:
    ```json
    {"magic":"DRIVESYNC_HERE","ver":1,"id":"<device_uuid>","name":"<device_name>","port":47832}
    ```
- **Manual IP:Port (Fallback 2):** Direct TCP/TLS connection to user-entered `IP:Port`.

---

## 7. Filename Sanitization (PUA) & Case-Collision Rules

### 7.1 Bidirectional Private Use Area (PUA) Mapping
Windows-illegal characters in each path segment are mapped bidirectionally using Microsoft SFM/WSL PUA code points:

| Android Char | ASCII | Windows PUA | Rule |
| :--- | :--- | :--- | :--- |
| `"` | `0x22` | `U+F022` | Anywhere in segment |
| `*` | `0x2A` | `U+F02A` | Anywhere in segment |
| `:` | `0x3A` | `U+F03A` | Anywhere in segment |
| `<` | `0x3C` | `U+F03C` | Anywhere in segment |
| `>` | `0x3E` | `U+F03E` | Anywhere in segment |
| `?` | `0x3F` | `U+F03F` | Anywhere in segment |
| `\|` | `0x7C` | `U+F07C` | Anywhere in segment |
| `' '` (space) | `0x20` | `U+F028` | Only if last character of segment |
| `.` (dot) | `0x2E` | `U+F029` | Only if last character of segment |

### 7.2 Case-Collision Disambiguation (Per Directory)
1. Sort raw Android entry names ascending by raw UTF-8 byte order (matching `READDIR`).
2. Apply §7.1 PUA encoding to each name → `mapped`.
3. Track `mapped.toLowerCase()` seen in the directory:
   - First occurrence keeps `mapped` verbatim.
   - Collision `N` (`N = 2, 3, ...`) inserts `~ds<N>` before the last `.` if a `.` exists at index `> 0`; otherwise appends `~ds<N>` to the end (e.g. `Foto.jpg` → `Foto~ds2.jpg`, `readme` → `readme~ds2`, `.env` → `.env~ds2`).
