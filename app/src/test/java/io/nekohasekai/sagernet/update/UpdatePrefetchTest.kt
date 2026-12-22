package io.nekohasekai.sagernet.update

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class UpdatePrefetchTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun manualWaitObservesOnlyChangesToTheOfferedPartial() {
        val seen = mutableListOf<Long>()
        val observe = UpdateFiles(temp.root).observeProgress("current", 10) { seen.add(it) }
        temp.newFile("old.part.apk").writeText("old")
        observe()
        val part = temp.newFile("current.part.apk")
        part.writeText("one")
        observe()
        observe()
        part.appendText("two")
        observe()
        part.delete()
        observe()
        assertEquals(listOf(3L, 6L), seen)
    }

    @Test fun wifiArrivalAndLossRequireEveryCapability() {
        assertFalse(UpdatePolicy.eligible(null))
        assertTrue(UpdatePolicy.wifi(true, true, true, true, true))
        for (missing in 0..4) {
            assertFalse(UpdatePolicy.wifi(missing != 0, missing != 1, missing != 2, missing != 3, missing != 4))
        }
        assertFalse(UpdatePolicy.enabled(false, true, false))
        assertFalse(UpdatePolicy.enabled(true, false, false))
        assertFalse(UpdatePolicy.enabled(true, true, true))
        assertTrue(UpdatePolicy.enabled(true, true, false))
    }

    @Test fun losingEligibilityCancelsEvenAStalledRead() = runBlocking {
        var wifi = true
        var cancelled = false
        val error = runCatching {
            withTimeout(5000) {
                UpdatePolicy.monitor({ if (!wifi) throw IOException() }) {
                    try {
                        wifi = false
                        awaitCancellation()
                    } finally {
                        cancelled = true
                    }
                }
            }
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(cancelled)
    }

    @Test fun lostEligibilityBeforePublicationKeepsOnlyAPartial() = runBlocking {
        val files = UpdateFiles(temp.root)
        files.exclusive {
            val result = runCatching {
                files.prepare("one", 4, { part, _ -> part.writeText("test") }, { throw IOException() }) {}
            }
            assertTrue(result.isFailure)
            assertFalse(files.apk("one").exists())
            val file = files.prepare("one", 4, { _, _ -> fail() }) { assertEquals("test", it.readText()) }
            assertTrue(file.exists())
        }
    }

    @Test fun diskBudgetAndRange() {
        val reserve = 8L * 1024 * 1024
        assertFalse(UpdateFiles.enoughSpace(reserve, 100, 0))
        assertTrue(UpdateFiles.enoughSpace(reserve + 10, 100, 90))
        assertFalse(UpdateFiles.enoughSpace(Long.MAX_VALUE, Long.MAX_VALUE, 0))
        assertEquals(0L, UpdateFiles.resumeAt(200, null, 2, 4))
        assertEquals(2L, UpdateFiles.resumeAt(206, "bytes 2-3/4", 2, 4))
        for (range in listOf(null, "bytes 0-3/4", "bytes 2-4/5")) {
            assertTrue(runCatching { UpdateFiles.resumeAt(206, range, 2, 4) }.exceptionOrNull() is IOException)
        }
    }

    @Test fun oneTransferEvenWhenManualRequestArrivesDuringPrefetch() = runBlocking {
        val files = UpdateFiles(temp.root)
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var transfers = 0
        var checks = 0
        suspend fun request() = files.exclusive {
            files.prepare("one", 4, { part, _ ->
                transfers++
                entered.complete(Unit)
                finish.await()
                part.writeText("test")
            }) {
                checks++
                assertEquals("test", it.readText())
            }
        }
        val worker = async { request() }
        entered.await()
        val manual = async { request() }
        yield()
        assertFalse(manual.isCompleted)
        assertFalse(files.apk("one").exists())
        finish.complete(Unit)
        assertEquals(worker.await(), manual.await())
        assertEquals(1, transfers)
        assertEquals(2, checks)
    }

    @Test fun cancellationRestartAndCacheOnlyInstall() = runBlocking {
        val files = UpdateFiles(temp.root)
        val started = CompletableDeferred<Unit>()
        val worker = launch {
            files.exclusive {
                files.prepare("a", 4, { part, _ ->
                    part.writeText("te")
                    started.complete(Unit)
                    awaitCancellation()
                }) { fail() }
            }
        }
        started.await()
        worker.cancelAndJoin()
        assertFalse(files.apk("a").exists())
        val restarted = UpdateFiles(temp.root)
        restarted.exclusive {
            val apk = restarted.prepare("a", 4, { part, offset ->
                assertEquals(2L, offset)
                part.appendText("st")
            }) { assertEquals("test", it.readText()) }
            assertEquals(apk, restarted.prepare("a", 4, null) { assertEquals("test", it.readText()) })
            apk.writeText("evil")
            assertTrue(runCatching {
                restarted.prepare("a", 4, null) { require(it.readText() == "test") }
            }.isFailure)
            assertFalse(apk.exists())
            assertTrue(runCatching { restarted.prepare("a", 4, null) { fail() } }.isFailure)
        }
    }

    @Test fun supersededAndRejectedAreRemoved() = runBlocking {
        val files = UpdateFiles(temp.root)
        files.exclusive {
            files.apk("old").writeText("test")
            File(temp.root, "old.part.apk").writeText("te")
            assertTrue(runCatching {
                files.prepare("new", 4, { part, _ -> part.writeText("evil") }) { error("signature") }
            }.isFailure)
            assertEquals(listOf("transfer.lock"), temp.root.list()!!.toList())
        }
    }

    @Test fun durableIdentityIncludesManifestAndPlatform() {
        fun offer(hash: String = "a".repeat(64), abi: String = "x86_64", code: Long = 2L) = UpdateChecker.Offer(
            UpdateChecker.Release("v1.1.0", "ignored", "", false, emptyList()), "1.1.0", code, abi,
            UpdateChecker.Asset("test.apk", 4, "https://updates.test/example"),
            UpdateChecker.ManifestAsset("test.apk", 4, hash), null, "notes"
        )
        val stored = UpdateCache.decode(UpdateCache.encode(offer()))
        assertEquals(offer().key, stored.key)
        assertNotEquals("ignored", stored.release.htmlUrl)
        assertNotEquals(offer(code = 3).key, stored.key)
        assertNotEquals(offer(abi = "arm64-v8a").key, stored.key)
        assertNotEquals(offer(hash = "b".repeat(64)).key, stored.key)
        assertTrue(runCatching { UpdateCache.decode("{") }.isFailure)
    }

    @Test fun archiveMustIncludeSelectedAbi() {
        val apk = temp.newFile()
        ZipOutputStream(apk.outputStream()).use {
            it.putNextEntry(ZipEntry("lib/x86_64/libtest.so"))
            it.closeEntry()
        }
        assertTrue(UpdateVerifier.hasNativeCode(apk, "x86_64"))
        assertFalse(UpdateVerifier.hasNativeCode(apk, "x86"))
    }
}
