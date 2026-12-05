definition(
    name: "Battery Monitor",
    namespace: "cse",
    author: "cse",
    description: "Monitors battery levels and silent devices; alerts once per device with a daily reminder",
    category: "My Apps",
    iconUrl: "",
    iconX2Url: "",
    importUrl: "https://raw.githubusercontent.com/chadeldridge123/hubitatbattery/main/hubitatbattery.groovy",
    documentationLink: "https://github.com/chadeldridge123/hubitatbattery",
    version: "1.9.2"
)

// v1.9 (2026-12-05): silent-device alert, one threshold box per device, per-device alerts + reminder,
// debug logging switch (auto-off 30 min), threshold 0 honoured, uneven cron intervals, decimal readings.

preferences {
    page(name: "mainPage")
}

def mainPage() {
    dynamicPage(name: "mainPage", title: "Easy Battery Monitor v1.9.2", install: true, uninstall: true) {
        section("Name") {
            label title: "App name", required: false, defaultValue: "Easy Battery Monitor"
        }
        section("Alert settings") {
            input "alertThreshold", "number", title: "Default low-battery threshold (%)", required: true, defaultValue: 20
            input "notificationDevices", "capability.notification", title: "Notification devices", multiple: true, required: true
            input "checkInterval", "number", title: "Check every (minutes)", required: true, defaultValue: 30
            input "staleHours", "number", title: "Alert when a device has not reported for (hours, 0 = off)", required: true, defaultValue: 24
            input "reminderHours", "number", title: "Repeat an alert for the same device every (hours, 0 = never)", required: true, defaultValue: 24
            input "notifyRecovered", "bool", title: "Notify when a device is OK again", defaultValue: false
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
    migrateOldThresholds()
    initialize()
}

def initialize() {
    def interval = toInt(checkInterval) ?: 30
    if (interval < 1) {
        log.warn "checkInterval must be at least 1 minute. Using 30."
        interval = 30
    }
    // App name: the hub fills an empty name box with the type name ("Battery Monitor") after Done, so set ours a
    // moment later. A name you typed yourself is kept.
    runIn(3, "fixLabel")
    if (state.alerted == null) state.alerted = [:]
    state.remove("lastNotificationTime")   // v1.8 global cooldown, no longer used
    if (logEnable) runIn(1800, "logsOff")
    validateDeviceSelections()
    scheduleCheckBatteryLevels(interval)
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

// v1.8 kept custom thresholds as a comma list in the order of the selected devices; copy them once into the
// per-device boxes (only where a box is still empty), then drop the old setting.
def migrateOldThresholds() {
    if (!customThresholdValues || !customThresholdDevices) return
    def values = customThresholdValues.split(",").collect { it.trim() }
    customThresholdDevices.eachWithIndex { d, idx ->
        if (idx < values.size() && values[idx].isNumber() && settings["thr_${d.id}"] == null) {
            app.updateSetting("thr_${d.id}", [value: values[idx].toInteger(), type: "number"])
            log.info "Migrated threshold ${values[idx]}% for ${d.displayName} - check it on the app page"
        }
    }
    app.removeSetting("customThresholdValues")
    app.removeSetting("alertCooldownMinutes")
}

def validateDeviceSelections() {
    if (batteryDevices && customThresholdDevices) {
        def dup = batteryDevices*.id.intersect(customThresholdDevices*.id)
        if (dup) log.warn "Devices ${dup} are in both lists; their own threshold is used."
    }
    if (!batteryDevices && !customThresholdDevices) log.warn "No devices selected to monitor."
}

def scheduleCheckBatteryLevels(interval) {
    state.useRunIn = false
    if (interval < 60 && 60 % interval == 0) {
        schedule("0 0/${interval} * * * ?", "checkBatteryLevels")
        log.info "Battery check every ${interval} minute(s) via cron."
    } else if (interval % 60 == 0 && interval <= 1440 && 24 % (interval / 60).toInteger() == 0) {
        def hours = (interval / 60).toInteger()
        // 1440 min: "0/24" is not a valid hour step (the v1.8 bug that forced 1439), so daily = midnight
        schedule(hours == 24 ? "0 0 0 * * ?" : "0 0 0/${hours} * * ?", "checkBatteryLevels")
        log.info "Battery check every ${hours} hour(s) via cron."
    } else {
        // intervals that don't divide the hour/day evenly: runIn, re-armed after each run
        state.useRunIn = true
        runIn(interval * 60, "checkBatteryLevels")
        log.info "Battery check in ${interval} minute(s) via runIn."
    }
    state.checkIntervalSeconds = interval * 60
}

def thresholdFor(d) {
    def t = toInt(settings["thr_${d.id}"])
    return (t != null) ? t : toInt(alertThreshold)
}

def checkBatteryLevels() {
    logDebug "Checking battery levels..."
    def customIds = customThresholdDevices ? (customThresholdDevices*.id as Set) : ([] as Set)
    def devices = []
    batteryDevices?.each { d ->
        if (customIds.contains(d.id)) logDebug "Skipping ${d.displayName} in default list (own threshold)."
        else devices << [dev: d, thr: toInt(alertThreshold)]
    }
    customThresholdDevices?.each { d -> devices << [dev: d, thr: thresholdFor(d)] }

    def problems = [:]   // device id -> text
    devices.each { e ->
        def p = checkDevice(e.dev, e.thr)
        if (p) problems[e.dev.id.toString()] = p
    }
    sendAlerts(problems, devices.collectEntries { [(it.dev.id.toString()): it.dev.displayName] })

    if (state.useRunIn) runIn(state.checkIntervalSeconds, "checkBatteryLevels")
}

// returns a problem text or null
def checkDevice(d, threshold) {
    def stale = toInt(staleHours) ?: 0
    if (stale > 0) {
        def last = d.getLastActivity()
        if (last == null || (now() - last.time) > stale * 3600000L) {
            def ago = last ? "${((now() - last.time) / 3600000L).toInteger()} h" : "never"
            return "${d.displayName}: no report for ${ago} (battery may be dead)"
        }
    }
    def raw = d.currentValue("battery")
    def level = toInt(raw)
    if (level == null) {
        log.warn "${d.displayName} returned an invalid battery level: ${raw}"
        return null
    }
    logDebug "${d.displayName}: ${level}% (threshold: ${threshold}%)"
    return (threshold != null && level < threshold) ? "${d.displayName}: ${level}% (threshold ${threshold}%)" : null
}

// alert once per device when it becomes a problem, then every reminderHours while it stays one
def sendAlerts(problems, names) {
    def nowMs = now()
    def remindMs = (toInt(reminderHours) ?: 0) * 3600000L
    def alerted = state.alerted ?: [:]
    def lines = []
    problems.each { id, text ->
        def last = alerted[id]
        if (last == null || (remindMs > 0 && nowMs - (last as Long) >= remindMs)) {
            lines << text
            alerted[id] = nowMs
        }
    }
    def recovered = alerted.keySet().findAll { !problems.containsKey(it) }
    recovered.each { id ->
        alerted.remove(id)
        if (notifyRecovered && names[id]) lines << "${names[id]}: OK again"
    }
    state.alerted = alerted
    if (!lines) {
        logDebug "Nothing new to report (${problems.size()} device(s) already alerted)."
        return
    }
    def message = "${app.label ?: 'Easy Battery Monitor'}:\n" + lines.join("\n")
    logDebug "Sending: ${message}"
    if (notificationDevices) notificationDevices.each { it.deviceNotification(message) }
    else log.warn "No notification devices configured - alert not sent."
}

def toInt(v) {
    if (v == null) return null
    try {
        return new BigDecimal(v.toString().trim()).intValue()
    } catch (e) {
        return null
    }
}
