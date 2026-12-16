# ILW buffered output: report the board's queue, take host-sized frames

**Status:** Ready (2026-12-15)   **Last verified against:** bf4f22f
**Depends on:** host 2026-12-15-buffered-output/0 (contract doc), host 2026-12-15-buffered-output/1 (lane `engine`) (host repo `laser-idn-project`)   **Supersedes:** none   **Related findings:** brief-plans.md "ILW" (host repo, same folder)

Tier 2: the driver map (the output API) and the driver lifecycle change. The host plan owns the contract's final shape; where it lands differently from the sketch in `brief-plans.md`, this plan follows the host and is edited in place.

## Start here
Last reconciled with host plan 476df1ea (`plans/2026-12-15-buffered-output/plan.md` §7.1). Nothing built. Read `docs/ilw-contract.md` (A.4, B S-5/S-6/S-7, D.1, D.3, E), then the host plan's §7.1 contract. Next is **I0** (contract doc + pins), which can start once host Phase 0 has committed the contract to `docs/OUTPUT_DRIVERS.md`; I1–I3 need host Phase 1 (lane `engine`) on the host `master` the `:dev` alias reads (AGENTS.md § Commands). The host fills short frames by whole copies (host Q4 ★); if the owner answers host Q4 (b), I2's "send once" must keep `next-segments`' repeat.

## 1. Current behaviour (file:line)
- **Open-loop pacing.** `ildawave.ilw.pacing` keeps `{:fill :at-ns}` in an atom (`src/ildawave/ilw/pacing.clj:42-50`), drains it by the computer's clock (`:52-57`) and tops it up to `lead` (`:64-68`). The lead is `max(rate × lead-ms, start-floor)` (`:36-40`). Nothing from the board ever corrects it; `forget!` (`:76-81`) is the only reset.
- **The lead lives in the add-on.** `:lead-ms` is a projector field, 20–250 ms, default 60 (`src/ildawave/ilw/driver.clj:53-67`, `:75-76`), checked at `:91-93`, passed to the pacer at `:153`.
- **The host pushes one frame a tick** and the driver decides how many points go out: `send-frame!` (`driver.clj:239-282`) calls `send-run!` (`:226-237`), which asks `pacing/wanted` for `k` and pulls `k` points from the stream cursor.
- **Frames swap only at a boundary.** A lit frame is queued as `:next` (`driver.clj:269`); `next-segments` (`:206-224`) repeats the current frame until its cursor reaches `n`, then takes `:next`. A long frame delays the newest one by up to its whole length; a short one is repeated, so the board plays old content.
- **Dark.** `[]` after lit: CLEAR twice, `forget!`, then `blank-frame` (256 dark points, `driver.clj:49-51`) paced to the lead (`:262-268`). An own gap ≥ 100 ms forgets the estimate (`:252-254`); ≥ 400 ms resends CONFIG (`:255-258`, S-7).
- **`accepted-pts` is shown, not used.** The monitor (`src/ildawave/ilw/board_api.clj:193-222`) polls `/api/rp/status` every `MONITOR_MS` = 2000 (`:31-33`) and `observe` (`:166-191`) stores `stream_ilw_samples` as `:accepted-pts` in `(:board session)`; `status` only reports it (`driver.clj:325`). The pacer never sees it.
- **Capabilities are fixed** at `{:scan-rate {:min 1000 :max 100000 :default 30000} :max-points-per-frame nil}` (`driver.clj:347-348`), though the firmware takes 200,000 (`wire.clj:35-36`, contract A.2 step 4). The rate actually opened (after the board's limit, `driver.clj:187`) is known only to the add-on and its status (`:320`).
- **The fake board** models the ring, start threshold, timeouts and `stream_ilw_samples` (`test/ildawave/ilw/fake_board.clj:39-146`, `:182-193`) but has no loss injection and no way to read what it has queued against what the driver thinks.

## 2. Root cause
The host's send loop is IDN-shaped (brief: fixed 60 Hz push, boolean `:ready?`). The add-on therefore owns timing it can't see: it guesses the board's fill open-loop, so it keeps a 60 ms lead to survive its own error (contract E, clock drift *unverified*), and because the host's frame length isn't fitted to what the board needs, it must repeat whole frames and swap only at their ends (S-5) to avoid cutting one mid-line.

## 3. Reuse / extend
| Existing thing (file:line) | How it's reused |
|---|---|
| `pacing/make`, `fill`, `sent!`, `forget!` (`pacing.clj:44-81`) | Stays the estimator; gains a correction step (NEW `corrected!`) and a `:buffer-state` reader |
| `pacing/start-floor` (`pacing.clj:30-34`) | The board's start threshold; the host contract has no key for it, so the driver pads to it (Q4) |
| `board-api/observe` (`board_api.clj:166-191`) | Extended to also emit the deficit `sent − accepted` for the pacer; the pure step stays the test seam |
| `board-api/start-monitor!` (`board_api.clj:193-222`) | Same thread, same HTTP rules (S-10); its interval becomes a session value (§4) |
| `next-segments` (`driver.clj:206-224`) | Kept only for blank streaming; lit frames are sent once as the host sized them |
| `wire/send-segments!` (`wire.clj:102`) | Unchanged: points still flow across datagrams (S-4) |
| `wire/pps100` (`wire.clj:88`) | Unchanged; its result feeds the session info's `:scan-rate` |
| fake board (`fake_board.clj`) | Extended (§4), never its firmware rules (AGENTS.md § Rules) |

## 4. Changes per namespace
- `ildawave.ilw.pacing` (existing):
  - NEW `corrected! [pacer deficit now-ns]`: subtracts the points the board never accepted since the last correction (`deficit` ≥ 0) from the estimate, and marks it measured. A deficit is UDP loss or a full-ring drop (A.3); the board can't hold more than it accepted.
  - NEW `buffer-state [pacer now-ns]` → the host's map `{:queued-points :capacity-points :scan-rate :measured?}` (§7), every value finite. Pure read of the atom after `drained`; never blocks (C-9 style).
  - `make` loses `:lead-ms`: the host's target fill sets how much goes out; the pacer only counts. `lead-points` goes; `start-floor` stays.
- `ildawave.ilw.board-api` (existing): `observe` returns, besides `[board memory]`, `:deficit` in memory = `(sent − prev-sent) − (accepted − prev)` when both moved, clamped ≥ 0; `start-monitor!` calls `pacing/corrected!` with it on the monitor thread (an atom write, S-9 holds: no UDP). Poll interval while lit: owner question **Q3**.
- `ildawave.ilw.driver` (existing):
  - `:lead-ms` field, `MIN_LEAD_MS`, `MAX_LEAD_MS`, its check and `defaults` entry go (`driver.clj:53-67`, `:75-76`, `:91-93`): the host owns `:lead-ms` per projector (brief).
  - `open` keeps the opened rate (`pps100 × 100`) in the session (opaque to the host); NEW driver key `:session-info (fn [session] {:scan-rate <opened rate>})`, which the host calls once after `:open` and renders for (fixes the 25,000-limit case in D.2 without a warning-only path). No `:max-points-per-frame` or `:points-multiple`: absent means no limit.
  - `make-driver` capabilities: `:scan-rate :max` becomes 200,000 (**Q1**); adds `:buffer-state (fn [session now-ns] (pacing/buffer-state (:pacer session) now-ns))` and `:session-info`. No `:ready?` (the host's validator rejects it beside `:buffer-state`). A dead socket makes `:buffer-state` throw `(ex-info … {:reopen? true})`.
  - `send-frame! (fn [session frame ctx])`, ctx `{:tick :rendered-at-ns :present-at-ns :point-budget}`. It sends the frame's points exactly once, no repeat, no `:next` wait; the host sized and filled it to the gap. The newer frame starts at once because the host only sends when the queue needs it, so S-5's swap at a frame's end goes.
  - Start floor: while the board hasn't started a run, a lit send shorter than `start-floor` is padded with dark points up to it (**Q4**).
  - Idle: `[]` and host stalls keep S-6/S-7. The 100 ms board timeout (A.4) is what forces the driver to keep the board fed in the dark; see **Q2**.
  - `status` `:info` adds `:queued-pts` and `:measured?`; its `:lead-ms` goes (the host shows its own).
- `ildawave.ilw.fake-board` (test, existing): NEW `:drop-every` option (drop every nth POINTS datagram before the ring, as UDP loss) and NEW `queued` reader (`snapshot`'s `:queued`, `fake_board.clj:254`) used to compare the driver's `:buffer-state` with the fake's truth; NEW `:clock-ppm` option that scales the fake's drain (`drain`, `fake_board.clj:46-56`) to model crystal drift. Firmware rules untouched.
- `docs/ilw-contract.md` (existing): Part B S-5 rewritten (each frame sent once, as the host sized it); NEW S-11 `:buffer-state`; D.1 table without lead-ms; D.3 adds the deficit column; E's drift paragraph points at the correction.

## 5. State placement
All runtime atoms in the session (the add-on has no app state, no undo).

| Key / path | Lives in | Written by | Undo/dirty? |
|---|---|---|---|
| `(:pacer session)` `:state` `{:fill :at-ns :measured-at-ns}` (`:measured-at-ns` NEW) | runtime atom | streaming thread (`sent!`, `forget!`), monitor thread (`corrected!`) | no |
| `(:board session)` `:accepted-pts` (exists, `board_api.clj:153`) | runtime atom | monitor thread | no |
| monitor memory `:deficit` (NEW, local atom `board_api.clj:200`) | runtime atom | monitor thread | no |
| opened `:scan-rate` (NEW, in the session; read by `:session-info`) | session map, copied into the host engine's `:session-info` atom | `open` | no |
| projector `:lead-ms` | host rig document (host plan §5, default host Q2) | host | yes, host-side |

Two threads write the pacer atom: each write is one `swap!` of a pure fn, so the order between `sent!` and `corrected!` doesn't lose either.

## 6. Events and effects
No app events or effects: the add-on has none. The driver calls are the host's: `:open`, `:send-frame!`, `:session-info` (NEW, once after `:open`), `:buffer-state` (NEW, streaming thread only), `:status`, `:close!`, from the host's `backend/streaming_engine.clj` (`open-session!` and NEW `pull-loop`, host Phase 1). The monitor is a daemon thread (`board_api.clj:193`), not an effect.

## 7. Data examples and invariants
`:buffer-state` at 30,000 pts/s:

| Situation | Returns |
|---|---|
| just opened, nothing sent | `{:queued-points 0 :capacity-points 16384 :scan-rate 30000 :measured? false}` |
| 1,800 sent 20 ms ago, no poll yet | `{:queued-points 1200 … :measured? false}` |
| poll: sent 60,000, accepted 59,920 since last poll | estimate − 80; `:measured? true` until the next `forget!` |
| deficit larger than the estimate | `:queued-points 0`, never negative |
| after `[]` (CLEAR) | `0`, `:measured? false` |

`:capacity-points` is the ring, 16,384 (A.3, `ilw.c:50`). Pull sizing (host does it, shown for checking): target 30 ms → 900 points; queue 400 → budget 500 → one frame of 500 points → 7 datagrams of 80 (last 20).

Start floor (Q4 ★), `start-floor` 1,280 at 30 kpps:

| board running? | frame / budget | on the wire |
|---|---|---|
| no (just opened, or after CLEAR) | 900 lit | 900 lit + 380 dark |
| yes | 500 lit | 500 lit |
| no | `[]` | blank streaming, unchanged (S-6) |

Invariants (tests): **B-1** `:queued-points` ∈ [0, capacity]. **B-2** `:buffer-state` takes no lock and does no I/O. **B-3** the driver never repeats a lit point: each point of a frame reaches the wire once (copies are the host's). **B-4** padding is only dark points, only before the board has started. **B-5** W-1…W-6 still hold, W-5 by the start-floor pad. **B-6** with `:drop-every 10` on the fake, the driver's estimate stays within one poll's deficit of the fake's `:queued`.

## 8. Tests (named test vars + fixtures)
I0 pins first, on today's code: `ildawave.ilw.driver-test/frames-reach-the-board-in-order-test` and `stream-keeps-the-lead-test` (existing, `driver_test.clj:50`, `:89`) recorded as the push-path goldens; `wire-test` vectors untouched (outside oracle).

NEW, fixture `fake_board` on loopback (`test_support.clj`):
- `ildawave.ilw.pacing-test/buffer-state-table-test` (§7 table, pure, clock as argument)
- `ildawave.ilw.pacing-test/correction-never-negative-test`
- `ildawave.ilw.board-api-test/monitor-deficit-table-test` (extends `monitor-table-test`, `board_api_test.clj:85`)
- `ildawave.ilw.driver-test/pull-sends-each-frame-once-test` (B-3)
- `ildawave.ilw.driver-test/pads-to-start-floor-test` (B-4, §7 start-floor table)
- `ildawave.ilw.driver-test/dead-socket-throws-reopen-test`
- `ildawave.ilw.driver-test/driver-map-validates-test` (`laser-show.output.driver/validate` accepts it)
- `ildawave.ilw.driver-test/estimate-tracks-lossy-board-test` (B-6, `:drop-every 10`)
- `ildawave.ilw.driver-test/estimate-tracks-drifting-board-test` (`:clock-ppm 50`, 10 s, error bounded by one poll)
- `ildawave.ilw.driver-test/open-reports-true-rate-test` (limit 25,000 → session info `:scan-rate 25000`)
- `ildawave.ilw.fake-board-test/fake-follows-the-firmware-test` (existing, `fake_board_test.clj:25`) stays green with the new options off.
- `ildawave.jar-load-test` against host master with host Phase 1.

## 9. Out of scope / alternatives considered
- Resending a frame during a host stall: the host plan's question; until answered, S-6/S-7 unchanged.
- Reading `/api/rp/status` buffer fill: stale while ILW streams (A.4), so not used.
- Pacing by the 100 ms timeout alone (no estimate): rejected, the board gives no back-pressure.
- Replace or refactor (rule 12): **refactor in place**. The driver's seam is the host's driver map, and its goldens are the existing driver tests; the pacer and monitor are extended, not rewritten.

## 10. Lanes and merge order
One lane: the pacer, monitor and driver share the session's atoms (AGENTS.md host § Parallel Agents: shared state shape → one agent).

| Phase | Branch | Owns | Focused tests | After |
|---|---|---|---|---|
| I0 contract + pins | `buffered-output/i0` | `docs/ilw-contract.md`, goldens | driver-test, wire-test | host Phase 0 |
| I1 `:buffer-state` + correction | `buffered-output/i1` | pacing, board_api, fake_board | pacing-test, board-api-test | I0, host Phase 1 |
| I2 3-arg send, send once, `:session-info`, `:ready?` gone, 200 kpps | `buffered-output/i2` | driver | driver-test | I1, host Q4 |
| I3 start-floor pad, lead removed, dark idle | `buffered-output/i3` | driver, contract doc | driver-test, jar-load-test | I2, Q2, Q4 |

## Questions for the owner
- **Q1** Rate ceiling. The firmware takes up to 200,000 pts/s but the add-on offers 100,000. ★(a) offer 200,000; the board's saved limit still clamps it, and the host renders at what the board says — costs only a test row. (b) keep 100,000 until seen on a board — no risk, no gain. Blocks I2.
- **Q2** Dark idle. The board blanks after 100 ms without points, so the driver must keep sending dark points while the show is dark. ★(a) keep the host's target fill (e.g. 20–30 ms) for blanks too; the host wakes the driver often enough — lowest latency on the next lit frame. (b) keep a 100 ms blank lead while dark — fewer wakes, but the first lit frame waits up to 100 ms unless CLEAR is sent first (it is today, S-6). Blocks I3.
- **Q3** Correction rate. The measured correction comes from the board's web page, polled every 2 s today. ★(a) poll every 500 ms while lit, 2 s while dark — the board's ESP32 serves a small JSON 2×/s, still one request in flight. (b) keep 2 s — drift grows up to 2 s × error before correction. (c) 250 ms — tighter, more load on the board's Wi-Fi. Blocks I1.

- **Q4** Start floor (W-5). The board won't start playing until it holds `start-floor` points (1,280 at 30 kpps, about 43 ms), more than the host's ★ 30 ms lead (host Q2), and the host contract has no key to ask for more. ★(a) the driver pads its first sends of a run with dark points up to the floor — the first lit frame starts a few ms later, no host change. (b) ask the host plan for a NEW optional `:session-info` key (e.g. a minimum queue) so the host keeps the target above it — needs a host-plan edit before host Phase 1. (c) set the ILW projector's lead to ≥ 45 ms by hand — the owner must remember. Blocks I3.

Reply all ★, or name the ids you'd change.

## Owner answers

2026-12-15: all ★ (the owner). Every Q in this plan takes its ★ option.

## As built (2026-12-15, branch buffered-output/impl, against host master 4a0afb5c)

- **I0.** Pins recorded on today's code before any change: `driver-test`, `pacing-test`, `board-api-test` green (20 tests, 127 assertions). The push-path goldens then changed on purpose in I2 (W-4 now: each point once, the first send padded to the floor). `sender_vectors.edn` and the fake's firmware rules untouched.
- **I1** (33e16f4). `pacing/corrected!`, `buffer-state`, `run`, `CAPACITY` 16,384. `observe` emits `:deficit`; **deviation:** a negative difference is kept as `:credit` against the next deficit, and the sent count is read before the GET, because the plan's per-poll formula counted points in flight at one poll as lost at the next (seen: an estimate 1,200–3,400 points low after 10 s with no loss). Monitor polls every `MONITOR_LIT_MS` 500 while lit (Q3 ★). Fake: `:drop-every`, `:clock-ppm`, `queued`, `:lost`. Red runs: `No such var: pacing/buffer-state`; `monitor-deficit-table-test` 5 failures.
- **I2–I3** (e087cf4, d40d09d). 3-arg `send-frame!` sends each frame once; `:buffer-state` (throws `{:reopen? true}` closed or restarted), `:session-info {:scan-rate}`, max 200,000 (Q1 ★); `:lead-ms` field, `MIN_LEAD_MS`, `MAX_LEAD_MS`, `lead-points`, `wanted`, the stream cursor and `next-segments` gone. Start-floor pad (Q4 ★): lit runs padded with dark copies of the frame's last point, `[]` sends `max(budget, floor − run)` blanks (Q2 ★). Red run: `No such var: driver/buffer-state` (test_support). **Deviation:** `MIN_FPS` and its status warning removed: under pull the host's sends no longer follow fps. `huge-frame-plays-whole-test` now 12,000 points: a frame longer than the ring (16,384) on a stopped board is dropped by the firmware, and the driver no longer paces it.
- Tests: the add-on's 48 tests green against the host ref, kondo 0/0, reflection 0. `estimate-tracks-lossy-board-test` measured error 187–466 against its 600 bound (6 runs).
- **Open (then):** no `:max-points-per-frame`, so a host frame longer than `capacity − queued` could overflow the ring; drift isn't corrected (E). Hardware check of both goes on the README checklist.

### As built, round 2 (2026-12-16, against host master 3e932318)

- **Owner (2026-12-16):** `:session-info` reports `:max-points-per-frame`, what the board takes without the firmware dropping it; the `MIN_FPS` (20 fps) warning's removal above is accepted.
- **Frame limit.** `driver/MAX_FRAME_POINTS` = `pacing/CAPACITY` = 16,384, the ring (contract A.3): a frame to a stopped board must fit it whole. Nothing is reserved below it: the start-floor pad only lengthens a frame shorter than the floor (1,280–3,328), and `[]` sends only blanks. `:session-info` is `{:scan-rate :max-points-per-frame 16384}`; contract S-11, README check 9 updated. `huge-frame-plays-whole-test` is now `ring-sized-frame-plays-whole-test` (16,384 at 100 k, whole) plus `longer-frame-is-cut-to-the-ring-test` (20,000 cut by `api/cut-frame`, no datagram dropped).
- **Host C-14 (since 4a0afb5c).** The driver's `:buffer-state` never returns nil, so push pacing only reaches it as the host's recovery and dark-tail `[]`, with `:point-budget nil`: that threw an NPE in `segments-for` (`(long nil)`). Fixed: no budget sends only the start-floor pad (S-6); `dark-without-a-budget-test`. Red run: `No such var: driver/MAX_FRAME_POINTS`.
- **Harness.** `test_support` `send!`/`stream!` now use the host's own `streaming-engine/pull-step`, `point-budget/fill` (capped at the frame limit), `api/cut-frame`, `sanitize-buffer-state`/`sanitize-session-info`, the room rule (a frame over `capacity − queued` waits for the overflow to drain and is made anew) and nil-state push pacing, as `pull-loop` does. `ring-sized-frames-stream-without-a-drop-test` streams 16,384-point frames; it passes with the room rule turned off too, because the fake (after the firmware) takes ring + output stage once started, so the room rule is the safe side of the board, not something the fake can catch.
- Tests: 51 tests, 334 assertions green against host 3e932318, jar-load-test included; kondo 0/0; reflection-test green.
- **Open:** drift isn't corrected (E); the estimate's error (≤ 600 points, B-6) is under the room the host leaves, unverified on hardware (README checks 7–9).
