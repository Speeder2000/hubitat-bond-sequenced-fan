# Hunter ceiling fan RF protocol (433.92 MHz)

These notes come from decoding the signals a Bond Bridge stores for Hunter AC ceiling fans. All of them were checked by rebuilding every stored button from the rules below and comparing them bit for bit (50 of 50 matched, across five fans and two remote templates), and by live tests on the fans. Hunter doesn't publish this protocol. Other receivers may differ, so compare a few of your own stored buttons against these rules before relying on them.

## Signal

- **Carrier:** 433.92 MHz, OOK (on-off keying)
- **Timing:** 400 µs per chip (Bond: `bps: 2501`, `encoding: cq`)
- **Symbols:** each bit is 3 chips: `1` = `110` (long pulse), `0` = `100` (short pulse)
- **One frame:**
  1. **Preamble:** 12 alternating pulses, `101010101010101010101010`
  2. **Gap:** 12 chips low (13 units, counting the next symbol's leading edge)
  3. **65 data bits** as symbols
  4. **Stop pulse:** a single `1` chip
  5. **Padding:** zeros to 298 chips, about **119 ms per frame**
- **Repeats:** normal buttons send the frame 4 times. "Hold" buttons (dimming) use `reps: 1000` and are ended early with Bond's `Stop` action.

## Data bits

| Bits | Field |
|---|---|
| 43 | Remote address, the same as Bond's `addr` device property |
| 11 | Command |
| 11 | Check: `1` followed by the inverse of the command's first 10 bits |

The check value depends only on the command, so a valid frame can be built for any command and any address.

## Commands

All fans on this receiver use the same command codes. Only the address differs.

| Command | Bits | Type |
|---|---|---|
| Min Speed (speed 1) | `00000000101` | press; also starts the fan from off |
| Max Speed | `00010000101` | press |
| Speed Down | `10000000101` | press; from speed 1 turns the fan **off** |
| Speed Up | `10000000011` | press |
| Power | `00001000111` | toggle |
| Light | `11000000001` | toggle |
| Dimmer | `01000010001` | hold |
| Dim Up | `00100010011` | hold |
| Dim Down | `01000010011` | hold |
| Dim Mode | `00000001011` | press (purpose not tested) |

Also tried: `00100000101` and `01000000101` both act as **light toggles**. No separate light on/off, fan off, or direct medium-speed command has been found, and no public source (FCC filings, rtl_433, forums) lists one.

## Observed behavior (Hunter AC fan receiver)

- **Fan:** Speed Down at the lowest speed turns the fan off, and Min Speed starts it from off at speed 1. These two are what make reliable on/off and speed possible.
- **Brightness steps:** the light dims in about **8 steps** between dimmest and brightest.
- **Hold timing:** while Dim Up/Down is held, the first step comes about **0.3 s** after the press, then one step every **~1.3 s**.
- **Turning on with Dim Up:** Dim Up turns the light on from off, at its last brightness. A very short press is unreliable, though: sent from a Hubitat hub, presses up to 0.25 s were dropped. A reliable way is one step up then one step down (about 1 s each), which turns the light on and leaves the brightness unchanged.
- **Reliable light off:** turn it on that way, then send the Light toggle.
- **Remote templates:** some Bond remote templates for these fans lack Dim Up/Dim Down, or report the wrong number of speeds (6 for a 3-speed fan). The speed count can't be changed through Bond's API. The driver's *Number of fan speeds* setting overrides it.

## Adding missing buttons

If a fan's remote has no Dim Up/Dim Down but shares the receiver, you can add the buttons in Bond through its [local API](https://docs-local.appbond.com/):
1. **Create the command:** `POST /v2/devices/<id>/commands` with `{"name": "Dim Up", "action": "StartIncreasingBrightness"}` (use `StartDecreasingBrightness` for Dim Down).
2. **Store its signal:** `PUT /v2/devices/<id>/commands/<command-id>/signal` with the frame built from the fan's `addr` and the command code above. Copy `freq` and `bps` from one of the fan's existing buttons (`GET .../commands/<id>/signal`), and set `reps: 1000`, `encoding: "cq"`, `modulation: "OOK"`.

The new buttons appear in the Bond app too. In Hubitat, click **Discover** on the Bond Sequenced Bridge device so the fan picks them up; its light then becomes a dimmer with reliable on/off.
