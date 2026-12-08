---
name: review-plan
description: Run a parallel, read-only review or audit of the add-on (by area, or through a lens the user names such as tech debt, architecture, conformance to the firmware and the ILW contract, redundant tests, or a performance concern), check its High findings, and merge the reports into one improvement plan under docs/reviews/. Use when the user asks to audit, review or analyse the code with subagents.
---

# Review the add-on in parallel

Adapted from the host repo's `review-plan`. A parallel, read-only improvement review of this add-on: one Laser Show output driver, `:ildawave/ilw`, that streams to ILDAWaveX16 boards over ILW (UDP, no replies), reads the board's web API (HTTP) and finds boards through IDN-Hello. About 1,000 lines of `src/`, so three agents, not the host's eight.

Optional focus from the user: areas, an extra focus, or a lens.
- Empty: review all three areas below.
- Areas named: run only those. Any other text is an extra focus that every agent weighs.
- **A lens** (tech debt, architecture (the `architecture-review` skill sets its agents and rules), conformance to `docs/ilw-contract.md` Part A and the firmware, redundant tests, a speed concern): split the agents by the lens's perspectives instead of the areas, keep the shared instructions, and name the files `01-<perspective>.md`…. Two or three perspectives are enough at this size.

## Setup

1. Let `DATE` be today's date (YYYY-MM-DD), `SLUG` be `improvement-review` (`<lens>-review` for a lens), and `OUT` be `docs/reviews/DATE-SLUG/`.
2. If the checkout is clean, make a branch `review/DATE-SLUG` from `origin/main` and write there; if it has the owner's uncommitted work, make a worktree for that branch at `../laser-show-ildawave-worktrees/DATE-SLUG` instead, and every agent reads the code there. A worktree there finds the host for `:dev` at `../laser-show-ildawave-worktrees/laser-idn-project`: if that link is missing, make it (AGENTS.md Commands).
3. Skim `docs/reviews/` for earlier `*-review/00-overview.md` files and other notes in the area (an `as-built.md`). Tell each agent their paths so it can mark earlier findings as fixed, still open or regressed, instead of rediscovering them.

## Launch agents

Launch one read-only agent per area **in a single message, in the background**, so they all run in parallel. Do not do their work yourself while they run.

| # | Area | File | Scope |
|---|------|------|-------|
| 01 | Wire and pacing | `01-wire-pacing.md` | `src/ildawave/ilw/wire.clj`, `pacing.clj`, `wire_test.clj`, `pacing_test.clj`, `sender_vectors.edn`, `tools/ilw_vectors.py`, `docs/ilw-contract.md` A, B.1, C and D.1. Byte layouts against Part A and the vectors, the datagram split (S-4, W-1), the queue estimate and the start floor (W-5), what the vectors don't cover, per-frame cost of the encoder and the split. |
| 02 | Session, web API and Scan | `02-session.md` | `driver.clj`, `board_api.clj`, `json.clj`, `discovery.clj`, `fake_board.clj`, `fake_idn_responder.clj`, `driver_test.clj`, `board_api_test.clj`, `discovery_test.clj`, `fake_board_test.clj`, `json_test.clj`, `docs/ilw-contract.md` B, D.2–D.4 and E. Open and close (S-1, S-8), the stream cursor (S-5, W-4), dark (S-6), own gaps (S-7), the monitor thread (S-9, S-10), refusals and status, Scan, the host contract (C-1…C-11, host `docs/OUTPUT_DRIVERS.md`), and whether the fake still follows Part A. |
| 03 | Tests, build, docs | `03-tests-build-docs.md` | `test/**` as a whole, `build.clj`, `deps.edn`, `.github/**`, `resources/laser-show-addon.edn`, `README.md`, `AGENTS.md`, `.agents/skills/**`, `docs/` as a whole. Coverage gaps, test quality and timing (real-time waits against the fake), packaging and `verify-jar`, CI, docs that disagree with the code or with each other, claims without evidence. |

Every brief holds its area (or perspective), its scope, its output path (`OUT/<file>`), any prior overview and note paths, any extra focus from the user, the agent rules and the shared instructions below. In Claude Code, launch each as a general-purpose agent with the agent rules pasted in.

Agent rules:

> You are a read-only reviewer. AGENTS.md is the add-on's rules: read it first. Change no repo file but your report; scratch probes go outside the repo. Git: read-only commands only (no commit, checkout, reset, stash, merge). Run only what a claim needs: kondo on your paths (the command in AGENTS.md) or one focused test namespace. Never the full suite, `ildawave.jar-load-test`, a jar build or a long loop: other agents share this machine. There is no board: a claim that needs one is *unverified*, and its check belongs in `README.md`'s Hardware checklist. Never propose editing `sender_vectors.edn` or the fake board's firmware rules to match the code, nor changing an S-rule, a timeout, a blank or a pacing limit without saying it needs the owner. Write your report early and add to it as you go. Each finding: file:line at the commit you read, what's wrong, why it matters, a fix, a severity (High/Med/Low), and *Read* or *Ran*.

Shared instructions:

> Produce an IMPROVEMENT PLAN for your assigned area only; your report file is the plan. Read `docs/ilw-contract.md` and the parts of it your area cites; where the contract names a firmware line (`ilw.c:…`), the ILDAWaveX16V2 checkout beside the main checkout (`../ILDAWaveX16V2` from it) may have it (read only). Check `docs/reviews/` for earlier reviews in your area; reference them rather than duplicating them, and flag stale ones.
> Read the code in your area thoroughly. Look for bugs and correctness risks (bytes that differ from Part A, an unbounded wait, a failure that doesn't go dark, a lit point from outside `send-frame!`, a CONFIG outside S-1 and S-7), performance issues on the per-frame path (allocation, boxing, seqs per point), copies between the driver, the web API and Scan, unclear naming and structure, error-handling gaps, missing tests, and departures from AGENTS.md. Apply the `clojure-practice` skill's §3 and §5 to code on the frame path and to the monitor thread, and the `quality-review` skill's checks to structure.
> Write Markdown with these sections: 1. Summary (3–5 sentences). 2. Findings: a numbered list, each with file:line refs, the problem, why it matters, and a severity (High/Med/Low). 3. Proposed improvements: Quick wins / Medium refactors / Larger efforts, each with concrete steps, files touched, effort (S/M/L) and risk. 4. Suggested order of work and dependencies on the other areas (wire and pacing, session, tests/build/docs).
> Be specific and evidence-based; no generic advice. Say clearly which findings you verified by running something and which come from reading the code. Finish by replying with your top 5 recommendations and the report path, in under 3,500 characters.

## Check the High findings

When all agents have finished, give the High findings to one or two fresh read-only agents (a few findings each, in parallel, with the same agent rules), which confirm or refute each one against the code at HEAD and reply with a verdict per finding: confirmed, refuted (and why) or unverified. Mark each High finding's verdict in its area file and in the overview.

## Overview

Write `OUT/00-overview.md`. Under its title, put `**Status:** Review (DATE)   **Last verified against:** <HEAD's short hash>`. Then:
- A table of area reports with finding counts, and how many High findings were confirmed or refuted.
- **Cross-cutting themes**: issues reported by two or more areas, with one central fix each.
- **Ranked priorities** grouped into phases: Phase 0 safety net (tests, CI, going dark), Phase 1 quick correctness wins, Phase 2 structural fixes, Phase 3 performance and polish. Tag each item with the area numbers. Refuted findings don't rank.
- What needs a board, as steps for `README.md`'s Hardware checklist, and open decisions for the owner, each with the options and a recommendation.
- If a prior overview existed: a short "Since last review" section (fixed / still open / new).

Commit the area files and the overview on `review/DATE-SLUG`, and ask the owner before pushing it or merging it into main. Then give the user a concise summary of the top themes and phases, and offer to start a phase.
