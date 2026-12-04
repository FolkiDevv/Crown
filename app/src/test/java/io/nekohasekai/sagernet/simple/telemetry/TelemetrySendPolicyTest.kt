package io.nekohasekai.sagernet.simple.telemetry

import androidx.work.WorkInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a trigger does to the one-time "send now" work (add-proactive-telemetry C6, design D6), and what counts as
 * coming to the foreground.
 */
class TelemetrySendPolicyTest {

    @Test
    fun aDueTriggerIsNotSwallowedByARunWaitingInItsBackoff() {
        // A failed send waits 1 … 32 minutes: the foreground (or a subscription appearing) replaces that wait.
        assertEquals(SendPolicy.Choice.REPLACE, SendPolicy.choose(SendTrigger.DUE, SendWork.BACKOFF))
        // A run that is running or not yet run sends what is queued: kept.
        assertEquals(SendPolicy.Choice.KEEP, SendPolicy.choose(SendTrigger.DUE, SendWork.RUNNING))
        assertEquals(SendPolicy.Choice.KEEP, SendPolicy.choose(SendTrigger.DUE, SendWork.PENDING))
        assertEquals(SendPolicy.Choice.KEEP, SendPolicy.choose(SendTrigger.DUE, SendWork.NONE))
    }

    @Test
    fun theFarewellIsNeverQueuedBehindAnotherRun() {
        for (work in SendWork.entries) {
            assertEquals("farewell over $work", SendPolicy.Choice.REPLACE, SendPolicy.choose(SendTrigger.RESTART, work))
        }
    }

    @Test
    fun theVolumeTriggerNeverCutsAPauseShort() {
        for (work in SendWork.entries) {
            assertEquals("500 events over $work", SendPolicy.Choice.KEEP, SendPolicy.choose(SendTrigger.QUEUE, work))
        }
    }

    @Test
    fun theBackgroundProcessRegistersTheHourlyJobToo() {
        // After an update only :bg starts; a tile or autostart user may not open the UI for days.
        assertTrue(SendPolicy.periodicOnStart("bg", enabled = true, farewell = false))
        assertTrue(SendPolicy.periodicOnStart("ui", enabled = true, farewell = false))
        assertTrue(SendPolicy.periodicOnStart("bg", enabled = false, farewell = true))
        assertFalse(SendPolicy.periodicOnStart("bg", enabled = false, farewell = false))
        assertFalse(SendPolicy.periodicOnStart("watch", enabled = true, farewell = false))
        assertFalse(SendPolicy.periodicOnStart(null, enabled = true, farewell = false))
    }

    @Test
    fun theWorkStateIsReadFromWorkManager() {
        assertEquals(SendWork.NONE, SendPolicy.view(emptyList()))
        assertEquals(SendWork.NONE, SendPolicy.view(listOf(WorkInfo.State.SUCCEEDED to 3, WorkInfo.State.CANCELLED to 0)))
        assertEquals(SendWork.PENDING, SendPolicy.view(listOf(WorkInfo.State.ENQUEUED to 0)))
        assertEquals(SendWork.PENDING, SendPolicy.view(listOf(WorkInfo.State.BLOCKED to 0)))
        assertEquals(SendWork.BACKOFF, SendPolicy.view(listOf(WorkInfo.State.ENQUEUED to 2)))
        assertEquals(SendWork.RUNNING, SendPolicy.view(listOf(WorkInfo.State.ENQUEUED to 2, WorkInfo.State.RUNNING to 0)))
    }

    @Test
    fun aRotationIsNoComingToTheForeground() {
        val foreground = SendPolicy.Foreground()
        assertTrue("the app opens", foreground.started())
        // A rotation: the old activity stops for a configuration change, the new one starts.
        foreground.stopped(changingConfigurations = true)
        assertFalse("rotation", foreground.started())
        // Another screen of the app over the first: no coming to the foreground either.
        assertFalse(foreground.started())
        foreground.stopped(changingConfigurations = false)
        // Home, then back.
        foreground.stopped(changingConfigurations = false)
        assertTrue("back from home", foreground.started())
        // A rotation of the second of two screens leaves the first stopped: still no coming to the foreground.
        assertFalse(foreground.started())
        foreground.stopped(changingConfigurations = false)
        foreground.stopped(changingConfigurations = true)
        assertFalse(foreground.started())
        // An unbalanced stop does not make the count negative.
        foreground.stopped(changingConfigurations = false)
        foreground.stopped(changingConfigurations = false)
        assertTrue(foreground.started())
    }
}
