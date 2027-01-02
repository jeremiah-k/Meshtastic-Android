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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.meshtastic.core.common.di.asServiceScope
import org.meshtastic.core.model.DatabaseSource
import org.meshtastic.core.model.Node
import org.meshtastic.core.repository.RadioSessionContext
import org.meshtastic.core.testing.admin.FakeAdminApi
import org.meshtastic.core.testing.node.FakeNodeManager
import org.meshtastic.core.testing.node.FakeNodeRepository
import org.meshtastic.core.testing.packet.FakePacketRepository
import org.meshtastic.core.testing.platform.FakeMeshNotificationManager
import org.meshtastic.core.testing.radio.FakeRadioInterfaceService
import org.meshtastic.proto.User
import org.meshtastic.sdk.AdminResult
import org.meshtastic.sdk.MeshtasticException
import org.meshtastic.sdk.NodeId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NodeControllerImplTest {

    @Test
    fun `setFavoriteOn launches the favorite on the captured session and updates the cached contact`() = runTest {
        val fixture = fixture()

        val result = fixture.controller.setFavoriteOn(SESSION_A, fixture.sourceA, storedContact(), favorite = true)

        assertTrue(result)
        assertEquals(listOf("favorite:$DEST_NUM:true"), fixture.adminA.commands)
        assertTrue(fixture.adminB.commands.isEmpty(), "the replacement admin must not receive the favorite")
        assertEquals(listOf(Triple(DEST_NUM, true, fixture.sourceA)), fixture.favoriteWrites)
        assertEquals(storedContact(favorite = true), fixture.nodeRepository.nodeDBbyNum.value[DEST_NUM])
        assertEquals(storedContact(favorite = true), fixture.nodeManager.nodeDBbyNodeNum[DEST_NUM])
        assertTrue(fixture.nodeRepository.upserted.isEmpty(), "the favorite must not upsert a full row")
    }

    @Test
    fun `setFavoriteOn refuses a favorite without a local node number`() = runTest {
        val fixture = fixture(myNodeNum = null)

        val result = fixture.controller.setFavoriteOn(SESSION_A, fixture.sourceA, storedContact(), favorite = true)

        assertFalse(result)
        assertRefused(fixture, storedContact())
    }

    @Test
    fun `setFavoriteOn refuses a node already in the requested favorite state`() = runTest {
        val favorite = storedContact(favorite = true)
        val fixture = fixture(cachedNodes = listOf(favorite), storedNodes = listOf(favorite))

        val result = fixture.controller.setFavoriteOn(SESSION_A, fixture.sourceA, favorite, favorite = true)

        assertFalse(result)
        assertRefused(fixture, favorite)
    }

    @Test
    fun `setFavoriteOn refuses a favorite whose captured source is no longer active`() = runTest {
        val fixture = fixture()
        fixture.packetRepository.publishMessageSource(fixture.sourceB)

        val result = fixture.controller.setFavoriteOn(SESSION_A, fixture.sourceA, storedContact(), favorite = true)

        assertFalse(result)
        assertRefused(fixture, storedContact())
    }

    @Test
    fun `setFavoriteOn refuses a favorite for a session that is no longer active`() = runTest {
        val fixture = fixture(activeSession = SESSION_B)

        val result = fixture.controller.setFavoriteOn(SESSION_A, fixture.sourceA, storedContact(), favorite = true)

        assertFalse(result)
        assertRefused(fixture, storedContact())
    }

    @Test
    fun `setFavoriteOn records nothing locally when the admin command fails before its first suspension`() = runTest {
        val fixture = fixture()
        fixture.adminA.onSetFavorite = { _, _ -> throw MeshtasticException.Transport("link rejected") }

        val result = fixture.controller.setFavoriteOn(SESSION_A, fixture.sourceA, storedContact(), favorite = true)

        assertFalse(result)
        assertRefused(fixture, storedContact())
    }

    @Test
    fun `setFavoriteOn updates the stored row without recreating an evicted contact in the cache`() = runTest {
        val fixture = fixture(cachedNodes = emptyList(), storedNodes = listOf(storedContact()))

        val result = fixture.controller.setFavoriteOn(SESSION_A, fixture.sourceA, storedContact(), favorite = true)

        assertTrue(result)
        assertEquals(listOf("favorite:$DEST_NUM:true"), fixture.adminA.commands)
        assertTrue(fixture.adminB.commands.isEmpty())
        assertEquals(listOf(Triple(DEST_NUM, true, fixture.sourceA)), fixture.favoriteWrites)
        assertEquals(storedContact(favorite = true), fixture.nodeRepository.nodeDBbyNum.value[DEST_NUM])
        assertNull(
            fixture.nodeManager.nodeDBbyNodeNum[DEST_NUM],
            "an evicted contact must not be recreated in the cache",
        )
        assertTrue(fixture.nodeRepository.upserted.isEmpty(), "the favorite must not upsert a full row")
        assertTrue(fixture.nodeManager.nodeUpdates.isEmpty(), "the favorite must not recreate an evicted node")
    }

    private fun TestScope.fixture(
        activeSession: RadioSessionContext? = SESSION_A,
        myNodeNum: Int? = LOCAL_NODE,
        cachedNodes: List<Node> = listOf(storedContact()),
        storedNodes: List<Node> = listOf(storedContact()),
    ): NodeFixture = NodeFixture(backgroundScope, activeSession, myNodeNum, cachedNodes, storedNodes)

    private fun assertRefused(fixture: NodeFixture, expectedNode: Node) {
        assertTrue(fixture.adminA.commands.isEmpty(), "a refused favorite must not reach the captured admin")
        assertTrue(fixture.adminB.commands.isEmpty(), "a refused favorite must not reach the replacement admin")
        assertTrue(fixture.favoriteWrites.isEmpty(), "a refused favorite must not write the stored row")
        assertEquals(expectedNode, fixture.nodeRepository.nodeDBbyNum.value[DEST_NUM])
        assertEquals(expectedNode, fixture.nodeManager.nodeDBbyNodeNum[DEST_NUM])
        assertTrue(fixture.nodeRepository.upserted.isEmpty(), "a refused favorite must not upsert a row")
        assertTrue(fixture.nodeManager.nodeUpdates.isEmpty(), "a refused favorite must not update the cache")
    }
}

private const val LOCAL_NODE = 100
private const val DEST_NUM = 12345
private const val CONTACT = "!dest"
private const val RADIO_ADDRESS = "tcp:radio"

private val SESSION_A = RadioSessionContext(generation = 1L, address = RADIO_ADDRESS)
private val SESSION_B = RadioSessionContext(generation = 2L, address = RADIO_ADDRESS)

private fun storedContact(favorite: Boolean = false, longName: String = "Contact A", lastHeard: Int = 1_234) = Node(
    num = DEST_NUM,
    user =
    User.Builder()
        .also { wb ->
            wb.id = CONTACT
            wb.long_name = longName
            wb.short_name = longName.take(3)
        }
        .build(),
    isFavorite = favorite,
    lastHeard = lastHeard,
)

private class NodeFixture(
    scope: CoroutineScope,
    activeSession: RadioSessionContext?,
    myNodeNum: Int?,
    cachedNodes: List<Node>,
    storedNodes: List<Node>,
) {
    val sourceA = DatabaseSource()
    val sourceB = DatabaseSource()
    val packetRepository = FakePacketRepository()
    val nodeRepository = FakeNodeRepository()
    val nodeManager = FakeNodeManager()
    val adminA = NodeRecordingAdmin()
    val adminB = NodeRecordingAdmin()
    val favoriteWrites = mutableListOf<Triple<Int, Boolean, DatabaseSource>>()
    val radio = FakeRadioInterfaceService(scope)

    init {
        packetRepository.publishMessageSource(sourceA)
        nodeRepository.publishSource(sourceA)
        nodeRepository.setNodes(storedNodes)
        nodeRepository.onSetFavoriteForSource = { num, favorite, source ->
            favoriteWrites += Triple(num, favorite, source)
        }
        nodeManager.myNodeNum.value = myNodeNum
        nodeManager.setNodes(cachedNodes)
        val admins = mapOf(SESSION_A to adminA, SESSION_B to adminB)
        radio.adminForSessionOverride = { admins[it] }
        radio.setActiveSession(activeSession, scope)
    }

    val controller =
        NodeControllerImpl(
            sessionAdmin = SessionAdmin(radio, scope.asServiceScope()),
            nodeManager = nodeManager,
            nodeRepository = nodeRepository,
            serviceNotifications = FakeMeshNotificationManager(),
            packetRepository = lazyOf(packetRepository),
            scope = scope,
        )
}

private class NodeRecordingAdmin : FakeAdminApi() {
    val commands = mutableListOf<String>()
    var onSetFavorite: suspend (NodeId, Boolean) -> Unit = { _, _ -> }
    var setFavoriteResult: AdminResult<Unit> = AdminResult.Success(Unit)

    override suspend fun setFavorite(node: NodeId, favorite: Boolean): AdminResult<Unit> {
        onSetFavorite(node, favorite)
        commands += "favorite:${node.raw}:$favorite"
        return setFavoriteResult
    }
}
