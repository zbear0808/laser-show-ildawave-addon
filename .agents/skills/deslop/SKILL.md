---
name: deslop
description: Clean agent slop out of a branch's or a commit range's own diff before it is reviewed or landed - comments that say what, TODOs, `or` defaults, literals for named values, unused bindings, needless nesting, copied checks and readers, overclaimed hardware status - without changing behaviour, and without touching what this add-on requires (type hints, bounded waits, catches that go dark, the oracle vectors, the fake board's firmware rules). Use when a piece of work finishes, before it lands on main, or when the user says deslop or clean up the diff.
---

# Deslop a diff

Adapted from the host repo's `deslop` (itself from cursor/plugins `deslop`). The diff should read as if someone who knows this code wrote it. Several things that look like slop elsewhere are required here: read **Keep** before you remove anything.

## Scope

- Only what the work added. On a branch: `git diff $(git merge-base origin/main HEAD)..HEAD -- src test`. Work committed straight to main: the range the user names, or the commits since `origin/main`. Older code in the same file is a review finding, not part of this pass, unless the user asks for a survey of the whole tree: then apply the Remove list to all of `src/` and `test/` and note each hit (file:line, what, the fix, mechanical or judgement) before you edit anything.
- Behaviour stays the same. A real bug you find gets its own commit with a failing test first (the red run in the commit body), or goes in your reply.
- Never `test/ildawave/ilw/sender_vectors.edn`, and never the fake board's firmware rules (`test/ildawave/ilw/fake_board.clj`: the datagram checks, CONFIG's and CONTROL's effects, the ring, prefill, the 100 ms and 500 ms timeouts): AGENTS.md Outside oracle. Never a blank, a timeout (`TIMEOUT_MS`, `CLOSE_LOCK_MS`, `LISTEN_MS`), a pacing limit (`OWN_GAP_MS`, `BOARD_BLANK_MS`, `MIN_FPS`, the lead bounds) or an S-rule of `docs/ilw-contract.md` Part B: report what you'd change there as an owner question.

## Remove

1. **Comments that say what** the next line does, that narrate the change ("now uses…", "fixed…"), or that are a TODO or a fix for now. AGENTS.md: comments say why. A why that belongs to the whole design goes in `docs/ilw-contract.md`, not on the line.
2. **Docstrings** that restate the name and arguments, or that name an argument the fn no longer takes. Keep units (pts/s, hundreds, ms, ns), ranges, byte order, the firmware fact behind a value (`ilw_protocol.c`, `web_server.c`, an S- or W-rule), the thread a fn runs on, what it blocks on and for how long, and invariants.
3. **`or` defaults:** `(or x 80)` in a `let`, `(:web-port config 80)`, or `:or {timeout-ms 3000}` in an argument map, where every caller passes the value or the default is already in `driver/defaults`. The host always gives `:open` a ctx with `:scan-rate`, `:fps` and `:cancelled?`, and `:discover` its `:timeout-ms`. Make the argument required, or give the default once: a setting in `driver/defaults` (merged in `check-config`), a fake's knob where the fake makes its state. A field's `:default` in `driver/fields` reads `defaults`, never a second literal.
4. **Literals for named values:** `45457` where `wire/DEFAULT_PORT` exists, `0x49` or a type byte where `wire.clj` names it, `256` where `pacing/BLOCK` exists, an offset of the IDN-Hello reply written bare beside `SCAN_RESPONSE_BYTES`, a bound written in both `fields` and `check-config`. A repeated magic number deserves a `def`. The fake board and `fake_idn_responder.clj` keep their own literals: they stand for the board, not the add-on.
5. **Dead code:** unused bindings, arguments, requires, private fns and session keys nothing reads:
   `clojure -M:kondo --lint <files> --config '{:linters {:unused-binding {:level :warning :exclude-destructured-keys-in-fn-args true :exclude-destructured-as true}}}'`
   For a session key, `grep -rn ':the-key' src test`.
6. **Nesting:** `(if a (if b …))` that `cond`, `when-let`, `some->` or `cond->` flattens. A form six or more levels deep gets a named helper. An atom used as a local counter (`(let [extra (atom 0)] … (swap! extra + 2))`) becomes a value.
7. **Copies:** the same check, refusal, parser or reader pasted into two or more places: a read of `/api/protocols/config` in `board_api.clj` and `discovery.clj`, a try/catch that turns no answer into nil, a stream-cursor map built in three branches, a test helper (`ctx`, `open!`, `stream!`, `settle`) in two test namespaces. It becomes one helper in the namespace that owns the data: `wire.clj` for ILW's bytes, `pacing.clj` for the queue estimate, `board_api.clj` for the web API's replies, `test/ildawave/ilw/test_support.clj` for tests. If the copies disagree, that's a bug (see Scope).
8. **Pass-throughs:** a fn that only calls one other fn with the same arguments, or a namespace that only re-exports one. Not `make-driver`'s `(fn [session frame] (send-frame! session frame))` wrappers: they call through the var, so a reloaded namespace takes effect in a host that already registered the driver (`clojure-practice` §2).
9. **Overclaims:** "verified", "confirmed", "on a board", "on hardware", "matches the firmware" in a docstring, comment, doc or commit message where only the fake was run. The add-on has **not yet run on a board** (`README.md`, Hardware status): say "against the fake board", "read from `ilw_protocol.c`" or *unverified*, and put the hardware step in `README.md`'s Hardware checklist. A claim of faster code or less garbage quotes a measurement or says *unverified*.
10. **Tests:** `(is true)`, assertions that restate the setup, a fixed `Thread/sleep` longer than the fake needs (the fake drains in real time, so `settle` and `fake/snapshot` are the waits), and private helpers copied from another test namespace. Never delete or loosen a test's assertion here: that changes what it checks.

## Keep

These look like slop, but this add-on requires them:
- Type hints, `(long x)`, `^long`/`^double` returns, `ByteBuffer`s and index loops (AGENTS.md Type-hint interop; `ildawave.reflection-test` fails on any reflection or boxed-math warning in `src/`).
- Bounded waits: `TIMEOUT_MS` on every HTTP connect and read, `CLOSE_LOCK_MS` on `close!`'s `tryLock`, the monitor's bounded `join`, `.get` with a timeout on discovery's futures, `setSoTimeout` on every receive.
- `close!`'s order and its nested `try`/`finally`s: the STOPs go out, the socket closes and the lock is released whatever failed; with a send stuck, the socket closes first and the STOPs go from a short-lived socket (S-8).
- Catches that turn a board's silence into data: `preflight`'s `{:answered? false}`, the monitor's nil poll, discovery's nil `ilw-of`. A board whose web page doesn't answer still streams (D.2).
- Sends in pairs: two CONFIGs (S-1, S-7), two CLEARs (S-6), two STOPs (S-8), for UDP loss.
- A comment or docstring citing a fact from outside: a firmware file and function (`ilw_protocol.c safety_check`), a constant (`ILW_BLANK_TIMEOUT_US`), an offset, a JSON key the board writes, a section of `docs/ilw-contract.md`.
- The fake board's own decoding and state, written apart from `wire.clj` on purpose: it checks it. Its start rule is not apart: it reads the add-on's `pacing/prefill-blocks` and `pacing/BLOCK` (`fake_board.clj` `handle-config`, `handle-points`), so a review may flag that; changing it is a fake-rule change, the owner's call.
- `or` as a real fallback chain, where the value may come from more than one source. Name the chain in the docstring of the public fn it serves.

## Then

1. kondo on the files you touched (`clojure -M:kondo --lint src test --fail-level warning`), `clojure -M:dev:test -n ildawave.reflection-test`, and the focused test namespace of each touched source namespace (`driver.clj` → `driver-test`, `board_api.clj` → `board-api-test`, and so on). Touched packaging or the descriptor: `clojure -T:build jar && clojure -T:build verify-jar`, then `clojure -M:dev:test -n ildawave.jar-load-test`.
2. One commit, `deslop: <what>`, with no behaviour change, and a body that says why.
3. Reply with what you changed, by kind, and what you left alone and why.
