---
name: clojure-practice
description: Clojure-on-the-JVM habits for this add-on. Load it when diagnosing a bug (broken, throwing, flaky or slow, and one read of the code doesn't show why), reloading changed code into a REPL or into the host app, writing or reviewing code on the per-frame path (send-frame!, the stream cursor, pacing, wire's encoder and datagram split), running a style-drift review of a diff or the tree, or writing code that starts or stops threads (the board monitor, discovery's web checks).
---

# Clojure practice in this add-on

Adapted from the host repo's `clojure-practice` skill (itself from jlt-commons/jolt-skills). The host's own copy covers its app; this one covers the `:ildawave/ilw` driver. The host contract is host `docs/OUTPUT_DRIVERS.md` (C-1…C-11); how ILW meets it is `docs/ilw-contract.md` Part B (S-1…S-10, W-1…W-6).

## 1. Diagnose a bug

1. **A loop before a theory.** Before reading code for a cause, get one command that goes red on this exact symptom in seconds, unattended: a focused test namespace (`clojure -M:dev:test -n <ns>`), a REPL call with the real bytes, or a run against the fakes in `test/ildawave/ilw/`: `fake_board.clj` (the board's ILW server on 127.0.0.1, and with `:web?` its web API; `@(:state board)` has every datagram's effect, `:log`, `:samples` decoded as the firmware decodes them, `:ignored`, `:dropped-full`, `:underruns`; `(:web board)` is an atom of web knobs: `:ilw-enabled?` `:ilw-port` `:rate-limit` `:ilda-running?` `:test-running?` `:hang-ms` `:down?` `:omit-rate-limit?`), `fake_idn_responder.clj` (IDN-Hello scan replies). Open the driver against them as `driver-test` does. Assert the symptom, not "didn't throw".
2. **Make it deterministic.** `pacing` takes its clock (`now-ns`) as an argument, and `board-api/observe` is pure: drive them with numbers, not time. The fake board drains its queue and runs its 100 ms and 500 ms timeouts in real time, so a test against it waits (`settle`, `fake/snapshot`); keep those waits short and the thresholds wide. For a flaky one, loop the trigger until it fails at a known rate. If only a board can show it, say so, list what you tried, and add the step to `README.md`'s Hardware checklist.
3. **Minimise.** Cut inputs, steps and config one at a time, re-running after each, until every part is load-bearing. For a wire bug, cut down to the fewest points and the one datagram that differs.
4. **Hypothesise.** Write 3–5 ranked hypotheses before testing any, each with its prediction: "if X is the cause, changing Y removes it". One with no prediction is a guess: sharpen it or drop it.
5. **Probe one variable at a time.** Inspect in the REPL first (an inline `def` of the value in question). Log only where the REPL can't reach, through `laser-show.output.api/log`, each line tagged `[DEBUG-<4 hex>]`; `grep -rn "DEBUG-" src test` finds nothing before you commit. For a slowdown, measure (section 3), don't log.
6. **Fix.** The minimal repro becomes a failing test first: watch it fail, fix, watch it pass, then re-run the original loop. A wire bug the sender vectors don't catch, or a fake that disagrees with `ilw_protocol.c`, is a finding about the oracle: report it, don't edit `sender_vectors.edn` or the fake's firmware rules (AGENTS.md Outside oracle). The commit message names the hypothesis that held.

## 2. Reload

- `(require 'the.ns :reload)` re-runs each `def`; there is no `defonce` in `src/`.
- `driver/driver` is a map whose `:open`, `:send-frame!`, `:close!`, `:status`, `:describe` and `:discover` are wrappers that call the var (`(fn [session frame] (send-frame! session frame))`), and the host isn't direct-linked, so reloading `ildawave.ilw.driver` (or `board-api`, `wire`, `pacing`) changes what the next call runs, even in a host that registered the driver already. Its `:fields` and `:capabilities` are values: re-register the new `driver` with `laser-show.output.driver/register!` (unregister the old id first) to change them.
- A session already open keeps what `open-session` built: its `:layout`, `:config-bytes`, `:pacer`, `:buf`, and its monitor thread, which keeps polling with the code it started with. Reopen the projector.
- `^:const` defs (`wire/MAGIC`, `OWN_GAP_MS`, `pacing/BLOCK`, `board-api/TIMEOUT_MS`) are inlined into their callers: reload the callers too.
- A deleted or renamed def stays interned until the JVM ends, so a caller of it still passes in the REPL. Confirm a change with a focused test in a fresh `clojure -M:dev:test -n <ns>`, and once with `clojure -M:dev:test -n ildawave.jar-load-test`, which builds the jar and loads it through the host's `load-all!` in a fresh JVM.

## 3. Code on the frame path

The per-frame path: `driver/send-frame!` and what it calls, `send-run!`, `pacing/run` and `pacing/sent!`, `wire/send-segments!` (the split into POINTS datagrams) and `api/encode-points!`, and the socket sends. The host calls it once per tick per projector, from its streaming thread, holding the session's lock.

- Walk points with `api/encode-points!` over a range, or an indexed `loop`, not `every?`, `doseq`, `for`, `map` or `some` per point: each makes a seq. Per send, a few small vectors (frame ranges and dark runs) are fine; per point, nothing. The fake board's decoder and the JSON reader run off this path and may stay seq-shaped.
- Treat host frames as opaque. Use `api/point-count` and the indexed accessors (`api/x`, `api/y`) for the padding position; use `api/encode-points!` on host frame ranges. Encode generated dark records separately.
- A Clojure fn takes primitives only with at most four arguments hinted `^double` or `^long`; with more, or an unhinted one, every call boxes. A `^long` or `^double` fn that ends in `cond … :else v` boxes v; use nested `if`s.
- Hoist the layout, the CONFIG bytes, the datagram buffer and the packet out of the call: `open-session` builds them once and keeps them in the session.
- Count before you claim: a speed or garbage claim quotes a before/after measurement naming the machine and its load (`clojure -M:dev:scorecard` for bytes per call, `clj-async-profiler` or JFR's allocation profile), or says *unverified*.
- Nothing on this path blocks without a bound: UDP sends don't wait for a peer, `close!` takes the lock with `tryLock` and `CLOSE_LOCK_MS`, and no HTTP request ever runs on the streaming thread but the two preflight GETs in `:open` (S-10).
- Only `send-frame!` sends lit points (host C-11, W-3); a CONFIG goes out only in `open-session` and after an own gap of `OWN_GAP_MS` (S-7).

## 4. Style drift review

Mechanical checks only. Run it alone on a diff or the tree, or as a lens for the `review-plan` skill.

- **Alias drift:** a namespace required under two or more aliases:

  ```sh
  grep -rhoE '\[[a-z][a-z0-9._-]+ :as [a-z0-9.-]+' src test | sort -u | awk '{print $1}' | uniq -c | awk '$1 > 1' | sort -rn
  ```

  Propose one alias each: the last segment, or the last two joined when that is ambiguous.
- **Printing:** `println` or `prn` in `src/`; the add-on logs through `api/log` under `"ildawave.ilw"` or `"ildawave.ilw.discovery"`.
- **Host reach:** any `laser-show.` namespace in `src/` but `laser-show.output.api`, or any library (AGENTS.md Rules). Tests may require the host's `output.driver` and `output.addons` (`jar_load_test.clj` does, in its child JVM).
- **Reflection and boxed math:** `clojure -M:dev:test -n ildawave.reflection-test` is green, and the one-liner in AGENTS.md Commands prints nothing.
- A rule the codebase departs from consistently is one finding, a decision (change the code or the rule), not one per site.
- Report each as `file:line — rule — note`. Fix only when asked: the mechanical fixes in one commit, each structural one in its own.

## 5. Threads, interrupts and shutdown

The add-on owns one thread per session, the board monitor (`board-api/start-monitor!`, named `ildawave-ilw-monitor-<host>`), which sleeps `MONITOR_MS`, does an HTTP GET of `/api/rp/status` and writes the session's `:board` atom; it never sends UDP (S-9). `discovery/discover` checks each board's web API on a `future`. The streaming thread is the host's.

- Name each thread for its board, make it a daemon, and start it last in `open`, after everything that can throw: `open` closes the session if `start-monitor!` fails.
- `close!` is idempotent (`compare-and-set!` on `:closed?`), stops the monitor first, then sends the STOPs inside a bounded `tryLock`, and closes the socket whatever happened (S-8).
- The monitor stops on its `running` flag and an interrupt. `HttpURLConnection` doesn't answer an interrupt, so a request in flight ends at its `TIMEOUT_MS`; the stop joins with a bound and every write after a GET checks `running` first, so a late answer never lands in a closed session.
- On `InterruptedException`, finish your own release work, then restore the flag with `(.interrupt (Thread/currentThread))`, so the caller sees it. Only a thread's own top-level loop (the monitor's) may end on it without restoring it.
- Join a thread with a timeout, then check `.isAlive` and log what was left behind; a join alone says nothing about whether the thread stopped.
- A monitor finding reaches the streaming thread as data in `:board` (`:error`, `:warning`, `:reopen-reason`), and the next `send-frame!` throws `{:reopen? true}` for a reason that needs a reopen: never up the monitor thread, where no one sees it.
