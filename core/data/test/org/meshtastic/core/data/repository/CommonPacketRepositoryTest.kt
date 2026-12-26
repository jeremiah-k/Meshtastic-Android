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
package org.meshtastic.core.data.repository

import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import androidx.paging.cachedIn
import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.ByteString.Companion.toByteString
import org.meshtastic.core.database.entity.MyNodeEntity
import org.meshtastic.core.database.getInMemoryDatabaseBuilder
import org.meshtastic.core.di.CoroutineDispatchers
import org.meshtastic.core.model.DataPacket
import org.meshtastic.core.model.Message
import org.meshtastic.core.model.MessageStatus
import org.meshtastic.core.model.Node
import org.meshtastic.core.repository.PersistedPacketId
import org.meshtastic.core.testing.database.FakeDatabaseProvider
import org.meshtastic.core.testing.paging.PagingDataTestPresenter
import org.meshtastic.proto.Data
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.PortNum
import org.meshtastic.proto.User
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

abstract class CommonPacketRepositoryTest {

    protected lateinit var dbProvider: FakeDatabaseProvider
    private val testDispatcher = UnconfinedTestDispatcher()
    private val dispatchers = CoroutineDispatchers(main = testDispatcher, io = testDispatcher, default = testDispatcher)

    protected lateinit var repository: PacketRepositoryImpl

    @BeforeTest
    fun setupRepo() {
        dbProvider = FakeDatabaseProvider()
        repository = PacketRepositoryImpl(dbProvider, dispatchers)
    }

    @AfterTest
    fun tearDown() {
        dbProvider.close()
    }

    @Test
    fun `savePacket persists and retrieves waypoints`() = runTest(testDispatcher) {
        val myNodeNum = 1
        val contact = "contact"

        // Ensure my_node is present so getMessageCount finds the packet
        dbProvider.currentDb.value
            .nodeInfoDao()
            .setMyNodeInfo(
                MyNodeEntity(
                    myNodeNum = myNodeNum,
                    model = "model",
                    firmwareVersion = "1.0",
                    minAppVersion = 0,
                    hasWifi = false,
                ),
            )

        val packet = DataPacket(to = "0!ffffffff", bytes = okio.ByteString.EMPTY, dataType = 1, id = 123)

        repository.savePacket(myNodeNum, contact, packet, 1000L)

        // Verify it was saved.
        val count = repository.getMessageCount(contact)
        assertEquals(1, count)
    }

    @Test
    fun `clearAllUnreadCounts works with real DB`() = runTest(testDispatcher) {
        repository.clearAllUnreadCounts()
        // No exception thrown
    }

    @Test
    fun `same mesh packet id persists as distinct durable rows`() = runTest(testDispatcher) {
        val first =
            DataPacket(
                to = "!aaaa0001",
                bytes = "first".encodeToByteArray().toByteString(),
                dataType = 1,
                id = 77,
                status = MessageStatus.QUEUED,
            )
        val second =
            DataPacket(
                to = "!aaaa0001",
                bytes = "second".encodeToByteArray().toByteString(),
                dataType = 1,
                id = 77,
                status = MessageStatus.QUEUED,
            )

        val firstId = repository.savePacket(0, "0!aaaa0001", first, 1L)
        val secondId = repository.savePacket(0, "0!aaaa0001", second, 2L)
        val meshPacket =
            MeshPacket.Builder()
                .also { wb ->
                    wb.from = 1
                    wb.to = 0xAAAA0001.toInt()
                    wb.id = 77
                    wb.decoded = Data.Builder().also { wb -> wb.portnum = PortNum.TEXT_MESSAGE_APP }.build()
                }
                .build()

        assertNotEquals(firstId, secondId)
        assertEquals("first", repository.getPacketByPersistedId(firstId)?.text)
        assertEquals("second", repository.getPacketByPersistedId(secondId)?.text)
        assertEquals(setOf(firstId, secondId), repository.getQueuedPackets().map { it.id }.toSet())
        assertNull(repository.getPacketByPacketIdIfUnique(77))
        assertNull(repository.updateOutgoingMessageStatus(meshPacket, MessageStatus.ENROUTE))
        assertEquals(MessageStatus.QUEUED, repository.getPacketByPersistedId(firstId)?.status)
        assertEquals(MessageStatus.QUEUED, repository.getPacketByPersistedId(secondId)?.status)

        repository.updateMessageStatus(firstId, MessageStatus.ENROUTE)

        assertEquals(firstId, repository.updateOutgoingMessageStatus(meshPacket, MessageStatus.ENROUTE))
        assertEquals(MessageStatus.ENROUTE, repository.getPacketByPersistedId(firstId)?.status)
        assertEquals(MessageStatus.QUEUED, repository.getPacketByPersistedId(secondId)?.status)
    }

    @Test
    fun `queued row can be claimed for send only once`() = runTest(testDispatcher) {
        val queued =
            DataPacket(
                to = "!aaaa0001",
                bytes = "claim".encodeToByteArray().toByteString(),
                dataType = PortNum.TEXT_MESSAGE_APP.value,
                id = 81,
                status = MessageStatus.QUEUED,
            )
        val id = repository.savePacket(0, "0!aaaa0001", queued, 1L)

        val firstClaim = assertNotNull(repository.claimQueuedPacket(id))
        val secondClaim = assertNotNull(repository.claimQueuedPacket(id))

        assertEquals(MessageStatus.QUEUED, firstClaim.packet.status, "first caller owns the send")
        assertEquals(MessageStatus.ENROUTE, secondClaim.packet.status, "later caller must not send again")
        assertEquals(MessageStatus.ENROUTE, repository.getPacketByPersistedId(id)?.status)
    }

    @Test
    fun `concurrent UUID and legacy claims produce one send owner`() = runTest(testDispatcher) {
        val racingRepository =
            PacketRepositoryImpl(
                dbProvider,
                CoroutineDispatchers(
                    main = testDispatcher,
                    io = Dispatchers.Default,
                    default = Dispatchers.Default,
                ),
            )
        val queued =
            DataPacket(
                to = "!aaaa0001",
                bytes = "upgrade race".encodeToByteArray().toByteString(),
                dataType = PortNum.TEXT_MESSAGE_APP.value,
                id = 86,
                status = MessageStatus.QUEUED,
            )
        val id = repository.savePacket(0, "0!aaaa0001", queued, 1L)
        val start = CompletableDeferred<Unit>()
        val enteredProvider = Channel<Unit>(capacity = 2)
        val releaseProvider = CompletableDeferred<Unit>()
        dbProvider.beforeWithDb = {
            enteredProvider.send(Unit)
            releaseProvider.await()
        }
        val stableClaim =
            async(Dispatchers.Default) {
                start.await()
                racingRepository.claimQueuedPacket(id)
            }
        val legacyClaim =
            async(Dispatchers.Default) {
                start.await()
                racingRepository.claimQueuedPacketByPacketIdIfUnique(queued.id)
            }

        start.complete(Unit)
        repeat(2) { enteredProvider.receive() }
        releaseProvider.complete(Unit)
        val claims = listOf(stableClaim, legacyClaim).awaitAll().map { assertNotNull(it) }
        dbProvider.beforeWithDb = {}

        assertEquals(setOf(id), claims.map { it.id }.toSet())
        assertEquals(1, claims.count { it.packet.status == MessageStatus.QUEUED }, "one caller owns the send")
        assertEquals(1, claims.count { it.packet.status == MessageStatus.ENROUTE }, "one caller observes the claim")
        assertEquals(MessageStatus.ENROUTE, racingRepository.getPacketByPersistedId(id)?.status)
    }

    @Test
    fun `legacy claim returns exact row identity and fails closed when ambiguous`() = runTest(testDispatcher) {
        val unique =
            DataPacket(
                to = "!aaaa0001",
                bytes = "unique".encodeToByteArray().toByteString(),
                dataType = PortNum.TEXT_MESSAGE_APP.value,
                id = 82,
                status = MessageStatus.QUEUED,
            )
        val uniqueId = repository.savePacket(0, "0!aaaa0001", unique, 1L)

        val claim = assertNotNull(repository.claimQueuedPacketByPacketIdIfUnique(unique.id))

        assertEquals(uniqueId, claim.id)
        assertEquals(MessageStatus.QUEUED, claim.packet.status)
        assertEquals(MessageStatus.ENROUTE, repository.getPacketByPersistedId(uniqueId)?.status)

        val colliding = unique.copy(id = 83, bytes = "first".encodeToByteArray().toByteString())
        val firstId = repository.savePacket(0, "0!aaaa0001", colliding, 2L)
        val secondId =
            repository.savePacket(
                0,
                "0!aaaa0001",
                colliding.copy(bytes = "second".encodeToByteArray().toByteString()),
                3L,
            )

        assertNull(repository.claimQueuedPacketByPacketIdIfUnique(colliding.id))
        assertEquals(MessageStatus.QUEUED, repository.getPacketByPersistedId(firstId)?.status)
        assertEquals(MessageStatus.QUEUED, repository.getPacketByPersistedId(secondId)?.status)
    }

    @Test
    fun `failed-send rollback is exact and preserves a racing ACK`() = runTest(testDispatcher) {
        val packet =
            DataPacket(
                to = "!aaaa0001",
                bytes = "rollback".encodeToByteArray().toByteString(),
                dataType = PortNum.TEXT_MESSAGE_APP.value,
                id = 84,
                status = MessageStatus.QUEUED,
            )
        val ackedId = repository.savePacket(0, "0!aaaa0001", packet, 1L)
        val failedId = repository.savePacket(0, "0!aaaa0001", packet.copy(id = 85), 2L)
        repository.claimQueuedPacket(ackedId)
        repository.claimQueuedPacket(failedId)

        repository.updateMessageStatus(ackedId, MessageStatus.DELIVERED)

        assertFalse(repository.rollbackEnroutePacket(ackedId), "ACK advanced the row beyond ENROUTE")
        assertTrue(repository.rollbackEnroutePacket(failedId), "the exact failed row is still ENROUTE")
        assertEquals(MessageStatus.DELIVERED, repository.getPacketByPersistedId(ackedId)?.status)
        assertEquals(MessageStatus.QUEUED, repository.getPacketByPersistedId(failedId)?.status)
    }

    @Test
    fun `outgoing status update ignores inbound and different-port ID collisions`() = runTest(testDispatcher) {
        val packetId = 91
        val outgoing =
            DataPacket(
                from = "^local",
                to = "!22222222",
                bytes = "outgoing".encodeToByteArray().toByteString(),
                dataType = PortNum.TEXT_MESSAGE_APP.value,
                id = packetId,
                status = MessageStatus.QUEUED,
            )
        val inbound =
            DataPacket(
                from = "!33333333",
                to = "!11111111",
                bytes = "inbound".encodeToByteArray().toByteString(),
                dataType = PortNum.TEXT_MESSAGE_APP.value,
                id = packetId,
                status = MessageStatus.RECEIVED,
            )
        val otherPort =
            DataPacket(
                from = "^local",
                to = "!22222222",
                bytes = byteArrayOf(1).toByteString(),
                dataType = PortNum.ADMIN_APP.value,
                id = packetId,
                status = MessageStatus.QUEUED,
            )
        val inboundId = repository.savePacket(0, "0!33333333", inbound, 1L)
        val otherPortId = repository.savePacket(0, "0!22222222", otherPort, 2L)
        val outgoingId = repository.savePacket(0, "0!22222222", outgoing, 3L)

        val updated =
            repository.updateOutgoingMessageStatus(
                MeshPacket.Builder()
                    .also { wb ->
                        wb.from = 0x11111111
                        wb.to = 0x22222222
                        wb.id = packetId
                        wb.decoded = Data.Builder().also { wb -> wb.portnum = PortNum.TEXT_MESSAGE_APP }.build()
                    }
                    .build(),
                MessageStatus.ENROUTE,
            )

        assertEquals(outgoingId, updated)
        assertEquals(MessageStatus.ENROUTE, repository.getPacketByPersistedId(outgoingId)?.status)
        assertEquals(MessageStatus.RECEIVED, repository.getPacketByPersistedId(inboundId)?.status)
        assertEquals(MessageStatus.QUEUED, repository.getPacketByPersistedId(otherPortId)?.status)
    }

    @Test
    fun `a limited history leaves filtered messages out without spending the limit on them`() =
        runTest(testDispatcher) {
            val contact = "0^all"
            fun text(body: String, id: Int) = DataPacket(
                from = "!aaaa0001",
                to = "^all",
                bytes = body.encodeToByteArray().toByteString(),
                dataType = PortNum.TEXT_MESSAGE_APP.value,
                id = id,
                status = MessageStatus.RECEIVED,
            )
            repository.savePacket(0, contact, text("oldest", 1), 1L)
            repository.savePacket(0, contact, text("older", 2), 2L)
            repository.savePacket(0, contact, text("newer", 3), 3L)
            repository.savePacket(0, contact, text("filtered", 4), 4L, filtered = true)

            val messages =
                repository.getMessagesFrom(contact, limit = 2, includeFiltered = false, getNode = ::testNode).first()

            assertEquals(listOf("newer", "older"), messages.map { it.text })
        }

    @Test
    fun `reply lookups stay in the current conversation when packet IDs collide`() = runTest(testDispatcher) {
        val contactA = "0!aaaa0001"
        val contactB = "0!bbbb0002"
        val parentId = 77
        val parentB =
            DataPacket(
                from = "!bbbb0002",
                to = "^local",
                bytes = "parent B".encodeToByteArray().toByteString(),
                dataType = PortNum.TEXT_MESSAGE_APP.value,
                id = parentId,
                status = MessageStatus.RECEIVED,
            )
        val parentA = parentB.copy(from = "!aaaa0001", bytes = "parent A".encodeToByteArray().toByteString())
        val replyB =
            DataPacket(
                from = "!bbbb0002",
                to = "^local",
                bytes = "reply B".encodeToByteArray().toByteString(),
                dataType = PortNum.TEXT_MESSAGE_APP.value,
                id = 78,
                status = MessageStatus.RECEIVED,
                replyId = parentId,
            )
        // Insert the wrong-conversation parent first so an old global LIMIT 1 lookup selects the wrong row.
        repository.savePacket(0, contactA, parentA, 1L)
        repository.savePacket(0, contactB, parentB, 2L)
        repository.savePacket(0, contactB, replyB, 3L)

        val messages = repository.getMessagesFrom(contactB, getNode = ::testNode).first()
        val reply = messages.single { it.packetId == replyB.id }
        val pagedParent =
            dbProvider.currentDb.value.packetDao().getPacketsByPacketIdAndContact(parentId, contactB).singleOrNull()

        assertEquals("parent B", reply.originalMessage?.text)
        assertEquals("parent B", pagedParent?.packet?.data?.text)
    }

    @Test
    fun `reply parent fails closed for same-conversation ID collisions`() = runTest(testDispatcher) {
        val contact = "0^all"
        val parentId = 44
        val firstParent =
            DataPacket(
                from = "!aaaa0001",
                to = "^all",
                bytes = "first parent".encodeToByteArray().toByteString(),
                dataType = PortNum.TEXT_MESSAGE_APP.value,
                id = parentId,
                status = MessageStatus.RECEIVED,
            )
        val secondParent =
            firstParent.copy(from = "!bbbb0002", bytes = "second parent".encodeToByteArray().toByteString())
        val reply =
            DataPacket(
                from = "!cccc0003",
                to = "^all",
                bytes = "ambiguous reply".encodeToByteArray().toByteString(),
                dataType = PortNum.TEXT_MESSAGE_APP.value,
                id = 45,
                status = MessageStatus.RECEIVED,
                replyId = parentId,
            )
        repository.savePacket(0, contact, firstParent, 1L)
        repository.savePacket(0, contact, secondParent, 2L)
        repository.savePacket(0, contact, reply, 3L)

        val replyMessage =
            repository.getMessagesFrom(contact, getNode = ::testNode).first().single { it.packetId == reply.id }
        val pagedCandidates =
            dbProvider.currentDb.value.packetDao().getPacketsByPacketIdAndContact(parentId, contact)

        assertNull(replyMessage.originalMessage)
        assertEquals(2, pagedCandidates.size)
        assertNull(pagedCandidates.singleOrNull())
    }

    @Test
    fun `getMessagesFrom follows the active database across a device switch`() = runTest(testDispatcher) {
        val contact = "0^all"
        repository.savePacket(0, contact, textPacket(id = 1, text = "device A"), 1L)

        repository.getMessagesFrom(contact, getNode = ::testNode).test {
            assertEquals(listOf("device A"), awaitItem().map { it.text })

            dbProvider.switchToNewDatabase()
            assertEquals(emptyList(), awaitItem().map { it.text })

            repository.savePacket(0, contact, textPacket(id = 2, text = "device B"), 2L)
            assertEquals(listOf("device B"), awaitItem().map { it.text })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `getMessagesFromPaged follows the active database across a device switch`() = runTest(testDispatcher) {
        val contact = "0^all"
        val dbA = dbProvider.currentDb.value
        repository.savePacket(0, contact, textPacket(id = 1, text = "device A"), 1L)
        val dbB = getInMemoryDatabaseBuilder().build()

        // Paging's producer pipeline never progresses on the virtual-time test scheduler: its loads complete on
        // Room's own real query context (configureCommon's setQueryCoroutineContext), so the pager collection and
        // every snapshot wait run on real dispatchers with bounded real-time awaits on the snapshots flow — the
        // same reasoning as MessageViewModelTest's eventually helper — instead of pumping or polling the scheduler.
        val cachingJob = Job()
        val cachingScope = CoroutineScope(Dispatchers.Default + cachingJob)

        val presenter = PagingDataTestPresenter<Message>()
        val collector =
            launch(Dispatchers.Default) {
                repository
                    .getMessagesFromPaged(contact, showFiltered = false, getNode = ::testNode)
                    .cachedIn(cachingScope)
                    .collectLatest { presenter.collectFrom(it) }
            }

        suspend fun awaitSnapshot(texts: List<String>) {
            withContext(Dispatchers.Default) {
                withTimeout(5_000L) {
                    presenter.snapshots.first { it.map { message -> message.text } == texts }
                }
            }
        }

        try {
            awaitSnapshot(listOf("device A"))

            // Production keeps the old pool open across the switch, so B replaces A while A stays open: the first
            // B snapshot is the empty new database, not A's rows.
            dbProvider.switchTo(dbB)

            awaitSnapshot(emptyList())

            repository.savePacket(0, contact, textPacket(id = 2, text = "device B"), 2L)
            awaitSnapshot(listOf("device B"))

            repository.savePacket(0, contact, textPacket(id = 3, text = "device B live"), 3L)
            awaitSnapshot(listOf("device B live", "device B"))

            collector.cancelAndJoin()
            cachingJob.cancelAndJoin()
        } finally {
            // Also runs when a snapshot await fails: the body job is already cancelled there, so plain cancel()
            // stops the pager and collector without suspending, and both databases are handed back settled.
            collector.cancel()
            cachingJob.cancel()
            dbB.close()
            dbProvider.switchTo(dbA)
        }
    }

    @Test
    fun `paged reply parents resolve in their own generation's database across a switch`() = runTest(testDispatcher) {
        val contact = "0^all"
        val parentId = 31
        // Each database carries a different parent under the SAME packet id, so any lookup that
        // escapes the generation's own database resolves the collision against the wrong parent.
        repository.savePacket(0, contact, textPacket(id = parentId, text = "A parent"), 1L)
        repository.savePacket(0, contact, textPacket(id = 32, text = "A reply").copy(replyId = parentId), 2L)
        val dbA = dbProvider.currentDb.value
        val dbB = getInMemoryDatabaseBuilder().build()
        dbProvider.switchTo(dbB)
        repository.savePacket(0, contact, textPacket(id = parentId, text = "B parent"), 1L)
        repository.savePacket(0, contact, textPacket(id = 33, text = "B reply").copy(replyId = parentId), 2L)
        dbProvider.switchTo(dbA)

        // Paging's producer pipeline never progresses on the virtual-time test scheduler (same
        // reasoning as the db-switch test above): collection and snapshot waits run on real
        // dispatchers. Plain collect presents generations sequentially, so a generation parked
        // mid-decoration completes before the next one is accepted.
        val cachingJob = Job()
        val cachingScope = CoroutineScope(Dispatchers.Default + cachingJob)
        val presenter = PagingDataTestPresenter<Message>()
        // The fixtures share one sender node, so each generation's decoration makes exactly one
        // getNode call; the gates park the first decoration across the switch and hold the second
        // until the first generation has been asserted on.
        val firstDecorationStarted = CompletableDeferred<Unit>()
        val firstDecorationReleased = CompletableDeferred<Unit>()
        val secondDecorationStarted = CompletableDeferred<Unit>()
        val secondDecorationReleased = CompletableDeferred<Unit>()
        var decorationCalls = 0
        suspend fun gatingGetNode(id: String?): Node {
            when (++decorationCalls) {
                1 -> {
                    firstDecorationStarted.complete(Unit)
                    firstDecorationReleased.await()
                }

                2 -> {
                    secondDecorationStarted.complete(Unit)
                    // Held until the first generation's snapshot has been asserted, so the second
                    // generation cannot overwrite the presenter's state before it is checked.
                    secondDecorationReleased.await()
                }
            }
            return testNode(id)
        }

        val collector =
            launch(Dispatchers.Default) {
                repository
                    .getMessagesFromPaged(contact, getNode = { gatingGetNode(it) })
                    .cachedIn(cachingScope)
                    .collect { presenter.collectFrom(it) }
            }

        suspend fun awaitSnapshot(texts: List<String>) {
            withContext(Dispatchers.Default) {
                withTimeout(5_000L) { presenter.snapshots.first { it.map { message -> message.text } == texts } }
            }
        }

        try {
            // The A generation's decoration starts while A is still the active database.
            withContext(Dispatchers.Default) { withTimeout(5_000L) { firstDecorationStarted.await() } }

            // Switch while the decoration is parked: its reply lookups must still resolve against
            // the generation's own database, not against the now-active B's colliding parent.
            dbProvider.switchTo(dbB)
            firstDecorationReleased.complete(Unit)

            // B's generation cannot start presenting before A's finished, so the snapshot is
            // settled the moment the second decoration begins.
            withContext(Dispatchers.Default) { withTimeout(5_000L) { secondDecorationStarted.await() } }
            assertEquals(listOf("A reply", "A parent"), presenter.snapshots.value.map { it.text })
            assertEquals(
                "A parent",
                presenter.snapshots.value.single { it.text == "A reply" }.originalMessage?.text,
            )
            secondDecorationReleased.complete(Unit)

            awaitSnapshot(listOf("B reply", "B parent"))
            assertEquals(
                "B parent",
                presenter.snapshots.value.single { it.text == "B reply" }.originalMessage?.text,
            )

            dbProvider.switchTo(dbA)
            awaitSnapshot(listOf("A reply", "A parent"))
            assertEquals(
                "A parent",
                presenter.snapshots.value.single { it.text == "A reply" }.originalMessage?.text,
            )

            collector.cancelAndJoin()
            cachingJob.cancelAndJoin()
        } finally {
            // Releases a decoration still parked in a gate when an assertion above has failed,
            // so no collector coroutine outlives the test on a failure path.
            firstDecorationReleased.complete(Unit)
            secondDecorationReleased.complete(Unit)
            collector.cancel()
            cachingJob.cancel()
            dbB.close()
            dbProvider.switchTo(dbA)
        }
    }

    @Test
    fun `switched database's first load applies its own filtering setting`() = runTest(testDispatcher) {
        val contact = "0^all"
        // A disables filtering for this contact, so its generation includes the filtered row.
        repository.setContactFilteringDisabled(contact, true)
        repository.savePacket(0, contact, textPacket(id = 1, text = "A normal"), 1L)
        repository.savePacket(0, contact, textPacket(id = 2, text = "A filtered"), 2L, filtered = true)
        val dbA = dbProvider.currentDb.value
        val dbB = getInMemoryDatabaseBuilder().build()
        dbProvider.switchTo(dbB)
        // B keeps filtering enabled: B's first load must not show its filtered row on the previous
        // database's effective filter, whatever the switch timing is.
        repository.savePacket(0, contact, textPacket(id = 3, text = "B normal"), 1L)
        repository.savePacket(0, contact, textPacket(id = 4, text = "B filtered"), 2L, filtered = true)
        dbProvider.switchTo(dbA)

        val cachingJob = Job()
        val cachingScope = CoroutineScope(Dispatchers.Default + cachingJob)
        val presenter = RecordingPresenter()
        val collector =
            launch(Dispatchers.Default) {
                repository
                    .getMessagesFromPaged(contact, showFiltered = false, getNode = ::testNode)
                    .cachedIn(cachingScope)
                    .collectLatest { presenter.collectFrom(it) }
            }

        suspend fun awaitEventCount(count: Int): List<List<Message>> = withContext(Dispatchers.Default) {
            withTimeout(5_000L) { presenter.events.first { it.size >= count } }
        }

        try {
            awaitEventCount(1)
            assertEquals(listOf("A filtered", "A normal"), presenter.events.value.first().map { it.text })

            dbProvider.switchTo(dbB)
            assertEquals(listOf("B normal"), awaitEventCount(2).last().map { it.text })

            dbProvider.switchTo(dbA)
            assertEquals(listOf("A filtered", "A normal"), awaitEventCount(3).last().map { it.text })

            collector.cancelAndJoin()
            cachingJob.cancelAndJoin()
        } finally {
            collector.cancel()
            cachingJob.cancel()
            dbB.close()
            dbProvider.switchTo(dbA)
        }
    }

    @Test
    fun `switched database's first load includes filtered rows when its setting disables filtering`() =
        runTest(testDispatcher) {
            val contact = "0^all"
            // A keeps filtering enabled for this contact, so its generation hides the filtered row.
            repository.savePacket(0, contact, textPacket(id = 1, text = "A normal"), 1L)
            repository.savePacket(0, contact, textPacket(id = 2, text = "A filtered"), 2L, filtered = true)
            val dbA = dbProvider.currentDb.value
            val dbB = getInMemoryDatabaseBuilder().build()
            dbProvider.switchTo(dbB)
            // B disables filtering: its first load must include its filtered row on its own setting,
            // not wait for a later recomputation to correct the previous database's filter.
            repository.setContactFilteringDisabled(contact, true)
            repository.savePacket(0, contact, textPacket(id = 3, text = "B normal"), 1L)
            repository.savePacket(0, contact, textPacket(id = 4, text = "B filtered"), 2L, filtered = true)
            dbProvider.switchTo(dbA)

            val cachingJob = Job()
            val cachingScope = CoroutineScope(Dispatchers.Default + cachingJob)
            val presenter = RecordingPresenter()
            val collector =
                launch(Dispatchers.Default) {
                    repository
                        .getMessagesFromPaged(contact, showFiltered = false, getNode = ::testNode)
                        .cachedIn(cachingScope)
                        .collectLatest { presenter.collectFrom(it) }
                }

            suspend fun awaitEventCount(count: Int): List<List<Message>> = withContext(Dispatchers.Default) {
                withTimeout(5_000L) { presenter.events.first { it.size >= count } }
            }

            try {
                awaitEventCount(1)
                assertEquals(listOf("A normal"), presenter.events.value.first().map { it.text })

                dbProvider.switchTo(dbB)
                assertEquals(listOf("B filtered", "B normal"), awaitEventCount(2).last().map { it.text })

                dbProvider.switchTo(dbA)
                assertEquals(listOf("A normal"), awaitEventCount(3).last().map { it.text })

                collector.cancelAndJoin()
                cachingJob.cancelAndJoin()
            } finally {
                collector.cancel()
                cachingJob.cancel()
                dbB.close()
                dbProvider.switchTo(dbA)
            }
        }

    @Test
    fun `incidental contact settings keep the pager generation and the effective filter controls it`() =
        runTest(testDispatcher) {
            val contact = "0^all"
            repository.savePacket(0, contact, textPacket(id = 1, text = "older"), 1L)
            repository.savePacket(0, contact, textPacket(id = 2, text = "newer"), 2L)
            repository.savePacket(0, contact, textPacket(id = 3, text = "hidden"), 3L, filtered = true)

            val cachingJob = Job()
            val cachingScope = CoroutineScope(Dispatchers.Default + cachingJob)
            val presenter = PagingDataTestPresenter<Message>()
            var generations = 0
            val collector =
                launch(Dispatchers.Default) {
                    repository
                        .getMessagesFromPaged(contact, showFiltered = false, getNode = ::testNode)
                        .cachedIn(cachingScope)
                        .collect {
                            generations++
                            presenter.collectFrom(it)
                        }
                }

            suspend fun awaitSnapshot(texts: List<String>) {
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { presenter.snapshots.first { it.map { message -> message.text } == texts } }
                }
            }

            try {
                awaitSnapshot(listOf("newer", "older"))
                val beforeSettingsChanges = generations

                // Draft, read-marker and mute writes re-emit the generation's contact settings without
                // changing what the query includes, so they must not replace the pager or its content.
                repository.setDraft(contact, "typed")
                repository.setMuteUntil(listOf(contact), Long.MAX_VALUE)
                repository.updateLastReadMessage(contact, messageUuid = 1L, lastReadTimestamp = 2L)
                withContext(Dispatchers.Default) { delay(500L) }

                assertEquals(
                    beforeSettingsChanges,
                    generations,
                    "draft, read-marker and mute updates must not replace the pager",
                )
                assertEquals(listOf("newer", "older"), presenter.snapshots.value.map { it.text })

                // A change to what the query includes still replaces the pager and its content.
                repository.setContactFilteringDisabled(contact, true)
                awaitSnapshot(listOf("hidden", "newer", "older"))
                assertTrue(
                    generations > beforeSettingsChanges,
                    "an effective filter change must replace the pager",
                )

                collector.cancelAndJoin()
                cachingJob.cancelAndJoin()
            } finally {
                collector.cancel()
                cachingJob.cancel()
            }
        }

    @Test
    fun `resendMessage keeps the row's uuid and timestamp and queues it under a fresh packet id`() =
        runTest(testDispatcher) {
            val failed = textPacket(id = 1, text = "original").copy(status = MessageStatus.ERROR)
            val original = repository.savePacket(0, "0^all", failed, 1_000L)
            val queued = mutableListOf<PersistedPacketId>()

            val id = repository.resendMessage(original.uuid, packetId = 2) { queued += it }

            assertEquals(original, id)
            assertEquals(listOf(original), queued)
            val row = assertNotNull(dbProvider.currentDb.value.packetDao().getPacketByUuid(original.uuid))
            assertEquals(1_000L, row.received_time)
            assertEquals(2, row.packetId)
            assertEquals(2, row.data.id)
            assertEquals(MessageStatus.QUEUED, row.data.status)
            assertEquals("original", row.data.text)
        }

    @Test
    fun `resendMessage keeps the reply link`() = runTest(testDispatcher) {
        val reply = textPacket(id = 1, text = "reply").copy(replyId = 777, status = MessageStatus.ERROR)
        val original = repository.savePacket(0, "0^all", reply, 1_000L)

        repository.resendMessage(original.uuid, packetId = 2) {}

        assertEquals(777, repository.getPacketByPersistedId(original)?.replyId)
    }

    @Test
    fun `resendMessage keeps the original row exactly as it was when the enqueue throws`() = runTest(testDispatcher) {
        val failed = textPacket(id = 1, text = "original").copy(status = MessageStatus.ERROR)
        val original = repository.savePacket(0, "0^all", failed, 1_000L)
        val before = assertNotNull(dbProvider.currentDb.value.packetDao().getPacketByUuid(original.uuid))

        assertFailsWith<IllegalStateException> {
            repository.resendMessage(original.uuid, packetId = 2) { error("queue refused the message") }
        }

        assertEquals(before, dbProvider.currentDb.value.packetDao().getPacketByUuid(original.uuid))
    }

    @Test
    fun `resendMessage returns null and enqueues nothing for a missing row`() = runTest(testDispatcher) {
        var enqueued = false

        val id = repository.resendMessage(uuid = 12345L, packetId = 2) { enqueued = true }

        assertNull(id)
        assertFalse(enqueued)
    }

    @Test
    fun `resendMessage leaves the newly active database alone when the enqueue fails`() = runTest(testDispatcher) {
        val original = repository.savePacket(0, "0^all", textPacket(id = 1, text = "device A"), 1L)
        var unrelated: PersistedPacketId? = null

        assertFailsWith<IllegalStateException> {
            repository.resendMessage(original.uuid, packetId = 2) {
                dbProvider.switchToNewDatabase()
                unrelated = repository.savePacket(0, "0^all", textPacket(id = 3, text = "device B"), 2L)
                error("queue refused the message")
            }
        }

        val survivor = assertNotNull(unrelated)
        assertEquals("device B", repository.getPacketByPersistedId(survivor)?.text)
        assertEquals(MessageStatus.RECEIVED, repository.getPacketByPersistedId(survivor)?.status)
    }

    /**
     * Records every presented page non-conflated, so the FIRST page of a generation is asserted directly and a wrong
     * first page cannot hide behind a later, corrected one.
     */
    private class RecordingPresenter : PagingDataPresenter<Message>(EmptyCoroutineContext) {
        private val _events = MutableStateFlow<List<List<Message>>>(emptyList())

        val events: StateFlow<List<List<Message>>> = _events

        override suspend fun presentPagingDataEvent(event: PagingDataEvent<Message>) {
            _events.value = _events.value + listOf(snapshot().items)
        }
    }

    private fun textPacket(id: Int, text: String) = DataPacket(
        from = "!aaaa0001",
        to = "^all",
        bytes = text.encodeToByteArray().toByteString(),
        dataType = PortNum.TEXT_MESSAGE_APP.value,
        id = id,
        status = MessageStatus.RECEIVED,
    )

    private fun testNode(id: String?): Node =
        Node(num = 0, user = User.Builder().also { wb -> wb.id = id.orEmpty() }.build())
}
