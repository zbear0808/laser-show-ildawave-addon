# ILDAWave add-on: agent instructions

A Laser Show add-on (output API 1) whose driver `:ildawave/ilw` streams to ILDAWaveX16 V2 and V1 boards over ILW, the board's own UDP protocol. The plan and the contract are in the host repo: `plans/2026-12-06-ildawave-addon/` (`00-overview.md`, `01-ilw-contract.md`, `02-phases.md`) while it is open, then in git history there.

## Rules

- **Only `laser-show.output.api`** from the host, and no other library: Clojure namespaces are global to the app, so bundled libraries clash with other add-ons' (host `docs/OUTPUT_DRIVERS.md` §4.4). The JDK is fine.
- **Namespaces start with `ildawave.`**, never `laser-show.`.
- **Outside oracle:** `test/ildawave/ilw/sender_vectors.edn` comes from ILDAWaveX16V2's `tools/ilw_sender.py` (`tools/ilw_vectors.py`), and the fake board (`test/ildawave/ilw/fake_board.clj`) follows the firmware's `ilw_protocol.c`. A failing test changes the add-on, never the vectors or the fake's firmware rules. A deliberate change regenerates the vectors from a named ILDAWave commit, in a commit of its own.
- **Only `send-frame!` sends lit points** (host C-11). The monitor thread does HTTP GETs and writes atoms.
- **No CONFIG after `open`**: each one empties the board's buffer and can write its flash.
- Type-hint interop: tests load every namespace with `*warn-on-reflection*` on.
- Comments say why, not what.

## Commands

The `:dev` alias needs the host checkout at `../laser-idn-project`.

```sh
clojure -M:dev:test                               # every test (loopback only, no hardware)
clojure -M:dev:test -n ildawave.ilw.driver-test   # one namespace
clojure -T:build jar && clojure -T:build verify-jar
python3 tools/ilw_vectors.py ../ILDAWaveX16V2 > test/ildawave/ilw/sender_vectors.edn
```
