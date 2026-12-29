# ILW v1 as the board reads it, and what the add-on sends

**Firmware reference:** ILDAWaveX16V2 `c545ef3` (firmware 0.2.0). **Host contract:** Laser Show `146bd13b` (unversioned output API). The add-on descriptor’s `:version` is its own release number.

Part A is the firmware's behaviour, read from its source: an outside fact, so a test that disagrees with it changes the add-on, never this part (the fake board, `test/ildawave/ilw/fake_board.clj`, follows it). Part B is what the add-on promises to send. Part C is the pin. Part D has the preflight, monitor and pacing tables the tests check.

`ILW/` is a checkout of [ILDAWaveX16V2](https://github.com/zbear0808/ILDAWaveX16V2) at `c545ef3`; its main file is `ILW/firmware/ESP32S3/main/ilw_protocol.c` (`ilw.c` below). ILW is the board's own protocol, not a standard: `ILW/docs/research/protocols.md:15-35` is its only prose description, and the firmware is the authority where the two differ.

This document began as the host repo's plan, `plans/2026-12-06-ildawave-addon/01-ilw-contract.md@c9c7ffb8` (`git show c9c7ffb8:plans/2026-12-06-ildawave-addon/01-ilw-contract.md` there).

## A. What the firmware does (outside facts)

### A.1 Transport

- UDP, one socket bound to port **45457** on any address (`ILW/firmware/ESP32S3/main/ilw_protocol.h:5`, `ilw.c:547-579`). No discovery, no handshake, **no reply of any kind**, no sequence numbers, no timestamps.
- The receive buffer is 4096 bytes (`ilw.c:49`, `:581`): a longer datagram is cut, fails its length check and is dropped.
- A datagram shorter than 2 bytes, or whose byte 0 isn't the magic `0x49`, is ignored (`ilw.c:594`). Byte 1 is the type: 1 CONFIG, 2 POINTS, 3 CONTROL; any other is ignored (`ilw.c:598-611`).
- ILW can be turned off in the board's web page (Protocols card); the setting is read at boot (`ILW/firmware/ESP32S3/main/main.c:79-84`, `protocol_settings.c:75`). The same port is LaserCube's command port (`protocols.md:31-33`); the magic keeps their packets out.

### A.2 CONFIG (type 1): exactly 7 bytes (`ilw.c:381-434`)

| Offset | Size | Field |
|---|---|---|
| 0 | 1 | magic `0x49` |
| 1 | 1 | type `0x01` |
| 2 | 1 | version, must be `0x01` |
| 3 | 1 | point format (A.5) |
| 4 | 1 | flags: `0x01` OUTPUT_ENABLE, `0x02` CLEAR_BUFFER, `0x04` APPLY_DEFAULTS |
| 5 | 2 | scan rate ÷ 100, **little-endian**, not 0 |

Any other length or version, an unknown format or a rate of 0: ignored. Otherwise, in order:

1. APPLY_DEFAULTS resets the missing-channel defaults (A.5);
2. the format is set, the stream is **configured**, the 100 ms timer restarts, the board's sample ring is emptied and the start threshold (A.4) is set for the rate;
3. `ensure_realtime_rp_buffer` (`ilw.c:241-263`): if the output processor's buffer watermarks differ from ILW's, it sends BUFFER, **which stops output and writes that processor's flash** (`ILW/docs/galvo-safety-review.md:140-143`, finding F11). The watermarks differ after Ether Dream, IDN or a fresh board used it;
4. the rate: pps = value × 100, at most 200,000, then **clamped to the board's saved scanner limit** (`rp_manager.c:1382`; `ILW/README.md`, "Scanner rate limit", default 30,000);
5. CLEAR_BUFFER stops output; no OUTPUT_ENABLE stops it and disables the stream.

### A.3 POINTS (type 2) and CONTROL (type 3)

POINTS (`ilw.c:436-479`): `49 02 n` then n points, 1 ≤ n ≤ 255, the length exactly 3 + n × size. The **whole datagram** is dropped, uncounted, when the stream isn't configured, isn't enabled, or the board's ring has fewer than n free places (16,384 places, `ilw.c:50`).

CONTROL (`ilw.c:481-521`): exactly 3 bytes, `49 03 c`.

| c | Name | Effect |
|---|---|---|
| 0 | STOP | stop output (scanners ramp to centre in 10 ms, blanked), empty the ring, **disable** |
| 1 | OUTPUT_ON | enable, if configured. Nothing else: no reset, no flash, and **not the 500 ms timer** (A.4) |
| 2 | OUTPUT_OFF | as STOP |
| 3 | CLEAR_BUFFER | stop output, empty the ring; **stays enabled** |
| 4 | PARK | as STOP |

The board's own **Stop** (web page, `ILW/firmware/ESP32S3/main/web_server.c:1244-1260`) calls `ilw_protocol_stop`: disabled, configured still. POINTS are then dropped until OUTPUT_ON or a CONFIG.

### A.4 Start, feed and timeouts

- The board forwards points to its output processor in blocks of 256 (`rp_manager.h:19`, `ilw.c:354-379`); a partial block waits for more points.
- Output **starts** once `prefill(pps)` blocks have gone out (`ilw.c:325-352`): `prefill(pps) = clamp(ceil(ceil(pps × 0.030) / 256), 4, 12)` (`ilw.c:217-233`). Until then nothing plays.
- `safety_check` (`ilw.c:523-546`) runs after every receive (each 10 ms at most, `ilw.c:565`): no POINTS for **100 ms** → output stops and the ring empties (dark, stays enabled); for **500 ms** → disabled too.
- **OUTPUT_ON can't undo that timeout.** It doesn't reset the time of the last POINTS, so the check before the next datagram (the POINTS that follow it) finds it still over 500 ms and disables ILW again. After a timeout only a CONFIG, which resets that time (`ilw.c:410`), re-enables ILW. OUTPUT_ON works only within 500 ms of the last POINTS. Found by the fake board's test (`fake-board-test`); not seen on a board.
- While ILW streams, the output processor's status is **not refreshed** (`ilw.c:339` sets realtime streaming; `rp_manager.c:1194-1199` then returns at once), so `/api/rp/status`'s buffer fill, underruns and running rate are stale. Its `stream_ilw_samples`, the count of accepted points, is live (`ilw.c:476`).

### A.5 Point formats and decoding (`ilw.c:118-130`, `:265-323`)

| Format | Id | Bytes | Fields after x, y (all little-endian) |
|---|---|---|---|
| XY | 1 | 4 | none |
| XYRGB16 | 2 | 10 | r g b u16 |
| **XYRGBI16** | 3 | 12 | r g b i u16 |
| FULL16 | 4 | 16 | r g b i u1 u2 u16 |
| XYRGB8 | 5 | 7 | r g b u8 |
| **XYRGBI8** | 6 | 8 | r g b i u8 |
| FULL8 | 7 | 10 | r g b i u1 u2 u8 |

x and y are s16 and kept as they are. A u16 channel becomes `v − 32768`; a u8 one `((v << 8) | v) − 32768`. A channel the format lacks takes its default: r g b **i = 32767 (full)**, u1 u2 = −32768 (`ilw.c:81-83`).

### A.6 The board's web API (HTTP, port 80)

| GET | Keys the add-on reads | Source |
|---|---|---|
| `/api/protocols/config` | `active.ilw_enabled` (what runs now; the top-level `ilw_enabled` is the saved setting, applied at the next boot), `ilw_udp_port` | `web_server.c:1059-1110` |
| `/api/rp/status` | `product` ("ILDAWaveX16 V2" or "… V1"), `esp_fw`, `rp_fw`, `rate_limit`, `ilda_running`, `test_stream_running`, `stream_ilw_samples` | `web_server.c:734-880` |

The JSON is written by `snprintf`, flat except `active`. The board's own page polls status every 2 s (`web_server.c:1968`, `setInterval(update,2000)`). Older firmware may lack `rate_limit` (added in 0.2.0).

## B. What the add-on sends

| Id | Rule |
|---|---|
| **S-1** | CONFIG in `:open`: two identical datagrams, `flags 0x07`. Again only after S-7's gap (A.2 step 3 can write flash, and any CONFIG empties the ring). |
| **S-2** | The rate on the wire is `round(rate / 100)`, where rate is `ctx :scan-rate`, lowered to `floor(rate_limit / 100) × 100` when the web API gave a limit. The session's effective rate is that value × 100, and the pacer and `:duration-us` use it. |
| **S-3** | Host frames are opaque; their point ranges are encoded by `laser-show.output.api/encode-points!` with `{:byte-order :little :fields [[:x :s16] [:y :s16] [:r T] [:g T] [:b T] [:i T]]}`, T `:u16` (XYRGBI16) or `:u8` (XYRGBI8). `:i` is max(r, g, b), and 0 on a dark point (`docs/OUTPUT_DRIVERS.md` E-3). Driver-generated padding repeats one wire record with signed little-endian X/Y and all colour and intensity bytes zero. |
| **S-4** | A POINTS datagram carries at most `:points-per-packet` points (16–120, default 80): at most 3 + 120 × 12 = 1,443 bytes, under a 1,500-byte MTU. Points flow across frame and copy boundaries; only the last datagram of a send may be short. |
| **S-5** | The driver is a buffered one (host `docs/OUTPUT_DRIVERS.md` §1.6a): the app sizes each frame to what the queue is missing, repeating it whole, and the driver sends it **once**, whole, in order. A newer frame starts at once, at its dark first point (host C-1). While the board hasn't started (fewer than the start floor sent since its queue emptied, D.1), the run is padded with dark points at the frame's last point up to the floor (W-5). |
| **S-6** | `[]` after a lit send: CONTROL CLEAR_BUFFER twice, the pacer forgets its estimate, then blank points at (0, 0): the app's budget of them, and at least what pads the run to the start floor; with no budget (the host's push pacing, its recovery and dark tail, host §1.6a), only that pad. Every later `[]`: the same. The next lit frame starts at once. |
| **S-7** | When the driver's own last send is 400 ms or more old (an app stall; the board may have timed out, A.4), the session's CONFIG goes out again, twice, before the points. Never because the board stopped taking points: the board's own Stop holds. A gap of 100 ms or more makes the pacer forget its estimate (the board emptied its queue). OUTPUT_ON is never sent (A.4). |
| **S-8** | `:close!`: CONTROL STOP twice, then the socket closes. If a send is stuck, close the socket first and send the STOPs from a short-lived socket (as `src/laser_show/output/lsps.clj:208-235` does). |
| **S-9** | Only the streaming thread sends UDP. The monitor thread does HTTP GETs and writes the session's atoms (`docs/OUTPUT_DRIVERS.md` §1.10, C-11). |
| **S-11** | `:buffer-state` is the pacer's estimate (D.1) as `{:queued-points :capacity-points 16384 :scan-rate :measured?}`, read from the session's atoms with no lock and no I/O; it throws `{:reopen? true}` once the session is closed or the board restarted (D.3). `:session-info` is `{:scan-rate :max-points-per-frame 16384}`: the rate opened (S-2), and the ring (A.3), the longest frame a stopped board takes whole, so the host cuts a longer frame (host C-12) and, with the queue known, sends none longer than `16384 − queued` (host C-14). Nothing is reserved below the ring: the start-floor pad (W-5) only lengthens a frame shorter than the floor. |
| **S-10** | HTTP: connect and read timeouts 300 ms each; at most one request in flight per session; never on the streaming thread except the two preflight GETs in `:open`. |

### B.1 Byte examples

CONFIG, XYRGBI16, 30,000 pts/s (300 = `0x012C`), enable + clear + defaults:

```
49 01 01 03 07 2C 01
```

CONTROL STOP, OUTPUT_ON, CLEAR_BUFFER: `49 03 00`, `49 03 01`, `49 03 03`.

POINTS, XYRGBI16, the frame `[[0 0 0 0 0] [0.5 -0.5 1 0 0]]` (27 bytes):

```
49 02 02                                  magic, POINTS, 2 points
00 00  00 00  00 00 00 00 00 00 00 00     (0, 0) dark: r g b i 0
00 40  00 C0  FF FF 00 00 00 00 FF FF     x 16384, y -16384, r 65535, g 0, b 0, i 65535
```

The board decodes the second point as `[16384 -16384 32767 -32768 -32768 32767 -32768 -32768]` (A.5).

The same frame in XYRGBI8 (19 bytes): `49 02 02 | 00 00 00 00 00 00 00 00 | 00 40 00 C0 FF 00 00 FF`.

A rate of 30,303 pts/s goes out as 303 (`2F 01`) and runs at 30,300. With a board limit of 25,000 and a projector at 30,000, it goes out as 250 (`FA 00`) and the status says so (D.2).

### B.2 Invariants (tests)

- **W-1.** Every datagram is one of: a 7-byte CONFIG, a 3-byte CONTROL, or `3 + n × size` bytes with 1 ≤ n ≤ `:points-per-packet`.
- **W-2.** In a session, CONFIGs are the first two datagrams, and later ones come only in pairs after an own gap of 400 ms or more.
- **W-3.** A lit point reaches the board only from `:send-frame!` with a non-empty frame; blank points have r g b i = 0.
- **W-4.** The board decodes a frame's points in order, each point once (copies are the app's); a newer frame starts right after.
- **W-5.** A run (the points since the queue emptied) is padded with dark points to `(prefill(rate) + 1) × 256`, so output always starts (A.4); padding comes only before that.
- **W-6.** The last datagrams of a session are two STOPs.

### B.3 `:open-dry`, the warm-up's session (`driver-test/dry-session-*`)

At launch the app may stream made-up, lit frames to `(:open-dry config ctx)` so the JVM has compiled the send path before a show. The session is a real one (same fns, same bytes, same rules above) with one difference: its address is a UDP socket of its own on loopback, which `:close!` closes last. Any `:host`, `:port` or `:web-api?` in the config is ignored: no lookup, no web API, no monitor, no Scan, and nothing logged at INFO. `{}` opens one with the defaults.

- **The socket isn't read.** The kernel drops what its buffer can't hold. Being bound is what matters: a send to a closed port would come back as an ICMP refusal. A draining thread would compete with the JIT for the CPU.
- **One session warms one point format**, the config's `:format` (default `:xyrgbi16`), since the format picks the layout the encoder runs. A rig with boards on both formats needs two sessions, one with `:format :xyrgbi16` and one with `:format :xyrgbi8`.
- **Not warmed:** the web API's preflight and monitor, so `:measured?` stays false.

## C. The pin

Committed before the codec existed:

- `tools/ilw_vectors.py` imports `ILW/tools/ilw_sender.py` from a path given on the command line and writes `test/ildawave/ilw/sender_vectors.edn`: for each of XYRGBI16 and XYRGBI8, the bytes `ILWSender.send_config`, `send_control` (all five commands) and `send_points_packet` produce (`ILW/tools/ilw_sender.py:148-245`) for integer points chosen so the add-on's scaling reaches the same integers (−32767, 0, 16384, 32767; colours 0, 32768 [0.5 rounds up], 65535), captured by replacing the socket with one that records. The file names the ILDAWave commit it came from.
- The rule, in `AGENTS.md`: the vectors and Part A come from outside. A failing test changes the add-on, never the vectors; a deliberate change regenerates them from a named ILDAWave commit in its own commit.
- The sender scales with Python's `round` (half to even) and the add-on with the API's half away from zero (`docs/OUTPUT_DRIVERS.md` §2), so the vectors pin byte layout and packet shape, and the API's own table pins scaling.
- `ilw_sender.py` is GPLv3. Its output bytes are data, and the add-on copies no firmware or tool code.
- ILW has no version byte of the add-on's own to raise. A breaking change in the board's protocol arrives as a new ILW version byte (A.2); the add-on sends version 1 only.

## D. Tables the tests check

### D.1 Pacing (`ildawave.ilw.pacing`, `pacing-test`)

`start-floor = (prefill + 1) × 256` (A.4).

| Rate | prefill | start floor |
|---|---|---|
| 10,000 | 4 | 1,280 (128 ms) |
| 30,000 | 4 | 1,280 (43 ms) |
| 100,000 | 12 | 3,328 |

The estimate drains at the rate by the computer's clock, grows by each point sent, and loses each poll's deficit (D.3). `:buffer-state` (S-11) at 30,000 pts/s (`pacing-test/buffer-state-table-test`):

| Situation | `:queued-points`, `:measured?` |
|---|---|
| just opened, nothing sent | 0, false |
| 1,800 sent 20 ms ago, no poll yet | 1,200, false |
| a poll's deficit of 80 | 1,120, true |
| a deficit larger than the estimate | 0, never negative |
| after `[]` (CLEAR) | 0, false |

At the app's 30 ms lead (900 points): the first lit send is 900 points plus 380 dark (the floor); then a send of about what played since. `:duration-us` is the time of the points sent; `nil` for `[]`.

### D.2 Open, with the web API (`board-api-test/preflight-table-test`)

| Board says | `:open` |
|---|---|
| ILW on, limit 30,000, projector 30,000 | CONFIG at 300; status `:ok` |
| ILW on, limit 25,000, projector 30,000 | CONFIG at 250; `:warning` "Scan rate lowered to 25000, the board's limit" |
| `active.ilw_enabled` false | throws "ILW is off on this board: turn on ILW-UDP in its web page (Protocols) and restart it" |
| `ilw_udp_port` other than the projector's | throws "The board listens for ILW on port 45458" |
| `ilw_udp_port` not a whole number 1–65535 | counts as no port: no refusal for it |
| `ilda_running` true | throws, `{:busy? true :holder "the board's SD player"}` |
| `test_stream_running` true | throws, `{:busy? true :holder "the board's test pattern"}` |
| no answer within 300 ms, an HTTP error, or a host name no URI can hold | CONFIG at the projector's rate; `:warning` "The board's web page didn't answer: its rate limit wasn't checked" |
| no `rate_limit` key (older firmware), or one that isn't a finite number | CONFIG at the projector's rate; `:warning` "This firmware doesn't report its rate limit" |
| `:web-api? false` | CONFIG at the projector's rate; `:ok`; no request, no monitor |

### D.3 The monitor (`board-api-test/monitor-table-test`, `monitor-deficit-table-test`), every 500 ms while lit, 2 s while dark

It compares `stream_ilw_samples` with the points the driver sent since the last poll, the sent count read before the request. When both moved, sent − accepted is the **deficit** the pacer takes off its estimate (UDP loss, a full ring); accepted more than sent (points in flight at the last poll) is a credit against the next deficit, so in-flight points are never counted lost.

| Poll sees | Then |
|---|---|
| accepted went up | status as before; `:info :accepted-pts` |
| accepted didn't move while the driver sent, twice running | `:error` "The board isn't taking points (stopped from its web page?). Stop and start this projector to resume"; cleared once points are taken again |
| accepted went down (the counters restarted) | the next `:send-frame!` throws "The board restarted", `{:reopen? true}`; the host reopens, which sends CONFIG again |
| no answer three times | `:info :web-api "no answer"` |

### D.4 Scan (`discovery-test`)

To every `:broadcast-addresses` entry and the `:broadcast-address`, UDP 7255: `10 00 00 01`. A reply `11 …` whose unit id is `07 01` + a MAC and whose host name starts with "ILDAWave" (any case), then the board's `/api/protocols/config`:

```clojure
[{:device-key "24:6F:28:AA:BB:CC"
  :name "ILDAWaveX16 AABBCC"
  :outputs [{:output-id 0 :name "ILW" :driver-config {:host "192.168.1.50" :port 45457}}]}]
```

Another unit's reply is left out; so is a board whose web API says ILW is off; a board whose web API doesn't answer, or whose `ilw_udp_port` isn't a whole number 1–65535, is listed on port 45457. These are the add-on's rules for what the board's reply means, read by `board-api/protocols` for both Scan and `:open` (D.2). Replies are collected for up to 1 s.

## E. Known limits

- **Clock drift (*unverified*).** The estimate drains by the computer's clock, the board by its own crystal. At 50 ppm between them (typical crystals are ±10–30 ppm each) and 30,000 pts/s the estimate is off by 1.5 points a second: a faster board empties a 900-point lead in about 10 minutes of unbroken lit output, then underruns in bursts; a slower one gains about 180 ms of latency an hour. D.3's correction takes out lost points, not drift: the board reports what it accepted, not what it played. Every dark moment resets it (S-6's CLEAR). The board's status can't show its buffer while ILW streams (A.4).
- **Flash writes (A.2 step 3).** Each session's first CONFIG after IDN or Ether Dream used the board writes its output processor's flash once.
- **UDP loss** is a gap in the stream nobody sees: a cut line, and a jump the galvos follow. Use Ethernet, or 8-bit colour with fewer points a packet on Wi-Fi.
- **Two cards for one board** after Scan: the app's IDN card and this ILW card. Turn on one of them.
