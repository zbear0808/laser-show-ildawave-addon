# Agent skills and a deslop of the whole tree: as built

**Status:** Done (2026-12-08), branch `agent-skills/deslop` from `main` at `a0ce704`. Pushed to `origin/agent-skills/deslop`; not merged.

The five agent skills the Pangolin add-on has, rewritten for this add-on, then the `deslop` skill's Remove list applied to all of `src/` and `test/`: four bugs fixed with a failing test first, the mechanical hits swept with no behaviour change, the judgement items and owner questions listed below.

## Commits

| Commit | What |
|---|---|
| `c22a5a6` | skills: `clojure-practice`, `deslop`, `quality-review`, `review-plan` (three areas), `architecture-review` (two perspectives) in `.agents/skills/`, `.claude/skills` linked; AGENTS.md gains a layout table, the lint and reflection commands, the worktree's host link and a Skills section (every rule kept as written); `deps.edn` gains `:kondo` (clj-kondo 2026.10.26, the host's pin) |
| `0490f51` | bug: a bad `\u` escape threw a `NumberFormatException` past every caller's catch |
| `e446c82` | bug: Scan and the preflight read `ilw_udp_port` differently; a `rate_limit` of `1e999` failed `:open` |
| `02dc1c4` | bug: a host `java.net.URI` refuses (`my_host`) failed `:open` in the preflight |
| `b7f2a38` | bug: `wire/config-packet` and `wire/layout` failed differently on an unknown format |
| `00e101c` | deslop of `src/`: defaults once, named values, one helper per copy, dead code, stale docstrings |
| `60bbcb6` | deslop of `test/`: `ildawave.ilw.test-support`, kondo's notes |
| `ab7d4ea` | skills: the ILDAWaveX16V2 checkout's path from a worktree |

## Checks at the end

- `clojure -M:dev:test`: 36 tests, 286 assertions, green (at `a0ce704`: 33 tests, 276 assertions).
- `clojure -M:kondo --lint src test --fail-level warning`: no errors, no warnings, no notes (at `a0ce704`: four notes).
- Reflection: `ildawave.reflection-test` green, and the load-file one-liner in AGENTS.md prints no warning.
- `clojure -T:build jar && clojure -T:build verify-jar`: built and verified, 8 files, source-only.
- kondo with the deslop skill's unused-binding config: no unused binding.

## The survey

Each hit by the deslop skill's Remove list. *Fixed* is in the commits above; *left* is listed under Judgement items or Owner questions.

| # | Category | Hits | Fixed | Left |
|---|---|---|---|---|
| 1 | Comments that say what | 1 | 0 | 1 |
| 2 | Docstrings: stale or restating | 4 | 2 | 2 |
| 3 | `or` defaults | 12 | 9 | 3 |
| 4 | Literals for named values | 6 | 4 | 2 |
| 5 | Dead code | 4 | 2 | 2 |
| 6 | Nesting | 5 | 1 | 4 |
| 7 | Copies (and readers that disagree) | 10 | 8 | 2 |
| 8 | Pass-throughs | 2 | 1 | 1 |
| 9 | Overclaims | 4 | 3 | 1 |
| 10 | Tests | 10 | 7 | 3 |
| | **Total** | **58** | **37** | **21** |

The comments the tree has (`driver.clj`'s two in `send-frame!`, `build.clj`'s allowlist, `fake_board_test.clj`'s labels for each bad datagram) say why and stay. The `make-driver` wrappers stay (they call through the var, so a reload takes effect: `clojure-practice` §2), as do the fake board's own command map and decoder (it stands for the board).

### Fixed: bugs (a failing test first, each its own commit)

1. **`json.clj`: a bad `\u` escape** (`"\u00zz"`, `"\u 041"`) reached `Integer/parseInt`, whose `NumberFormatException` passed the callers' catches of `IOException` and `ExceptionInfo`: the preflight would fail `:open`, the monitor thread would stop, Scan would throw from the board's future. `parseInt` also took a sign (`"\u+041"` read as `A`). Red: 1 failure, 2 errors in `json-test`.
2. **Two readers of `/api/protocols/config`** (`board_api.clj` preflight, `discovery.clj` `ilw-of`) disagreed on `ilw_udp_port`: `45458.0` gave a card on 45457 that the preflight then refused as "port 45458.0", and `70000` a card no config check takes. Now `board-api/protocols` reads it for both, a whole number 1–65535 or nil. And `number-or-nil` checked for NaN, which the reader never makes, while `1e999`'s Infinity failed `:open` with "Value out of range for long" in `wire/pps100`; numbers now read finite. Red: 3 failures, 1 error in `board-api-test` and `discovery-test`.
3. **A host no URI can hold** (`my_host`): `get-json`'s `URISyntaxException` passed the preflight, so `:open` failed with "Illegal character in hostname", against D.2's no-answer row. Now an `IOException`, so no answer. Red: 1 error.
4. **`wire/config-packet` on an unknown format** threw a `NullPointerException` where `wire/layout` throws "Unknown ILW point format"; one lookup now. Unreachable from the driver (`check-config` refuses first). Red: 1 error.

### Fixed: the mechanical sweep (no behaviour change)

- `or` defaults: `driver/fields`' five `:default`s now read `driver/defaults`; `:web-port` and `:monitor-ms` default there, not at their reads; `(:scan-rate ctx 30000)` and discover's `:or {timeout-ms 3000}` go (the host always passes both); discover's test ports default once; `open` passes `{}` rather than `open-session`'s `(or board {})`; `board-api/monitor-memory` starts `:stuck` and `:misses` at 0, so `observe` has no `(or stuck 0)` or `(:misses m 0)`.
- Named values: `driver/MIN_LEAD_MS`, `MAX_LEAD_MS` (field, check, message); `board-api/WEB_PORT`; `discovery/HOST_NAME_OFFSET` beside `SCAN_RESPONSE_BYTES`.
- Copies: `board-api/or-no-answer` (the monitor's and Scan's try/catch), `send-twice!` (CONFIG, CLEAR), `stream-of` (the cursor, four sites), pacing's `empty-queue`, one counter update in `send-frame!` (was two, with an atom as a local counter).
- Dead code: `get-json`'s unused `timeout-ms` arity; the session's `:requested-rate`, `:lead-ms`, `:format`.
- Docstrings: `open-session`'s named a `rate` argument; `TIMEOUT_MS` claimed two GETs stay under STUCK_MS; `fake/start!` didn't name `:web?`.
- Tests: `ctx`, `stream!`, the board's Stop and `elapsed-ms` in `test/ildawave/ilw/test_support.clj` (were copied across `driver-test`, `board-api-test`, `discovery-test`); a `count` that shadowed `clojure.core/count`; a vector as an assertion message; three redundant `(long x)` in the fake (no firmware rule touched).

## Left: judgement items

| Where | What | Why left |
|---|---|---|
| `wire.clj:138` `send-points!` | Used only by `wire-test` | Moving a fn from `src/` to `test/` is a call on the module's interface |
| `driver.clj:125` `open-session` | Public; only `open` calls it | As above |
| `driver.clj:331` `make-driver` | A seam with one caller, `driver` | Keep if tests or a second driver map will fill it |
| `driver.clj:232` `send-frame!` | Decides and acts across the gap, dark and lit cases; `board-api/observe` shows the pure-step shape | A reshaping of the frame path needs a measurement (`clojure-practice` §3) |
| `wire.clj:102`, `board_api.clj:193`, `discovery.clj:70` | `send-segments!`'s loop, the monitor's thread fn and `collect!` run seven levels deep | Splitting deep nesting was out of this pass's scope |
| `driver.clj:190` `datagram-sender` | A closure per send; could be built once in `open-session` | A frame-path change, unmeasured |
| `board_api.clj:22`, `driver.clj:25` | Two private `logger`s, both `"ildawave.ilw"` | One shared name or one per namespace: a naming decision |
| `discovery.clj:128` | Scan's web checks run on Clojure's `future` pool: unnamed, not daemons (`clojure-practice` §5) | A thread-layout change |
| `board_api.clj:222` | The monitor's stop joins with a bound but doesn't check `.isAlive` or log a thread left behind | Adds a log line: small, but behaviour |
| `wire.clj:63`, `:97` | `point-bytes` and `datagram-buffer` docstrings restate the name | Low value |
| `json.clj:37` | `;; i is just past the opening quote` states a precondition | Arguably a why |
| `wire_test.clj:51` | Asserts the length of its own hex literal | Deleting an assertion is not this pass's call |
| `board_api_test.clj:150`, `driver_test.clj:21`, `fake_board_test.clj:16` | A fixed 400 ms wait for the monitor to end; two `settle`s, 40 and 30 ms | Polling would change the tests' timing |
| `jar_load_test.clj:37`, `:59` | The version `0.1.0` written where the descriptor has it | It is the assertion |
| `pacing.clj` `prefill-blocks` | 30000, 4, 12 bare | The firmware's formula, cited in the docstring |
| `fake_board.clj:203` | `(or hang-ms 0)` | A fake's knob |

## Owner questions

The owner declined all five (2026-12-08): the behaviours stay as they are. Kept here as the record.


1. **`stream_ilw_samples` wraps.** It is a `uint32_t` (ILDAWaveX16V2 `protocol_stream_stats.h:16`), counting every ILW point since boot, so it wraps after 2^32 points: about 39.8 hours of ILW at 30,000 pts/s, 11.9 at 100,000. D.3 reads any decrease as "The board restarted" (`board_api.clj:182`), so a wrap reopens the session, which sends CONFIG again (and may write flash, A.2 step 3). Treat a decrease from near 2^32 as a wrap? It changes D.3.
2. **`TIMEOUT_MS` (300).** A board that doesn't answer fails the first GET in about 300 ms, but two slow answers can take a connect and a read timeout each: up to 1.2 s in `:open`, past the host's `STUCK_MS` (1,000), where S-10 and the old docstring said the GETs stay under it. Accept it, lower the timeout, or give both GETs one deadline?
3. **`MIN_FPS` (20).** Its docstring and D.1 say below 20 fps the app's sends come further apart than the board's 100 ms timeout, but that happens below 10 fps. At 20 fps (50 ms between sends) the gap nears the default 60 ms lead, which looks like the real limit. Which is the reason, and should the warning follow the lead (1000 / lead-ms)?
4. **The fake's default rate limit.** `fake_board.clj:189` reports `rate_limit` 30,000 (the firmware's default limit, A.2 step 4), but `fake_board.clj:90` clamps the UDP rate only when started with `:rate-limit`, so a fake without it plays 100,000 pts/s where a default board would play 30,000. Make the fake clamp at 30,000 by default (the 100 k tests would then pass `:rate-limit`)? A change to the fake's firmware rules, so yours to make.
5. **The fake's start rule isn't independent.** `fake_board.clj:94` computes its start threshold with the add-on's own `pacing/prefill-blocks` and `pacing/BLOCK`, so W-5's tests check pacing against itself. Give the fake its own copy of `prefill_packets_for_pps` (`ilw.c:217-233`)?
