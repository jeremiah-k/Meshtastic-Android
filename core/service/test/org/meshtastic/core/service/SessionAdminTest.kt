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
package org.meshtastic.core.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.meshtastic.core.common.di.asServiceScope
import org.meshtastic.core.repository.RadioSessionContext
import org.meshtastic.core.testing.admin.FakeAdminApi
import org.meshtastic.core.testing.radio.FakeRadioInterfaceService
import org.meshtastic.sdk.AdminResult
import org.meshtastic.sdk.MeshtasticException
import org.meshtastic.sdk.NodeId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionAdminTest {

    @Test
    fun `onSession returns the block result for the active session`() = runTest {
        val fixture = fixture()
        var ran = false

        val result =
            fixture.sessionAdmin.onSession(fixture.sessionA) {
                ran = true
                "work"
            }

        assertTrue(ran)
        assertEquals("work", result)
    }

    @Test
    fun `onSession returns null without running the block for a replaced session`() = runTest {
        val fixture = fixture()
        fixture.replaceSession()
        var ran = false

        val result =
            fixture.sessionAdmin.onSession(fixture.sessionA) {
                ran = true
                "work"
            }

        assertFalse(ran, "a replaced session must not run its captured work")
        assertNull(result)
    }

    @Test
    fun `onSession returns null without running the block when no session is active`() = runTest {
        val fixture = fixture()
        fixture.radio.setActiveSession(null)
        var ran = false

        val result =
            fixture.sessionAdmin.onSession(fixture.sessionA) {
                ran = true
                "work"
            }

        assertFalse(ran, "an inactive session must not run its captured work")
        assertNull(result)
    }

    @Test
    fun `awaitOn answers from the captured session's admin`() = runTest {
        val fixture = fixture()

        val result =
            fixture.sessionAdmin.awaitOn("Set favorite", fixture.sessionA) {
                setFavorite(NodeId(DEST_NUM), true)
            }

        assertEquals(AdminResult.Success(Unit), result)
        assertEquals(listOf("favorite:$DEST_NUM:true"), fixture.adminA.commands)
        assertTrue(fixture.adminB.commands.isEmpty(), "the replacement admin must not receive the command")
    }

    @Test
    fun `awaitOn returns NodeUnreachable for a replaced session and no replacement admin records a command`() =
        runTest {
            val fixture = fixture()
            fixture.replaceSession()

            val result =
                fixture.sessionAdmin.awaitOn("Set favorite", fixture.sessionA) {
                    setFavorite(NodeId(DEST_NUM), true)
                }

            assertEquals(AdminResult.NodeUnreachable, result)
            assertTrue(fixture.adminA.commands.isEmpty())
            assertTrue(fixture.adminB.commands.isEmpty(), "the replacement admin must not receive the command")
        }

    @Test
    fun `launchOn returns true while the command is still suspended on the captured session`() = runTest {
        val fixture = fixture()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture.adminA.onSetFavorite = { _, _ ->
            started.complete(Unit)
            release.await()
        }

        val accepted =
            fixture.sessionAdmin.launchOn("Set favorite", fixture.sessionA) {
                setFavorite(NodeId(DEST_NUM), true)
            }

        assertTrue(accepted, "an in-flight command is accepted before its answer arrives")
        assertTrue(started.isCompleted, "the command started undispatched up to its suspension")
        assertTrue(fixture.adminA.commands.isEmpty(), "the suspended command has not completed yet")
        release.complete(Unit)
        runCurrent()

        assertEquals(listOf("favorite:$DEST_NUM:true"), fixture.adminA.commands)
        assertTrue(fixture.adminB.commands.isEmpty(), "the replacement admin must not receive the command")
    }

    @Test
    fun `launchOn returns false when the command throws before its first suspension`() = runTest {
        val fixture = fixture()
        fixture.adminA.onSetFavorite = { _, _ -> throw MeshtasticException.Transport("link rejected") }

        val accepted =
            fixture.sessionAdmin.launchOn("Set favorite", fixture.sessionA) {
                setFavorite(NodeId(DEST_NUM), true)
            }

        assertFalse(accepted, "a command rejected before suspending is not accepted")
        assertTrue(fixture.adminA.commands.isEmpty())
        assertTrue(fixture.adminB.commands.isEmpty())
    }

    @Test
    fun `launchOn returns false when the command returns a non-Success result before its first suspension`() = runTest {
        val fixture = fixture()
        fixture.adminA.setFavoriteResult = AdminResult.Timeout

        val accepted =
            fixture.sessionAdmin.launchOn("Set favorite", fixture.sessionA) {
                setFavorite(NodeId(DEST_NUM), true)
            }

        assertFalse(accepted, "a non-Success answer before suspending is not accepted")
        assertEquals(listOf("favorite:$DEST_NUM:true"), fixture.adminA.commands)
        assertTrue(fixture.adminB.commands.isEmpty())
    }

    @Test
    fun `launchOn returns false for a session that no longer owns admission and no admin records the command`() =
        runTest {
            val fixture = fixture()
            fixture.replaceSession()

            val accepted =
                fixture.sessionAdmin.launchOn("Set favorite", fixture.sessionA) {
                    setFavorite(NodeId(DEST_NUM), true)
                }

            assertFalse(accepted, "a replaced session must not launch its command")
            assertTrue(fixture.adminA.commands.isEmpty())
            assertTrue(fixture.adminB.commands.isEmpty(), "the replacement admin must not receive the command")
        }

    @Test
    fun `isSessionActive is true for the active session and false after replacement`() = runTest {
        val fixture = fixture()

        assertTrue(fixture.sessionAdmin.isSessionActive(fixture.sessionA))
        fixture.replaceSession()
        assertFalse(fixture.sessionAdmin.isSessionActive(fixture.sessionA))
        assertTrue(fixture.sessionAdmin.isSessionActive(fixture.sessionB))
    }

    private fun TestScope.fixture(): SessionAdminFixture = SessionAdminFixture(backgroundScope)
}

private const val DEST_NUM = 12345
private const val RADIO_ADDRESS = "tcp:radio"

private class SessionAdminFixture(private val scope: CoroutineScope) {
    val radio = FakeRadioInterfaceService(scope)
    val adminA = SessionRecordingAdmin()
    val adminB = SessionRecordingAdmin()
    val sessionA = RadioSessionContext(generation = 1L, address = RADIO_ADDRESS)
    val sessionB = RadioSessionContext(generation = 2L, address = RADIO_ADDRESS)
    val sessionAdmin = SessionAdmin(radio, scope.asServiceScope())

    init {
        val admins = mapOf(sessionA to adminA, sessionB to adminB)
        radio.adminForSessionOverride = { admins[it] }
        radio.setActiveSession(sessionA, scope)
    }

    fun replaceSession() {
        radio.setActiveSession(sessionB, scope)
    }
}

private class SessionRecordingAdmin : FakeAdminApi() {
    val commands = mutableListOf<String>()
    var onSetFavorite: suspend (NodeId, Boolean) -> Unit = { _, _ -> }
    var setFavoriteResult: AdminResult<Unit> = AdminResult.Success(Unit)

    override suspend fun setFavorite(node: NodeId, favorite: Boolean): AdminResult<Unit> {
        onSetFavorite(node, favorite)
        commands += "favorite:${node.raw}:$favorite"
        return setFavoriteResult
    }
}
