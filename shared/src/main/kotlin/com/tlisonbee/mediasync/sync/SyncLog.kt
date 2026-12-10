package com.tlisonbee.mediasync.sync

import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * What each sync, check and apply did, kept on the device so a failure can be looked into after
 * the fact: summaries, every warning, the changes that didn't go through and why, and the full
 * stack trace of anything unexpected. Plain text in [file]; at [maxBytes] it moves to file.1, so
 * the two together hold the last runs and stay small.
 */
class SyncLog(val file: Path, private val maxBytes: Long = 512 * 1024, private val clock: () -> Long = System::currentTimeMillis) {
    private val old: Path = file.resolveSibling(file.fileName.toString() + ".1")

    /** A run that finished: [what] ("sync", "check", "apply: accept 3"), and what it reported. */
    fun finished(what: String, report: SyncReport) = write(
        buildString {
            line("$what: ${report.summary()}")
            report.failures.forEach { (id, reason) -> line("  didn't go through: $id: $reason") }
            report.warnings.filter { w -> report.failures.none { (_, reason) -> w.endsWith(reason) } }.forEach { line("  warning: $it") }
        },
    )

    /** A check that finished, with what waits for approval. */
    fun checked(review: Review) = write(
        buildString {
            line("check: ${review.summary()}")
            review.warnings.forEach { line("  warning: $it") }
            review.failed.forEach { line("  still waiting after failing: ${it.path}: ${it.failure}") }
        },
    )

    /** A run that stopped on [error]; the stack trace says where. */
    fun failed(what: String, error: Throwable) = write(
        buildString {
            line("$what failed: ${SyncEngine.reason(error)}")
            val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
            trace.lines().filter { it.isNotBlank() }.forEach { line("  $it") }
        },
    )

    /** Anything else worth keeping: a setting changed, a decision taken. */
    fun note(message: String) = write(line(message))

    /** The log, oldest first, the older file included. */
    // Files.readString and writeString aren't on Android (NoSuchMethodError), though its docs list
    // them: bytes work everywhere.
    fun read(): String = listOf(old, file).filter { Files.exists(it) }.joinToString("") { String(Files.readAllBytes(it), UTF_8) }

    @Synchronized
    private fun write(text: String) {
        try {
            Files.createDirectories(file.parent)
            if (Files.exists(file) && Files.size(file) > maxBytes) {
                Files.deleteIfExists(old)
                Files.move(file, old)
            }
            Files.write(file, text.toByteArray(UTF_8), CREATE, APPEND)
        } catch (e: Throwable) {
            // Logging must never stop a sync, but a log that silently stays empty helps nobody:
            // standard error reaches logcat on Android and the journal on the desktop.
            System.err.println("MediaSync couldn't write its sync log $file: $e")
        }
    }

    private fun line(text: String) = "${stamp()} $text\n"

    private fun StringBuilder.line(text: String) {
        append(if (isEmpty()) this@SyncLog.line(text) else "                    $text\n")
    }

    private fun stamp(): String = TIME.format(Instant.ofEpochMilli(clock()))

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
    }
}
