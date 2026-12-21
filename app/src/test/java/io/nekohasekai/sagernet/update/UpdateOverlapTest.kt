package io.nekohasekai.sagernet.update

import io.nekohasekai.sagernet.database.SettingsRegistry
import io.nekohasekai.sagernet.simple.telemetry.SnapshotLabels
import io.nekohasekai.sagernet.simple.telemetry.SnapshotType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UpdateOverlapTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun progressWhileCleanupOwnsLocalMutex() = runBlocking {
        val files = UpdateFiles(temp.root)
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cleanup = launch {
            files.exclusive {
                held.complete(Unit)
                release.await()
            }
        }
        held.await()
        val first = CompletableDeferred<Long>()
        val next = CompletableDeferred<Long>()
        val part = File(temp.root, "one.part.apk")
        part.writeText("a")
        val manual = launch {
            files.exclusive(files.observeProgress("one", 4) {
                if (!first.complete(it)) next.complete(it)
            }) { fail("Manual request entered before cleanup finished") }
        }
        withTimeout(5000) {
            assertEquals(1L, first.await())
            part.appendText("bc")
            assertEquals(3L, next.await())
        }
        manual.cancelAndJoin()
        release.complete(Unit)
        cleanup.join()
        files.exclusive { assertEquals("abc", part.readText()) }
    }

    @Test fun historyAndRecreationDoNotReplayActions() {
        assertNull(InstallRequest.resolve(true, false, null, false, "ready", null))
        assertNull(InstallRequest.resolve(true, false, null, false, null, "manual"))
        assertNull(InstallRequest.resolve(false, true, null, false, "old", "old"))
        assertEquals(InstallRequest("pending", true, false),
            InstallRequest.resolve(false, true, "pending", true, "old", null))
    }

    @Test fun onlyNotificationActionsApplySkipPolicy() {
        assertEquals(InstallRequest("new", true, true),
            InstallRequest.resolve(false, false, null, false, "new", null))
        assertEquals(InstallRequest("manual", true, false),
            InstallRequest.resolve(false, false, null, false, "manual", "manual"))
        assertEquals(InstallRequest("manual", false, false),
            InstallRequest.resolve(false, false, null, false, null, "manual"))
    }

    @Test fun entryEnqueuesSilently() {
        assertTrue(UpdateCache.Check.ENTRY.prefetch)
        assertFalse(UpdateCache.Check.ENTRY.notifyAvailable)
        assertTrue(UpdateCache.Check.SCHEDULED.notifyAvailable)
        assertTrue(UpdateCache.Check.SCHEDULED.prefetch)
        assertFalse(UpdateCache.Check.MANUAL.prefetch)
    }

    @Test fun desktopRestoreKeepsWifiPreference() {
        assertTrue("updateWifi" in SettingsRegistry.ANDROID_KEYS)
        val rule = requireNotNull(SnapshotLabels.ruleOf("updateWifi"))
        assertEquals(SnapshotType.BOOL, rule.type)
        assertEquals(true, rule.default)
    }
}
