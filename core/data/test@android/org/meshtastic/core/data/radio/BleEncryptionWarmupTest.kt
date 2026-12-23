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
package org.meshtastic.core.data.radio

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class BleEncryptionWarmupTest {

    // Pins the connect-time order the BLE fix depends on: the encryption-triggering read completes before the hold
    // returns, so the SDK transport's priority request is issued only past the encryption boundary.
    @Test
    fun `the connect hold completes the encryption read before returning`() = runTest {
        var readCompleted = false
        holdForEncryption(5.seconds) { readCompleted = true }
        assertTrue(readCompleted, "the encryption read must complete before the connect hold returns")
    }

    // Catches a pairing interaction the user never completes wedging connect() forever: the hold gives up inside its
    // window and leaves pairing to the transport's own warmup read.
    @Test
    fun `a read that outlives the window does not hold the connect`() = runTest {
        var returned = false
        val hold = launch {
            holdForEncryption(500.milliseconds) { delay(60.seconds) }
            returned = true
        }
        runCurrent()
        advanceTimeBy(499.milliseconds)
        runCurrent()
        assertFalse(returned, "the hold must still be waiting just before the window elapses")
        advanceTimeBy(1.milliseconds)
        hold.join()
        assertTrue(returned, "the hold must return when the window elapses")
    }

    // Catches a GATT rejection of the warmup read failing the whole connect: the read is best-effort and the
    // transport's warmup read keeps the bonding retries.
    @Test
    fun `a failed encryption read does not fail the connect`() = runTest {
        var returned = false
        val hold = launch {
            holdForEncryption(5.seconds) { throw IllegalStateException("gatt busy") }
            returned = true
        }
        hold.join()
        assertTrue(returned, "a failed read must not fail the connect: the hold must return normally")
    }

    // Catches a caller's shorter deadline being mistaken for the hold's own timeout: the flag pins the escape,
    // since withTimeout rethrows the foreign cancellation at its boundary even when the hold swallows it.
    @Test
    fun `a shorter outer timeout propagates instead of continuing`() = runTest {
        var swallowedByHold = false
        assertFailsWith<TimeoutCancellationException> {
            withTimeout(500.milliseconds) {
                holdForEncryption(60.seconds) { delay(60.seconds) }
                swallowedByHold = true
            }
        }
        assertFalse(swallowedByHold, "a foreign timeout must escape the hold instead of continuing it")
    }

    // Catches a cancelled connect left suspended in the hold: cancellation must propagate, not be swallowed as a
    // read failure. A normal return after cancellation would leave the hold's caller running past the cancelled
    // connect, so the assertion watches for it explicitly.
    @Test
    fun `cancelling the connect cancels the encryption hold`() = runTest {
        var returnedNormally = false
        val hold = launch {
            holdForEncryption(60.seconds) { delay(30.seconds) }
            returnedNormally = true
        }
        runCurrent()
        hold.cancelAndJoin()
        assertFalse(returnedNormally, "cancellation must not let the encryption hold return normally")
    }
}
