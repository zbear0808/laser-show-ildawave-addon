# `:open-dry` for `:ildawave/ilw`: as built

**Status:** Done (2026-12-28), branch `addon-warm-up/build` from `origin/main` at `18ed588`. Not pushed, not merged. Lane P1b of the host plan `plans/2026-12-28-addon-warm-up/`; its `01-contract.md` is the contract. Loopback only: nothing here ran on a board.

## Commits

| Commit | What |
|---|---|
| `3c58080` | `driver.clj` `open-dry` and the `:open-dry` key; `start-session` split out of `open-session`; `close!` closes `:receiver`; four tests; `docs/ilw-contract.md` B.3 |

## Decisions

- **The address** is a `DatagramSocket` bound to loopback, one per dry session, in the session as `:receiver`. `:host` and `:port` are overwritten with its own, so one that arrives is never read, and `resolve-host` isn't called.
- **Not drained.** A full UDP receive buffer drops the datagram and the send still succeeds; the bound socket is what prevents ICMP refusals. A draining thread would compete with the JIT.
- **`close!` has one new step**, for every session: close `:receiver` if there is one, last, so the STOPs find it open. A real session has none. There is no dry test on the per-frame path, which this branch doesn't touch, so the scorecard wasn't run.
- **Point formats:** a session has one, the config's `:format`. To warm both, the host opens two sessions, `:format :xyrgbi16` and `:format :xyrgbi8`.
- **Not warmed:** the preflight and the monitor (HTTP), so `pacing/corrected!` isn't either.

## Contract § Tests

| # | Test in `driver-test` |
|---|---|
| 1 | `dry-session-answers-as-a-real-one-test`: 245 frames in each format, dry against a real session on the fake board; `:session-info`, each result, `:buffer-state` and `:status` equal. On a stepped clock, with 150 ms and 450 ms gaps, so S-7's CONFIG runs too |
| 2, 3, 5 | `dry-session-reaches-only-loopback-test`: `{}`, an unreachable and a bogus host; the real fns redefined to throw; the receiver's address read from its socket; the CONFIGs and first POINTS read from it; nothing logged at INFO or above |
| 4 | `dry-session-closes-everything-test`: twice, beside another dry session, and with a send stuck |
| D-7 | `failed-dry-open-leaves-nothing-open-test` |

## Checks

- Red first, against the parent's `src/`: `driver-test`, 28 tests, 8 errors (`:open-dry` was nil).
- `driver-test` and `reflection-test`: 30 tests, 160 assertions, green. kondo: no errors, no warnings.
- The full suite, the jar test and the scorecard were not run (lane rule: focused namespaces).

**`driver-test` fails now and then on a loaded machine.** One run just before the commit had 1 failure, at a load average of about 80 to 110; its output wasn't kept, so which test it was isn't known. The next 13 runs were green. With the CPU overloaded on purpose, 3 of 9 runs failed, only in `frames-reach-the-board-in-order-test` (3) and `stream-keeps-the-lead-test` (1): older tests that stream in real time to the fake board. The same load wasn't tried on `origin/main`. The four new tests passed 40 times each in a loop, and in all 9 overloaded runs.

## Left

- The integrator runs the full suite, with the jar test, on a quiet machine.
- The host adds `:open-dry` to its driver keys (P2); until then it ignores the key.
