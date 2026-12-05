# Bond Sequenced Fan (Hubitat driver)

A Hubitat driver for RF ceiling fans controlled through a [Bond Bridge](https://bondhome.io/), built for fans whose remotes only have **toggle** buttons.

## The problem

Many RF fan remotes have no separate "on" and "off" buttons, only a power toggle, a light toggle, and speed up/down. The fan never reports its state. Bond and Hubitat have to guess whether the fan and light are on, and every "turn off" sent on a wrong guess turns it **on** instead. The guess goes wrong whenever someone uses the wall remote or a press is missed.

## The approach

The driver never relies on a guess. It sends sequences of the fan's **real remote buttons** that end in a known state no matter what state the fan started in:

| Command | Buttons sent |
|---|---|
| Fan off | Speed Down × (number of speeds + 1) |
| Fan on at speed *N* | Min Speed, then Speed Up × (*N* − 1) |
| Light on | One step of Dim Up, then one step of Dim Down (on, brightness unchanged) |
| Light off | The same, then Light toggle |
| Dim up / down | One step, or hold for *N* seconds |
| Light brightness % | Hold Dim Up/Down for the number of brightness steps needed (estimated, see below) |

After each sequence, the driver also updates Bond's own record of the fan, so the Bond app agrees with Hubitat.

The driver reads each fan's buttons from Bond and uses whatever it finds:
- **Remotes without Dim Up:** the light falls back to a single toggle, sent only when the tracked state differs.
- **Fans without speed buttons** (e.g. bath fans): power falls back to a single toggle, sent only when the tracked state differs.

For those toggle-only cases, the driver also has **Fix fan state** and **Fix light state** commands. They correct the recorded state without sending anything to the fan.

> **Check your fan first.** These sequences assume that *Speed Down at the lowest speed turns the fan off*, *Min Speed starts the fan from off*, and *Dim Up turns the light on from off*. That's common for these remotes but not universal. Test with your physical remote before relying on it.

## Features

- Standard Hubitat **Fan Controller**: `on`/`off`, `setSpeed` (low … high), `cycleSpeed`, and `setLevel` (percent mapped onto the fan's speeds).
- **Fan Speed Up / Fan Speed Down** (one step, like the remote) and **Set Fan Speed** (an exact speed number, e.g. 3 on a 6-speed fan).
- The fan's light becomes a separate device: a **dimmer** if the remote has Dim Up and Dim Down, otherwise a **switch**. Voice assistants see a fan and a light, and can brighten or dim a dimmable light.
- **Works with Google Home and Alexa** through Hubitat's built-in integrations, which see the fan and its light as normal devices.
- **Local only:** the driver talks straight to the Bond Bridge's local API on your network. No cloud, no Bond integration app.
- **Optional periodic sync:** the driver reads Bond's state on a schedule (every 1, 5 or 15 minutes, or never). That picks up changes Bond detects, such as when it hears the physical remote, on bridges that support it.

## Install

1. **Add both drivers:** in Hubitat, go to **Drivers Code → New Driver → Import**, paste each link, and click **Save**:
   - `https://raw.githubusercontent.com/Speeder2000/hubitat-bond-sequenced-fan/main/bond-sequenced-fan.groovy`
   - `https://raw.githubusercontent.com/Speeder2000/hubitat-bond-sequenced-fan/main/bond-sequenced-bridge.groovy`
2. **Create one bridge device:** go to **Devices → Add Device → Virtual** and choose type **Bond Sequenced Bridge**.
3. **Fill in the bridge's preferences:**
   - **Bond Bridge IP address**
   - **Bond local token:** in the Bond app, open the bridge's settings and look under *Advanced*. Or run `GET http://<bond-ip>/v2/token` shortly after power-cycling the bridge.
4. **Save Preferences.** The bridge finds every ceiling fan set up in Bond, creates a fan device for each one (named as in the Bond app), and adds a "*Fan name* Light" device for fans with a light. The log lists what it added and skipped. Fans with no remote buttons stored in Bond are skipped, as are devices that aren't fans.
5. **Test from a fan's device page.** Try on, off, speeds, and light on/off. If presses get missed, raise **Pause between button presses** on the bridge, or on just that fan.

**Adding fans later:** after you set up a new fan in the Bond app, click **Discover** on the bridge device. Existing devices keep their names and settings.

**Already using Bond's own Hubitat integration?** Both can be installed side by side; this driver's devices have separate names and network IDs. Don't share the other integration's devices with Google Home or Alexa, though, because they send Bond's guessing commands.

**Using a fan without the bridge:** create a virtual **Bond Sequenced Fan** device and enter the IP, token and Bond device ID in its own preferences. To list device IDs, run `GET http://<bond-ip>/v2/devices` with the header `BOND-Token: <token>`.

## Settings

| Setting | Default | Notes |
|---|---|---|
| Pause between button presses | 750 ms | Raise it if the fan misses presses during speed sequences. Set on the bridge; a fan's own value overrides it |
| Number of fan speeds | from Bond | Bond's count comes from the remote model and can be wrong (e.g. a 3-speed fan on a 6-speed remote template). Set it on the bridge for all fans, or on one fan |
| Speed for a plain "on" | 1 | Used until a speed has been set; after that, "on" restores the last speed |
| Reliable light on/off using Dim Up | on | Turn off to use simple toggle-and-track instead |
| Read Bond's state every | 1 minute | Skipped for 20 s after the driver sends a command. Set on the bridge; a fan's own value overrides it |

## Speed names

Fans with up to 4 speeds advertise one name per speed, so Google Home and dashboards show the right number of speeds: 3 speeds = low / medium / high, 4 = low / medium-low / medium-high / high. Fans with 5 or more speeds advertise all five names, spread across the speeds. Any standard name still works on any fan:

| Fan speeds | low | medium-low | medium | medium-high | high |
|---|---|---|---|---|---|
| 3 | 1 | 1 | 2 | 2 | 3 |
| 6 | 1 | 2 | 4 | 5 | 6 |

Percentages (`setLevel`) map onto every speed, e.g. 50 % on a 6-speed fan = speed 3.

## Limitations

- **Toggle-only lights** (no Dim Up on the remote) can't be forced on or off. The driver tracks their state, and the Fix commands let you correct it.
- **Brightness is an estimate, in steps.** On remotes with Dim Up and Dim Down, the light is a dimmer. Many RF lights dim in discrete steps while the button is held: the first step about 0.3 s after the press, then one every ~1.3 s. The driver tracks the position in steps and holds Dim Up/Down for a whole number of them, releasing mid-step. Calibrate with *Brightness steps from dimmest to brightest* (default 8) and *Seconds per brightness step* (default 1.3). The fan never reports brightness, so the estimate drifts after the wall remote is used. Setting 100 % or 1 % runs the light to the end of its range and resets it.
- **Sequences take a few seconds.** For example, turning off a 6-speed fan is 7 presses. Commands on the same device are queued and run one at a time.

## Hunter fans: protocol notes

[docs/hunter-rf.md](docs/hunter-rf.md) documents the decoded Hunter 433.92 MHz RF protocol: frame format, check value, command codes and observed behavior. It also explains how to add **Dim Up / Dim Down** in Bond to fans whose remote template lacks them. Since the fans share a receiver, that gives every fan's light reliable on/off and brightness in this driver.

## License

MIT, see [LICENSE](LICENSE).
