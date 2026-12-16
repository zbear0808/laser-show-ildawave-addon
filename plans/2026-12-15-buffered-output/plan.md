# ILW buffered output: report the board's queue, take host-sized frames

**Status:** Proposed (2026-12-15)   **Last verified against:** bf4f22f
**Depends on:** buffered-output/P1, buffered-output/P2, buffered-output/P3 (host repo `laser-idn-project`, `plans/2026-12-15-buffered-output/`)   **Supersedes:** none   **Related findings:** brief-plans.md "ILW" (host repo, same folder)

Tier 2: the driver map (output API 1) and the driver lifecycle change. The host plan owns the contract's final shape; where it lands differently from the sketch in `brief-plans.md`, this plan follows the host and is edited in place.

## Start here
Nothing built. Read `docs/ilw-contract.md` (A.4, B S-5/S-6/S-7, D.1, D.3, E), then the host plan's P1 contract. Next is **I0** (contract doc + pins), which can start as soon as the host's P1 contract doc is committed; I1–I3 need host P2/P3 on the host `master` the `:dev` alias reads (AGENTS.md § Commands).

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
| `pacing/start-floor` (`pacing.clj:30-34`) | Reported to the host as the smallest useful target fill (`:min-queued-points`, if host P1 names it) |
| `board-api/observe` (`board_api.clj:166-191`) | Extended to also emit the deficit `sent − accepted` for the pacer; the pure step stays the test seam |
| `board-api/start-monitor!` (`board_api.clj:193-222`) | Same thread, same HTTP rules (S-10); its interval becomes a session value (§4) |
| `next-segments` (`driver.clj:206-224`) | Kept for the push path (a host without pull) and for blank streaming; pull mode sends the host's frame once |
| `wire/send-segments!` (`wire.clj:102`) | Unchanged: points still flow across datagrams (S-4) |
| `wire/pps100` (`wire.clj:88`) | Unchanged; its result feeds the session info's `:scan-rate` |
| fake board (`fake_board.clj`) | Extended (§4), never its firmware rules (AGENTS.md § Rules) |

## 4. Changes per namespace
- `ildawave.ilw.pacing` (existing):
  - NEW `corrected! [pacer deficit now-ns]`: subtracts the points the board never accepted since the last correction (`deficit` ≥ 0) from the estimate, and marks it measured. A deficit is UDP loss or a full-ring drop (A.3); the board can't hold more than it accepted.
  - NEW `buffer-state [pacer now-ns]` → the host's map (§7). Pure read of the atom after `drained`; never blocks (C-9 style).
  - `make` loses `:lead-ms`: the host's target fill sets how much goes out; the pacer only counts. `lead-points` goes; `start-floor` stays.
- `ildawave.ilw.board-api` (existing): `observe` returns, besides `[board memory]`, `:deficit` in memory = `(sent − prev-sent) − (accepted − prev)` when both moved, clamped ≥ 0; `start-monitor!` calls `pacing/corrected!` with it on the monitor thread (an atom write, S-9 holds: no UDP). Poll interval while lit: owner question **Q3**.
- `ildawave.ilw.driver` (existing):
  - `:lead-ms` field, `MIN_LEAD_MS`, `MAX_LEAD_MS`, its check and `defaults` entry go (`driver.clj:53-67`, `:75-76`, `:91-93`): the host owns `:lead-ms` per projector (brief).
  - `open` returns the session with NEW session info `{:scan-rate <pps100 × 100> :max-points-per-frame nil :points-multiple nil}` under the key host P1 names; the host renders for that rate (fixes the 25,000-limit case in D.2 without a warning-only path).
  - `make-driver` capabilities: `:scan-rate :max` becomes 200,000 (**Q1**); adds `:buffer-state (fn [session now-ns] (pacing/buffer-state (:pacer session) now-ns))`.
  - `send-frame!` gains the host's ctx/frame meta `{:tick :rendered-at-ns :present-at-ns :point-budget}` (host P3). In pull mode it sends the frame's points exactly once, no repeat, no `:next` wait; the host sized it to the gap. Swap-at-blank: if a frame arrives while the previous one's points are still being cut into datagrams in the same call (never across calls in pull mode), nothing to do; across calls, the newer frame starts at once because the host only sends when the queue needs it.
  - Push path (host without pull for this driver, or the host's fallback) keeps S-5 but swaps at the first **dark point at or after the cursor** instead of the frame's end (swap-at-blank), so the newest frame waits at most until the next blank, not a whole frame.
  - Idle: `[]` and host stalls keep S-6/S-7. The 100 ms board timeout (A.4) is what forces the driver to keep the board fed in the dark; see **Q2**.
  - `status` `:info` adds `:queued-pts` and `:measured?`; `:lead-ms` there becomes the host's value read from ctx.
- `ildawave.ilw.fake-board` (test, existing): NEW `:drop-every` option (drop every nth POINTS datagram before the ring, as UDP loss) and NEW `queued` reader (`snapshot`'s `:queued`, `fake_board.clj:254`) used to compare the driver's `:buffer-state` with the fake's truth; NEW `:clock-ppm` option that scales the fake's drain (`drain`, `fake_board.clj:46-56`) to model crystal drift. Firmware rules untouched.
- `docs/ilw-contract.md` (existing): Part B S-5 rewritten (pull: once; push: swap-at-blank); NEW S-11 `:buffer-state`; D.1 table without lead-ms; D.3 adds the deficit column; E's drift paragraph points at the correction.

## 5. State placement
All runtime atoms in the session (the add-on has no app state, no undo).

| Key / path | Lives in | Written by | Undo/dirty? |
|---|---|---|---|
| `(:pacer session)` `:state` `{:fill :at-ns :measured-at-ns}` (`:measured-at-ns` NEW) | runtime atom | streaming thread (`sent!`, `forget!`), monitor thread (`corrected!`) | no |
| `(:board session)` `:accepted-pts` (exists, `board_api.clj:153`) | runtime atom | monitor thread | no |
| monitor memory `:deficit` (NEW, local atom `board_api.clj:200`) | runtime atom | monitor thread | no |
| session info `:scan-rate` (NEW, return of `:open`) | host's engine | `open` | no |
| projector `:lead-ms` | host config (host plan) | host | host plan decides |

Two threads write the pacer atom: each write is one `swap!` of a pure fn, so the order between `sent!` and `corrected!` doesn't lose either.

## 6. Events and effects
No app events or effects: the add-on has none. The driver calls are the host's: `:open`, `:send-frame!`, `:buffer-state` (NEW, host P1), `:status`, `:close!`, dispatched from the host's `backend/streaming_engine.clj` (lines per the host plan's P2). The monitor is a daemon thread (`board_api.clj:193`), not an effect.

## 7. Data examples and invariants
`:buffer-state` at 30,000 pts/s:

| Situation | Returns |
|---|---|
| just opened, nothing sent | `{:queued-points 0 :capacity-points 16384 :scan-rate 30000 :measured? false :min-queued-points 1280}` |
| 1,800 sent 20 ms ago, no poll yet | `{:queued-points 1200 … :measured? false}` |
| poll: sent 60,000, accepted 59,920 since last poll | estimate − 80; `:measured? true` until the next `forget!` |
| deficit larger than the estimate | `:queued-points 0`, never negative |
| after `[]` (CLEAR) | `0`, `:measured? false` |

`:capacity-points` is the ring, 16,384 (A.3, `ilw.c:50`). Pull sizing (host does it, shown for checking): target 30 ms → 900 points; queue 400 → budget 500 → one frame of 500 points → 7 datagrams of 80 (last 20).

Swap-at-blank (push path), current frame 1,000 points, cursor 300, dark points at 0, 450, 800:

| Newer frame waiting? | Next 400 points |
|---|---|
| no | 300…700 of current |
| yes | 300…450 of current, then 0…250 of newer |

Invariants (tests): **B-1** `:queued-points` ∈ [0, capacity]. **B-2** `:buffer-state` takes no lock and does no I/O. **B-3** pull mode never repeats a lit point the host didn't send. **B-4** push mode cuts a frame only before a dark point. **B-5** W-1…W-6 still hold, W-5 now as: the host's target fill is raised to `:min-queued-points` (or the driver pads to it). **B-6** with `:drop-every 10` on the fake, the driver's estimate stays within one poll's deficit of the fake's `:queued`.

## 8. Tests (named test vars + fixtures)
I0 pins first, on today's code: `ildawave.ilw.driver-test/frames-reach-the-board-in-order-test` and `stream-keeps-the-lead-test` (existing, `driver_test.clj:50`, `:89`) recorded as the push-path goldens; `wire-test` vectors untouched (outside oracle).

NEW, fixture `fake_board` on loopback (`test_support.clj`):
- `ildawave.ilw.pacing-test/buffer-state-table-test` (§7 table, pure, clock as argument)
- `ildawave.ilw.pacing-test/correction-never-negative-test`
- `ildawave.ilw.board-api-test/monitor-deficit-table-test` (extends `monitor-table-test`, `board_api_test.clj:85`)
- `ildawave.ilw.driver-test/pull-sends-each-frame-once-test` (B-3)
- `ildawave.ilw.driver-test/push-swaps-at-blank-test` (B-4, §7 table)
- `ildawave.ilw.driver-test/estimate-tracks-lossy-board-test` (B-6, `:drop-every 10`)
- `ildawave.ilw.driver-test/estimate-tracks-drifting-board-test` (`:clock-ppm 50`, 10 s, error bounded by one poll)
- `ildawave.ilw.driver-test/open-reports-true-rate-test` (limit 25,000 → session info `:scan-rate 25000`)
- `ildawave.ilw.fake-board-test/fake-follows-the-firmware-test` (existing, `fake_board_test.clj:25`) stays green with the new options off.
- `ildawave.jar-load-test` against host master with P1–P3.

## 9. Out of scope / alternatives considered
- Resending a frame during a host stall: the host plan's question; until answered, S-6/S-7 unchanged.
- Reading `/api/rp/status` buffer fill: stale while ILW streams (A.4), so not used.
- Pacing by the 100 ms timeout alone (no estimate): rejected, the board gives no back-pressure.
- Replace or refactor (rule 12): **refactor in place**. The driver's seam is the host's driver map, and its goldens are the existing driver tests; the pacer and monitor are extended, not rewritten.

## 10. Lanes and merge order
One lane: the pacer, monitor and driver share the session's atoms (AGENTS.md host § Parallel Agents: shared state shape → one agent).

| Phase | Branch | Owns | Focused tests | After |
|---|---|---|---|---|
| I0 contract + pins | `buffered-output/i0` | `docs/ilw-contract.md`, goldens | driver-test, wire-test | host P1 doc |
| I1 `:buffer-state` + correction | `buffered-output/i1` | pacing, board_api, fake_board | pacing-test, board-api-test | host P1 |
| I2 pull mode + session info + 200 kpps | `buffered-output/i2` | driver | driver-test | host P2 |
| I3 frame meta, swap-at-blank, lead removed | `buffered-output/i3` | driver, contract doc | driver-test, jar-load-test | host P3 |

## Questions for the owner
- **Q1** Rate ceiling. The firmware takes up to 200,000 pts/s but the add-on offers 100,000. ★(a) offer 200,000; the board's saved limit still clamps it, and the host renders at what the board says — costs only a test row. (b) keep 100,000 until seen on a board — no risk, no gain. Blocks I2.
- **Q2** Dark idle. The board blanks after 100 ms without points, so the driver must keep sending dark points while the show is dark. ★(a) keep the host's target fill (e.g. 20–30 ms) for blanks too; the host wakes the driver often enough — lowest latency on the next lit frame. (b) keep a 100 ms blank lead while dark — fewer wakes, but the first lit frame waits up to 100 ms unless CLEAR is sent first (it is today, S-6). Blocks I3.
- **Q3** Correction rate. The measured correction comes from the board's web page, polled every 2 s today. ★(a) poll every 500 ms while lit, 2 s while dark — the board's ESP32 serves a small JSON 2×/s, still one request in flight. (b) keep 2 s — drift grows up to 2 s × error before correction. (c) 250 ms — tighter, more load on the board's Wi-Fi. Blocks I1.

Reply all ★, or name the ids you'd change.
