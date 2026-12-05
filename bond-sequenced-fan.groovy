/**
 *  Bond Sequenced Fan  (Hubitat driver)
 *  https://github.com/Speeder2000/hubitat-bond-sequenced-fan
 *  MIT License
 *
 *  Controls an RF ceiling fan through a Bond Bridge using only the fan's real
 *  remote buttons, so on/off/speed always end in a known state even though the
 *  fan never reports what it is doing.
 *
 *    Fan off          -> Speed Down x (max speed + 1)
 *    Fan on, speed N  -> Min Speed, then Speed Up x (N - 1)
 *    Light on         -> one step of Dim Up, then one step of Dim Down (turns the light
 *                        on and leaves the brightness where it was)
 *    Light off        -> the same, then Light toggle
 *    Dim up / down    -> one step, or hold the button for N seconds
 *    Light level %    -> hold Dim Up/Down for a whole number of brightness steps
 *                        (the light dims in steps: first ~0.3 s after the press,
 *                        then one every ~1.3 s while held). The position is an
 *                        estimate; 100% or 1% runs to the end and resets it.
 *                        (fans without Dim Up: Light toggle, sent only when the
 *                        tracked state differs; use "Fix light state" if someone
 *                        used the wall remote)
 *
 *  Devices with no speed buttons (e.g. a bath fan) fall back to the power toggle.
 *  After every sequence the driver also writes the result into Bond's own state,
 *  so the Bond app agrees, and (optionally) reads Bond's state back on a schedule.
 *
 *  Setup: normally created for you by the "Bond Sequenced Bridge" driver, which
 *         supplies the IP, token and device ID. To use it on its own instead:
 *         Devices -> Add Device -> Virtual -> type "Bond Sequenced Fan", then fill
 *         in Bond IP, token and device ID and Save Preferences.
 */
import groovy.json.JsonOutput
import groovy.transform.Field

@Field static final List NAMED = ["low", "medium-low", "medium", "medium-high", "high"]

metadata {
    definition(name: "Bond Sequenced Fan", namespace: "speeder2000", author: "Speeder2000", singleThreaded: true,
               importUrl: "https://raw.githubusercontent.com/Speeder2000/hubitat-bond-sequenced-fan/main/bond-sequenced-fan.groovy") {
        capability "Actuator"
        capability "Switch"
        capability "FanControl"
        capability "SwitchLevel"
        capability "Refresh"
        capability "Configuration"

        attribute "fanSpeed", "number"
        attribute "light", "enum", ["on", "off"]
        attribute "lightLevel", "number"

        command "fanSpeedUp"
        command "fanSpeedDown"
        command "setFanSpeed", [[name: "Speed*", type: "NUMBER", description: "1 to the fan's top speed; 0 = off"]]
        command "lightOn"
        command "lightOff"
        command "lightToggle"
        command "lightDimUp", [[name: "Seconds", type: "NUMBER", description: "Hold time in seconds; blank = one step"]]
        command "lightDimDown", [[name: "Seconds", type: "NUMBER", description: "Hold time in seconds; blank = one step"]]
        command "setLightLevel", [[name: "Level*", type: "NUMBER", description: "0-100 % (estimated brightness; 0 = off)"]]
        command "startLightLevelChange", [[name: "Direction*", type: "ENUM", constraints: ["up", "down"]]]
        command "stopLightLevelChange"
        command "fixFanState", [[name: "Speed*", type: "NUMBER", description: "Record the fan's real speed without sending anything (0 = off)"]]
        command "fixLightState", [[name: "Light*", type: "ENUM", constraints: ["on", "off"], description: "Record the light's real state without sending anything"]]
    }
    preferences {
        input "bondIp", "text", title: "Bond Bridge IP address (leave blank if created by a Bond Sequenced Bridge)"
        input "bondToken", "password", title: "Bond local token (leave blank if created by a Bond Sequenced Bridge)"
        input "bondDeviceId", "text", title: "Bond device ID (leave blank if created by a Bond Sequenced Bridge)"
        input "pressDelay", "number", title: "Pause between button presses (ms; blank = bridge setting, or 750)", range: "200..5000"
        input "speedCount", "number", title: "Number of fan speeds (blank = bridge setting, or what Bond reports)", range: "1..10"
        input "defaultOnSpeed", "number", title: "Speed for a plain 'on' before any speed was used", defaultValue: 1
        input "reliableLight", "bool", title: "Reliable light on/off using Dim Up (only on remotes with Dim Up and Dim Down)", defaultValue: true
        input "dimSteps", "number", title: "Brightness steps from dimmest to brightest", defaultValue: 8, range: "1..30"
        input "dimStepSeconds", "decimal", title: "Seconds per brightness step while Dim Up/Down is held", defaultValue: 1.3, range: "0.3..5"
        input "syncMinutes", "enum", title: "Read Bond's state every (blank = bridge setting, or 1 minute)",
              options: ["0": "Never", "1": "1 minute", "5": "5 minutes", "15": "15 minutes"]
        input "logEnable", "bool", title: "Debug logging", defaultValue: true
    }
}

/* ---------------- lifecycle ---------------- */

def installed() {
    state.speedNow = 0
    state.lightOn = false
}

def updated() {
    if (ip() && token() && devId()) configure()
}

def configure() {
    unschedule()
    Map props = bondGet("/v2/devices/${devId()}/properties") ?: [:]
    Map cmdList = bondGet("/v2/devices/${devId()}/commands")
    if (cmdList == null) { log.error "Could not read buttons from Bond; check IP, token and device ID"; return }

    Map cmd = [:]
    cmdList.keySet().findAll { !it.startsWith("_") }.each { id ->
        Map c = bondGet("/v2/devices/${devId()}/commands/${id}")
        if (!c) return
        switch (c.action) {
            case "IncreaseSpeed": cmd.up = id; break
            case "DecreaseSpeed": cmd.down = id; break
            case "SetSpeed":      if ((c.argument as Integer) == 1) cmd.min = id; break
            case "TogglePower":   cmd.power = id; break
            case "ToggleLight":   cmd.light = id; break
            case "StartIncreasingBrightness": cmd.dimUp = id; break
            case "StartDecreasingBrightness": cmd.dimDown = id; break
        }
    }
    state.cmd = cmd
    // Bond's speed count comes from the remote model and can be wrong for the actual fan
    def speeds = settings.speedCount ?: getParent()?.bridgeSpeedCount() ?: props.max_speed
    state.maxSpeed = (cmd.up && cmd.down && cmd.min && speeds) ? (speeds as int) : 0
    log.info "${device.displayName}: buttons ${cmd.keySet()}, ${state.maxSpeed ?: 'no'} speeds"

    sendEvent(name: "supportedFanSpeeds",
              value: JsonOutput.toJson(state.maxSpeed ? speedNames() + ["off"] : ["on", "off"]))
    if (cmd.light) ensureLightChild()

    syncFromBond(true)   // start from whatever Bond believes
    int m = syncMin()
    if (m == 1) runEvery1Minute("syncFromBond")
    else if (m == 5) runEvery5Minutes("syncFromBond")
    else if (m == 15) runEvery15Minutes("syncFromBond")
}

def refresh() { syncFromBond(true) }

/* ---------------- fan commands ---------------- */

def on()  { runFan(onSpeed()) }
def off() { runFan(0) }

def setSpeed(String s) {
    if (s == "off") { off(); return }
    if (s == "on" || s == "auto") { on(); return }
    if (!maxSpeed()) { on(); return }
    int i = speedNames().indexOf(s)
    if (i >= 0 && maxSpeed() <= 4) { runFan(i + 1); return }     // one name per speed
    i = NAMED.indexOf(s)                                         // any other standard name
    if (i < 0) { log.warn "Unknown speed '${s}'"; return }
    runFan(namedToNum(i))
}

def cycleSpeed() {
    int max = maxSpeed()
    int cur = (state.speedNow ?: 0) as int
    if (!max) { cur ? off() : on(); return }
    runFan(cur >= max ? 0 : cur + 1)
}

// One step up or down, like the remote (down from speed 1 = off, up from off = speed 1),
// but sent as a full sequence so it lands on the right speed even if the fan drifted.
def fanSpeedUp() {
    int max = maxSpeed()
    int cur = (state.speedNow ?: 0) as int
    if (!max) { on(); return }
    runFan(Math.min(cur + 1, max))
}

def fanSpeedDown() {
    int cur = (state.speedNow ?: 0) as int
    if (!maxSpeed()) { off(); return }
    runFan(Math.max(cur - 1, 0))
}

def setFanSpeed(speed) {
    int s = Math.max(0, (speed ?: 0) as int)
    runFan(maxSpeed() ? Math.min(s, maxSpeed()) : (s > 0 ? 1 : 0))
}

def setLevel(level, duration = null) {
    int lv = Math.max(0, Math.min(100, level as int))
    if (lv == 0) { off(); return }
    int max = maxSpeed()
    runFan(max ? Math.max(1, Math.ceil(lv * max / 100.0d) as int) : 1)
}

def fixFanState(speed) {
    int s = Math.max(0, (speed ?: 0) as int)
    if (maxSpeed()) s = Math.min(s, maxSpeed()) else s = Math.min(s, 1)
    setFanAttrs(s, "corrected by hand")
    pushBondState()
}

/* ---------------- light commands ---------------- */

def lightOn()  { setLight(true) }
def lightOff() { setLight(false) }

def lightToggle() {
    if (!press("light")) return
    setLightAttr(!state.lightOn, "toggled")
    pushBondState()
}

// Dimming also turns the light on (Dim Up from off) or leaves it on.
def lightDimUp(seconds = null)   { dimCommand("dimUp", seconds) }
def lightDimDown(seconds = null) { dimCommand("dimDown", seconds) }

private void dimCommand(String which, seconds) {
    int ms = seconds ? (((seconds as BigDecimal) * 1000) as int) : holdForSteps(1)   // blank = one step
    if (!dim(which, ms)) return
    if (dimmable()) {
        int n = stepsForHold(ms as long)
        setStep(curStep() + (which == "dimUp" ? n : -n))
    }
    if (which == "dimUp") { setLightAttr(true, "dimmed up"); pushBondState() }
}

// Set brightness: make sure the light is on, then hold Dim Up/Down for the number of
// steps between the estimated position and the target, releasing mid-step.
// The brightest and dimmest settings run past the end, which resets the estimate.
def setLightLevel(level) {
    int target = Math.max(0, Math.min(100, (level ?: 0) as int))
    if (target == 0) { lightOff(); return }
    if (!dimmable()) { lightOn(); return }
    if (!ensureLightOn()) return                              // on, at its last brightness
    int want = pctToStep(target)
    int cur = curStep()
    if (want == steps()) {
        dim("dimUp", (steps() + 1) * stepMs())
    } else if (want == 0) {
        dim("dimDown", (steps() + 1) * stepMs())
    } else if (want != cur) {
        dim(want > cur ? "dimUp" : "dimDown", holdForSteps(Math.abs(want - cur)))
    }
    setStep(want)
    setLightAttr(true, "set to ${stepToPct(want)}%")
    pushBondState()
}

// Press-and-hold from a dashboard or rule; the elapsed time updates the estimate.
def startLightLevelChange(String direction) {
    if (!dimmable()) return
    String which = direction == "down" ? "dimDown" : "dimUp"
    try {
        bondPut("/v2/devices/${devId()}/commands/${state.cmd[which]}/tx")
    } catch (e) {
        log.error "${device.displayName}: ${which} failed: ${e.message}"; return
    }
    state.levelChange = [dir: which, at: now()]
    state.lastSent = now()
    runIn((((steps() + 1) * stepMs()) / 1000 as int) + 1, "stopLightLevelChange")   // never hold forever
}

def stopLightLevelChange() {
    Map lc = state.levelChange
    if (!lc) return
    state.remove("levelChange")
    unschedule("stopLightLevelChange")
    try { bondPut("/v2/devices/${devId()}/actions/Stop") } catch (e) { log.error "${device.displayName}: Stop failed: ${e.message}" }
    int n = stepsForHold(now() - (lc.at as long))
    setStep(curStep() + (lc.dir == "dimUp" ? n : -n))
    if (lc.dir == "dimUp") { setLightAttr(true, "dimmed up"); pushBondState() }
}

def fixLightState(String v) {
    setLightAttr(v == "on", "corrected by hand")
    pushBondState()
}

// callbacks from the light child (Generic Component Switch / Dimmer)
def componentOn(cd)      { lightOn() }
def componentOff(cd)     { lightOff() }
def componentRefresh(cd) { refresh() }
def componentSetLevel(cd, level, duration = null) { setLightLevel(level) }
def componentStartLevelChange(cd, direction)      { startLightLevelChange(direction) }
def componentStopLevelChange(cd)                  { stopLightLevelChange() }

/* ---------------- sequences ---------------- */

private void runFan(int speed) {
    int max = maxSpeed()
    if (max) {
        if (speed <= 0) {
            press("down", max + 1)                // walk all the way down to off
        } else {
            speed = Math.min(speed, max)
            press("min")                          // Min Speed starts the fan at 1 from any state
            if (speed > 1) press("up", speed - 1)
        }
    } else {
        speed = speed > 0 ? 1 : 0                 // toggle-only device: rely on tracked state
        if ((speed > 0) != (((state.speedNow ?: 0) as int) > 0)) press("power")
    }
    setFanAttrs(speed, "commanded")
    pushBondState()
}

private void setLight(boolean wantOn) {
    if (!state.cmd?.light) { log.warn "${device.displayName} has no light button"; return }
    if (state.cmd.dimUp && settings.reliableLight != false) {
        if (!ensureLightOn()) return              // light is now on, at its last brightness
        if (!wantOn && !press("light")) return    // ...and one toggle turns it off
    } else if (wantOn != (state.lightOn as boolean)) {
        if (!press("light")) return
    } else if (dbg()) {
        log.debug "Light already ${wantOn ? 'on' : 'off'}; nothing sent"
    }
    setLightAttr(wantOn, "commanded")
    pushBondState()
}

/* ---------------- state ---------------- */

private void setFanAttrs(int speed, String why) {
    int max = maxSpeed()
    state.speedNow = speed
    if (speed > 0) state.lastSpeed = speed
    sendEvent(name: "switch", value: speed > 0 ? "on" : "off", descriptionText: "${device.displayName} fan ${speed > 0 ? 'on' : 'off'} (${why})")
    sendEvent(name: "speed", value: numToName(speed))
    sendEvent(name: "fanSpeed", value: speed)
    if (speed > 0) sendEvent(name: "level", value: max ? Math.round(speed * 100.0d / max) as int : 100, unit: "%")
}

// Brightness position in steps: 0 = dimmest .. steps() = brightest, shown as 1-100 %.
private void setStep(int st) {
    st = Math.max(0, Math.min(steps(), st))
    state.lightStep = st
    int pct = stepToPct(st)
    sendEvent(name: "lightLevel", value: pct, unit: "%")
    lightDevice()?.parse([[name: "level", value: pct, unit: "%"]])
}

private void setLightAttr(boolean isOn, String why) {
    state.lightOn = isOn
    String v = isOn ? "on" : "off"
    sendEvent(name: "light", value: v, descriptionText: "${device.displayName} light ${v} (${why})")
    lightDevice()?.parse([[name: "switch", value: v, descriptionText: "${device.displayName} Light ${v} (${why})"]])
}

def syncFromBond(boolean force = false) {
    // skip right after we sent something; our own update to Bond may still be in flight
    if (!force && state.lastSent && now() - (state.lastSent as long) < 20000) return
    Map s = bondGet("/v2/devices/${devId()}/state")
    if (!s) return
    int max = maxSpeed()
    int sp = ((s.power ?: 0) as int) == 1 ? (max ? Math.min(max, Math.max(1, (s.speed ?: 1) as int)) : 1) : 0
    if (force || sp != ((state.speedNow ?: 0) as int)) setFanAttrs(sp, "from Bond")
    if (state.cmd?.light && s.light != null) {
        boolean l = (s.light as int) == 1
        if (force || l != (state.lightOn as boolean)) setLightAttr(l, "from Bond")
    }
}

private void pushBondState() {
    Map s = [power: ((state.speedNow ?: 0) as int) > 0 ? 1 : 0]
    if (maxSpeed() && state.lastSpeed) s.speed = state.lastSpeed as int
    if (state.cmd?.light) s.light = state.lightOn ? 1 : 0
    asynchttpPatch("bondPatched", [uri: "http://${ip()}", path: "/v2/devices/${devId()}/state",
                                   headers: ["BOND-Token": token()], body: JsonOutput.toJson(s),
                                   requestContentType: "application/json", contentType: "application/json", timeout: 10])
}

def bondPatched(resp, data) {
    if (resp.status >= 300) log.warn "Bond state update failed: HTTP ${resp.status}"
}

/* ---------------- Bond HTTP ---------------- */

private boolean press(String which, int times = 1) {
    String id = state.cmd?."${which}"
    if (!id) { log.warn "${device.displayName}: no '${which}' button"; return false }
    int delay = delayMs()
    for (int i = 0; i < times; i++) {
        if (i > 0) pauseExecution(delay)
        try {
            httpPut([uri: "http://${ip()}", path: "/v2/devices/${devId()}/commands/${id}/tx",
                     headers: ["BOND-Token": token()], body: "{}", requestContentType: "application/json", timeout: 10]) { }
        } catch (e) {
            log.error "${device.displayName}: sending '${which}' failed: ${e.message}"
            return false
        }
    }
    state.lastSent = now()
    if (dbg()) log.debug "Sent ${which} x${times}"
    pauseExecution(delay)   // let the last press finish before anything else is sent
    return true
}

// Turn the light on without changing its brightness. Dim Up turns the light on from off,
// but a very short press sent from the hub is dropped, so hold exactly one step up and
// then one step down (only up when already at the top, where up changes nothing).
private boolean ensureLightOn() {
    if (!dim("dimUp", holdForSteps(1))) return false
    if (curStep() < steps() && state.cmd?.dimDown) return dim("dimDown", holdForSteps(1))
    return true
}

// Press a dim button and release it with Bond's Stop action after holdMs.
private boolean dim(String which, int holdMs) {
    String id = state.cmd?."${which}"
    if (!id) { log.warn "${device.displayName}: no '${which}' button"; return false }
    try {
        bondPut("/v2/devices/${devId()}/commands/${id}/tx")
        if (holdMs > 0) pauseExecution(holdMs)
        bondPut("/v2/devices/${devId()}/actions/Stop")
    } catch (e) {
        log.error "${device.displayName}: ${which} failed: ${e.message}"
        try { bondPut("/v2/devices/${devId()}/actions/Stop") } catch (ignored) { }
        return false
    }
    state.lastSent = now()
    if (dbg()) log.debug "${which} ${holdMs ? "held ${holdMs} ms" : 'tapped'}"
    pauseExecution(delayMs())
    return true
}

private void bondPut(String path) {
    httpPut([uri: "http://${ip()}", path: path, headers: ["BOND-Token": token()],
             body: "{}", requestContentType: "application/json", timeout: 10]) { }
}

private Map bondGet(String path) {
    Map res = null
    try {
        httpGet([uri: "http://${ip()}", path: path, headers: ["BOND-Token": token()], timeout: 10]) { resp -> res = resp.data as Map }
    } catch (e) {
        log.error "Bond GET ${path} failed: ${e.message}"
    }
    return res
}

/* ---------------- helpers ---------------- */

private int maxSpeed() { (state.maxSpeed ?: 0) as int }

private int onSpeed() {
    int s = ((state.lastSpeed ?: settings.defaultOnSpeed ?: 1) as int)
    return Math.max(1, maxSpeed() ? Math.min(s, maxSpeed()) : 1)
}

// The speed names this fan advertises (Google Home and dashboards count these):
// one name per speed up to 4 speeds, otherwise all five spread across the speeds.
private List speedNames() {
    switch (maxSpeed()) {
        case 1: return ["low"]
        case 2: return ["low", "high"]
        case 3: return ["low", "medium", "high"]
        case 4: return ["low", "medium-low", "medium-high", "high"]
        default: return NAMED
    }
}

// Standard names spread across the fan's speeds: 3 speeds -> 1,1,2,2,3   6 speeds -> 1,2,4,5,6
private int namedToNum(int i) {
    return Math.max(1, Math.round((i + 1) * maxSpeed() / 5.0d) as int)
}

private String numToName(int n) {
    if (n <= 0) return "off"
    if (!maxSpeed()) return "on"
    if (maxSpeed() <= 4) return speedNames()[Math.min(n, maxSpeed()) - 1]
    int best = 0
    int bestDiff = 99
    NAMED.eachWithIndex { nm, i ->
        int d = Math.abs(namedToNum(i) - n)
        if (d < bestDiff) { bestDiff = d; best = i }
    }
    return NAMED[best]
}

/* ---------------- settings (from the bridge when there is one) ---------------- */

private String ip()    { settings.bondIp ?: getParent()?.bridgeIp() }
private String token() { settings.bondToken ?: getParent()?.bridgeToken() }
private String devId() { settings.bondDeviceId ?: device.getDataValue("bondDeviceId") }
private int delayMs()  { (settings.pressDelay ?: getParent()?.bridgePressDelay() ?: 750) as int }
private int syncMin()  { (settings.syncMinutes ?: getParent()?.bridgeSyncMinutes() ?: "1") as int }
private boolean dbg()  { settings.logEnable != false }

/* ---------------- light device ---------------- */
// Under a bridge the light is the bridge's child (a sibling of this fan);
// on its own, this fan creates the light as its own child.

private boolean dimmable() { state.cmd?.dimUp && state.cmd?.dimDown }
private int steps()        { Math.max(1, (settings.dimSteps ?: 8) as int) }
private int stepMs()       { (((settings.dimStepSeconds ?: 1.3) as BigDecimal) * 1000) as int }
private int curStep()      { state.lightStep != null ? (state.lightStep as int) : steps() }
private int pctToStep(int pct) { Math.round((Math.max(1, pct) - 1) * steps() / 99.0d) as int }
private int stepToPct(int st)  { 1 + (Math.round(st * 99.0d / steps()) as int) }

// Measured on an RF fan light: the first step lands ~0.3 s after the press (so a quick tap
// changes nothing), then one more every stepMs() while held.
@Field static final int FIRST_STEP_MS = 300
private int holdForSteps(int n) { FIRST_STEP_MS + (int) ((n - 0.5d) * stepMs()) }   // release mid-step
private int stepsForHold(long ms) { ms < FIRST_STEP_MS ? 0 : 1 + (int) ((ms - FIRST_STEP_MS) / stepMs()) }

private String lightType() { dimmable() ? "Generic Component Dimmer" : "Generic Component Switch" }

private String lightDni() { "${device.deviceNetworkId}-light" }

private def lightDevice() { getParent() ? getParent().lightFor(device.deviceNetworkId) : getChildDevice(lightDni()) }

// Dimmable lights (remote has Dim Up and Dim Down) are created as a dimmer, others as a switch.
// An existing light of the wrong type is replaced, keeping its name.
private void ensureLightChild() {
    if (getParent()) { getParent().ensureLight(device, lightType()); return }
    def c = getChildDevice(lightDni())
    if (c && c.typeName == lightType()) return
    String label = c?.label ?: "${device.displayName} Light"
    if (c) { log.info "Replacing '${label}' with a ${lightType()}"; deleteChildDevice(lightDni()) }
    addChildDevice("hubitat", lightType(), lightDni(), [name: label, label: label, isComponent: false])
}
