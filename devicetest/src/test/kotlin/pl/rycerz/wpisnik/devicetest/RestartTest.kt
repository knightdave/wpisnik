package pl.rycerz.wpisnik.devicetest

import org.junit.Assert.*
import org.junit.Test

class RestartTest {
    private class Device(val polls: String = "rc=1", val proc: String = "gone", val next: String = "43\nrc=0") {
        val events = mutableListOf<String>()
        var pauses = 0

        fun restart() = restartApp({ command ->
            val first = events.isEmpty()
            events += command
            when {
                command.startsWith("pidof ") -> when {
                    first -> "42\nrc=0"
                    "launch" in events -> next
                    else -> polls
                }
                command.startsWith("am force-stop ") -> ""
                command.contains("/proc/42") -> proc
                else -> error("unexpected command")
            }
        }, { events += "launch" }, { assertEquals(250L, it); pauses++ })
    }

    @Test fun aVerifiedRestartPasses() {
        val device = Device()
        assertNull(device.restart())
        assertEquals(listOf("pidof", "am", "pidof", "if", "launch", "pidof"),
            device.events.map { it.substringBefore(' ') })
    }

    @Test fun anOldProcessThatSurvivesTheForceStopFails() {
        val device = Device(polls = "42\nrc=0")
        assertEquals("old-alive", device.restart())
        assertFalse("launch" in device.events)
        assertEquals(39, device.pauses)
    }

    @Test fun aProcEntryStillThereFails() {
        val device = Device(proc = "alive")
        assertEquals("old-alive", device.restart())
        assertFalse("launch" in device.events)
    }

    @Test fun theSameProcessAfterRelaunchFails() =
        assertEquals("same-process", Device(next = "42\nrc=0").restart())

    @Test fun aFailedQueryFails() {
        val device = Device(polls = "error")
        assertEquals("query", device.restart())
        assertFalse("launch" in device.events)
    }

    @Test fun scheduledWorkCanHaveAWorkerTagAndNamespaceBeforeThePackage() {
        val service = "androidx.work.impl.background.systemjob.SystemJobService"
        // The same service as printed by JobScheduler on Android 13 and 17.
        val older = "JOB #u0a126/18: 261d113 $APP_PACKAGE/$service"
        val prefix = "JOB androidx.work.systemjobscheduler:u0a156/3: 43c0ce5 " +
            "#OutboxWakeWorker#@androidx.work.systemjobscheduler@"
        val entry = "$prefix$APP_PACKAGE/$service"
        val jobs = appJobs("""
            Registered jobs:
              $older
              $entry
              ${prefix}another.$APP_PACKAGE/$service
              $prefix$APP_PACKAGE.devicetest/$service
              Service: $APP_PACKAGE/$service
        """.trimIndent())
        assertEquals(listOf(older, entry), jobs)
    }

    @Test fun scheduledWorkCanHaveANamespace() {
        val normal = "JOB #u0a112/4: $APP_PACKAGE/.Worker"
        val named = "JOB androidx.work.systemjobscheduler:u0a112/5: $APP_PACKAGE/.Worker"
        val jobs = appJobs("""
            Registered jobs:
              $normal
              $named
              JOB #u0a111/6: $APP_PACKAGE.devicetest/.Other
              JOB #u0a111/7: another.$APP_PACKAGE/.Other
              Service: $APP_PACKAGE/.Worker
        """.trimIndent())
        assertEquals(listOf(normal, named), jobs)
    }
}
