/**
 *  Bond Sequenced Bridge  (Hubitat driver)
 *  https://github.com/Speeder2000/hubitat-bond-sequenced-fan
 *  MIT License
 *
 *  Enter your Bond Bridge's IP address and local token once. The bridge reads the
 *  ceiling fans configured in Bond and creates a "Bond Sequenced Fan" device for
 *  each one (named as in the Bond app), plus a light device for fans with a light.
 *  Shared settings (press delay, sync interval) live here; each fan can override them.
 *
 *  Separate from Hubitat's / Bond's own integration: it uses its own device names
 *  and network IDs, so both can be installed side by side.
 *
 *  Requires the "Bond Sequenced Fan" driver to be installed too.
 */

metadata {
    definition(name: "Bond Sequenced Bridge", namespace: "speeder2000", author: "Speeder2000",
               importUrl: "https://raw.githubusercontent.com/Speeder2000/hubitat-bond-sequenced-fan/main/bond-sequenced-bridge.groovy") {
        capability "Actuator"
        capability "Refresh"

        attribute "fans", "number"
        attribute "status", "string"

        command "discover"
    }
    preferences {
        input "bondIp", "text", title: "Bond Bridge IP address", required: true
        input "bondToken", "password", title: "Bond local token", required: true
        input "speedCount", "number", title: "Number of fan speeds for all fans (blank = what Bond reports for each fan)", range: "1..10"
        input "pressDelay", "number", title: "Pause between button presses (ms)", defaultValue: 750, range: "200..5000"
        input "syncMinutes", "enum", title: "Read Bond's state every", defaultValue: "1",
              options: ["0": "Never", "1": "1 minute", "5": "5 minutes", "15": "15 minutes"]
        input "logEnable", "bool", title: "Debug logging", defaultValue: true
    }
}

def installed() { sendEvent(name: "status", value: "enter IP and token, then Save Preferences") }

def updated() { discover() }

def refresh() { fans().each { it.refresh() } }

// Find Bond ceiling fans and create (or refresh) a device for each.
def discover() {
    if (!bondIp || !bondToken) { log.warn "Set the Bond IP and token first"; return }
    Map list = bondGet("/v2/devices")
    if (list == null) { sendEvent(name: "status", value: "can't reach Bond: check IP and token"); return }

    int added = 0, kept = 0
    list.keySet().findAll { !it.startsWith("_") }.each { id ->
        Map info = bondGet("/v2/devices/${id}") ?: [:]
        String name = info.name ?: "Bond ${id}"
        if (info.type != "CF") { log.info "Skipping '${name}': not a ceiling fan (type ${info.type})"; return }
        Map cmds = bondGet("/v2/devices/${id}/commands") ?: [:]
        if (!cmds.keySet().any { !it.startsWith("_") }) { log.info "Skipping '${name}': no remote buttons stored in Bond"; return }

        String dni = "bondseq-${id}"
        def fan = getChildDevice(dni)
        if (!fan) {
            try {
                fan = addChildDevice("speeder2000", "Bond Sequenced Fan", dni, [name: name, label: name, isComponent: false])
            } catch (e) {
                log.error "Could not create '${name}': is the Bond Sequenced Fan driver installed? (${e.message})"
                return
            }
            fan.updateDataValue("bondDeviceId", id)
            added++
            log.info "Added '${name}'"
        } else {
            kept++
        }
        fan.configure()   // reads its buttons, creates its light, applies the sync setting
    }
    sendEvent(name: "fans", value: fans().size())
    sendEvent(name: "status", value: "found ${added + kept} fans (${added} new)")
    log.info "Discovery done: ${added} added, ${kept} already present"
}

/* ---------------- called by the fan devices ---------------- */

def bridgeIp()          { bondIp }
def bridgeToken()       { bondToken }
def bridgePressDelay()  { pressDelay ?: 750 }
def bridgeSyncMinutes() { syncMinutes ?: "1" }
def bridgeSpeedCount()  { speedCount }

def lightFor(String fanDni) { getChildDevice("${fanDni}-light") }

// type: "Generic Component Dimmer" for dimmable lights, "Generic Component Switch" otherwise.
// An existing light of the wrong type is replaced, keeping its name.
def ensureLight(fan, String type = "Generic Component Switch") {
    String dni = "${fan.deviceNetworkId}-light"
    def c = getChildDevice(dni)
    if (c && c.typeName == type) return
    String label = c?.label ?: "${fan.displayName} Light"
    if (c) { log.info "Replacing '${label}' with a ${type}"; deleteChildDevice(dni) }
    addChildDevice("hubitat", type, dni, [name: label, label: label, isComponent: false])
}

/* ---------------- light devices (Generic Component Switch / Dimmer) ---------------- */

def componentOn(cd)      { fanOf(cd)?.lightOn() }
def componentOff(cd)     { fanOf(cd)?.lightOff() }
def componentRefresh(cd) { fanOf(cd)?.refresh() }
def componentSetLevel(cd, level, duration = null) { fanOf(cd)?.setLightLevel(level) }
def componentStartLevelChange(cd, direction)      { fanOf(cd)?.startLightLevelChange(direction) }
def componentStopLevelChange(cd)                  { fanOf(cd)?.stopLightLevelChange() }

private def fanOf(cd) { getChildDevice(cd.deviceNetworkId.replaceAll(/-light$/, "")) }

/* ---------------- helpers ---------------- */

private List fans() { getChildDevices().findAll { !it.deviceNetworkId.endsWith("-light") } }

private Map bondGet(String path) {
    Map res = null
    try {
        httpGet([uri: "http://${bondIp}", path: path, headers: ["BOND-Token": bondToken], timeout: 10]) { resp -> res = resp.data as Map }
    } catch (e) {
        log.error "Bond GET ${path} failed: ${e.message}"
    }
    return res
}
