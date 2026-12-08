---
name: architecture-review
description: Find deepening opportunities in the add-on - shallow modules, pass-throughs, one concept spread over several namespaces (the session's atoms, the web API's replies), copies between the driver, the board API and Scan, decide-and-act tangles on the send path - using the deletion test and churn-first scoping, as a lens of review-plan that writes findings and owner questions, never code. Use when the user asks about architecture, module structure, coupling, or which refactors would pay off.
---

# Architecture review

Adapted from the host repo's `architecture-review` (itself from mattpocock/skills `improve-codebase-architecture`). It runs as a **lens of the `review-plan` skill**: follow review-plan's Setup, Check the High findings and Overview as written, with `SLUG` set to `architecture-review`, and the changes below. It proposes no code. Its output is findings in review-plan's shape, plus the owner's decisions as questions with options and a recommendation.

The skill always finds candidates. A review whose findings are all Speculative found nothing, and says so.

## Words

Use these in every finding:
- **Module:** a namespace, a cluster of namespaces, or a family of fns with one job.
- **Interface:** everything a caller must know: the public vars and their argument shapes, the session map's keys they read or write (`:state`, `:stream`, `:board`, `:pacer`, `:lock`), the invariants, the thread they run on, what they block on and for how long, and what they throw (`{:reopen? true}`, `{:busy? true :holder …}`).
- **Deep / shallow:** a deep module puts much behaviour behind a small interface. A shallow module has an interface nearly as wide as what it hides.
- **Seam:** where behaviour changes without editing the caller: the host's driver contract, `wire/send-segments!`'s `send!` argument, `make-driver`'s `:open` and `:discover`.
- **Adapter:** what fills a seam: the driver map for the host contract, `datagram-sender` and the tests' recording fn for `send!`.
- **Leverage:** what a caller gets per var it learns.
- **Locality:** whether a change or a bug stays in one file.

## Tests

- **Deletion test:** imagine deleting the module. If its complexity vanishes, it's a pass-through: delete it. If the complexity reappears in N callers, it earns its keep.
- **One adapter is a hypothetical seam; two make it real.** Don't propose a protocol or multimethod with one implementation. A second board protocol is not planned: the board's IDN is the host's.
- **The interface is the test surface:** a test that reaches past it (a `defn-` through `#'`, a session key the module doesn't own, a fn public only for its test) marks the wrong shape.

## Scope first

1. Use the user's area if they give one. Otherwise rank `src/` files by commits in the last two months:

   ```sh
   git log --since="2 months ago" --name-only --format= -- src | sort | uniq -c | sort -rn | head -20
   ```

   Look there first.
2. Each agent measures its files: lines, public vars, requires in and out, and which session keys each namespace reads and writes. A session key written in one namespace and read in another (`:board`, written by the monitor in `board_api.clj`, read by `send-frame!` and `status` in `driver.clj`) is an interface: say whether it is a narrow one.
3. Look for:
   - one concept spread over several namespaces (the web API's replies read in `board_api.clj` and `discovery.clj`; the session's counters in `driver.clj` and the monitor);
   - logic copied between the driver, the board API and Scan that one namespace could own;
   - `send-frame!` deciding and acting at once (the gap, dark and lit cases), against `observe`'s pure-step shape;
   - a fn public only so a test can reach it (`wire/send-points!`, `driver/open-session`);
   - a module that can't be tested through its own interface or a fake.

## Agents

Use two read-only agents, not review-plan's three. Give each one this file, review-plan's agent rules, and its perspective:

| # | Perspective | File | Scope |
|---|---|---|---|
| 01 | The session's layers | `OUT/01-session-layers.md` | `src/**`: wire → pacing → the stream cursor and `send-frame!` → the driver map, and beside them the board API, the JSON reader and Scan |
| 02 | Test surface | `OUT/02-test-surface.md` | `test/**`: what `fake_board.clj`, `fake_idn_responder.clj` and the test helpers let a test reach, where tests reach past an interface, and which tests wait on real time where a pure step could be driven instead |

## Limits here

- The byte layouts follow the firmware (`docs/ilw-contract.md` Part A), not taste: don't propose regrouping fields across datagrams.
- The send path (`send-frame!`, `next-segments`, `wire/send-segments!`, the encoder) needs a measurement for any change of shape (`clojure-practice` §3). A blank, timeout, pacing limit or S-rule moves only with the owner's yes: report it, don't propose the move.
- Tests are kept or moved, never deleted for a new shape, unless the owner agrees. Sender-vector tests and the fake board's firmware rules: never.

## Each finding adds

- A badge:
  - **Strong:** it passes the deletion test, or there's real churn or a real copy that disagrees;
  - **Worth exploring:** it pays only if the area keeps changing;
  - **Speculative.**
- The interface before and after (vars and session keys), the callers with file:line, and the tests that become its surface.
- A **Rejected** list at the end of each file: candidates the deletion test kept, each with its reason, so the next run doesn't suggest them again. The overview carries the list forward, as it carries "Since last review".
