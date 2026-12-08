---
name: quality-review
description: Read-only structural review of a diff - files it pushes past 1,000 lines, checks, parsers and readers copied between the driver, the web API and Scan, `or` defaults, functions that both decide and act, board-API logic leaking into the send path, host reach past the output API, overclaimed hardware status, pass-throughs - with the add-on's do-not-flag rules. Use before landing a piece of work, when the user asks for a code quality or structure review, or as a reviewer's structure checklist.
---

# Code quality review of a diff

Adapted from the host repo's `quality-review` (itself from cursor/plugins `thermo-nuclear-code-quality-review`). A correctness review asks whether the code is right. This one asks whether the diff leaves each file it touches easier or harder to change next time. Run it across the whole diff: copies span the driver, the web API and Scan.

The bar: would someone who knows this add-on want this shape on main? A structure finding is **should-fix**. It is never a blocker by itself unless it hides a bug, such as copies that disagree. A copy that predates the diff is should-fix if the diff touched its lines, and a follow-up otherwise. Say which checks don't fit the kind of diff (a docs-only change has none of them, a pure move has no decide-and-act tangles) and skip them.

## The diff

```sh
base=$(git merge-base origin/main HEAD)   # or the range the user names
git diff --stat ${base}..HEAD -- src test
git diff --name-only ${base}..HEAD -- src | while read -r f; do
  if [ -f "$f" ]; then a=$(wc -l < "$f"); else a=0; fi
  b=$(git show "${base}:$f" 2>/dev/null | wc -l)
  if [ "$b" -le 1000 ] && [ "$a" -gt 1000 ]; then echo "$f: $b -> $a lines"; fi
done
```

## Checks

1. **A file the diff takes past 1,000 lines**, or `driver.clj` (the largest, near 350) growing by a second concern: a new message type, a second transport, a feature the board's web API adds. Name the seam it could split on: a sub-domain with its own callers, as `board_api.clj` and `wire.clj` stand apart from the driver. Say whether the split needs a require cycle broken.
2. **One check, refusal, parser or reader written at two or more sites:** a read of a web API key in `board_api.clj` and again in `discovery.clj`, a config bound in both `driver/fields` and `check-config`, a point format looked up in two fns that fail differently on an unknown one, a queue calculation outside `pacing.clj`. It belongs in one helper, in the namespace that owns the data. Say whether the copies disagree; if they do, it's a bug. When the diff adds a reader for a field, grep every other read of it (`git grep -n '<key>' -- src`) and list the ones that bypass it.
3. **`or` defaults:** an `:or` or `(or x default)` where the caller always has the value (the host's ctx and discover opts, AGENTS.md), or where the setting already has a default in `driver/defaults`. Ask whether two sites default it differently.
4. **One function that both decides and acts** across many cases: `send-frame!`'s gap, dark and lit cases each send, reset the stream and update the counters. The monitor shows the shape to follow: `observe` decides (pure, its table is `monitor-table-test`) and `start-monitor!` applies. A new case added to a tangle is the time to split it.
5. **Web-API or Scan logic in the send path:** `send-frame!` reading anything of the board's but the `:board` atom's `:reopen-reason`, an HTTP call reachable from the streaming thread outside `open` (S-10), the monitor sending UDP (S-9). Could the board API hand the driver a value instead?
6. **Pass-throughs and one-implementation seams:** a wrapper fn or namespace that fails the deletion test, or a protocol or multimethod with one implementation and no second one planned. `make-driver`'s var-calling wrappers earn their place (`clojure-practice` §2); `make-driver` itself has one caller, `driver`.
7. **Host reach:** `src/` requiring any `laser-show.` namespace but `laser-show.output.api`, a library dependency, or a namespace outside `ildawave.` (AGENTS.md Rules); and a test reaching past a module's interface (a `defn-` through `#'`).
8. **Evidence:** "verified", "confirmed", "on a board" or "on hardware" where only the fake ran (the add-on has not run on a board: `README.md` Hardware status), and a behaviour change whose doc (`README.md`'s Settings and status tables, `docs/ilw-contract.md` Parts B and D) the diff didn't update.
9. **Slop the diff adds:** the deslop skill's Remove list. Here you report it; deslop fixes it. Alias drift and printing are the `clojure-practice` skill's §4.

## Don't flag

The deslop skill's **Keep** list: type hints, `ByteBuffer`s and index loops, bounded waits, `close!`'s order, the catches that turn silence into data, the sends in pairs, firmware citations, the fake board's decoding written apart from `wire.clj`. Its start rule reads the add-on's `pacing/prefill-blocks` and `pacing/BLOCK`, so W-5's tests check pacing against itself: that may be flagged, as an owner question. Also leave alone:
- the byte-level layout of `wire.clj` and the IDN-Hello offsets in `discovery.clj`, which follow the firmware, not Clojure taste;
- `json.clj` existing at all: an add-on may not bundle a JSON library (AGENTS.md Rules);
- the S-rules and the D tables of `docs/ilw-contract.md`: a finding against one is an owner question.

## Report

Each finding: file:line at the commit you read, which check it is, what's wrong, why the next change gets harder, the fix, the severity, and *Read* or *Ran*. End with the files over 1,000 lines the diff created or grew, and the copies grouped by what they copy.
