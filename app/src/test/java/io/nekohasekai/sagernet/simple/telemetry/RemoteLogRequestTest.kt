package io.nekohasekai.sagernet.simple.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The seam of «прислать журнал» (C7 → C8): what the bundle step returns becomes the action's result the way
 * `RemoteChanges.finish` records it: an id is `done` (status `applied`, nothing skipped), none is `unavailable`
 * (`partially_skipped`, `send_log:unavailable`).
 */
class RemoteLogRequestTest {

    private val changeId = "11111111-2222-4333-8444-555555555555"
    private val logId = "0b9f6a2e-6d1c-4f3e-9a8b-7c6d5e4f3a2b"

    /** As `RemoteChanges.finish` maps the seam's answer. */
    private fun result(id: String?) = if (id != null) RemoteChangePlan.DONE else RemoteChangePlan.UNAVAILABLE

    @Test
    fun aBundleMadeIsDone() {
        var asked: String? = null
        val id = RemoteLogRequest.request(changeId) { asked = it; logId }
        assertEquals(changeId, asked)
        assertEquals(logId, id)
        val results = mapOf(RemoteChangeCheck.SEND_LOG to result(id))
        assertEquals(RemoteChangePlan.APPLIED, RemoteChangePlan.status(emptyList(), results))
        assertEquals(emptyList<String>(), RemoteChangePlan.skipped(emptyList(), results))
    }

    @Test
    fun noBundleIsUnavailable() {
        val id = RemoteLogRequest.request(changeId) { null }
        assertNull(id)
        val results = mapOf(RemoteChangeCheck.SEND_LOG to result(id))
        assertEquals(RemoteChangePlan.PARTIALLY_SKIPPED, RemoteChangePlan.status(emptyList(), results))
        assertEquals(listOf("send_log:unavailable"), RemoteChangePlan.skipped(emptyList(), results))
    }

    @Test
    fun aFailingBundleStepIsUnavailableNotAThrow() {
        assertNull(RemoteLogRequest.request(changeId) { throw IllegalStateException("no store") })
    }
}
