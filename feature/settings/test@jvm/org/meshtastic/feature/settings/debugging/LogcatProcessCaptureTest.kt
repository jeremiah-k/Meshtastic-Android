/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.meshtastic.feature.settings.debugging

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.lang.ProcessBuilder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The bounded logcat capture mechanics against real child processes: the wait deadline must bound the whole capture
 * (not follow the stream read), the reader must be released on every exit path, and a timed-out capture must not leave
 * its child behind.
 */
class LogcatProcessCaptureTest {

    @Test
    fun `a finishing capture returns the exit code and the merged output`() {
        val result =
            runBoundedLogcatCapture(listOf("sh", "-c", "printf out-line; printf err-line >&2; exit 3"), 10)
                as LogcatProcessResult.Finished

        assertEquals(3, result.exitCode)
        assertTrue("out-line" in result.output)
        assertTrue("err-line" in result.output, "stderr is merged into the capture")
    }

    @Test
    fun `a stalled capture returns within the deadline with the partial output it produced`() {
        val startedAt = System.nanoTime()

        val result = runBoundedLogcatCapture(listOf("sh", "-c", "printf partial-entry; exec sleep 30"), 1)

        val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue(
            result is LogcatProcessResult.TimedOut,
            "a capture that never finishes is reported as timed out, not read forever",
        )
        assertTrue("partial-entry" in result.output, "output produced before the stall survives")
        assertTrue(elapsedMillis < 5_000, "the deadline bounds the whole capture, took ${elapsedMillis}ms")
    }

    @Test
    fun `a timed-out capture destroys its child process`() {
        val process = ProcessBuilder("sh", "-c", "exec sleep 30").redirectErrorStream(true).start()

        val result = runBoundedLogcatCapture(process, 1)

        assertTrue(result is LogcatProcessResult.TimedOut)
        assertFalse(process.isAlive, "a terminated capture's child must not outlive the capture")
    }

    @Test
    fun `an interrupted capture stands down as a timeout and restores the interrupt flag`() {
        val process = ProcessBuilder("sh", "-c", "exec sleep 30").redirectErrorStream(true).start()
        Thread.currentThread().interrupt()

        val result = runBoundedLogcatCapture(process, 1)

        assertTrue(
            result is LogcatProcessResult.TimedOut,
            "an interrupted wait is treated as a timeout, not an escaping exception",
        )
        assertTrue(
            Thread.currentThread().isInterrupted,
            "the caller's interrupt flag is restored, not swallowed",
        )
        Thread.interrupted()
    }

    @Test
    fun `an interrupt racing the child's exit reports the finished capture with its complete output`() {
        val process = ExitedBeforeInterruptProcess("complete-entry\n")
        Thread.currentThread().interrupt()

        val result = runBoundedLogcatCapture(process, 5)

        assertTrue(
            result is LogcatProcessResult.Finished,
            "a capture whose child exited before the interrupt must not export as a timeout",
        )
        val finished = result as LogcatProcessResult.Finished
        assertEquals(0, finished.exitCode)
        assertTrue("complete-entry" in finished.output, "the completed capture keeps its full output")
        assertTrue(
            Thread.currentThread().isInterrupted,
            "the caller's interrupt flag is restored, not swallowed",
        )
        Thread.interrupted()
    }

    @Test
    fun `a reader finishing within the capture budget keeps its output even when it starts late`() {
        val process = DelayedStreamProcess("late-entry\n", delayMillis = 2_000)

        val result = runBoundedLogcatCapture(process, 10) as LogcatProcessResult.Finished

        assertEquals(0, result.exitCode)
        assertTrue(
            "late-entry" in result.output,
            "the drain grace must cover a reader that finishes within the capture's budget",
        )
    }

    @Test
    fun `an unstartable command reports a launch failure`() {
        val result = runBoundedLogcatCapture(listOf("logcat-not-on-path-xyz"), 10)

        assertTrue(result is LogcatProcessResult.LaunchFailed)
    }
}

/** Stream whose first read blocks for [delayMillis] before releasing the content and EOF. */
private class DelayedInputStream(
    private val content: ByteArrayInputStream,
    private val delayMillis: Long,
) : InputStream() {

    private val firstRead = AtomicBoolean(true)

    override fun read(): Int {
        if (firstRead.compareAndSet(true, false)) Thread.sleep(delayMillis)
        return content.read()
    }
}

/**
 * A child whose reader thread starts late: the stream's first read blocks for [delayMillis] before the content and
 * EOF arrive. The fixed one-second drain grace this test replaced raced such a reader under CI load and silently
 * dropped a finished capture's output; the grace must cover the reader for the capture's remaining budget.
 */
private class DelayedStreamProcess(outputText: String, private val delayMillis: Long) : Process() {
    private val stream = DelayedInputStream(ByteArrayInputStream(outputText.toByteArray()), delayMillis)

    override fun getInputStream(): InputStream = stream

    override fun isAlive(): Boolean = false

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true

    override fun waitFor(): Int = 0

    override fun exitValue(): Int = 0

    override fun destroy() {}

    override fun getOutputStream(): OutputStream = error("unused by the capture")

    override fun getErrorStream(): InputStream = error("unused by the capture")
}

/**
 * A child that has already exited while the waiting thread's wait is interrupted — the interrupt-races-exit shape the
 * bounded capture must report as a finished capture with its complete output, never as a timeout.
 */
private class ExitedBeforeInterruptProcess(outputText: String) : Process() {
    private val stream = ByteArrayInputStream(outputText.toByteArray())

    override fun isAlive(): Boolean = false

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = throw InterruptedException("racing the exit")

    override fun waitFor(): Int = 0

    override fun exitValue(): Int = 0

    override fun destroy() {}

    override fun getOutputStream(): OutputStream = error("unused by the capture")

    override fun getInputStream(): InputStream = stream

    override fun getErrorStream(): InputStream = error("unused by the capture")
}
