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

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Floor for the grace given to the reader thread to observe the closed pipe after the process ends or is destroyed. */
private const val DRAIN_GRACE_MILLIS = 1_000L

/** Grace given to a forcibly destroyed child to exit before the capture hands back its result. */
private const val REAP_GRACE_MILLIS = 5_000L

/** Bounded wait that treats an interrupt as "cut the wait short": the caller's interrupt flag is restored, not lost. */
private fun joinGracefully(thread: Thread, millis: Long) {
    try {
        thread.join(millis)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }
}

/**
 * Runs [argv] with the wait bound applied to the whole capture: the merged stream is drained on a side thread while the
 * process runs, so a process that never closes its output is destroyed at the deadline — which closes the pipe and
 * releases the reader — instead of an unbounded stream read outliving the wait. The child is destroyed on every exit
 * path (timeout, failure, interruption), so no capture outlives this call's I/O.
 */
internal fun runBoundedLogcatCapture(argv: List<String>, timeoutSeconds: Long): LogcatProcessResult = try {
    runBoundedLogcatCapture(ProcessBuilder(argv).redirectErrorStream(true).start(), timeoutSeconds)
} catch (e: IOException) {
    LogcatProcessResult.LaunchFailed(e)
}

/**
 * Bounded run of an already-started [process] whose stderr was merged into stdout via
 * [ProcessBuilder.redirectErrorStream]. Interruption of the waiting thread is treated as a timeout: the child is
 * destroyed and the partial output stands. An interrupt that lands as the child exits is not a timeout: the completed
 * capture is reported as [LogcatProcessResult.Finished] with its full output.
 */
internal fun runBoundedLogcatCapture(process: Process, timeoutSeconds: Long): LogcatProcessResult {
    val deadlineMillis = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(timeoutSeconds)

    // The reader's grace is the capture's remaining budget with [DRAIN_GRACE_MILLIS] as the floor, not a fixed short
    // constant: under load (a starved CI runner) a fixed grace raced the reader thread's start and read loop and
    // silently dropped a finished capture's output. The remaining budget keeps the whole capture bounded by its
    // deadline plus that floor.
    fun drainGraceMillis(): Long = maxOf(DRAIN_GRACE_MILLIS, deadlineMillis - System.currentTimeMillis())

    // StringBuffer, not StringBuilder: the reader thread appends while the caller may snapshot after the drain grace
    // expires.
    val output = StringBuffer()
    val drain =
        thread(isDaemon = true) {
            try {
                process.inputStream.bufferedReader().use { reader ->
                    val buffer = CharArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = reader.read(buffer)
                        if (read < 0) break
                        if (read > 0) output.append(buffer, 0, read)
                    }
                }
            } catch (_: IOException) {
                // The pipe was torn down by destroyForcibly() or close(); the output collected so far stands.
            }
        }
    try {
        var interrupted = false
        val finished =
            try {
                process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
                // An interrupt racing the child's exit is not a timeout: the capture completed and must report
                // Finished with its full output, not TimedOut. A live child restores the caller's interrupt flag
                // right away so the stand-down's bounded waits end immediately; an exited child defers the restore
                // until the grace join below has run — a set flag would end the join immediately and drop the
                // output's tail. A flag set before the wait (a caller interrupt that landed early, or a test's
                // synthetic InterruptedException) is not consumed by the mechanism itself, so consume it here
                // before the join regardless.
                if (process.isAlive) {
                    Thread.currentThread().interrupt()
                    false
                } else {
                    Thread.interrupted()
                    true
                }
            }
        if (!finished) {
            process.destroyForcibly()
            // destroyForcibly only signals the kill; the bounded wait reaps the child so a returned capture implies
            // the child is gone rather than mid-termination.
            try {
                process.waitFor(REAP_GRACE_MILLIS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            joinGracefully(drain, drainGraceMillis())
            return LogcatProcessResult.TimedOut(output.toString())
        }
        joinGracefully(drain, drainGraceMillis())
        if (interrupted) {
            Thread.currentThread().interrupt()
        }
        return LogcatProcessResult.Finished(exitCode = process.exitValue(), output = output.toString())
    } finally {
        // Already-exited processes ignore this; a wedged one is killed here, and closing the stream releases a drain
        // the grace join gave up waiting for.
        process.destroyForcibly()
        process.inputStream.close()
    }
}
