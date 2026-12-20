package pl.rycerz.wpisnik.devicetest

internal const val APP_PACKAGE = "pl.rycerz.wpisnik"

/** JobScheduler may put a worker tag and namespace directly before the service owner. */
internal fun appJobs(listing: String): List<String> {
    require("Registered" in listing) { "cannot read scheduled jobs" }
    return listing.lineSequence().map { it.trim() }
        .filter { it.startsWith("JOB ") && (" $APP_PACKAGE/" in it || "@$APP_PACKAGE/" in it) }
        .toList()
}

private val runningPid = Regex("([1-9][0-9]*)\nrc=0")

/** Wait for the old PID to disappear before starting the launcher again. */
internal fun restartApp(sh: (String) -> String, launch: () -> Unit, pause: (Long) -> Unit = Thread::sleep): String? {
    fun query() = sh("pidof $APP_PACKAGE; echo \"rc=\$?\"").trim()
    val old = runningPid.matchEntire(query())?.groupValues?.get(1) ?: return "no-pid"
    if (sh("am force-stop $APP_PACKAGE").isNotBlank()) return "query"
    repeat(40) { round ->
        val response = query()
        if (response == "rc=1") {
            when (sh("if [ -d /proc/$old ]; then echo alive; else echo gone; fi").trim()) {
                "gone" -> {
                    launch()
                    val pid = runningPid.matchEntire(query())?.groupValues?.get(1)
                    return if (pid != null && pid != old) null else "same-process"
                }
                "alive" -> Unit
                else -> return "query"
            }
        } else if (!runningPid.matches(response)) return "query"
        if (round < 39) pause(250)
    }
    return "old-alive"
}
