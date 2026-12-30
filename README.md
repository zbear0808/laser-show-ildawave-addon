# ILDAWaveX16 add-on for Laser Show

An add-on for [Laser Show](https://github.com/zbear0808/laser-idn-project) (tested with host revision `146bd13b`). Its driver, `:ildawave/ilw`, streams a projector to an [ILDAWaveX16](https://stanleyprojects.com/projects/ildawavex16v2) V2 (or V1) board over **ILW**, the board's own UDP protocol. ILW carries 16-bit colour and intensity at a fixed point rate.

The board also speaks IDN, which Laser Show drives without an add-on. Use one or the other for a board, not both at once: two streams into one board fight.

**Hardware status:** checked against a fake board on loopback that follows the firmware's source (ILDAWaveX16V2 `c545ef3`, firmware 0.2.0), and streamed from the app in test mode. **Not yet run on a board.** For the first runs use low power and a beam stop (the hardware checklist below).

## Install

1. Download the jar from **Actions → Build and test → ildawave-ilw-jar-…**, or build it (below).
2. In Laser Show, **Settings → Add-ons → Install add-on…** and pick the jar. Replace any older ILDAWave jar rather than keeping two jars with the same add-on ID.
3. Restart Laser Show.
4. On the board's web page, **Protocols**: ILW-UDP on (it is by default). Scan also needs IDN on there.
5. **Projectors → Scan** lists each board as "ILDAWaveX16 AABBCC" (the end of its MAC), or **Add Manual… → ILDAWaveX16 ILW (UDP)** takes its address (`192.168.1.50`, or `ildawavex16v2.local` on macOS, Windows 10+, and Linux with nss-mdns).

Scan finds the board twice, as an IDN card and an ILW card, both off. Turn on one of them.

## Settings

| Setting | Default | What it does |
|---|---|---|
| Board address | — | IP address or host name |
| ILW port | 45457 | The board's ILW port |
| Point format | 16-bit colour + intensity | 12 bytes a point. 8-bit (8 bytes) for Wi-Fi. Intensity is the brightest colour, 0 when dark |
| Points per packet | 80 | 16–120. Fewer for Wi-Fi |
| Read the board's settings | on | Reads the board's web page (HTTP): is ILW on, its scanner rate limit, is it busy; and checks that it takes the points, every 500 ms while lit (correcting the queue estimate for lost packets) and 2 s while dark |

The projector's **Scan rate** is lowered to the board's scanner limit, and rounded to hundreds (ILW's unit).

## What the card says

| Status | Meaning |
|---|---|
| Streaming | Fine. The line under it shows the rate, the points estimated queued on the board, points sent and points the board took |
| "Scan rate lowered to 25000, the board's limit" | The projector asks for more than the board's saved limit |
| "The board's web page didn't answer: its rate limit wasn't checked" | Streaming anyway; set the scan rate at or below the board's limit yourself |
| "The board isn't taking points (stopped from its web page?)…" | Someone pressed Stop on the board, or ILW was disabled. The board's Stop holds: stop and start the projector in Laser Show to resume |
| "ILW is off on this board…" | Turn on ILW-UDP in the board's Protocols and restart the board |
| "In use by the board's SD player" / "test pattern" | Stop that on the board; Laser Show retries every second |
| "The board restarted" | Seen once after a reboot; it reopens by itself |

When the show goes dark, the board's buffer is cleared at once and the scanners move to the centre, blanked.

## Hardware checklist (first runs)

At low power, with a beam stop:

1. Scan lists the board's ILW output; it streams at 25 k and 30 k pts/s, in 8-bit and 16-bit.
2. +x is right and +y is up, with the board's mirror settings off.
3. Dark (BLACKOUT, an empty cue) goes dark at once; the scanners move to the centre without a jump.
4. The board's web Stop holds while the show runs, and the card says so; Stop and Stream in Laser Show resumes.
5. Rebooting the board while streaming: output comes back by itself within about 5 s of the board being on the network.
6. A projector at 30 k against a board limit of 25 k: the card warns; no cut lines.
7. One hour of unbroken lit output at 30 k: note any flicker (an underrun) and the delay against a beat, at the start and the end (clock drift, `docs/ilw-contract.md` E).
8. Wi-Fi: the same at 8-bit and 64 points a packet; the card's queued points stay near the Lead (the monitor's loss correction, `docs/ilw-contract.md` D.3).
9. One very long frame (an ILDA file of more than 16,384 points) at 30 k: Laser Show cuts it to the board's 16,384, and that part plays with no dropped piece.

## How it works

[`docs/ilw-contract.md`](docs/ilw-contract.md) has ILW as the firmware reads it (with source lines), the rules the driver sends by, byte examples, and the tables the tests check. In short: one CONFIG sets the format and rate; then a stream of POINTS packets; the board never replies. Laser Show keeps the board's queue about the projector's Lead deep (30 ms by default) from the driver's estimate of it, and each frame it sends goes out once, whole; the first one after the board's queue empties is padded dark to what the board needs to start (43 ms at 30 k pts/s).

## Build and test

Needs the Clojure CLI and Java 22+ (developed and tested in CI on Java 27). The `:dev` alias puts the host app on the classpath from `../laser-idn-project`.

```sh
clojure -M:dev:test                  # every test: loopback fakes, no hardware
clojure -M:dev:test -n ildawave.ilw.driver-test
clojure -T:build jar                 # target/ildawave-ilw-0.1.0.jar
clojure -T:build verify-jar
```

CI runs the tests against the host's `master` and builds the jar on Linux, macOS and Windows.

## Layout

- `src/ildawave/ilw/`: `wire.clj` (ILW's bytes), `pacing.clj` (the queue estimate), `driver.clj` (the driver map and session), `board_api.clj` (the web API: preflight and monitor), `json.clj` (a small JSON reader), `discovery.clj` (Scan)
- `resources/laser-show-addon.edn`: the add-on descriptor
- `test/ildawave/ilw/`: `fake_board.clj` (the board's ILW server and web API, after its firmware), `fake_idn_responder.clj`, `sender_vectors.edn` (bytes from the board's own `ilw_sender.py`) and the tests
- `tools/ilw_vectors.py`: regenerates the vectors from an ILDAWaveX16V2 checkout

## License

GPLv3, as Laser Show and the ILDAWaveX16 firmware. See `LICENSE`.
