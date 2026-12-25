# ILDAWave add-on: agent instructions

A Laser Show add-on (unversioned output API; host `146bd13b`) whose driver `:ildawave/ilw` streams to ILDAWaveX16 V2 and V1 boards over ILW, the board's own UDP protocol. The contract is `docs/ilw-contract.md`: ILW as the firmware reads it, the rules the driver sends by, and the tables the tests check. `README.md` is for users.

## Layout

| Path | Purpose |
|---|---|
| `src/ildawave/ilw/wire.clj` | ILW's bytes: CONFIG, CONTROL, the point layouts (S-3), the rate in hundreds (S-2), a run of points as POINTS datagrams (S-4). Pure |
| `src/ildawave/ilw/pacing.clj` | The estimate of the board's queue the host reads as `:buffer-state`, corrected by the monitor's deficit, and the start floor (D.1, D.3, W-5). Pure, its clock an argument |
| `src/ildawave/ilw/driver.clj` | The `:ildawave/ilw` driver map, `check-config`, the session, `:buffer-state` and `:session-info` (S-11), each frame sent once with the start-floor pad (S-5), dark (S-6), own gaps (S-7), `close!` (S-8), `status` |
| `src/ildawave/ilw/board_api.clj` | The board's web API: the preflight in `:open` (D.2), the monitor thread (D.3), its pure step `observe` and the deficit it feeds the pacer |
| `src/ildawave/ilw/json.clj` | A small JSON reader for the web API's replies (no library may be bundled) |
| `src/ildawave/ilw/discovery.clj` | Scan: IDN-Hello's request, the replies named ILDAWave…, each board's ILW port (D.4) |
| `resources/laser-show-addon.edn` | The add-on descriptor |
| `test/ildawave/ilw/fake_board.clj`, `fake_idn_responder.clj` | The board's ILW server and web API on loopback, after its firmware; canned IDN-Hello replies |
| `test/ildawave/ilw/test_support.clj` | What the driver's tests share: the host's ctx, `send!` and `stream!` (the host's pull loop, with its own `pull-step`, `point-budget/fill`, cut and room rule), the board's own Stop, `elapsed-ms` |
| `test/ildawave/ilw/sender_vectors.edn`, `tools/ilw_vectors.py` | The outside oracle's bytes, and the script that makes them from an ILDAWaveX16V2 checkout |
| `test/ildawave/jar_load_test.clj`, `reflection_test.clj` | The jar built and loaded through the host's loader in a fresh JVM; every `src/` namespace loaded with no reflection or boxed-math warning |
| `test/ildawave/perf/scorecard.clj`, `scorecard_test.clj`, `scorecard.edn` | Bytes allocated per call on the per-frame path, in a JVM of its own with escape analysis off, against the baseline (±15%), after the host's scorecard |
| `build.clj` | `jar` and `verify-jar` |

## Rules

- **Only `laser-show.output.api`** from the host, and no other library: Clojure namespaces are global to the app, so bundled libraries clash with other add-ons' (host `docs/OUTPUT_DRIVERS.md` §4.4). The JDK is fine.
- **Frames are opaque.** Read only through `laser-show.output.api`; the range encoder receives only host frames, never driver-generated blanks.
- **Namespaces start with `ildawave.`**, never `laser-show.`.
- **Outside oracle:** `test/ildawave/ilw/sender_vectors.edn` comes from ILDAWaveX16V2's `tools/ilw_sender.py` (`tools/ilw_vectors.py`), and the fake board (`test/ildawave/ilw/fake_board.clj`) follows the firmware's `ilw_protocol.c`. A failing test changes the add-on, never the vectors or the fake's firmware rules. A deliberate change regenerates the vectors from a named ILDAWave commit, in a commit of its own.
- **Only `send-frame!` sends lit points** (host C-11). The monitor thread does HTTP GETs and writes atoms.
- **CONFIG only in `open`, and after an own gap of 400 ms or more** (S-7): each one empties the board's buffer and can write its flash.
- Type-hint interop and primitive math: every `src/` file sets `*warn-on-reflection*` and `*unchecked-math* :warn-on-boxed` after its `ns` form, and the tests fail on either warning. Unchecked math wraps on overflow, so coerce only values with a known range (rates, counts, nanos), not raw web-API numbers.
- A change on the per-frame path quotes the scorecard before and after; a saving lowers `scorecard.edn` (`--write`) in the same commit.
- Comments say why, not what.

## Commands

The `:dev` alias needs the host checkout at `../laser-idn-project`, relative to the checkout. From a worktree under `../laser-show-ildawave-worktrees/`, that is `../laser-show-ildawave-worktrees/laser-idn-project`: link it once with `ln -s ../laser-idn-project ../laser-show-ildawave-worktrees/laser-idn-project` (run from the main checkout).

```sh
clojure -M:dev:test                               # every test (loopback only, no hardware), the jar test too
clojure -M:dev:test -n ildawave.ilw.driver-test   # one namespace
clojure -M:dev:test -n ildawave.reflection-test   # every src/ namespace loads with no reflection or boxed-math warning
clojure -M:dev:scorecard [--write]                # bytes per call on the per-frame path [rewrite scorecard.edn]
clojure -M:kondo --lint src test --fail-level warning   # lint, at the host's pinned clj-kondo
clojure -T:build jar && clojure -T:build verify-jar
python3 tools/ilw_vectors.py ../ILDAWaveX16V2 > test/ildawave/ilw/sender_vectors.edn
```

To see the warnings themselves (every `src/` file sets both flags after its `ns` form):

```sh
clojure -M:dev -e '(doseq [f (file-seq (java.io.File. "src")) :when (.endsWith (str f) ".clj")] (load-file (str f)))' 2>&1 | grep -iE 'reflection warning|boxed math warning'
```

CI (`.github/workflows/build.yml`) runs `clojure -M:dev:test` on ubuntu against the host's `master`, and with `-Srepro` `clojure -T:build jar` and `verify-jar` on Linux, macOS and Windows.

## Skills

In `.agents/skills/` (Claude Code reads them through the `.claude/skills` link), adapted from the host repo's and the Pangolin add-on's:
- `clojure-practice`: diagnosing a bug against the fakes, reloading, code on the per-frame path, a style-drift review, the monitor thread and shutdown.
- `deslop`: clean slop out of a branch's or a commit range's own diff (or survey the tree) before it lands.
- `quality-review`: read-only structural review of a diff.
- `review-plan`: parallel read-only review of the add-on by area or lens, High findings checked, one overview under `docs/reviews/`.
- `architecture-review`: review-plan's architecture lens: deep and shallow modules, the deletion test.
