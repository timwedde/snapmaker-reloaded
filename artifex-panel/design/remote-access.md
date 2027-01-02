# Remote access and printer-owned dashboards

**Proposal · 2027-01-02 · No implementation yet**

Pair a phone or laptop once, then use it anywhere to check a print, watch the camera, respond to a problem or receive a completion alert. A single printer opens directly. A second printer adds a fleet overview and a switcher.

The central decision is **each printer ships its own dashboard**. Two printers on different firmware versions, or a community fork with a different interface, can sit side by side in one manager. Only the overview and connection protocol need to agree across machines. Publishing a firmware build should require no cloud deployment.

## What lives where

| Component | Responsibilities |
| --- | --- |
| Artifex Panel | Machine identity, paired devices, permissions, controller checks, dashboard bundle, files, history, telemetry, camera capture and print events |
| Artifex Manager | Small installable HTTPS web app, pairing, local printer list, connection setup, overview, dashboard isolation and notification handling |
| Artifex Cloud | Cloudflare Worker serving the manager, one Durable Object per printer for presence and signaling, short-lived TURN credentials and push delivery |

Remote access is opt-in. The printer initiates an outbound connection. No port forwarding, companion computer, account or native phone app is required. Existing [LAN and slicer access](../README.md#slicer-and-remote-access) stays independent. Losing the internet or disabling remote access must leave local operation and active jobs intact.

```text
 Manager  ───── HTTPS / WSS ───── Worker + Durable Object ───── WSS ───── Panel
    │                              setup and presence                     │
    └══════════════ authenticated WebRTC, direct when possible ════════════┘
                  TURN forwards encrypted packets when required

 Panel ── encrypted event ── Worker ── browser push service ── Manager
```

Cloudflare normally steps out of the data path after setup. It still serves the manager, handles reconnection and delivers notifications. Restrictive networks may require TURN for the entire session, including video. Keep G-code, dashboard bundles, camera footage and job history out of cloud storage.

## Pairing and access

1. The panel creates a persistent identity. Each manager installation creates its own signing identity and keeps the private key local.
2. **Pair device** displays a QR code with a printer identifier, public key and short-lived single-use secret. Put pairing material in the URL fragment and clear it immediately after reading. Offer a phone-assisted flow for laptops.
3. Authenticate the exchange using the scanned material and bind both identities to it. The touchscreen shows the requesting device and grants for monitoring, camera, notifications, control, starting jobs and managing devices. Default to monitoring only.
4. The panel records the approved public key and grants. The manager pins the printer key and stores a local name. Repeat for each printer. Never give a remote dashboard the LAN API key.
5. On each connection, authenticate the WebRTC offer and answer against the pinned identities. Bind both peers, their roles, fresh challenges and certificate fingerprints to the signed exchange. Reject mismatches and replay before accepting data or media. Use established libraries and review the handshake before enabling control.

WebRTC encrypts data channels with DTLS and media with DTLS-SRTP. Authenticating the [signaling exchange](https://www.rfc-editor.org/rfc/rfc8827.html) prevents a relay from substituting its own endpoints. The relay can still observe addresses, timing, traffic volume and presence, or interrupt service. The hosted manager remains trusted code. A compromised deployment could act with the user's permissions.

The panel enforces grants and machine-state checks on every operation. Revocation closes active sessions, stops media and removes push access. A lost browser profile can be paired again at the machine. Later, an authorized device could introduce a new device to selected printers. Each printer must accept the new identity before access takes effect, including after an offline period.

## One manager, different dashboards

The manager owns navigation, pairing and permission prompts. With multiple printers, show one card per machine with name, state, progress, time remaining, attention reason and an optional snapshot. Show last contact for offline machines. Keep connectivity separate from job state. A lost connection cannot establish whether a job failed.

Keep the shared protocol small and versioned. Exchange identity, model, firmware, supported capabilities, dashboard hash and format, status, camera descriptors and event types. Allow missing fields and unknown capabilities. A manager that cannot load a dashboard should explain why and retain any supported overview functions. Machine-specific controls stay inside the dashboard.

Subscribe to detailed telemetry only for an open dashboard. Fetch snapshots for visible cards on demand. Limit simultaneous connections and test the cost of opening an overview with many printers. A later live grid can subscribe to selected cameras.

### Loading the dashboard

Browsers need an HTTPS entry point before they can negotiate WebRTC. A [data channel](https://developer.mozilla.org/en-US/docs/Web/API/WebRTC_API/Using_data_channels) carries bytes but cannot be used as a website URL. Serve the manager from a stable origin and transfer the dashboard as one bundle.

1. Package the [existing embedded assets](../src/remote/dashboard.rs) at build time. Include scripts, styles, fonts and icons. Resolve absolute asset URLs during packaging. The current JS, CSS and font together measured about 121 KiB gzipped, excluding the shell and icon.
2. Request the bundle hash and size over the authenticated connection. Reuse an exact cache hit scoped to that printer. Otherwise receive bounded chunks over a reliable ordered channel with backpressure.
3. Limit compressed and expanded sizes, verify the hash before execution and discard incomplete transfers. On firmware changes, fetch the advertised bundle even after a downgrade.
4. Run the dashboard in an isolated frame. Start by testing a sandboxed frame with scripts enabled and an opaque origin. Give it a dedicated message port scoped to that printer. Keep identities, other printers, push subscriptions and privileged navigation in the manager. Close the port when switching machines.

The hash identifies bytes supplied by the paired machine. It cannot establish that its JavaScript is safe. Treat each dashboard as untrusted, constrain network access and validate every bridge operation. Test this boundary with a deliberately misbehaving dashboard before supporting multiple devices.

### Commands and files

Use the existing [web API client](../web/src/api.ts) as the transport boundary. Account for direct pairing and session requests in [App.svelte](../web/src/App.svelte) too. Keep HTTP and WebSocket for local use. Remote calls pass through the scoped bridge to WebRTC and reuse the panel's [service layer](../src/service.rs).

Use request IDs, explicit results and subscriptions. Send large files in bounded chunks with cancellation and flow control. Keep control traffic responsive during transfers. After disconnect, refresh authoritative state and never automatically replay a start, movement or heater command whose result is unknown. A remote stop cannot replace the physical emergency stop.

This avoids emulating HTTP and WebSocket semantics in a service worker. Hosting versioned bundles on Cloudflare would simplify loading but require publishing every custom build. Reconsider that trade-off if browser isolation proves impractical.

## Cameras from the first prototype

Describe cameras by stable ID, label and available modes. Start with one USB camera and one viewer. Use a WebRTC video track for live viewing and a data channel for snapshots. Negotiate camera access separately from control. Start capture on demand and release it after the last viewer leaves. Never allow a stalled encoder or viewer to block controller communications.

Try hardware H.264 at 720p and 15 fps, then measure CPU, memory, thermals, latency and print responsiveness. Treat this as a target. Earlier Artisan testing found UVC kernel support but the tested webcam never enumerated. Verify USB capture, encoder availability and browser interoperability on the actual ARMv7 panel before committing to a media stack. Measure a second viewer separately since peer-to-peer delivery multiplies uplink use.

At 1 Mbps, one relayed viewer uses roughly 0.45 GB per hour before overhead. Direct sessions use no TURN bandwidth. Meter relay traffic and constrain credential lifetime and issuance. Check [Realtime pricing](https://developers.cloudflare.com/realtime/pricing/) before estimating operating costs.

## Notifications and idle connections

Keep the panel's outbound signaling socket connected using [Durable Object WebSocket hibernation](https://developers.cloudflare.com/durable-objects/best-practices/websockets/). Use protocol pings or auto-responses for keepalives. Reconnect with backoff and jitter. Avoid continuous telemetry when nobody is watching.

The manager registers for Web Push once per installation. Let users choose alerts per printer. Begin with completion, failure and intervention required. Distinguish cancellation and intentional pauses. Deduplicate by printer, job and event ID. Tapping an alert opens the right printer and refreshes current state.

For private alerts, encrypt details on the panel for each subscribed device before forwarding through the Worker. Keep decryption keys in the manager's service worker context or accessible persistent storage. Verify background delivery and decryption with the dashboard closed on installed iOS and Android web apps. [Web Push encryption](https://www.rfc-editor.org/rfc/rfc8291.html) alone would still expose plaintext to a Worker composing the payload.

An offline alert needs separate handling because a disconnected printer cannot send it. Consider an opt-in delayed presence alert after a grace period. A generic connectivity alert discloses less than storing print state in the cloud.

## Validation order

1. **Hardware and network feasibility.** Prove local camera capture and encoding, then stream to a browser alongside a responsive data channel. Test direct and forced TURN connections, Wi-Fi loss and reconnect.
2. **Read-only vertical slice.** Pair a browser, authenticate signaling, fetch and isolate the bundle, show live status and video. Verify cold load, cache reuse, firmware change and revoked access.
3. **Multiple printers and alerts.** Pair two simulators with different dashboards. Switch between them, verify isolation and route real background notifications to the correct printer. Measure idle [Durable Object usage](https://developers.cloudflare.com/durable-objects/platform/pricing/).
4. **Control and transfers.** Review the trust boundary and remote action policy. Test denied actions, interrupted uploads and ambiguous command outcomes in the simulator before controlled hardware checks.

Decisions still open include the ARMv7 WebRTC and capture libraries, the exact pairing protocol, the browser isolation mechanism, which actions require local confirmation, and whether to offer a public relay, self-hosting or both.
