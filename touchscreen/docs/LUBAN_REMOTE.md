# Luban Remote Integration (`:remote`)

Upstream audit reference: `Snapmaker/Luban@db573f5dff3c6db2361e198d120fb3481088196b` (`ProtocolDetector.ts`, `SacpTcpChannel.ts`, `SacpChannel.ts`, `SacpClient.ts`). Stock Android anchors: `S30RemoteService`, `RemoteClient`, `RemoteFileController`, `DiscoverServer`, `TCPServer`, `ScreenProxy`.

## Discovery, TCP Framing & Authorization

- **Lifecycle:** UDP `20054` (`discover` → `name@IPv4|model:Snapmaker Artisan|SACP:1`) and TCP `8888` (`WIRE_MAX_FRAME_SIZE = 65542` vs `1024` UART limit) start automatically after stock handover completes (preventing `EADDRINUSE` races). UART is borrowed **only after** `01:05` authentication.
- **Single-slot admission (`RemoteAuthorization`):** One candidate holds the slot from `accept()` through joined endpoint cleanup; competing sockets (and Luban's `ProtocolDetector` probe-and-close sockets) are closed immediately without reserving an auth slot.
- **Deliberate stock-bug fixes:**
  1. Malformed `01:05` hello immediately returns result `6` without entering approval.
  2. Empty tokens always require approval and are never saved in `FileRemoteTrustStore` (stores SHA-256 token fingerprints only, starts empty).
  3. `RemoteSettingsStore` starts with stock defaults (enabled, remember clients, Safe Mode) in a synced 3-byte atomic record; trust/settings I/O failures deny and close rather than admitting.
  4. `b0:0a` calls actual Resume and preserves error replies (fixing stock `S30RemoteService.resumePrint` calling `pause()` and dropping error responses).
- **Safe Mode:** Captured at authentication as a local-control lockout dialog (non-dismissible by Back/outside tap; emergency recovery still takes precedence). Disabling access closes active/pending clients without breaking the `01:05 -> 201` refusal listener.

## Wire Commands & `RemoteControllerBridge`

| Command | Peer | Meaning & Handling |
|---|---|---|
| `01:05` / `01:01` / `01:06` | Screen `2` | Hello (`0` ok, `200` denied, `201` disabled, `6` bad), heartbeat, disconnect. |
| `b0:00` / `b0:01` / `b0:02` | Screen `2` | G-code upload (`10` concurrent chunk pulls in flight, `RemoteFileReceiver` verifies exact length + MD5 + SHA-256, `JobImporter` atomic `.import` stage into library). |
| `b0:08` / `b0:0a` / `b0:0b` | Screen `2` | Start, screen Resume and acknowledgement. FDM uses the existing direct path. CNC and laser require local review of the prepared machine for each Start and Resume. Disconnect to change positioning. |
| `b0:03–07`, `09`, `90/91` | Screen `2` | Camera geometry, capture and photo transfer, 10 W thickness measurement and camera position. Motion and calibration writes require local approval. |
| `ac:04` / `ac:05` / `ac:06` | Ctrl `1` | For machining, allow Pause and Stop and require screen Resume. FDM controller-addressed Pause / Resume / Stop are intercepted through `PrintOwner`/journal while preserving peer `0` identity, native ACKs, and completions. |
| `ac:1a` | Screen `2` | Selected print-file metadata (`SacpClient.filePeerId` defaults to Screen; stock lacks this case). |

- **`RemotePrintFiles`:** Matches `(filename, MD5)` via `readUnverifiedIdentity()`, rejects conflicting SHA-256 duplicates, and calls full `JobArtifact.open()` before starting.
- **`RemoteControllerBridge`:** Channel capacities scale from OS `SO_RCVBUF`/`SO_SNDBUF` ÷ 1024 B (min 1). Full queues close TCP rather than blocking the UART reader (keeping local faults/E-Stop responsive). Teardown closes TCP, joins workers, and sends screen `01:07 [0]` to clear peer-`0` subscriptions. Inbound retries use a bounded sequence-wrap-aware ledger coalescing replies and cleanup races.

## Snapmaker Orca on HTTP 8080

Use the OctoPrint host type with `<printer-ip>:8080` and an empty API key. After handover, the service runs a Ktor CIO listener alongside Luban. The stock `OrcaRequestHandler` routes are separate from the deprecated Luban endpoints.

- `GET /` shows the machine name, model and touchscreen version. `GET /api/version` returns the stock OctoPrint compatibility response.
- `POST /api/files/local` accepts a multipart `file` and `print=true|false` in either order. The server stages one request at a time (Content-Length required, 512 MiB total, ten-minute receive timeout). The local importer validates the FDM job before publication. Start uses the exact published directory and identity, the retained controller and the usual idle, head, emergency and recovery checks.
- **Allow Remote Connection** controls all three routes. While enabled, anyone on the LAN can upload and start a print without a key or approval. Luban verification and Safe Mode apply to Luban sessions only. An authorized Luban session blocks Orca starts. Use on a trusted network only.

## Deprecated Luban HTTP API

`SacpTcpChannel.ts` uses pure SACP TCP 8888 for Artisan FDM; the old HTTP command API (`MainRequestHandler`, `/api/v1/{connect,disconnect,status,print_file,upload,prepare_print,start_print,pause_print,resume_print,stop_print,execute_code,filament_load,filament_unload,override_*,enclosure}`, 5000 ms `SessionManager` expiry) is deprecated and intentionally omitted.
