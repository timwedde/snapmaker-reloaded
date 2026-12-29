# Job Execution, G-code Artifacts & Recovery (`0xAC`)

Leading stock reference: `A400Application::initBaseServices()` → `BaseMachine` → `NewPrintController` (NOT legacy `PrintController`). Native reference: `service/client_node.cpp/.h`, `service/job_ctrl.cpp`, `service/emergency_handler.cpp`.

## `JobArtifact` Storage & Batching (`:jobs`)

- **`JobArtifact.import()`** streams input into an app-private directory:
  - Validates UTF-8 strictly (rejecting NUL and malformed UTF-8 even inside comments), converts `CRLF → LF`, handles lone `CR` at EOF (Okio `readUtf8Line()` parity), strips from the first `;` through EOL, ensures physical lines end with `LF`, and enforces `canonicalLineBytes < 511` (`CONTROLLER_BYTE_LIMIT`) and `physicalLineCount <= 0xffffffff`.
  - Writes `original.gcode`, `canonical.gcode`, `lines.idx` (44 B/line: `offset:i64, len:i32, lineSha256:32B` bound to `(line, offset, bytes)`), `identity.bin` (MD5 + SHA-256 + sizes + line count), and `metadata.bin`.
- **`batch(startLine, byteLimit = 511)`** validates directory stamps before/after reading and checks every line's SHA-256. Lines fit **strictly less** than `byteLimit` (`output.size + lineLen < byteLimit`). EOF is an empty batch at `startLine == physicalLineCount` with `endLineInclusive = -1` (encoded on wire as `uint32 0xffffffff`), emitted after the last non-empty data batch.
- **`validateIdentity()` / `open()`** hashes `original.gcode`, `canonical.gcode`, and `lines.idx` completely before authorizing execution (`START`/`RECOVER`). Listing (`readUnverifiedIdentity()`) never authorizes a print.

## Missing file details

`JobMetadataReader` streams commands through `MotionReader` during the header scan. Explicit slicer fields take precedence, even at the end of the file. The MET2 cache stores the results. A cache miss triggers a scan of the original file without changing the job or its journal.

- File details show the highest requested nozzle and bed temperatures and, for laser jobs, peak power from M3/M4 or inline G1 P (%) or S (0–255). Temperature commands with an explicit tool do not switch the active extruder.
- Estimated seconds use programmed distance and feed plus G4 dwell. Acceleration, warmup, homing and moves without a known feed are excluded. A final G28 preserves the estimate. Resuming travel after a mid-job G28 invalidates it because the new position is unknown. The scan starts at zero and tracks G20/G21, G90/G91, G92, extrusion mode and XY arcs with I/J offsets. Unsupported motion modes and radius arcs suppress motion estimates. Rotary B movement suppresses time because degree-based feed semantics are uncertain.
- The ≈ symbol marks inferred time, power and travel. Only declared ranges can satisfy machining admission or supply physical boundary vertices. The preview includes rapid travel and cannot establish clearance.

## Start Review & Bytecode-Recovered `GcodeParser` (`PRINT_START`)

- **Stock FDM start review (`BrowseA400FileDetailFragment`, `BrowseFileDetailViewModel`):** warns (with Continue override) on toolhead ID mismatch, dual-nozzle diameter mismatch (head 13 only), and ordinary `Extruder 0/1 Retraction Distance > 2 mm` (excludes switch retraction). When either retraction header is absent, Reloaded infers that nozzle’s longest ordinary G0/G1 retraction below 8 mm. It tracks absolute and relative extrusion, G92 resets, tool changes and arcs. No FDM XY bounds preflight exists in stock (controller runs `G28` on start). Continue applies Whole/Inner bed mode (`14:03`) and verifies targets before `AC:03`.
- **9-entry case-sensitive `tool_head` mapping** (recovered from `classes4.dex` SHA-256 `f6e6cf432adf1398f22c5af27281774bad9f378db47474c1436bffd286628633` of 2.8.0 APK):

| Exact `tool_head` value | Module ID | Exact `tool_head` value | Module ID |
|---|---:|---|---:|
| `singleExtruderToolheadForSM2` | `0` | `levelTwoCNCToolheadForSM2` | `15` |
| `standardCNCToolheadForSM2` | `1` | `20W Laser Module` | `19` |
| `levelOneLaserToolheadForSM2` | `2` | `40W Laser Module` | `20` |
| `dualExtruderToolheadForSM2` | `13` | `2W Laser Module` | `23` |
| `levelTwoLaserToolheadForSM2` | `14` | | |

- **Header rules:** parsed only between `;Header Start`/`;Header End` or `;START_OF_HEADER`/`;END_OF_HEADER`; `ForOriginal` variants are no-ops; `Version: N` (`N > 0`) stops ID assignment across remaining headers; malformed `Version` clears ID; `dualExtruderToolheadForArtisan` (e.g. Orca/Optik) stays unknown (`-1`).
- **Print Again (`PrintA400CompleteFragment`):** split completion button defaults to Print Again (or Next Job via menu; Complete returns Home). Revalidates artifact identity + fresh idle + `AC:07 == [208]`, resets clock/progress, opens fresh Start Review.

## `0xAC` Wire Protocol & Per-Action Receipts

All integers little-endian; `MD5` is the **32-char hex string**, filename ≤ **127 UTF-8 bytes** without NUL (`common/type.h`). Work type on `AC:03`: `FDM = 0`, `CNC = 1`, `LASER = 2`.

| ID | Direction | Meaning & Semantics |
|---|---|---|
| `00` | App → Ctrl | File info (`get_gcode_info`). |
| `01` | Ctrl → App | Job issue (`[issue:u8]`), ACKed `[0]` with incoming sequence. |
| `02` | Ctrl → App | Pull G-code (`[startLine:u32, byteLimit:u16]`) → `[result (0 or 201 EOF), start:u32, end:u32, bytes:StringProp]`. Controller validates `LF count == end - start + 1`. |
| `03` / `04` / `05` / `06` / `08` | App → Ctrl | Start / Pause / Resume / Stop / Power-loss Recovery. Immediate ACK `0` precedes execution! |
| `14` / `15` / `16` / `17` / `18` | Ctrl → App | Async execution completion for `03/04/05/06/08` (`[result:u8]`), ACKed `[0]`. |
| `07` / `09` | App → Ctrl | `07` recovery info (no workType byte: `[result, md5, fileName]`); `09` clear recovery (ACK-only, no `AC:18`!). |
| `0A–11` | App ↔ Ctrl | `0A/0B/0C` print mode/offset; `0D` work speed; `0E/0F` feedrate %; `10/11` flow %. |
| `A0` | Subscription | Consumed physical line cursor (`[result, consumedLines:u32]`), 2000 ms interval. |

- **`JobActionReceipt` & UART writer guard (`JobSession`):** Actions reserve `beforeSend` guards executed on the shared UART writer thread with the reserved sequence; cancelling while queued preserves the link, while post-dispatch cancel aborts. Immediate rejection (`!= 0`) always fails even if an early completion packet arrived first.
- **Preflight rejections & issue codes (`client_node.h`, `job_ctrl.cpp`, `common/error.h`):**
  - Start `AC:14` retryable preflight codes preserving `READY`: `6, 9, 204, 214, 216–222, 227` (`13` = `UNKNOWN`; `10` = `FAILED`).
  - Resume `AC:16` retryable codes preserving `PAUSED`: `9` (resource), `216/217` (absent/offline head), `218` (ban), `219–221` (extruder/nozzle fault), `222` (latched runout), `227` (enclosure). `206` = status mismatch.
  - Pause `AC:15` rejected `9` keeps `WORKING`; Stop `AC:17` `11` means stop already pending (keep `STOPPING` for terminal issue).
  - **Issues (`AC:01`):** `0` normal `COMPLETED`; `22` `STOP_EXCEPTION` precursor (`STOPPING`, fences old completions); `12/20` `STOPPED`; `4` `PAUSED` on CNC stall vs `STOPPED` on FDM (unless preceded by `22`); `1` pause, `16` door open, `3/17–19` pause on FDM / fail on machining; `8` emergency stop; `21` (`REQ_RESUME` emitted after entering `PRINTING`) promotes `PAUSED/RESUMING → WORKING` without resending Resume.
  - **Marlin runout hold bug (`runout.h:166`, `millis_t.h:26`):** `uint32_t` `millis() - ranout_timer > 0` underflows before deadline and evaluates true immediately; runout fault clearing cannot rely on that 1s hold in source.

## Progress, ETA & In-Print Adjustments

- **FDM progress (`ExecutableLines`):** `AC:A0` counts physical LFs queued into Marlin's command buffer (`consume_a_gcode`, ahead of physical motion and `gcode_file_pass_line_number`). For FDM, `ExecutableLines` indexes executable commands (excluding blanks, `;` comments, and `M73`), capping display at `<100%` until `AC:01` issue `0` (`0.29.3` fix: 996-line disc with 245 commands reaches 97–99% Finishing at line ~358–367 instead of 36%).
- **ETA & subtitles:** **Preparing** during startup temp waits; **M73 R** decreasing minute estimate if present, otherwise slicer total scaled by remaining executable fraction; **Finishing** after trailing `G28`/last executable command. Machining uses stock `(1 - p) * elapsed + (1 - p)^2 * estimated`.
- **`ObservedJobClock`:** monotonic `elapsedRealtime` tracking confirmed `WORKING` intervals only; stored in journal/terminal records and excludes offline gaps on recovery.
- **Adjustments:** Speed `10–500%` (writes both dual channels), flow `10–200%`, nozzle `0–300/275°C`, bed `14:04` mode `0xFF`, fan `percent * 255 / 100` (linked `0/1`; fan `2` auto), live Z `A0:15/16/19` ±0.5 mm (`0.02/0.05/0.1` steps), filament detection `10:04` (`0`=enabled/`1`=disabled, confirmed via `10:A0`, NOT stale `10:01`), enclosure `15:*` & purifier `17:*` (`FDM_WITH_ACCESSORIES` profile).

## Power-Loss Recovery & `AC:09` Decline (`RECOVERY_DECLINE`)

- `AC:07` omits work type; `AC:08` verifies toolhead, MD5, filename, and permissions before resuming via `AC:18`. (Stock `HomePrintIdleModuleFragment` echoes controller MD5 without re-hashing; our `PrintOwner` validates the full local `JobArtifact`.)
- An immediate `AC:08` refusal for filament runout (222) or an open door (227) preserves the checkpoint and allows an explicit retry. Refill and retry both require fresh idle state and a matching controller record. Once the controller accepts the request, it can heat and home before `AC:18`. A later failure or lost reply keeps the replay guard in place.
- `AC:09` (`emergency_handler.cpp:644`, `prepare_flash(true)` at `:222`) has **no `AC:18` completion**, runs up to 10 × 500 ms sector erases with interrupts disabled (can exceed the 2000 ms SACP timeout!), and returns ACK `0` even if erase fails.
- **`JobRunJournal` + `RecoveryIntentStore`:** synced temp-file + atomic rename records action intents before UART writes and terminal outcomes after confirmation. Process restart restores `UNKNOWN` without replaying commands or `AC:08/09`; **Close** never sends `AC:09` or deletes protected recovery files.
