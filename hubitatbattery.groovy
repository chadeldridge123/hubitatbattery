definition(
    name: "Battery Monitor",
    namespace: "cse",
    author: "cse",
    description: "Easy Battery Monitor: low and silent battery devices, per-device alerts, quiet hours, snooze, status page",
    category: "My Apps",
    iconUrl: "",
    iconX2Url: "",
    importUrl: "https://raw.githubusercontent.com/chadeldridge123/hubitatbattery/main/hubitatbattery.groovy",
    documentationLink: "https://github.com/chadeldridge123/hubitatbattery",
    version: "1.10.0"
)

// v1.10.0 (2026-12-05): status section, quiet hours / modes, check-interval choice list (+ daily time), snooze,
//   switch on while anything is low, fast-drop warning, battery-replaced log.
// v1.9.x: silent-device alert, per-device thresholds and alerts, debug log switch, rename to Easy Battery Monitor.

preferences {
    page(name: "mainPage")
}

def mainPage() {
    dynamicPage(name: "mainPage", title: "Easy Battery Monitor v1.10.0", install: true, uninstall: true) {
        section("Status") {
            paragraph statusTable()
        }
        section("Name") {
            label title: "App name", required: false, defaultValue: "Easy Battery Monitor"
        }
        section("Alert settings") {
            input "alertThreshold", "number", title: "Default low-battery threshold (%)", required: true, defaultValue: 20
            input "notificationDevices", "capability.notification", title: "Notification devices", multiple: true, required: true
            input "checkEvery", "enum", title: "Check", required: true, defaultValue: "1440", submitOnChange: true,
                options: ["60": "Every hour", "180": "Every 3 hours", "360": "Every 6 hours", "720": "Every 12 hours", "1440": "Once a day"]
            if ((checkEvery ?: "1440") == "1440") {
                input "checkTime", "time", title: "Daily check time", required: false, defaultValue: "09:00"
            }
            input "staleHours", "number", title: "Alert when a device has not reported for (hours, 0 = off)", required: true, defaultValue: 24
            input "reminderHours", "number", title: "Repeat an alert for the same device every (hours, 0 = never)", required: true, defaultValue: 24
            input "dropPct", "number", title: "Warn when a battery falls this many % within 7 days (0 = off)", required: true, defaultValue: 20
            input "notifyRecovered", "bool", title: "Notify when a device is OK again", defaultValue: false
        }
        section("Quiet time (alerts are held, then sent when it ends)") {
            input "quietStart", "time", title: "Quiet from", required: false
            input "quietEnd", "time", title: "Quiet until", required: false
            input "quietModes", "mode", title: "Also quiet in these modes", multiple: true, required: false
        }
        section("Devices with the default threshold") {
            input "batteryDevices", "capability.battery", title: "Select devices", multiple: true, required: false
        }
        section("Devices with their own threshold") {
            input "customThresholdDevices", "capability.battery", title: "Select devices", multiple: true, required: false, submitOnChange: true
            customThresholdDevices?.sort { it.displayName }?.each { d ->
                input "thr_${d.id}", "number", title: "${d.displayName} threshold (%)", required: false, defaultValue: alertThreshold ?: 20
            }
        }
        section("Snooze (no alerts for these devices for a while)") {
            input "snoozeDevices", "capability.battery", title: "Snooze devices", multiple: true, required: false
            input "snoozeDays", "number", title: "For how many days", required: false, defaultValue: 7
        }
        section("Switch while anything needs attention") {
            input "lowSwitches", "capability.switch", title: "Turn these on while a device is low, silent or dropping fast (off when all OK)", multiple: true, required: false
        }
        section("Actions and logging") {
            input "triggerNow", "bool", title: "Run battery check now?", defaultValue: false, submitOnChange: true
            input "logEnable", "bool", title: "Debug logging (turns itself off after 30 minutes)", defaultValue: false
        }
    }
}

def installed() {
    log.info "Installed"
    initialize()
}

def updated() {
    log.info "Updated"
    unschedule()
    unsubscribe()
    migrateOldSettings()
    initialize()
}

def initialize() {
    runIn(3, "fixLabel")   // the hub fills an empty name with the type name after Done; set ours a moment later
    ["alerted", "snoozeUntil", "hist", "replaced"].each { if (state[it] == null) state[it] = [:] }
    if (state.pending == null) state.pending = []
    state.remove("lastNotificationTime")
    if (logEnable) runIn(1800, "logsOff")
    updateSnoozes()
    validateDeviceSelections()
    scheduleChecks()
    if (quietEnd) schedule(cronAt(quietEnd, "07:00"), "flushPending")
    if (triggerNow) {
        app.updateSetting("triggerNow", [value: false, type: "bool"])
        checkBatteryLevels()
    }
}

def fixLabel() {
    if (!app.label || app.label in ["Battery Monitor - CSE", "Battery Monitor"]) {
        app.updateLabel("Easy Battery Monitor")
        log.info "App name set to Easy Battery Monitor"
    }
}

def logsOff() {
    log.info "Debug logging turned off"
    app.updateSetting("logEnable", [value: false, type: "bool"])
}

def logDebug(msg) {
    if (logEnable) log.debug msg
}

// ---- settings from older versions ----
def migrateOldSettings() {
    // v1.8: custom thresholds as a comma list in device order -> per-device boxes
    if (customThresholdValues && customThresholdDevices) {
        def values = customThresholdValues.split(",").collect { it.trim() }
        customThresholdDevices.eachWithIndex { d, idx ->
            if (idx < values.size() && values[idx].isNumber() && settings["thr_${d.id}"] == null) {
                app.updateSetting("thr_${d.id}", [value: values[idx].toInteger(), type: "number"])
                log.info "Migrated threshold ${values[idx]}% for ${d.displayName} - check it on the app page"
            }
        }
    }
    app.removeSetting("customThresholdValues")
    app.removeSetting("alertCooldownMinutes")
    // v1.9: free-typed minutes -> nearest choice
    if (checkInterval != null && checkEvery == null) {
        def m = toInt(checkInterval) ?: 1440
        def pick = [60, 180, 360, 720, 1440].min { Math.abs(it - m) }
        app.updateSetting("checkEvery", [value: pick.toString(), type: "enum"])
        log.info "Check interval ${m} min -> ${pick} min"
    }
    app.removeSetting("checkInterval")
}

def validateDeviceSelections() {
    if (batteryDevices && customThresholdDevices) {
        def dup = batteryDevices*.id.intersect(customThresholdDevices*.id)
        if (dup) log.warn "Devices ${dup} are in both lists; their own threshold is used."
    }
    if (!batteryDevices && !customThresholdDevices) log.warn "No devices selected to monitor."
}

def scheduleChecks() {
    def m = toInt(checkEvery) ?: 1440
    if (m >= 1440) {
        schedule(cronAt(checkTime, "09:00"), "checkBatteryLevels")
        log.info "Battery check once a day"
    } else {
        def h = (m / 60).toInteger()
        schedule("0 0 0/${h} * * ?", "checkBatteryLevels")
        log.info "Battery check every ${h} hour(s)"
    }
}

// daily cron from a time input ("2026-12-05T09:00:00.000-0500") or "HH:mm"
def cronAt(t, fallback) {
    def m = (t ?: fallback).toString() =~ /(?:T|^)(\d{1,2}):(\d{2})/
    if (!m.find()) m = fallback =~ /^(\d{1,2}):(\d{2})/
    if (!m.find(0)) return "0 0 9 * * ?"
    return "0 ${m.group(2).toInteger()} ${m.group(1).toInteger()} * * ?"
}

// ---- devices ----
def monitored() {
    def customIds = customThresholdDevices ? (customThresholdDevices*.id as Set) : ([] as Set)
    def list = []
    batteryDevices?.each { d -> if (!customIds.contains(d.id)) list << [dev: d, thr: toInt(alertThreshold)] }
    customThresholdDevices?.each { d -> list << [dev: d, thr: thresholdFor(d)] }
    return list
}

def thresholdFor(d) {
    def t = toInt(settings["thr_${d.id}"])
    return (t != null) ? t : toInt(alertThreshold)
}

// snooze: a device newly put in the list gets now + snoozeDays; expired ones leave the list
def updateSnoozes() {
    def until = state.snoozeUntil ?: [:]
    def selected = snoozeDevices ? snoozeDevices*.id.collect { it.toString() } : []
    def days = toInt(snoozeDays) ?: 7
    selected.each { id -> if (!until[id]) until[id] = now() + days * 86400000L }
    until.keySet().findAll { !selected.contains(it) }.each { until.remove(it) }
    def expired = until.findAll { id, t -> (t as Long) <= now() }.keySet() as List
    if (expired) {
        expired.each { until.remove(it) }
        app.updateSetting("snoozeDevices", [type: "capability.battery", value: selected - expired])
        log.info "Snooze ended for device(s) ${expired}"
    }
    state.snoozeUntil = until
}

def isSnoozed(id) {
    def t = (state.snoozeUntil ?: [:])[id.toString()]
    return t != null && (t as Long) > now()
}

// ---- the check ----
def checkBatteryLevels() {
    logDebug "Checking battery levels..."
    updateSnoozes()
    def problems = [:]   // key -> text
    def names = [:]
    monitored().each { e ->
        def id = e.dev.id.toString()
        names[id] = e.dev.displayName
        names[id + "-drop"] = e.dev.displayName
        def level = toInt(e.dev.currentValue("battery"))
        if (level != null) trackHistory(e.dev, level)
        if (isSnoozed(id)) return
        def p = checkDevice(e.dev, e.thr, level)
        if (p) problems[id] = p
        def drop = fastDrop(id)
        if (drop) problems[id + "-drop"] = "${e.dev.displayName}: dropped ${drop}% in under 7 days (bad battery or device retrying?)"
    }
    setSwitches(!problems.isEmpty())
    sendAlerts(problems, names)
}

// returns a problem text or null
def checkDevice(d, threshold, level) {
    def stale = toInt(staleHours) ?: 0
    if (stale > 0) {
        def last = d.getLastActivity()
        if (last == null || (now() - last.time) > stale * 3600000L) {
            def ago = last ? "${((now() - last.time) / 3600000L).toInteger()} h" : "never"
            return "${d.displayName}: no report for ${ago} (battery may be dead)"
        }
    }
    if (level == null) {
        log.warn "${d.displayName} returned an invalid battery level: ${d.currentValue('battery')}"
        return null
    }
    logDebug "${d.displayName}: ${level}% (threshold: ${threshold}%)"
    return (threshold != null && level < threshold) ? "${d.displayName}: ${level}% (threshold ${threshold}%)" : null
}

// history: one sample per 12 h, 8 days kept; a jump of 30+ points to 90%+ = battery replaced
def trackHistory(d, level) {
    def id = d.id.toString()
    def hist = state.hist ?: [:]
    def h = (hist[id] ?: []) as List
    def last = h ? h[-1] : null
    if (last && level >= 90 && level - (last[1] as Integer) >= 30) {
        def rep = state.replaced ?: [:]
        rep[id] = now()
        state.replaced = rep
        h = []
        log.info "${d.displayName}: battery replaced (${last[1]}% -> ${level}%)"
    }
    if (!h || now() - (h[-1][0] as Long) >= 12 * 3600000L) h << [now(), level]
    hist[id] = h.findAll { now() - (it[0] as Long) <= 8 * 86400000L }
    state.hist = hist
}

def fastDrop(id) {
    def pct = toInt(dropPct) ?: 0
    if (pct <= 0) return null
    def h = ((state.hist ?: [:])[id] ?: []).findAll { now() - (it[0] as Long) <= 7 * 86400000L }
    if (h.size() < 2) return null
    def fall = (h*.getAt(1).collect { it as Integer }.max()) - (h[-1][1] as Integer)
    return fall >= pct ? fall : null
}

def setSwitches(on) {
    if (!lowSwitches) return
    lowSwitches.each { s ->
        if (on && s.currentValue("switch") != "on") s.on()
        if (!on && s.currentValue("switch") != "off") s.off()
    }
}

// ---- alerts ----
def isQuiet() {
    if (quietModes && quietModes.contains(location.mode)) return true
    if (quietStart && quietEnd) {
        return timeOfDayIsBetween(toDateTime(quietStart), toDateTime(quietEnd), new Date(), location.timeZone)
    }
    return false
}

// alert once per problem when it starts, then every reminderHours while it stays
def sendAlerts(problems, names) {
    def nowMs = now()
    def remindMs = (toInt(reminderHours) ?: 0) * 3600000L
    def alerted = state.alerted ?: [:]
    def lines = []
    problems.each { key, text ->
        def last = alerted[key]
        if (last == null || (remindMs > 0 && nowMs - (last as Long) >= remindMs)) {
            lines << text
            alerted[key] = nowMs
        }
    }
    alerted.keySet().findAll { !problems.containsKey(it) }.each { key ->
        alerted.remove(key)
        if (notifyRecovered && names[key] && !key.endsWith("-drop") && !isSnoozed(key)) lines << "${names[key]}: OK again"
    }
    state.alerted = alerted
    if (!lines) {
        logDebug "Nothing new to report (${problems.size()} open problem(s) already alerted)."
        return
    }
    if (isQuiet()) {
        state.pending = ((state.pending ?: []) + lines).unique()
        logDebug "Quiet time: holding ${lines.size()} line(s)"
        return
    }
    deliver(((state.pending ?: []) + lines).unique())
}

def flushPending() {
    if (state.pending && !isQuiet()) deliver(state.pending)
}

def deliver(lines) {
    state.pending = []
    def message = "${app.label ?: 'Easy Battery Monitor'}:\n" + lines.join("\n")
    logDebug "Sending: ${message}"
    if (notificationDevices) notificationDevices.each { it.deviceNotification(message) }
    else log.warn "No notification devices configured - alert not sent."
}

// ---- status section on the app page ----
def statusTable() {
    def rows = monitored().sort { it.dev.displayName }
    if (!rows) return "No devices selected yet."
    def fmt = { Long t -> t ? new Date(t).format("MMM d HH:mm", location.timeZone) : "-" }
    def html = "<table style='width:100%;border-collapse:collapse;font-size:0.9em'>" +
        "<tr style='text-align:left;border-bottom:1px solid #999'><th>Device</th><th>Battery</th><th>Last report</th>" +
        "<th>Alert at</th><th>Status</th><th>Replaced</th></tr>"
    rows.each { e ->
        def d = e.dev, id = d.id.toString()
        def level = toInt(d.currentValue("battery"))
        def last = d.getLastActivity()
        def stale = toInt(staleHours) ?: 0
        def status, color
        if (isSnoozed(id)) { status = "snoozed to ${fmt(state.snoozeUntil[id] as Long)}"; color = "#888" }
        else if (stale > 0 && (last == null || now() - last.time > stale * 3600000L)) { status = "SILENT"; color = "#c00" }
        else if (level != null && e.thr != null && level < e.thr) { status = "LOW"; color = "#c00" }
        else if (fastDrop(id)) { status = "dropping fast"; color = "#d80" }
        else { status = "OK"; color = "#080" }
        html += "<tr style='border-bottom:1px solid #ddd'><td>${d.displayName}</td><td>${level != null ? level + '%' : '?'}</td>" +
            "<td>${fmt(last?.time)}</td><td>${e.thr}%</td><td style='color:${color};font-weight:bold'>${status}</td>" +
            "<td>${fmt((state.replaced ?: [:])[id] as Long)}</td></tr>"
    }
    def pend = state.pending ? "<br>${state.pending.size()} alert line(s) held for quiet time." : ""
    return html + "</table>" + pend
}

def toInt(v) {
    if (v == null) return null
    try {
        return new BigDecimal(v.toString().trim()).intValue()
    } catch (e) {
        return null
    }
}
