package com.tlisonbee.mediasync.sync

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncLogTest {
    private val dir = Files.createTempDirectory("sync-log")

    @Test
    fun runsFailuresAndErrorsAreKept() {
        val log = SyncLog(dir.resolve("sync.log"))
        val report = SyncReport().apply {
            pushed = 1
            fail("/Music/a.jpeg", "/Music/a.jpeg", "the server stored this file but didn't read its contents as media")
            warn("/Music/b.flac changed while syncing; it's merged next time")
        }
        log.finished("apply", report)
        log.failed("sync", IllegalStateException("boom"))

        val text = log.read()
        assertTrue("apply: pushed 1" in text, text)
        assertTrue("didn't go through: /Music/a.jpeg: the server stored this file" in text, text)
        assertTrue("warning: /Music/b.flac changed while syncing" in text, text)
        assertFalse("warning: /Music/a.jpeg" in text, "a failure isn't said twice")
        assertTrue("sync failed: boom" in text)
        assertTrue("SyncLogTest" in text, "with the stack trace")
    }

    @Test
    fun aFullLogMovesAsideAndBothAreRead() {
        val log = SyncLog(dir.resolve("sync.log"), maxBytes = 200)
        repeat(20) { log.note("line $it") }
        assertTrue(Files.exists(dir.resolve("sync.log.1")))
        val lines = log.read().lines().filter { it.isNotBlank() }
        assertEquals("line 19", lines.last().substringAfter(' ').substringAfter(' '))
        assertTrue(lines.size < 20, "the oldest went")
    }
}
