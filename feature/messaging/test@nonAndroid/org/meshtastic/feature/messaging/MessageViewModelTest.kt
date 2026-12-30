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
package org.meshtastic.feature.messaging

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.toByteString
import org.meshtastic.core.model.DataPacket
import org.meshtastic.core.model.DatabaseSource
import org.meshtastic.core.model.DraftClear
import org.meshtastic.core.model.Message
import org.meshtastic.core.model.MessageStatus
import org.meshtastic.core.repository.ActiveConversationTracker
import org.meshtastic.core.repository.ConnectionIdentity
import org.meshtastic.core.repository.PersistedPacketId
import org.meshtastic.core.repository.TransparentModeController
import org.meshtastic.core.repository.usecase.SendMessageOutcome
import org.meshtastic.core.repository.usecase.SendMessageUseCase
import org.meshtastic.core.resources.Res
import org.meshtastic.core.resources.UiText
import org.meshtastic.core.resources.transparent_mode_send_blocked
import org.meshtastic.core.testing.message.FakeMessagingController
import org.meshtastic.core.testing.message.FakeQuickChatActionRepository
import org.meshtastic.core.testing.message.FakeSendMessageUseCase
import org.meshtastic.core.testing.node.FakeNodeManager
import org.meshtastic.core.testing.node.FakeNodeRepository
import org.meshtastic.core.testing.packet.FakePacketRepository
import org.meshtastic.core.testing.paging.PagingDataTestPresenter
import org.meshtastic.core.testing.platform.FakeMeshNotificationManager
import org.meshtastic.core.testing.prefs.FakeCustomEmojiPrefs
import org.meshtastic.core.testing.prefs.FakeFilterPrefs
import org.meshtastic.core.testing.prefs.FakeHomoglyphPrefs
import org.meshtastic.core.testing.prefs.FakeUiPrefs
import org.meshtastic.core.testing.radio.FakeRadioConfigRepository
import org.meshtastic.core.testing.radio.FakeRadioController
import org.meshtastic.core.testing.radio.FakeServiceRepository
import org.meshtastic.core.testing.support.TestDataFactory
import org.meshtastic.core.ui.util.SnackbarManager
import org.meshtastic.proto.Config
import org.meshtastic.proto.LocalConfig
import org.meshtastic.sdk.ConnectionState
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class MessageViewModelTest {

    private lateinit var viewModel: MessageViewModel
    private lateinit var savedStateHandle: SavedStateHandle
    private lateinit var nodeRepository: FakeNodeRepository
    private val radioConfigRepository = FakeRadioConfigRepository()
    private val quickChatActionRepository = FakeQuickChatActionRepository()
    private val packetRepository = FakePacketRepository()
    private val connectionStateProvider = FakeServiceRepository()
    private val messagingController = FakeMessagingController()
    private val sendMessageUseCase = FakeSendMessageUseCase()
    private val customEmojiPrefs = FakeCustomEmojiPrefs()
    private val homoglyphPrefs = FakeHomoglyphPrefs()
    private val uiPrefs = FakeUiPrefs()
    private lateinit var filterPrefs: FakeFilterPrefs
    private val meshNotificationManager = FakeMeshNotificationManager()
    private val activeConversationTracker = ActiveConversationTracker()
    private val messageTranslationService = FakeMessageTranslationService()
    private val snackbarManager: SnackbarManager = SnackbarManager()

    private val testDispatcher = StandardTestDispatcher()

    private val transparentConfig = FakeRadioConfigRepository()
    private val transparentService = FakeServiceRepository()
    private val transparentNodeManager = FakeNodeManager()
    private val transparentIdentity = transparentNodeManager.connectionIdentity

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        savedStateHandle = SavedStateHandle(mapOf("contactKey" to "0!12345678"))
        nodeRepository = FakeNodeRepository()
        filterPrefs = FakeFilterPrefs()

        uiPrefs.showQuickChat.value = false

        viewModel = createViewModel()
    }

    private fun createViewModel(
        handle: SavedStateHandle = savedStateHandle,
        sendUseCase: SendMessageUseCase = sendMessageUseCase,
    ): MessageViewModel = MessageViewModel(
        savedStateHandle = handle,
        nodeRepository = nodeRepository,
        radioConfigRepository = radioConfigRepository,
        quickChatActionRepository = quickChatActionRepository,
        connectionStateProvider = connectionStateProvider,
        messagingController = messagingController,
        packetRepository = packetRepository,
        sendMessageUseCase = sendUseCase,
        customEmojiPrefs = customEmojiPrefs,
        homoglyphEncodingPrefs = homoglyphPrefs,
        filterPrefs = filterPrefs,
        uiPrefs = uiPrefs,
        meshNotificationManager = meshNotificationManager,
        activeConversationTracker = activeConversationTracker,
        messageTranslationService = messageTranslationService,
        snackbarManager = snackbarManager,
        transparentModeController =
        TransparentModeController(
            transparentConfig,
            transparentService,
            FakeRadioController(),
            transparentNodeManager,
            TestScope(),
        ),
    )

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /**
     * Runs one test on the fixture's test scheduler and cancels and awaits the view-model scope it owns inside the same
     * awaited runTest, so [tearDown] resets Main only after test-owned work has settled.
     */
    private fun runViewModelTest(block: suspend TestScope.() -> Unit) = runTest(testDispatcher) {
        try {
            block()
        } finally {
            viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    /**
     * Waits for work the view model launched on the real IO dispatcher.
     *
     * [advanceUntilIdle] only drains the test scheduler, but `safeLaunch(context = ioDispatcher)` passes an explicit
     * dispatcher to `viewModelScope.launch`, which overrides the `Dispatchers.setMain` replacement — so that coroutine
     * runs on real `Dispatchers.IO` and an assertion straight after `advanceUntilIdle` races it. That is why these
     * tests pass locally and fail on a loaded CI machine. Retries [verification] in real time until it holds, then
     * gives up with the assertion's own error.
     *
     * Assert on collection contents rather than calling `single()` inside [verification]: `single()` throws
     * `NoSuchElementException`, not `AssertionError`, so a transient empty collection would escape the retry.
     */
    private suspend fun eventually(
        pumpScheduler: Boolean = false,
        timeout: Duration = 5.seconds,
        verification: suspend () -> Unit,
    ) {
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            if (pumpScheduler) testDispatcher.scheduler.runCurrent()
            try {
                verification()
                return
            } catch (e: AssertionError) {
                if (start.elapsedNow() >= timeout) throw e
            }
            withContext(Dispatchers.Default) { delay(POLL_INTERVAL) }
        }
    }

    @Test fun testInitialization() = runViewModelTest { assertNotNull(viewModel) }

    @Test
    fun testMessageFilterEnabledFollowsTheGlobalSetting() = runViewModelTest {
        assertEquals(false, viewModel.messageFilterEnabled.value)
        filterPrefs.setFilterEnabled(true)
        assertEquals(true, viewModel.messageFilterEnabled.value)
    }

    private val draftContact = "0!12345678"

    /** Draft tests seed the stored value before loading, so the first read already has content. */
    private suspend fun loadDraftAndAwait(stored: String = "") {
        packetRepository.seedDraft(draftContact, stored)
        packetRepository.clearDraftWrites()
        val readsBefore = packetRepository.draftReadRequests.size
        viewModel.draftMessage.test {
            assertNull(awaitItem())
            viewModel.loadDraft(draftContact)
            assertEquals(stored, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        val source = packetRepository.currentMessageSource.first()
        assertEquals(
            listOf(FakePacketRepository.DraftReadRequest(draftContact, source)),
            packetRepository.draftReadRequests.drop(readsBefore),
            "the restored draft must come from a read of this contact's stored draft under its source",
        )
        // Drain the load coroutine fully before the caller starts asserting on debounce timing, so a slow CI machine
        // cannot interleave its tail with the edits that follow.
        testDispatcher.scheduler.advanceUntilIdle()
    }

    /** Path-only proof that the last draft read targeted [contact] under [source]. */
    private fun assertDraftRead(contact: String = draftContact, source: DatabaseSource) {
        assertEquals(
            FakePacketRepository.DraftReadRequest(contact, source),
            packetRepository.draftReadRequests.lastOrNull(),
            "the load path must read $contact's draft under $source",
        )
    }

    /**
     * Forwarded read identities without the fake's admission outcome; the real PacketRepositoryTest gates own whether a
     * superseded token applies anything.
     */
    private fun forwardedReadAcks(): List<Pair<Triple<String, Long, Long>, DatabaseSource?>> =
        packetRepository.readAcknowledgments.map {
            Triple(it.contact, it.messageUuid, it.lastReadTimestamp) to it.source
        }

    /**
     * Waits for the view model's draft state to reach [expectedMessage]/[expectedRestore], draining the test scheduler
     * while real IO work completes. Asserts the last observed state on timeout.
     */
    private suspend fun awaitDraftState(
        target: MessageViewModel,
        expectedMessage: String?,
        expectedRestore: MessageViewModel.DraftRestore,
    ) {
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            testDispatcher.scheduler.advanceUntilIdle()
            if (target.draftMessage.value == expectedMessage && target.draftRestore.value == expectedRestore) return
            if (start.elapsedNow() >= 5.seconds) {
                assertEquals(expectedRestore, target.draftRestore.value)
                assertEquals(expectedMessage, target.draftMessage.value)
            }
            withContext(Dispatchers.Default) { delay(POLL_INTERVAL) }
        }
    }

    @Test fun testDraftIsRestoredFromTheRepository() = runViewModelTest { loadDraftAndAwait(stored = "half typed") }

    /**
     * Joins the coroutine that resumes after the held read's IO child and performs the view model's guarded
     * publication, pumping the test scheduler while the real IO read completes. Completion therefore proves the stale
     * result was consumed without publication before callers assert on draft state.
     */
    private suspend fun awaitDraftLoadCompletion(job: Job) {
        eventually {
            testDispatcher.scheduler.advanceUntilIdle()
            assertTrue(job.isCompleted, "the held draft read must be consumed by the view model")
        }
        job.join()
    }

    @Test
    fun testDraftEditBeforeTheLoadStartsIsIgnored() = runViewModelTest {
        // The composer reports its initial empty value as soon as it composes; that must not erase a stored draft.
        viewModel.setDraftMessage("")
        assertNull(viewModel.draftMessage.value)

        loadDraftAndAwait(stored = "survived")
        assertEquals("survived", viewModel.draftMessage.value)
    }

    @Test
    fun testDraftPersistenceDebouncesRapidEdits() = runViewModelTest {
        loadDraftAndAwait()
        viewModel.setDraftMessage("a")
        testDispatcher.scheduler.runCurrent()
        testDispatcher.scheduler.advanceTimeBy(100L)

        viewModel.setDraftMessage("ab")
        testDispatcher.scheduler.runCurrent()
        testDispatcher.scheduler.advanceTimeBy(100L)

        viewModel.setDraftMessage("abc")
        testDispatcher.scheduler.runCurrent()

        assertEquals("abc", viewModel.draftMessage.value)
        // The SavedState overlay records on acceptance so a recreation or conversation switch during the debounce keeps
        // the typed text; only the durable database write is deferred to avoid per-keystroke disk writes.
        assertEquals("abc", savedStateHandle.get<String>("draftMessage:$draftContact"))

        testDispatcher.scheduler.advanceTimeBy(299L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("abc", savedStateHandle.get<String>("draftMessage:$draftContact"))
        assertTrue(packetRepository.draftWrites.isEmpty(), "the database write stays debounced")

        testDispatcher.scheduler.advanceTimeBy(1L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("abc", savedStateHandle.get<String>("draftMessage:$draftContact"))
        val source = packetRepository.currentMessageSource.first()
        advanceUntilIdle()
        eventually {
            assertEquals(
                listOf(FakePacketRepository.DraftWrite(draftContact, "abc", source, true)),
                packetRepository.draftWrites,
            )
        }
    }

    @Test
    fun aPendingFlushUnderASwitchedDatabaseWritesNothingIntoTheReplacement() = runViewModelTest {
        loadDraftAndAwait()
        viewModel.setDraftMessage("typed for the active database")
        testDispatcher.scheduler.runCurrent()

        // The debounced flush still has its target database when the handoff lands: the timer is dropped and the
        // replacement's stored draft reloads into the composer — here a contact with no rows at all, whose token is
        // the active database's, not something inferred from row presence.
        val replacement = DatabaseSource()
        packetRepository.publishMessageSource(replacement)
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(packetRepository.draftWrites.isEmpty(), "the superseded flush persists nothing")
        awaitDraftState(
            viewModel,
            "",
            MessageViewModel.DraftRestore(draftContact, replacement, "", generation = 1L),
        )
        assertDraftRead(source = replacement)
    }

    @Test
    fun aDatabaseHandoffReloadsTheSameConversationUnderTheReplacementDatabase() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        loadDraftAndAwait(stored = "draft in A")

        val sourceB = DatabaseSource()
        packetRepository.publishMessageSource(sourceB)
        packetRepository.seedDraft(draftContact, "draft in B", sourceB)
        awaitDraftState(
            viewModel,
            "draft in B",
            MessageViewModel.DraftRestore(draftContact, sourceB, "draft in B", generation = 1L),
        )
        assertDraftRead(source = sourceB)

        // Round-trip: each generation's own draft is what the conversation reloads under.
        packetRepository.publishMessageSource(sourceA)
        awaitDraftState(
            viewModel,
            "draft in A",
            MessageViewModel.DraftRestore(draftContact, sourceA, "draft in A", generation = 2L),
        )
        assertDraftRead(source = sourceA)

        packetRepository.publishMessageSource(sourceB)
        awaitDraftState(
            viewModel,
            "draft in B",
            MessageViewModel.DraftRestore(draftContact, sourceB, "draft in B", generation = 3L),
        )
        assertDraftRead(source = sourceB)

        // Typing under the replacement persists into the replacement only.
        viewModel.setDraftMessage("typed on B")
        testDispatcher.scheduler.advanceTimeBy(300L)
        testDispatcher.scheduler.runCurrent()
        // The flush runs on real IO: retry until its record lands.
        eventually {
            assertEquals(
                listOf(FakePacketRepository.DraftWrite(draftContact, "typed on B", sourceB, true)),
                packetRepository.draftWrites,
            )
        }

        // And the previous database still holds its own draft: nothing leaked from B back into A — the reload
        // under A surfaces A's stored draft again through the view model instead of B's typing.
        packetRepository.publishMessageSource(sourceA)
        awaitDraftState(
            viewModel,
            "draft in A",
            MessageViewModel.DraftRestore(draftContact, sourceA, "draft in A", generation = 4L),
        )
        assertDraftRead(source = sourceA)
    }

    @Test
    fun aHandoffDoesNotCarryTheSavedStateOverlayIntoTheReplacementDatabase() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        loadDraftAndAwait(stored = "draft in A")
        savedStateHandle["draftMessage:$draftContact"] = "unflushed keystrokes from A"

        val sourceB = DatabaseSource()
        val gate = CompletableDeferred<Unit>()
        packetRepository.holdDraftReads = gate
        packetRepository.publishMessageSource(sourceB)
        packetRepository.seedDraft(draftContact, "draft in B", sourceB)
        testDispatcher.scheduler.runCurrent()
        eventually { assertTrue(packetRepository.startedDraftReads >= 2) }
        assertDraftRead(source = sourceB)

        assertNull(
            savedStateHandle.get<String>("draftMessage:$draftContact"),
            "the source-less overlay belongs to A and is removed on the handoff",
        )
        gate.complete(Unit)
        awaitDraftState(
            viewModel,
            "draft in B",
            MessageViewModel.DraftRestore(draftContact, sourceB, "draft in B", generation = 1L),
        )

        // Round-trip: the overlay was typed under A and must surface in neither database's reload.
        packetRepository.publishMessageSource(sourceA)
        awaitDraftState(
            viewModel,
            "draft in A",
            MessageViewModel.DraftRestore(draftContact, sourceA, "draft in A", generation = 2L),
        )
        assertDraftRead(source = sourceA)

        packetRepository.publishMessageSource(sourceB)
        awaitDraftState(
            viewModel,
            "draft in B",
            MessageViewModel.DraftRestore(draftContact, sourceB, "draft in B", generation = 3L),
        )
        assertDraftRead(source = sourceB)
    }

    @Test
    fun aRecreatedViewModelDoesNotAdoptASavedStateOverlayFromTheSupersededSource() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        loadDraftAndAwait(stored = "draft in A")
        savedStateHandle["draftMessage:$draftContact"] = "unflushed keystrokes from A"

        val sourceB = DatabaseSource()
        packetRepository.publishMessageSource(sourceB)
        packetRepository.seedDraft(draftContact, "draft in B", sourceB)
        awaitDraftState(
            viewModel,
            "draft in B",
            MessageViewModel.DraftRestore(draftContact, sourceB, "draft in B", generation = 1L),
        )
        assertDraftRead(source = sourceB)
        assertNull(savedStateHandle.get<String>("draftMessage:$draftContact"))

        // A fresh view model reading the same saved-state handle must not carry A's unflushed text into B.
        val recreated = createViewModel()
        try {
            recreated.loadDraft(draftContact)
            awaitDraftState(
                recreated,
                "draft in B",
                MessageViewModel.DraftRestore(draftContact, sourceB, "draft in B", generation = 0L),
            )
            assertDraftRead(source = sourceB)
        } finally {
            recreated.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aLoadDelayedAcrossAHandoffPublishesNothingFromTheSupersededDatabase() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        val sourceB = DatabaseSource()
        packetRepository.seedDraft(draftContact, "draft in A", sourceA)
        packetRepository.seedDraft(draftContact, "draft in B", sourceB)

        val gate = CompletableDeferred<Unit>()
        packetRepository.holdDraftReads = gate
        viewModel.loadDraft(draftContact)
        testDispatcher.scheduler.runCurrent()
        eventually { assertTrue(packetRepository.startedDraftReads >= 1) }
        assertDraftRead(source = sourceA)
        assertNull(viewModel.draftMessage.value, "the read is still held")

        // The database moves out from under the suspended read: it must publish nothing when released, and the
        // handoff's own reload under the replacement is what lands.
        packetRepository.publishMessageSource(sourceB)
        testDispatcher.scheduler.runCurrent()
        eventually { assertTrue(packetRepository.startedDraftReads >= 2) }
        assertDraftRead(source = sourceB)
        assertEquals(
            MessageViewModel.DraftRestore(draftContact, sourceB, "", generation = 1L, reset = true),
            viewModel.draftRestore.value,
        )
        gate.complete(Unit)
        awaitDraftState(
            viewModel,
            "draft in B",
            MessageViewModel.DraftRestore(draftContact, sourceB, "draft in B", generation = 1L),
        )
        assertTrue(packetRepository.completedDraftReads >= 2)
    }

    @Test
    fun typingUnderAHandoffSurvivesTheDelayedLoadedDraft() = runViewModelTest {
        loadDraftAndAwait(stored = "draft in A")
        val sourceB = DatabaseSource()
        val gate = CompletableDeferred<Unit>()
        packetRepository.holdDraftReads = gate
        packetRepository.seedDraft(draftContact, "stored in B", sourceB)
        packetRepository.publishMessageSource(sourceB)
        testDispatcher.scheduler.runCurrent()
        eventually { assertTrue(packetRepository.startedDraftReads >= 2) }
        assertDraftRead(source = sourceB)
        val heldRead = assertNotNull(packetRepository.heldDraftRead)
        assertEquals("stored in B", heldRead.value)
        val heldLoadJob = assertNotNull(heldRead.job)

        assertEquals(
            MessageViewModel.DraftRestore(draftContact, sourceB, "", generation = 1L, reset = true),
            viewModel.draftRestore.value,
            "the handoff resets ownership immediately, before the load publishes",
        )
        assertNull(viewModel.draftMessage.value)

        // Typing arrives while the stored B draft is still held: it must not be lost or overwritten by that draft.
        viewModel.setDraftMessage("typed in B")
        assertEquals("typed in B", viewModel.draftMessage.value)
        testDispatcher.scheduler.advanceTimeBy(300L)
        testDispatcher.scheduler.runCurrent()
        eventually {
            assertEquals(
                listOf(FakePacketRepository.DraftWrite(draftContact, "typed in B", sourceB, true)),
                packetRepository.draftWrites,
            )
        }

        gate.complete(Unit)
        awaitDraftLoadCompletion(heldLoadJob)
        awaitDraftState(
            viewModel,
            "typed in B",
            MessageViewModel.DraftRestore(draftContact, sourceB, "typed in B", generation = 1L),
        )
        assertTrue(packetRepository.draftWrites.none { it.draft == "stored in B" })
    }

    @Test
    fun aHandoffResetsOwnershipEvenWhenBothDatabasesStoreEqualDraftText() = runViewModelTest {
        loadDraftAndAwait(stored = "same text")
        val sourceB = DatabaseSource()
        val gate = CompletableDeferred<Unit>()
        packetRepository.holdDraftReads = gate
        packetRepository.publishMessageSource(sourceB)
        packetRepository.seedDraft(draftContact, "same text", sourceB)
        testDispatcher.scheduler.runCurrent()
        eventually { assertTrue(packetRepository.startedDraftReads >= 2) }
        assertDraftRead(source = sourceB)

        assertEquals(
            MessageViewModel.DraftRestore(draftContact, sourceB, "", generation = 1L, reset = true),
            viewModel.draftRestore.value,
            "equal text does not let A's draft pass as B's before B's load publishes",
        )

        gate.complete(Unit)
        awaitDraftState(
            viewModel,
            "same text",
            MessageViewModel.DraftRestore(draftContact, sourceB, "same text", generation = 1L),
        )
    }

    @Test
    fun aHandoffToAnEmptyContactResetsOwnershipWithoutPersistingTheOldDraft() = runViewModelTest {
        loadDraftAndAwait(stored = "draft in A")
        val sourceB = DatabaseSource()
        val gate = CompletableDeferred<Unit>()
        packetRepository.holdDraftReads = gate
        packetRepository.publishMessageSource(sourceB)
        testDispatcher.scheduler.runCurrent()
        eventually { assertTrue(packetRepository.startedDraftReads >= 2) }
        assertDraftRead(source = sourceB)

        assertEquals(
            MessageViewModel.DraftRestore(draftContact, sourceB, "", generation = 1L, reset = true),
            viewModel.draftRestore.value,
        )
        gate.complete(Unit)
        awaitDraftState(
            viewModel,
            "",
            MessageViewModel.DraftRestore(draftContact, sourceB, "", generation = 1L),
        )
        assertTrue(packetRepository.draftWrites.isEmpty(), "an empty contact's reset writes nothing")
    }

    @Test
    fun aHandoffResetDoesNotWriteTheReplacementDraftAndItsDelayedDraftStillLoads() = runViewModelTest {
        loadDraftAndAwait(stored = "draft in A")
        val sourceB = DatabaseSource()
        val gate = CompletableDeferred<Unit>()
        packetRepository.holdDraftReads = gate
        packetRepository.publishMessageSource(sourceB)
        packetRepository.seedDraft(draftContact, "stored in B", sourceB)
        testDispatcher.scheduler.runCurrent()
        eventually { assertTrue(packetRepository.startedDraftReads >= 2) }
        assertDraftRead(source = sourceB)

        assertEquals(
            MessageViewModel.DraftRestore(draftContact, sourceB, "", generation = 1L, reset = true),
            viewModel.draftRestore.value,
        )
        assertTrue(packetRepository.draftWrites.isEmpty(), "the programmatic reset writes no blank draft")

        gate.complete(Unit)
        awaitDraftState(
            viewModel,
            "stored in B",
            MessageViewModel.DraftRestore(draftContact, sourceB, "stored in B", generation = 1L),
        )
        assertTrue(packetRepository.completedDraftReads >= 2)
        assertTrue(packetRepository.draftWrites.isEmpty(), "loading the replacement draft writes nothing")
        assertEquals("stored in B", packetRepository.getDraft(draftContact, sourceB))
    }

    @Test
    fun clearingOrSendingDisarmsTheDelayedLoadedDraft() = runViewModelTest {
        loadDraftAndAwait(stored = "draft in A")
        val sourceB = DatabaseSource()
        val gate = CompletableDeferred<Unit>()
        packetRepository.holdDraftReads = gate
        packetRepository.seedDraft(draftContact, "stored in B", sourceB)
        packetRepository.publishMessageSource(sourceB)
        testDispatcher.scheduler.runCurrent()
        eventually { assertTrue(packetRepository.startedDraftReads >= 2) }
        assertDraftRead(source = sourceB)
        val heldRead = assertNotNull(packetRepository.heldDraftRead)
        assertEquals("stored in B", heldRead.value)
        val heldLoadJob = assertNotNull(heldRead.job)

        viewModel.setDraftMessage("typed in B")
        viewModel.clearDraftMessage()
        assertEquals("", viewModel.draftMessage.value)
        assertEquals(
            MessageViewModel.DraftRestore(draftContact, sourceB, "", generation = 1L),
            viewModel.draftRestore.value,
        )
        eventually {
            assertEquals(
                listOf(FakePacketRepository.DraftWrite(draftContact, "", sourceB, true)),
                packetRepository.draftWrites,
            )
        }

        gate.complete(Unit)
        awaitDraftLoadCompletion(heldLoadJob)
        awaitDraftState(
            viewModel,
            "",
            MessageViewModel.DraftRestore(draftContact, sourceB, "", generation = 1L),
        )
        assertEquals("", packetRepository.getDraft(draftContact, sourceB))
    }

    @Test
    fun aStaleEditFromThePreviousSourceOwnerCannotOverwriteTheReplacementDraft() = runViewModelTest {
        loadDraftAndAwait(stored = "draft in A")
        val ownerA = assertNotNull(viewModel.currentDraftOwner())
        val sourceB = DatabaseSource()
        val gate = CompletableDeferred<Unit>()
        packetRepository.holdDraftReads = gate
        packetRepository.publishMessageSource(sourceB)
        packetRepository.seedDraft(draftContact, "stored in B", sourceB)
        testDispatcher.scheduler.runCurrent()
        eventually { assertTrue(packetRepository.startedDraftReads >= 2) }

        assertFalse(viewModel.setDraftMessage("stale delayed A edit", ownerA))
        assertEquals(
            MessageViewModel.DraftRestore(draftContact, sourceB, "", generation = 1L, reset = true),
            viewModel.draftRestore.value,
        )
        gate.complete(Unit)
        awaitDraftState(
            viewModel,
            "stored in B",
            MessageViewModel.DraftRestore(draftContact, sourceB, "stored in B", generation = 1L),
        )
        assertFalse(viewModel.setDraftMessage("stale delayed A edit", ownerA))
        assertEquals("stored in B", viewModel.draftMessage.value)
        assertTrue(packetRepository.draftWrites.isEmpty(), "a stale edit must not disarm or overwrite B's load")
    }

    @Test
    fun aComposerSendCapturedBeforeASourcePublicationIsRefusedBeforeDispatch() = runViewModelTest {
        loadDraftAndAwait(stored = "draft in A")
        val ownerA = assertNotNull(viewModel.currentDraftOwner())
        packetRepository.publishMessageSource(DatabaseSource())
        var accepted = false
        assertTrue(
            viewModel.sendMessage(
                str = "text from A",
                contactKey = draftContact,
                replyId = 123,
                owner = ownerA,
                replySource = ownerA.source,
                onAccepted = { accepted = true },
            ),
            "the click-time owner still matches before the collector runs",
        )
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(sendMessageUseCase.sent.isEmpty(), "a stale source must not dispatch or persist")
        assertTrue(packetRepository.savedPackets.isEmpty())
        assertFalse(accepted)
    }

    @Test
    fun acceptedDraftOverlayIsSettledForItsSourceEvenAfterAnotherSourcePublishes() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "stored in A")
        val scripted = ScriptedSendMessageUseCase()
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(
                target,
                "stored in A",
                MessageViewModel.DraftRestore(draftContact, sourceA, "stored in A", generation = 0L),
            )
            assertDraftRead(source = sourceA)
            target.setDraftMessage("accepted in A")

            val gate = CompletableDeferred<Unit>()
            scripted.gates += gate
            var accepted = false
            assertTrue(
                target.sendMessage(
                    str = "accepted in A",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                    onAccepted = { accepted = true },
                ),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(
                listOf(ScriptedSendMessageUseCase.Sent("accepted in A", draftContact, null, sourceA)),
                scripted.sent,
            )

            val sourceB = DatabaseSource()
            packetRepository.seedDraft(draftContact, "draft in B", sourceB)
            packetRepository.publishMessageSource(sourceB)
            testDispatcher.scheduler.runCurrent()
            awaitDraftState(
                target,
                "draft in B",
                MessageViewModel.DraftRestore(draftContact, sourceB, "draft in B", generation = 1L),
            )
            assertDraftRead(source = sourceB)

            gate.complete(Unit)
            testDispatcher.scheduler.runCurrent()
            assertTrue(accepted)
            assertEquals("draft in B", target.draftMessage.value, "another source's draft must survive the settlement")
            assertEquals(
                MessageViewModel.DraftRestore(draftContact, sourceB, "draft in B", generation = 1L),
                target.draftRestore.value,
            )

            packetRepository.publishMessageSource(sourceA)
            testDispatcher.scheduler.runCurrent()
            awaitDraftState(
                target,
                "",
                MessageViewModel.DraftRestore(draftContact, sourceA, "", generation = 2L),
            )
            assertDraftRead(source = sourceB)
            assertEquals(
                2,
                packetRepository.draftReadRequests.size,
                "the settled clear on A comes from its pending overlay, not a database read",
            )
            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            eventually {
                assertTrue(
                    packetRepository.draftWrites.any { it.source == sourceA && it.draft.isEmpty() && it.applied },
                )
            }
            assertTrue(
                packetRepository.draftWrites.none {
                    it.source == sourceA && it.draft == "accepted in A" && it.applied
                },
                "the accepted source must settle to blank rather than restore or resave its text",
            )
            assertEquals("", packetRepository.getDraft(draftContact, sourceA))
        } finally {
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun anAcceptedSendClearsItsStoredDraftDurablyForAFreshViewModelAfterASourceSwitch() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "sent in A")
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val gate = CompletableDeferred<Unit>()
        scripted.gates += gate
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(
                target,
                "sent in A",
                MessageViewModel.DraftRestore(draftContact, sourceA, "sent in A", generation = 0L),
            )
            assertDraftRead(source = sourceA)

            assertTrue(
                target.sendMessage(
                    str = "sent in A",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            // The admission itself retired the stored draft, before any scheduling could move the database on.
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }

            // The composer moves to another database while the send is still in flight.
            val sourceB = DatabaseSource()
            packetRepository.seedDraft(draftContact, "stored in B", sourceB)
            packetRepository.publishMessageSource(sourceB)
            testDispatcher.scheduler.runCurrent()
            awaitDraftState(
                target,
                "stored in B",
                MessageViewModel.DraftRestore(draftContact, sourceB, "stored in B", generation = 1L),
            )
            assertDraftRead(source = sourceB)

            // Acceptance settles after the switch, where only an in-memory overlay could act: the stored draft
            // must already be gone.
            gate.complete(Unit)
            testDispatcher.scheduler.runCurrent()
            assertEquals("stored in B", target.draftMessage.value, "the switch's draft survives the settlement")

            // A fresh view model returning to A reads the database, not the old view model's memory.
            packetRepository.publishMessageSource(sourceA)
            val recreated = createViewModel(handle = SavedStateHandle(mapOf("contactKey" to draftContact)))
            try {
                recreated.loadDraft(draftContact)
                awaitDraftState(
                    recreated,
                    "",
                    MessageViewModel.DraftRestore(draftContact, sourceA, "", generation = 0L),
                )
                assertDraftRead(source = sourceA)
                eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }
            } finally {
                recreated.viewModelScope.coroutineContext.job.cancelAndJoin()
            }
        } finally {
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun anAcceptedSendClearsAWhitespacePaddedStoredDraftItsComposerTextStillMatches() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "sent in A ")
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(
                target,
                "sent in A ",
                MessageViewModel.DraftRestore(draftContact, sourceA, "sent in A ", generation = 0L),
            )
            assertDraftRead(source = sourceA)

            // The composer trims surrounding whitespace off the submission while the stored draft keeps its exact
            // keystrokes: the clear carries the submitted text and the admitted transaction matches it modulo
            // surrounding whitespace, retiring the exact stored bytes.
            assertTrue(
                target.sendMessage(
                    str = "sent in A",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }
            assertEquals(
                "sent in A",
                scripted.draftClearTexts.single(),
                "the clear carries the submitted text, not the stored bytes",
            )
            assertNull(scripted.draftClears.single().text, "an accepted send retires its clear token")
        } finally {
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aTypedDraftPersistedVerbatimIsStillClearedByItsTrimmedSubmission() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(target, "", MessageViewModel.DraftRestore(draftContact, sourceA, "", generation = 0L))
            assertDraftRead(source = sourceA)
            target.setDraftMessage("typed draft  ")
            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("typed draft  ", packetRepository.getDraft(draftContact, sourceA)) }

            assertTrue(
                target.sendMessage(
                    str = "typed draft",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }
            assertEquals("typed draft", scripted.draftClearTexts.single())
            assertNull(scripted.draftClears.single().text, "an accepted send retires its clear token")
        } finally {
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aPendingDraftFlushCancelledByASendCannotRestoreTheAdmittedClear() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val gate = CompletableDeferred<Unit>()
        scripted.gates += gate
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(target, "", MessageViewModel.DraftRestore(draftContact, sourceA, "", generation = 0L))
            assertDraftRead(source = sourceA)
            target.setDraftMessage("typed draft")
            assertTrue(
                target.sendMessage(
                    str = "typed draft",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            // The admitted save retired the stored draft while the send is still gated in flight.
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }

            // The unflushed persistence debounce must not land after that clear and restore the sent text.
            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            assertEquals("", packetRepository.getDraft(draftContact, sourceA))

            gate.complete(Unit)
            testDispatcher.scheduler.runCurrent()
            assertEquals("", target.draftMessage.value, "the accepted send clears the composer")
        } finally {
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aSameStorageReopenKeepsPendingDraftOverTheStaleStoredDraftAndRestartsPersistence() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        loadDraftAndAwait(stored = "stored in A")
        viewModel.setDraftMessage("pending in A")
        testDispatcher.scheduler.runCurrent()

        val reopened = packetRepository.publishReopenedMessageSource()
        assertNotEquals(sourceA, reopened, "a reopened pool mints a fresh handle token")
        assertEquals(sourceA.sameStorageKey, reopened.sameStorageKey)
        eventually(pumpScheduler = true) {
            assertEquals("pending in A", viewModel.draftMessage.value)
            assertEquals(
                MessageViewModel.DraftRestore(draftContact, reopened, "pending in A", generation = 1L),
                viewModel.draftRestore.value,
            )
        }
        assertEquals(
            listOf(FakePacketRepository.DraftReadRequest(draftContact, sourceA)),
            packetRepository.draftReadRequests,
            "the reopened same-storage load restores from its pending overlay without a database read",
        )
        assertEquals("pending in A", savedStateHandle.get<String>("draftMessage:$draftContact"))
        assertTrue(packetRepository.draftWrites.none { it.source == sourceA && it.applied })
        assertTrue(packetRepository.draftWrites.none { it.source == reopened && it.draft == "stored in A" })

        testDispatcher.scheduler.advanceTimeBy(300L)
        testDispatcher.scheduler.runCurrent()
        eventually {
            assertEquals("pending in A", packetRepository.getDraft(draftContact, reopened))
            assertTrue(
                FakePacketRepository.DraftWrite(draftContact, "pending in A", reopened, true) in
                    packetRepository.draftWrites,
            )
        }
    }

    @Test
    fun aSameStorageReopenCarriesPendingClearInsteadOfReloadingStaleStoredText() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        loadDraftAndAwait(stored = "stale stored")
        viewModel.clearDraftMessage()

        val reopened = packetRepository.publishReopenedMessageSource()
        eventually(pumpScheduler = true) {
            assertEquals("", viewModel.draftMessage.value)
            assertEquals(
                MessageViewModel.DraftRestore(draftContact, reopened, "", generation = 1L),
                viewModel.draftRestore.value,
            )
        }
        assertEquals(
            listOf(FakePacketRepository.DraftReadRequest(draftContact, sourceA)),
            packetRepository.draftReadRequests,
            "the reopened same-storage load carries its pending clear without a database read",
        )
        assertEquals(
            "stale stored",
            packetRepository.getDraft(draftContact, reopened),
            "the pending clear must not fall back to reading the older stored draft",
        )
        assertTrue(packetRepository.draftWrites.none { it.source == sourceA && it.applied })

        testDispatcher.scheduler.advanceTimeBy(300L)
        testDispatcher.scheduler.runCurrent()
        eventually {
            assertEquals("", packetRepository.getDraft(draftContact, reopened))
            assertTrue(
                FakePacketRepository.DraftWrite(draftContact, "", reopened, true) in packetRepository.draftWrites,
            )
        }
    }

    @Test
    fun aSameStorageReopenKeepsPendingSubmissionAndLateAcceptanceSettlesTheFreshComposer() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "sent draft")
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val gate = CompletableDeferred<Unit>()
        scripted.gates += gate
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(
                target,
                "sent draft",
                MessageViewModel.DraftRestore(draftContact, sourceA, "sent draft", generation = 0L),
            )
            assertDraftRead(source = sourceA)
            target.setDraftMessage("sent draft")
            assertTrue(
                target.sendMessage(
                    str = "sent draft",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }

            val readsBeforeReopen = packetRepository.draftReadRequests.size
            val reopened = packetRepository.publishReopenedMessageSource()
            testDispatcher.scheduler.runCurrent()
            awaitDraftState(
                target,
                "sent draft",
                MessageViewModel.DraftRestore(draftContact, reopened, "sent draft", generation = 1L),
            )
            assertEquals(
                emptyList(),
                packetRepository.draftReadRequests.drop(readsBeforeReopen),
                "the reopened same-storage load keeps its pending draft without a database read",
            )
            assertFalse(
                target.sendMessage(
                    str = "sent draft",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
                "the reservation must survive a same-storage reopen",
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)

            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            assertEquals(
                "",
                packetRepository.getDraft(draftContact, reopened),
                "reopening must not re-persist the pending draft over its admitted clear",
            )

            gate.complete(Unit)
            testDispatcher.scheduler.runCurrent()
            awaitDraftState(
                target,
                "",
                MessageViewModel.DraftRestore(draftContact, reopened, "", generation = 1L),
            )
            eventually { assertEquals("", packetRepository.getDraft(draftContact, reopened)) }

            val recreated = createViewModel(handle = SavedStateHandle(mapOf("contactKey" to draftContact)))
            try {
                recreated.loadDraft(draftContact)
                awaitDraftState(
                    recreated,
                    "",
                    MessageViewModel.DraftRestore(draftContact, reopened, "", generation = 0L),
                )
                assertDraftRead(source = reopened)
            } finally {
                recreated.viewModelScope.coroutineContext.job.cancelAndJoin()
            }
            assertEquals(1, packetRepository.savedPackets.size)
        } finally {
            gate.complete(Unit)
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aNewerEditAfterSameStorageReopenSurvivesTheLateAcceptanceOfTheEarlierSend() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "sent draft")
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val gate = CompletableDeferred<Unit>()
        scripted.gates += gate
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(
                target,
                "sent draft",
                MessageViewModel.DraftRestore(draftContact, sourceA, "sent draft", generation = 0L),
            )
            assertDraftRead(source = sourceA)
            target.setDraftMessage("sent draft")
            assertTrue(
                target.sendMessage(
                    str = "sent draft",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }

            val readsBeforeReopen = packetRepository.draftReadRequests.size
            val reopened = packetRepository.publishReopenedMessageSource()
            testDispatcher.scheduler.runCurrent()
            awaitDraftState(
                target,
                "sent draft",
                MessageViewModel.DraftRestore(draftContact, reopened, "sent draft", generation = 1L),
            )
            assertEquals(
                emptyList(),
                packetRepository.draftReadRequests.drop(readsBeforeReopen),
                "the reopened same-storage load keeps its pending draft without a database read",
            )
            target.setDraftMessage("newer in A")
            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("newer in A", packetRepository.getDraft(draftContact, reopened)) }

            gate.complete(Unit)
            testDispatcher.scheduler.runCurrent()
            assertEquals("newer in A", target.draftMessage.value)
            assertEquals("newer in A", packetRepository.getDraft(draftContact, reopened))
            assertTrue(
                packetRepository.draftWrites.none { it.source == reopened && it.draft.isEmpty() && it.applied },
            )
        } finally {
            gate.complete(Unit)
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aDelayedAcceptedSendCannotClearADraftEditedAwayAndBack() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "x")
        val scripted =
            ScriptedSendMessageUseCase(
                packetRepository,
                persistAdmittedDraft = true,
                admitAfterGate = true,
            )
        val gate = CompletableDeferred<Unit>()
        scripted.gates += gate
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(
                target,
                "x",
                MessageViewModel.DraftRestore(draftContact, sourceA, "x", generation = 0L),
            )
            assertDraftRead(source = sourceA)
            assertTrue(
                target.sendMessage(
                    str = "x",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)
            assertTrue(packetRepository.admittedSaves.isEmpty(), "the send is delayed before its admitted save")

            // The user edits away and back while the earlier send has not reached admission.
            target.setDraftMessage("y")
            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            eventually {
                assertEquals("y", packetRepository.getDraft(draftContact, sourceA))
                assertEquals(
                    listOf(FakePacketRepository.DraftWrite(draftContact, "y", sourceA, true)),
                    packetRepository.draftWrites,
                )
            }
            target.setDraftMessage("x")
            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            val expectedWrites =
                listOf(
                    FakePacketRepository.DraftWrite(draftContact, "y", sourceA, true),
                    FakePacketRepository.DraftWrite(draftContact, "x", sourceA, true),
                )
            eventually {
                assertEquals("x", packetRepository.getDraft(draftContact, sourceA))
                assertEquals(
                    expectedWrites,
                    packetRepository.draftWrites,
                    "the newer x must come from a fresh write after y",
                )
            }

            gate.complete(Unit)
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, packetRepository.admittedSaves.size)
            assertEquals("x", packetRepository.getDraft(draftContact, sourceA))
            assertEquals("x", target.draftMessage.value)
            assertEquals(expectedWrites, packetRepository.draftWrites, "no intermediate delete or repair may land")

            val recreated = createViewModel(handle = SavedStateHandle(mapOf("contactKey" to draftContact)))
            try {
                recreated.loadDraft(draftContact)
                awaitDraftState(
                    recreated,
                    "x",
                    MessageViewModel.DraftRestore(draftContact, sourceA, "x", generation = 0L),
                )
                assertDraftRead(source = sourceA)
            } finally {
                recreated.viewModelScope.coroutineContext.job.cancelAndJoin()
            }
        } finally {
            gate.complete(Unit)
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aFreshStorageAfterASwapNeverInheritsPendingDraftOrReservation() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "stored A")
        val scripted = ScriptedSendMessageUseCase()
        val gateA = CompletableDeferred<Unit>()
        val gateB = CompletableDeferred<Unit>()
        scripted.gates += gateA
        scripted.gates += gateB
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(
                target,
                "stored A",
                MessageViewModel.DraftRestore(draftContact, sourceA, "stored A", generation = 0L),
            )
            assertDraftRead(source = sourceA)
            target.setDraftMessage("pending A")
            assertTrue(
                target.sendMessage(
                    str = "pending A",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)

            val sourceB = DatabaseSource()
            packetRepository.seedDraft(draftContact, "restored stored B", sourceB)
            packetRepository.publishMessageSource(sourceB)
            testDispatcher.scheduler.runCurrent()
            awaitDraftState(
                target,
                "restored stored B",
                MessageViewModel.DraftRestore(draftContact, sourceB, "restored stored B", generation = 1L),
            )
            assertDraftRead(source = sourceB)

            assertTrue(
                target.sendMessage(
                    str = "restored stored B",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
                "a pending send on another storage must not reserve this storage's draft",
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(2, scripted.sent.size)
            assertEquals(listOf<DatabaseSource?>(sourceA, sourceB), scripted.sent.map { it.expectedSource })
            assertTrue(packetRepository.draftWrites.none { it.source == sourceB && it.draft == "pending A" })

            gateA.complete(Unit)
            testDispatcher.scheduler.runCurrent()
            assertEquals("restored stored B", target.draftMessage.value)
            gateB.complete(Unit)
            testDispatcher.scheduler.runCurrent()
            awaitDraftState(
                target,
                "",
                MessageViewModel.DraftRestore(draftContact, sourceB, "", generation = 1L),
            )
        } finally {
            gateA.complete(Unit)
            gateB.complete(Unit)
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aCancelledSendAfterAdmissionCannotReinsertItsDraftAndAFreshViewModelSeesItCleared() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "sent in A")
        val scripted =
            ScriptedSendMessageUseCase(
                packetRepository,
                persistAdmittedDraft = true,
                cancelAfterAdmission = true,
            )
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(
                target,
                "sent in A",
                MessageViewModel.DraftRestore(draftContact, sourceA, "sent in A", generation = 0L),
            )
            assertDraftRead(source = sourceA)
            target.setDraftMessage("sent in A")
            assertTrue(
                target.sendMessage(
                    str = "sent in A",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }
            val clear = scripted.draftClears.single()
            assertNull(clear.text, "cancellation retires the draft clear before releasing its reservation")

            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }
            assertTrue(
                packetRepository.draftWrites.none {
                    it.source == sourceA && it.draft == "sent in A" && it.applied
                },
                "a cancelled send must not re-arm a flush that re-inserts its admitted draft",
            )

            val recreated = createViewModel(handle = SavedStateHandle(mapOf("contactKey" to draftContact)))
            try {
                recreated.loadDraft(draftContact)
                awaitDraftState(
                    recreated,
                    "",
                    MessageViewModel.DraftRestore(draftContact, sourceA, "", generation = 0L),
                )
                assertDraftRead(source = sourceA)
            } finally {
                recreated.viewModelScope.coroutineContext.job.cancelAndJoin()
            }

            // A database block abandoned by its timeout can still finish with the retired token; it must not erase a
            // draft written after the cancelled send released its reservation.
            packetRepository.setDraft(draftContact, "sent in A", sourceA)
            packetRepository.saveQueuedPacketAdmitted(
                myNodeNum = 0,
                contactKey = draftContact,
                packet = textPacket(text = "sent in A", to = draftContact).copy(status = MessageStatus.QUEUED),
                receivedTime = 1L,
                source = sourceA,
                clearDraftMatching = clear,
            )
            assertEquals(
                "sent in A",
                packetRepository.getDraft(draftContact, sourceA),
                "a late abandoned admission cannot clear a draft after cancellation",
            )
        } finally {
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aRefusedSendReArmsTheDraftFlushItsEntryCancelled() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        val scripted = ScriptedSendMessageUseCase(packetRepository).apply { outcome = SendMessageOutcome.Refused }
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(target, "", MessageViewModel.DraftRestore(draftContact, sourceA, "", generation = 0L))
            assertDraftRead(source = sourceA)
            target.setDraftMessage("kept draft")

            assertTrue(
                target.sendMessage(
                    str = "kept draft",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)

            // The flush the send entry cancelled persists the kept draft once the refusal settles.
            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("kept draft", packetRepository.getDraft(draftContact, sourceA)) }
        } finally {
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aRefusedSendReArmsItsOwnDraftWhileAnotherConversationOwnsThePendingFlush() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        val otherContact = "0!87654321"
        val scripted = ScriptedSendMessageUseCase(packetRepository).apply { outcome = SendMessageOutcome.Refused }
        val sendGate = CompletableDeferred<Unit>()
        scripted.gates += sendGate
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(
                target,
                "",
                MessageViewModel.DraftRestore(draftContact, sourceA, "", generation = 0L),
            )
            assertDraftRead(source = sourceA)
            target.setDraftMessage("kept in A")
            assertTrue(
                target.sendMessage(
                    "kept in A",
                    draftContact,
                    null,
                    assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)

            // The composer moves to a second conversation whose edit owns the pending flush job.
            packetRepository.seedDraft(otherContact, "stored B")
            target.loadDraft(otherContact)
            awaitDraftState(
                target,
                "stored B",
                MessageViewModel.DraftRestore(otherContact, sourceA, "stored B", generation = 1L),
            )
            assertDraftRead(contact = otherContact, source = sourceA)
            target.setDraftMessage("pending in B")

            // The refusal settles while B's edit owns the pending flush.
            sendGate.complete(Unit)
            testDispatcher.scheduler.runCurrent()

            eventually {
                assertEquals(
                    "kept in A",
                    packetRepository.getDraft(draftContact, sourceA),
                    "the refused send re-arms its own draft without waiting for B's flush",
                )
            }

            // B's edit still persists through its own debounced flush.
            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("pending in B", packetRepository.getDraft(otherContact, sourceA)) }
        } finally {
            sendGate.complete(Unit)
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aSendAdmittedBeforeTheInitialLoadResolvesTheStoredDraftItRetires() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "older stored")
        val readGate = CompletableDeferred<Unit>()
        packetRepository.holdDraftReads = readGate
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val sendGate = CompletableDeferred<Unit>()
        scripted.gates += sendGate
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            testDispatcher.scheduler.runCurrent()
            eventually { assertTrue(packetRepository.startedDraftReads >= 1) }
            packetRepository.holdDraftReads = null
            assertDraftRead(source = sourceA)

            // The user edits and sends while the initial read is still held: no stored-draft observation exists.
            target.setDraftMessage("new typed")
            assertTrue(
                target.sendMessage("new typed", draftContact, null, assertNotNull(target.currentDraftOwner())),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)
            assertEquals(
                "older stored",
                scripted.draftClearPriors.single(),
                "the send resolves the stored draft from the admitted database before its clear",
            )
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }

            // The composer moves to another database before acceptance resumes.
            val sourceB = DatabaseSource()
            packetRepository.seedDraft(draftContact, "stored in B", sourceB)
            packetRepository.publishMessageSource(sourceB)
            testDispatcher.scheduler.runCurrent()
            eventually {
                assertEquals("stored in B", target.draftMessage.value)
                assertDraftRead(source = sourceB)
            }
            sendGate.complete(Unit)
            testDispatcher.scheduler.runCurrent()

            // Return to A before the fresh view model loads: the admitted clear must have retired A's stored draft.
            packetRepository.publishMessageSource(sourceA)
            testDispatcher.scheduler.runCurrent()
            val recreated = createViewModel(handle = SavedStateHandle(mapOf("contactKey" to draftContact)))
            try {
                recreated.loadDraft(draftContact)
                awaitDraftState(
                    recreated,
                    "",
                    MessageViewModel.DraftRestore(draftContact, sourceA, "", generation = 0L),
                )
                assertDraftRead(source = sourceA)
                assertEquals(
                    "",
                    packetRepository.getDraft(draftContact, sourceA),
                    "a fresh view model must not restore the retired stored draft",
                )
            } finally {
                recreated.viewModelScope.coroutineContext.job.cancelAndJoin()
            }
        } finally {
            readGate.complete(Unit)
            sendGate.complete(Unit)
            packetRepository.holdDraftReads = null
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun anAdoptedDraftThatDiffersFromTheStoredDraftRetiresItOnAdmission() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "older stored")
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact, prefill = "sent prefill")
            awaitDraftState(
                target,
                "older stored",
                MessageViewModel.DraftRestore(
                    draftContact,
                    sourceA,
                    "older stored",
                    generation = 0L,
                    prefill = "sent prefill",
                ),
            )
            assertDraftRead(source = sourceA)
            assertTrue(target.adoptDraftMessage("sent prefill", target.currentDraftOwner()))
            assertTrue(
                target.sendMessage("sent prefill", draftContact, null, assertNotNull(target.currentDraftOwner())),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)
            assertEquals(
                "older stored",
                scripted.draftClearPriors.single(),
                "the adoption's replaced stored draft rides into the admitted clear",
            )
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }
        } finally {
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun anAdmittedDraftWriteStaysObservedWhenTheSourcePublishesBeforeItReturns() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        val sourceB = DatabaseSource()
        packetRepository.seedDraft(draftContact, "old stored")
        loadDraftAndAwait(stored = "old stored")
        val writeGate = CompletableDeferred<Unit>()
        packetRepository.holdDraftWrites = writeGate
        packetRepository.onDraftWriteAdmitted = { packetRepository.publishMessageSource(sourceB) }
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(
                target,
                "old stored",
                MessageViewModel.DraftRestore(draftContact, sourceA, "old stored", generation = 0L),
            )
            assertDraftRead(source = sourceA)
            target.setDraftMessage("flushed edit")
            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            eventually { assertTrue(packetRepository.startedDraftWrites >= 1) }
            writeGate.complete(Unit)
            packetRepository.holdDraftWrites = null
            testDispatcher.scheduler.runCurrent()
            eventually {
                assertTrue(
                    FakePacketRepository.DraftWrite(draftContact, "flushed edit", sourceA, true) in
                        packetRepository.draftWrites,
                )
            }
            // Only the gated write publishes mid-write; later writes settle without a publication.
            packetRepository.onDraftWriteAdmitted = null

            // Back on A, the composer reloads its pending overlay and a later send must know the flushed value.
            packetRepository.publishMessageSource(sourceA)
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("flushed edit", target.draftMessage.value) }
            target.setDraftMessage("later typed")
            assertTrue(
                target.sendMessage("later typed", draftContact, null, assertNotNull(target.currentDraftOwner())),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size, "the later send must reach the scripted use case")
            assertEquals(
                "flushed edit",
                scripted.draftClearPriors.single(),
                "the admitted write's value stays the known stored draft across the mid-write publication",
            )
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }
        } finally {
            packetRepository.onDraftWriteAdmitted = null
            writeGate.complete(Unit)
            packetRepository.holdDraftWrites = null
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aComposerSendNeverClearsAStoredDraftItsTextNoLongerMatches() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "older stored")
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(
                target,
                "older stored",
                MessageViewModel.DraftRestore(draftContact, sourceA, "older stored", generation = 0L),
            )
            assertDraftRead(source = sourceA)
            target.setDraftMessage("typed after")
            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("typed after", packetRepository.getDraft(draftContact, sourceA)) }

            // A submission whose text no longer matches the stored draft cannot erase the newer draft.
            assertTrue(
                target.sendMessage(
                    str = "sent in A",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("typed after", packetRepository.getDraft(draftContact, sourceA)) }
            assertEquals("typed after", target.draftMessage.value)
        } finally {
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aRefusedComposerSendKeepsItsDraftAndAllowsTheRetry() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        val scripted = ScriptedSendMessageUseCase(packetRepository).apply { outcome = SendMessageOutcome.Refused }
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(
                target,
                "",
                MessageViewModel.DraftRestore(draftContact, sourceA, "", generation = 0L),
            )
            assertDraftRead(source = sourceA)
            target.setDraftMessage("kept draft")

            assertTrue(
                target.sendMessage(
                    str = "kept draft",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)
            assertNull(scripted.draftClears.single().text, "a refused send retires its draft clear")
            assertEquals("kept draft", target.draftMessage.value, "a refusal changes no draft state")
            assertTrue(packetRepository.admittedSaves.isEmpty(), "the refusal never admitted a save")

            // The reservation released with the refusal, so the retry is admitted.
            assertTrue(
                target.sendMessage(
                    str = "kept draft",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(2, scripted.sent.size)
            assertTrue(scripted.draftClears.all { it.text == null }, "the retried refusal also retires its clear")
        } finally {
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun anAcceptedSendRetiresTheOlderPersistedDraftAfterAStorageHandoffBeforeAcceptance() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "older stored")
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val gate = CompletableDeferred<Unit>()
        scripted.gates += gate
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(
                target,
                "older stored",
                MessageViewModel.DraftRestore(draftContact, sourceA, "older stored", generation = 0L),
            )
            assertDraftRead(source = sourceA)

            // The user edits past the stored draft and sends before its debounce writes the new text.
            target.setDraftMessage("new typed")
            assertTrue(target.sendMessage("new typed", draftContact, null, assertNotNull(target.currentDraftOwner())))
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)
            assertEquals(
                "older stored",
                scripted.draftClearPriors.single(),
                "the submission carries the positively known prior stored draft it replaced",
            )
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }

            // Admission is committed and paused; the composer moves to another database before acceptance resumes.
            val sourceB = DatabaseSource()
            packetRepository.seedDraft(draftContact, "stored in B", sourceB)
            packetRepository.publishMessageSource(sourceB)
            testDispatcher.scheduler.runCurrent()
            awaitDraftState(
                target,
                "stored in B",
                MessageViewModel.DraftRestore(draftContact, sourceB, "stored in B", generation = 1L),
            )
            assertDraftRead(source = sourceB)
            testDispatcher.scheduler.advanceTimeBy(1_000L)
            testDispatcher.scheduler.runCurrent()
            assertEquals("stored in B", packetRepository.getDraft(draftContact, sourceB), "B's draft stays untouched")
            assertTrue(packetRepository.draftWrites.none { it.applied && it.draft == "new typed" })

            gate.complete(Unit)
            testDispatcher.scheduler.runCurrent()
            assertEquals("stored in B", target.draftMessage.value, "accepting A's send leaves B's composer alone")
            assertEquals("stored in B", packetRepository.getDraft(draftContact, sourceB))

            packetRepository.publishMessageSource(sourceA)
            testDispatcher.scheduler.runCurrent()
            val recreated = createViewModel(handle = SavedStateHandle(mapOf("contactKey" to draftContact)))
            try {
                recreated.loadDraft(draftContact)
                awaitDraftState(
                    recreated,
                    "",
                    MessageViewModel.DraftRestore(draftContact, sourceA, "", generation = 0L),
                )
                assertDraftRead(source = sourceA)
                assertEquals(
                    "",
                    packetRepository.getDraft(draftContact, sourceA),
                    "a fresh view model on A must not restore the older persisted draft",
                )
            } finally {
                recreated.viewModelScope.coroutineContext.job.cancelAndJoin()
            }
        } finally {
            gate.complete(Unit)
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aStaleLoadReadCannotOverwriteANewerPersistedDraft() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "old read")
        val gate = CompletableDeferred<Unit>()
        packetRepository.holdDraftReads = gate
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            testDispatcher.scheduler.runCurrent()
            eventually { assertTrue(packetRepository.startedDraftReads >= 1) }
            packetRepository.holdDraftReads = null
            assertDraftRead(source = sourceA)
            val held = assertNotNull(packetRepository.heldDraftRead)
            assertEquals("old read", held.value)
            val heldLoadJob = assertNotNull(held.job)

            target.setDraftMessage("newer persisted")
            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("newer persisted", packetRepository.getDraft(draftContact, sourceA)) }

            gate.complete(Unit)
            awaitDraftLoadCompletion(heldLoadJob)
            assertEquals("newer persisted", target.draftMessage.value, "the stale read must not publish")

            target.setDraftMessage("latest unflushed")
            assertTrue(
                target.sendMessage(
                    "latest unflushed",
                    draftContact,
                    null,
                    assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)
            assertEquals(
                "newer persisted",
                scripted.draftClearPriors.single(),
                "the prior persisted value is the newer flushed draft, not the stale read",
            )
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }
        } finally {
            gate.complete(Unit)
            packetRepository.holdDraftReads = null
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aSameStorageReopenCarriesThePriorPersistedDraftIntoItsSubmission() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "older stored")
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(
                target,
                "older stored",
                MessageViewModel.DraftRestore(draftContact, sourceA, "older stored", generation = 0L),
            )
            assertDraftRead(source = sourceA)
            target.setDraftMessage("typed before reopen")

            val reopened = packetRepository.publishReopenedMessageSource()
            eventually(pumpScheduler = true) {
                assertEquals("typed before reopen", target.draftMessage.value)
                assertEquals(
                    MessageViewModel.DraftRestore(draftContact, reopened, "typed before reopen", generation = 1L),
                    target.draftRestore.value,
                )
            }
            assertEquals(
                listOf(FakePacketRepository.DraftReadRequest(draftContact, sourceA)),
                packetRepository.draftReadRequests,
                "the reopened same-storage load uses its pending overlay rather than a database read",
            )

            assertTrue(
                target.sendMessage(
                    "typed before reopen",
                    draftContact,
                    null,
                    assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals("older stored", scripted.draftClearPriors.single())
            eventually { assertEquals("", packetRepository.getDraft(draftContact, reopened)) }

            val recreated = createViewModel(handle = SavedStateHandle(mapOf("contactKey" to draftContact)))
            try {
                recreated.loadDraft(draftContact)
                awaitDraftState(
                    recreated,
                    "",
                    MessageViewModel.DraftRestore(draftContact, reopened, "", generation = 0L),
                )
                assertDraftRead(source = reopened)
                assertEquals("", packetRepository.getDraft(draftContact, reopened))
            } finally {
                recreated.viewModelScope.coroutineContext.job.cancelAndJoin()
            }
        } finally {
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun adoptedPrefillUnderAPendingSendIsNotRepersistedAfterTheDebounceHandoffOrSettlement() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "sent prefill")
        val readGate = CompletableDeferred<Unit>()
        packetRepository.holdDraftReads = readGate
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val sendGate = CompletableDeferred<Unit>()
        scripted.gates += sendGate
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact, prefill = "sent prefill")
            testDispatcher.scheduler.runCurrent()
            eventually { assertTrue(packetRepository.startedDraftReads >= 1) }
            packetRepository.holdDraftReads = null
            assertDraftRead(source = sourceA)

            assertTrue(
                target.sendMessage(
                    "sent prefill",
                    draftContact,
                    null,
                    assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }
            assertEquals(
                "sent prefill",
                scripted.draftClearPriors.single(),
                "the send resolves the stored draft from the admitted database while the initial read is still held",
            )

            readGate.complete(Unit)
            packetRepository.holdDraftReads = null
            awaitDraftState(
                target,
                "sent prefill",
                MessageViewModel.DraftRestore(
                    draftContact,
                    sourceA,
                    "sent prefill",
                    generation = 0L,
                    prefill = "sent prefill",
                ),
            )
            val childrenBeforeAdoption = target.viewModelScope.coroutineContext.job.children.toSet()
            assertTrue(target.adoptDraftMessage("sent prefill", target.currentDraftOwner()))
            assertEquals(
                childrenBeforeAdoption,
                target.viewModelScope.coroutineContext.job.children.toSet(),
                "adopting a prefill must not schedule a draft flush while its revision has a pending send",
            )

            testDispatcher.scheduler.advanceTimeBy(1_000L)
            testDispatcher.scheduler.runCurrent()
            assertEquals(
                "",
                packetRepository.getDraft(draftContact, sourceA),
                "the admitted clear must survive the released debounce before the handoff",
            )
            assertTrue(packetRepository.draftWrites.none { it.applied && it.draft == "sent prefill" })

            val sourceB = DatabaseSource()
            packetRepository.seedDraft(draftContact, "stored in B", sourceB)
            packetRepository.publishMessageSource(sourceB)
            testDispatcher.scheduler.runCurrent()
            awaitDraftState(
                target,
                "stored in B",
                MessageViewModel.DraftRestore(draftContact, sourceB, "stored in B", generation = 1L),
            )
            assertDraftRead(source = sourceB)
            assertTrue(packetRepository.draftWrites.none { it.source == sourceB && it.applied })

            sendGate.complete(Unit)
            testDispatcher.scheduler.runCurrent()
            assertEquals("stored in B", target.draftMessage.value)
            assertEquals("stored in B", packetRepository.getDraft(draftContact, sourceB))

            packetRepository.publishMessageSource(sourceA)
            testDispatcher.scheduler.runCurrent()
            awaitDraftState(
                target,
                "",
                MessageViewModel.DraftRestore(draftContact, sourceA, "", generation = 2L),
            )
            assertEquals("", packetRepository.getDraft(draftContact, sourceA))
            val recreated = createViewModel(handle = SavedStateHandle(mapOf("contactKey" to draftContact)))
            try {
                recreated.loadDraft(draftContact)
                awaitDraftState(
                    recreated,
                    "",
                    MessageViewModel.DraftRestore(draftContact, sourceA, "", generation = 0L),
                )
                assertDraftRead(source = sourceA)
                assertEquals(
                    "",
                    packetRepository.getDraft(draftContact, sourceA),
                    "a fresh view model on A must stay clear after the adopted prefill is accepted",
                )
            } finally {
                recreated.viewModelScope.coroutineContext.job.cancelAndJoin()
            }
        } finally {
            readGate.complete(Unit)
            sendGate.complete(Unit)
            packetRepository.holdDraftReads = null
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aLaterDraftRevisionAfterPendingSendAdoptionStillPersists() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "sent prefill")
        val readGate = CompletableDeferred<Unit>()
        packetRepository.holdDraftReads = readGate
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val sendGate = CompletableDeferred<Unit>()
        scripted.gates += sendGate
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact, prefill = "sent prefill")
            testDispatcher.scheduler.runCurrent()
            eventually { assertTrue(packetRepository.startedDraftReads >= 1) }
            packetRepository.holdDraftReads = null
            assertTrue(
                target.sendMessage(
                    "sent prefill",
                    draftContact,
                    null,
                    assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }

            readGate.complete(Unit)
            packetRepository.holdDraftReads = null
            awaitDraftState(
                target,
                "sent prefill",
                MessageViewModel.DraftRestore(
                    draftContact,
                    sourceA,
                    "sent prefill",
                    generation = 0L,
                    prefill = "sent prefill",
                ),
            )
            val childrenBeforeAdoption = target.viewModelScope.coroutineContext.job.children.toSet()
            assertTrue(target.adoptDraftMessage("sent prefill", target.currentDraftOwner()))
            assertEquals(
                childrenBeforeAdoption,
                target.viewModelScope.coroutineContext.job.children.toSet(),
                "adoption is not a persistence trigger while the send is pending",
            )

            target.setDraftMessage("later edit")
            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("later edit", packetRepository.getDraft(draftContact, sourceA)) }
            assertTrue(
                FakePacketRepository.DraftWrite(draftContact, "later edit", sourceA, true) in
                    packetRepository.draftWrites,
            )

            sendGate.complete(Unit)
            testDispatcher.scheduler.runCurrent()
            assertEquals("later edit", target.draftMessage.value)
            assertEquals("later edit", packetRepository.getDraft(draftContact, sourceA))
        } finally {
            readGate.complete(Unit)
            sendGate.complete(Unit)
            packetRepository.holdDraftReads = null
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aRefusedSendReArmsTheAdoptedPrefillFlushTheGuardSuppressed() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "sent prefill")
        val readGate = CompletableDeferred<Unit>()
        packetRepository.holdDraftReads = readGate
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        scripted.outcome = SendMessageOutcome.Refused
        val sendGate = CompletableDeferred<Unit>()
        scripted.gates += sendGate
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact, prefill = "sent prefill")
            testDispatcher.scheduler.runCurrent()
            eventually { assertTrue(packetRepository.startedDraftReads >= 1) }
            packetRepository.holdDraftReads = null
            assertTrue(
                target.sendMessage(
                    "sent prefill",
                    draftContact,
                    null,
                    assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }

            readGate.complete(Unit)
            packetRepository.holdDraftReads = null
            awaitDraftState(
                target,
                "sent prefill",
                MessageViewModel.DraftRestore(
                    draftContact,
                    sourceA,
                    "sent prefill",
                    generation = 0L,
                    prefill = "sent prefill",
                ),
            )
            assertTrue(target.adoptDraftMessage("sent prefill", target.currentDraftOwner()))
            assertTrue(
                packetRepository.draftWrites.none {
                    it.applied && it.draft == "sent prefill"
                },
                "the adoption did not schedule a flush for the pending send's revision",
            )

            sendGate.complete(Unit)
            testDispatcher.scheduler.runCurrent()
            assertEquals("sent prefill", target.draftMessage.value, "a refusal keeps the adopted composer draft")
            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("sent prefill", packetRepository.getDraft(draftContact, sourceA)) }
        } finally {
            readGate.complete(Unit)
            sendGate.complete(Unit)
            packetRepository.holdDraftReads = null
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun adoptedPrefillUnderAPendingSendSurvivesSameStorageReopenWithoutRepersisting() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "sent prefill")
        val readGate = CompletableDeferred<Unit>()
        packetRepository.holdDraftReads = readGate
        val scripted = ScriptedSendMessageUseCase(packetRepository, persistAdmittedDraft = true)
        val sendGate = CompletableDeferred<Unit>()
        scripted.gates += sendGate
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact, prefill = "sent prefill")
            testDispatcher.scheduler.runCurrent()
            eventually { assertTrue(packetRepository.startedDraftReads >= 1) }
            packetRepository.holdDraftReads = null
            assertTrue(
                target.sendMessage(
                    "sent prefill",
                    draftContact,
                    null,
                    assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }

            readGate.complete(Unit)
            packetRepository.holdDraftReads = null
            awaitDraftState(
                target,
                "sent prefill",
                MessageViewModel.DraftRestore(
                    draftContact,
                    sourceA,
                    "sent prefill",
                    generation = 0L,
                    prefill = "sent prefill",
                ),
            )
            val childrenBeforeAdoption = target.viewModelScope.coroutineContext.job.children.toSet()
            assertTrue(target.adoptDraftMessage("sent prefill", target.currentDraftOwner()))
            assertEquals(childrenBeforeAdoption, target.viewModelScope.coroutineContext.job.children.toSet())

            testDispatcher.scheduler.advanceTimeBy(1_000L)
            testDispatcher.scheduler.runCurrent()
            val readsBeforeReopen = packetRepository.draftReadRequests.size
            val reopened = packetRepository.publishReopenedMessageSource()
            eventually(pumpScheduler = true) {
                assertEquals("sent prefill", target.draftMessage.value)
                assertEquals(
                    MessageViewModel.DraftRestore(draftContact, reopened, "sent prefill", generation = 1L),
                    target.draftRestore.value,
                )
            }
            assertEquals(
                emptyList(),
                packetRepository.draftReadRequests.drop(readsBeforeReopen),
                "the reopened same-storage load uses its pending overlay rather than a database read",
            )
            testDispatcher.scheduler.advanceTimeBy(1_000L)
            testDispatcher.scheduler.runCurrent()
            assertEquals("", packetRepository.getDraft(draftContact, reopened))

            sendGate.complete(Unit)
            testDispatcher.scheduler.runCurrent()
            awaitDraftState(
                target,
                "",
                MessageViewModel.DraftRestore(draftContact, reopened, "", generation = 1L),
            )
            val recreated = createViewModel(handle = SavedStateHandle(mapOf("contactKey" to draftContact)))
            try {
                recreated.loadDraft(draftContact)
                awaitDraftState(
                    recreated,
                    "",
                    MessageViewModel.DraftRestore(draftContact, reopened, "", generation = 0L),
                )
                assertDraftRead(source = reopened)
                assertEquals("", packetRepository.getDraft(draftContact, reopened))
            } finally {
                recreated.viewModelScope.coroutineContext.job.cancelAndJoin()
            }
        } finally {
            readGate.complete(Unit)
            sendGate.complete(Unit)
            packetRepository.holdDraftReads = null
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aQuickChatSendNeverRequestsADraftClear() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        connectionStateProvider.setConnectionState(ConnectionState.Connected)
        loadDraftAndAwait(stored = "draft in A")
        viewModel.setDraftMessage("draft in A")

        assertTrue(
            viewModel.sendQuickChatMessage("quick text", draftContact, assertNotNull(viewModel.currentDraftOwner())),
        )
        testDispatcher.scheduler.runCurrent()

        assertNull(sendMessageUseCase.sentDrafts.single(), "quick chat carries no draft binding")
        assertEquals("draft in A", packetRepository.getDraft(draftContact, sourceA))
    }

    @Test
    fun aNullOwnerEditIsRefusedAfterAHandoffAndAdvancesNothing() = runViewModelTest {
        loadDraftAndAwait(stored = "draft in A")
        val sourceB = DatabaseSource()
        packetRepository.seedDraft(draftContact, "draft in B", sourceB)
        packetRepository.publishMessageSource(sourceB)
        testDispatcher.scheduler.advanceUntilIdle()
        eventually { assertEquals("draft in B", viewModel.draftMessage.value) }
        assertDraftRead(source = sourceB)
        val restoreBefore = assertNotNull(viewModel.draftRestore.value)

        // Null names the pre-first-restore generation-0 composer only; after the handoff the edit is refused and
        // no draft state, overlay or revision may move.
        assertFalse(viewModel.setDraftMessage("typed under no owner", null))
        assertEquals("draft in B", viewModel.draftMessage.value)
        eventually { assertEquals(restoreBefore, viewModel.draftRestore.value) }
        assertEquals("draft in B", packetRepository.getDraft(draftContact, sourceB))
    }

    @Test
    fun aSendWithASupersededReplyTargetSourceIsRefused() = runViewModelTest {
        loadDraftAndAwait(stored = "draft in A")
        val owner = assertNotNull(viewModel.currentDraftOwner())
        assertFalse(
            viewModel.sendMessage(
                str = "reply",
                contactKey = draftContact,
                replyId = 7,
                owner = owner,
                replySource = DatabaseSource(),
                onAccepted = null,
            ),
        )
        assertTrue(sendMessageUseCase.sent.isEmpty())
    }

    @Test
    fun aPendingSendReservationSurvivesOverlayEvictionAndStillSettlesItsAcceptance() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        packetRepository.seedDraft(draftContact, "sent in A")
        val sourceB = DatabaseSource()
        packetRepository.seedDraft(draftContact, "stored in B", sourceB)
        val sourceC = DatabaseSource()
        packetRepository.seedDraft(draftContact, "stored in C", sourceC)
        val scripted = ScriptedSendMessageUseCase()
        val gate = CompletableDeferred<Unit>()
        scripted.gates += gate
        val target = createViewModel(sendUseCase = scripted)
        try {
            target.loadDraft(draftContact)
            awaitDraftState(
                target,
                "sent in A",
                MessageViewModel.DraftRestore(draftContact, sourceA, "sent in A", generation = 0L),
            )
            // Editing to the stored text is still a user edit, so the pending send pins a revision > 0.
            target.setDraftMessage("sent in A")
            assertTrue(
                target.sendMessage(
                    str = "sent in A",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)

            // Typing under two newer databases evicts A's pending overlay; the reservation's revision must survive.
            packetRepository.publishMessageSource(sourceB)
            testDispatcher.scheduler.runCurrent()
            awaitDraftState(
                target,
                "stored in B",
                MessageViewModel.DraftRestore(draftContact, sourceB, "stored in B", generation = 1L),
            )
            assertDraftRead(source = sourceB)
            target.setDraftMessage("typed in B")
            packetRepository.publishMessageSource(sourceC)
            testDispatcher.scheduler.runCurrent()
            awaitDraftState(
                target,
                "stored in C",
                MessageViewModel.DraftRestore(draftContact, sourceC, "stored in C", generation = 2L),
            )
            assertDraftRead(source = sourceC)
            // This edit is the one that evicts A from the bounded overlay order.
            target.setDraftMessage("typed in C")

            packetRepository.publishMessageSource(sourceA)
            testDispatcher.scheduler.runCurrent()
            awaitDraftState(
                target,
                "sent in A",
                MessageViewModel.DraftRestore(draftContact, sourceA, "sent in A", generation = 3L),
            )
            assertDraftRead(source = sourceA)

            // The pending send still owns the identity: a repeated Send after the round trip is rejected.
            assertFalse(
                target.sendMessage(
                    str = "sent in A",
                    contactKey = draftContact,
                    replyId = null,
                    owner = assertNotNull(target.currentDraftOwner()),
                ),
                "returning to the sent source must not re-admit the pending draft's identity",
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)

            // The late acceptance matches the retained revision and clears the draft it sent.
            gate.complete(Unit)
            testDispatcher.scheduler.runCurrent()
            assertEquals("", target.draftMessage.value)
            eventually { assertEquals("", packetRepository.getDraft(draftContact, sourceA)) }

            // The reservation released, so a fresh draft sends again.
            target.setDraftMessage("next draft")
            assertTrue(
                target.sendMessage("next draft", draftContact, null, assertNotNull(target.currentDraftOwner())),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(2, scripted.sent.size)
        } finally {
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun pendingDraftSurvivesContactSwitchAndReturnUnderTheSameSource() = runViewModelTest {
        val source = packetRepository.currentMessageSource.first()
        val otherContact = "0!87654321"
        loadDraftAndAwait(stored = "a stored")
        packetRepository.seedDraft(otherContact, "b stored")
        viewModel.setDraftMessage("pending A")
        assertEquals("pending A", savedStateHandle.get<String>("draftMessage:$draftContact"))

        viewModel.loadDraft(otherContact)
        awaitDraftState(
            viewModel,
            "b stored",
            MessageViewModel.DraftRestore(otherContact, source, "b stored", generation = 1L),
        )
        assertDraftRead(contact = otherContact, source = source)
        viewModel.loadDraft(draftContact)
        awaitDraftState(
            viewModel,
            "pending A",
            MessageViewModel.DraftRestore(draftContact, source, "pending A", generation = 2L),
        )
        assertEquals(
            listOf(
                FakePacketRepository.DraftReadRequest(draftContact, source),
                FakePacketRepository.DraftReadRequest(otherContact, source),
            ),
            packetRepository.draftReadRequests,
            "returning to the contact uses its pending overlay without another database read",
        )
        eventually {
            assertTrue(
                FakePacketRepository.DraftWrite(draftContact, "pending A", source, true) in
                    packetRepository.draftWrites,
            )
        }
        assertEquals("b stored", packetRepository.getDraft(otherContact, source))
        assertTrue(packetRepository.draftWrites.none { it.contactKey == otherContact && it.draft == "pending A" })
    }

    @Test
    fun sameSourceContactHandoffPersistsOutgoingDraftWithoutBlockingNewContact() = runViewModelTest {
        val source = packetRepository.currentMessageSource.first()
        val otherContact = "0!87654321"
        loadDraftAndAwait(stored = "stored A")
        packetRepository.seedDraft(otherContact, "stored B")
        viewModel.setDraftMessage("pending A")
        val writeGate = CompletableDeferred<Unit>()
        packetRepository.holdDraftWrites = writeGate
        var recreated: MessageViewModel? = null
        try {
            viewModel.loadDraft(otherContact)
            awaitDraftState(
                viewModel,
                "stored B",
                MessageViewModel.DraftRestore(otherContact, source, "stored B", generation = 1L),
            )
            assertDraftRead(contact = otherContact, source = source)
            eventually(pumpScheduler = true) { assertTrue(packetRepository.startedDraftWrites >= 1) }
            assertEquals(
                "stored A",
                packetRepository.getDraft(draftContact, source),
                "the new contact loads without waiting for the outgoing write",
            )

            viewModel.viewModelScope.coroutineContext.job.cancel()
            writeGate.complete(Unit)
            packetRepository.holdDraftWrites = null
            eventually(pumpScheduler = true) {
                assertEquals("pending A", packetRepository.getDraft(draftContact, source))
            }
            viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
            assertEquals("stored B", packetRepository.getDraft(otherContact, source))

            recreated = createViewModel()
            recreated.loadDraft(draftContact)
            awaitDraftState(
                recreated,
                "pending A",
                MessageViewModel.DraftRestore(draftContact, source, "pending A"),
            )
            assertDraftRead(source = source)
        } finally {
            writeGate.complete(Unit)
            packetRepository.holdDraftWrites = null
            viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
            recreated?.let { it.viewModelScope.coroutineContext.job.cancelAndJoin() }
        }
    }

    @Test
    fun acceptedSendAfterSameSourceHandoffPersistsTheClearedDraft() = runViewModelTest {
        val source = packetRepository.currentMessageSource.first()
        val otherContact = "0!87654321"
        val scripted = ScriptedSendMessageUseCase()
        val sendGate = CompletableDeferred<Unit>()
        scripted.gates += sendGate
        val target =
            createViewModel(
                handle = SavedStateHandle(mapOf("contactKey" to draftContact)),
                sendUseCase = scripted,
            )
        var recreated: MessageViewModel? = null
        try {
            packetRepository.seedDraft(draftContact, "stored A")
            packetRepository.seedDraft(otherContact, "stored B")
            target.loadDraft(draftContact)
            awaitDraftState(target, "stored A", MessageViewModel.DraftRestore(draftContact, source, "stored A"))
            assertDraftRead(source = source)
            target.setDraftMessage("first")
            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            eventually { assertEquals("first", packetRepository.getDraft(draftContact, source)) }
            val owner = assertNotNull(target.currentDraftOwner())
            assertTrue(target.sendMessage("first", draftContact, null, owner))
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, scripted.sent.size)

            target.loadDraft(otherContact)
            awaitDraftState(
                target,
                "stored B",
                MessageViewModel.DraftRestore(otherContact, source, "stored B", generation = 1L),
            )
            assertDraftRead(contact = otherContact, source = source)
            eventually(pumpScheduler = true) {
                assertEquals("first", packetRepository.getDraft(draftContact, source))
            }

            sendGate.complete(Unit)
            testDispatcher.scheduler.runCurrent()
            eventually(pumpScheduler = true) {
                assertEquals("", packetRepository.getDraft(draftContact, source))
            }
            assertEquals("stored B", packetRepository.getDraft(otherContact, source))

            target.viewModelScope.coroutineContext.job.cancelAndJoin()
            recreated = createViewModel(handle = SavedStateHandle(mapOf("contactKey" to draftContact)))
            recreated.loadDraft(draftContact)
            awaitDraftState(recreated, "", MessageViewModel.DraftRestore(draftContact, source, ""))
            assertDraftRead(source = source)
            assertEquals(listOf(ScriptedSendMessageUseCase.Sent("first", draftContact, null, source)), scripted.sent)
        } finally {
            sendGate.complete(Unit)
            recreated?.let { it.viewModelScope.coroutineContext.job.cancelAndJoin() }
            target.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun sameSourceHandoffKeepsANewerEditAfterReturningToTheContact() = runViewModelTest {
        val source = packetRepository.currentMessageSource.first()
        val otherContact = "0!87654321"
        loadDraftAndAwait(stored = "stored A")
        packetRepository.seedDraft(otherContact, "stored B")
        viewModel.setDraftMessage("first")
        val writeGate = CompletableDeferred<Unit>()
        packetRepository.holdDraftWrites = writeGate
        var recreated: MessageViewModel? = null
        try {
            viewModel.loadDraft(otherContact)
            awaitDraftState(
                viewModel,
                "stored B",
                MessageViewModel.DraftRestore(otherContact, source, "stored B", generation = 1L),
            )
            assertDraftRead(contact = otherContact, source = source)
            eventually(pumpScheduler = true) { assertTrue(packetRepository.startedDraftWrites >= 1) }

            viewModel.loadDraft(draftContact)
            awaitDraftState(
                viewModel,
                "first",
                MessageViewModel.DraftRestore(draftContact, source, "first", generation = 2L),
            )
            assertDraftRead(contact = otherContact, source = source)
            assertEquals(
                2,
                packetRepository.draftReadRequests.size,
                "the returning contact uses its pending overlay without another database read",
            )
            viewModel.setDraftMessage("second")
            testDispatcher.scheduler.advanceTimeBy(300L)
            testDispatcher.scheduler.runCurrent()
            writeGate.complete(Unit)
            packetRepository.holdDraftWrites = null

            eventually(pumpScheduler = true) {
                assertEquals("second", packetRepository.getDraft(draftContact, source))
            }
            assertEquals("stored B", packetRepository.getDraft(otherContact, source))

            viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
            recreated = createViewModel()
            recreated.loadDraft(draftContact)
            awaitDraftState(recreated, "second", MessageViewModel.DraftRestore(draftContact, source, "second"))
            assertDraftRead(source = source)
        } finally {
            writeGate.complete(Unit)
            packetRepository.holdDraftWrites = null
            recreated?.let { it.viewModelScope.coroutineContext.job.cancelAndJoin() }
        }
    }

    @Test
    fun aSourceChangeNeverFlushesTheOldDraftIntoTheReplacementDatabase() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        val otherContact = "0!87654321"
        loadDraftAndAwait(stored = "stored A")
        viewModel.setDraftMessage("pending A")
        val sourceB = DatabaseSource()
        packetRepository.seedDraft(draftContact, "stored A in B", sourceB)
        packetRepository.seedDraft(otherContact, "stored B in B", sourceB)
        packetRepository.publishMessageSource(sourceB)
        testDispatcher.scheduler.runCurrent()
        awaitDraftState(
            viewModel,
            "stored A in B",
            MessageViewModel.DraftRestore(draftContact, sourceB, "stored A in B", generation = 1L),
        )
        assertDraftRead(source = sourceB)
        viewModel.loadDraft(otherContact)
        awaitDraftState(
            viewModel,
            "stored B in B",
            MessageViewModel.DraftRestore(otherContact, sourceB, "stored B in B", generation = 2L),
        )
        assertDraftRead(contact = otherContact, source = sourceB)
        assertTrue(packetRepository.draftWrites.none { it.source == sourceB && it.draft == "pending A" })
        assertTrue(packetRepository.draftWrites.none { it.source == sourceA && it.applied })
        assertEquals("stored A in B", packetRepository.getDraft(draftContact, sourceB))
        assertEquals("stored B in B", packetRepository.getDraft(otherContact, sourceB))
    }

    @Test
    fun pendingDraftReturnsOnlyToItsSourceAcrossARoundTrip() = runViewModelTest {
        val sourceA = packetRepository.currentMessageSource.first()
        loadDraftAndAwait(stored = "draft in A")
        viewModel.setDraftMessage("pending A")
        val sourceB = DatabaseSource()
        packetRepository.seedDraft(draftContact, "draft in B", sourceB)
        val gate = CompletableDeferred<Unit>()
        packetRepository.holdDraftReads = gate
        packetRepository.publishMessageSource(sourceB)
        testDispatcher.scheduler.runCurrent()
        eventually { assertTrue(packetRepository.startedDraftReads >= 2) }
        assertNull(savedStateHandle.get<String>("draftMessage:$draftContact"))
        gate.complete(Unit)
        awaitDraftState(
            viewModel,
            "draft in B",
            MessageViewModel.DraftRestore(draftContact, sourceB, "draft in B", generation = 1L),
        )
        assertDraftRead(source = sourceB)
        assertTrue(packetRepository.draftWrites.none { it.source == sourceB || it.draft == "pending A" })

        packetRepository.publishMessageSource(sourceA)
        awaitDraftState(
            viewModel,
            "pending A",
            MessageViewModel.DraftRestore(draftContact, sourceA, "pending A", generation = 2L),
        )
        assertDraftRead(source = sourceB)
        assertEquals(
            2,
            packetRepository.draftReadRequests.size,
            "the star-round-trip return uses its pending overlay without another database read",
        )
        eventually {
            assertTrue(
                FakePacketRepository.DraftWrite(draftContact, "pending A", sourceA, true) in
                    packetRepository.draftWrites,
            )
        }
        assertTrue(packetRepository.draftWrites.none { it.source == sourceB })
    }

    @Test
    fun aFreshViewModelNeverAdoptsASourceLessSavedStateOverlay() = runViewModelTest {
        loadDraftAndAwait(stored = "draft in A")
        viewModel.setDraftMessage("pending A")
        assertNotNull(savedStateHandle.get<String>("draftMessage:$draftContact"))
        viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
        val sourceB = DatabaseSource()
        packetRepository.publishMessageSource(sourceB)
        packetRepository.seedDraft(draftContact, "draft in B", sourceB)

        val recreated = createViewModel()
        try {
            recreated.loadDraft(draftContact)
            awaitDraftState(
                recreated,
                "draft in B",
                MessageViewModel.DraftRestore(draftContact, sourceB, "draft in B", generation = 0L),
            )
            assertDraftRead(source = sourceB)
            assertNull(savedStateHandle.get<String>("draftMessage:$draftContact"))
        } finally {
            recreated.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aNewerEditSupersedesAPendingFlushAndPersistsOnlyTheLatestText() = runViewModelTest {
        loadDraftAndAwait()
        val source = packetRepository.currentMessageSource.first()
        viewModel.setDraftMessage("stale")
        testDispatcher.scheduler.runCurrent()
        testDispatcher.scheduler.advanceTimeBy(100L)

        viewModel.setDraftMessage("fresh")
        testDispatcher.scheduler.runCurrent()
        assertEquals(
            "fresh",
            savedStateHandle.get<String>("draftMessage:$draftContact"),
            "accepting an edit records its per-contact overlay immediately",
        )
        testDispatcher.scheduler.advanceTimeBy(200L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(
            "fresh",
            savedStateHandle.get<String>("draftMessage:$draftContact"),
            "the superseded timer never flushes",
        )

        testDispatcher.scheduler.advanceTimeBy(100L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("fresh", savedStateHandle.get<String>("draftMessage:$draftContact"))
        eventually {
            assertEquals(
                listOf(FakePacketRepository.DraftWrite(draftContact, "fresh", source, true)),
                packetRepository.draftWrites,
            )
        }
    }

    @Test
    fun theSameConversationUnderTheSameDatabaseLoadsOnce() = runViewModelTest {
        loadDraftAndAwait(stored = "kept")
        viewModel.draftMessage.test {
            assertEquals("kept", awaitItem())
            viewModel.loadDraft(draftContact)
            testDispatcher.scheduler.advanceUntilIdle()
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(
            1,
            packetRepository.draftReadRequests.size,
            "a same-owner repeat load must not issue another database read",
        )
    }

    @Test
    fun theSameConversationUnderTheSameDatabaseKeepsAnUnsentDraft() = runViewModelTest {
        loadDraftAndAwait(stored = "kept")
        viewModel.setDraftMessage("unsent")
        val before = viewModel.draftRestore.value
        viewModel.loadDraft(draftContact)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("unsent", viewModel.draftMessage.value)
        assertEquals(before, viewModel.draftRestore.value)
        assertEquals(
            1,
            packetRepository.draftReadRequests.size,
            "a same-owner repeat load must not disturb the unsent draft with another database read",
        )
    }

    @Test
    fun draftPersistenceDoesNotRestartThePagedMessagesFlow() = runViewModelTest {
        loadDraftAndAwait()
        var pagingEmissions = 0
        val collector =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                viewModel.getMessagesFromPaged(draftContact).collect { pagingEmissions++ }
            }
        testDispatcher.scheduler.advanceUntilIdle()
        val beforeDraft = pagingEmissions
        assertTrue(beforeDraft >= 1, "collecting the paged messages starts a pager")

        val source = packetRepository.currentMessageSource.first()
        viewModel.setDraftMessage("typed")
        testDispatcher.scheduler.advanceTimeBy(300L)
        testDispatcher.scheduler.runCurrent()
        eventually {
            assertTrue(
                FakePacketRepository.DraftWrite(draftContact, "typed", source, true) in packetRepository.draftWrites,
            )
        }
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            beforeDraft,
            pagingEmissions,
            "persisting a draft must not replace the pager and reload the message list",
        )

        packetRepository.setContactFilteringDisabled(draftContact, true)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(
            pagingEmissions > beforeDraft,
            "a change to whether filtered messages are included must replace the pager",
        )
        collector.cancel()
    }

    /** Presents the pager like production [androidx.paging.LazyPagingItems] and counts its PagingData generations. */
    private fun TestScope.awaitPagedMessages(
        contact: String,
        presenter: PagingDataTestPresenter<Message>,
        onPagingData: () -> Unit = {},
    ) = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
        viewModel.getMessagesFromPaged(contact).collectLatest {
            onPagingData()
            presenter.collectFrom(it)
        }
    }

    @Test
    fun draftReadAndMuteSettingsKeepThePagerAndItsContent() = runViewModelTest {
        packetRepository.seedPacket(PersistedPacketId(0, 1L), draftContact, textPacket("older"), receivedTime = 1L)
        packetRepository.seedPacket(PersistedPacketId(0, 2L), draftContact, textPacket("newer"), receivedTime = 2L)
        packetRepository.seedPacket(
            PersistedPacketId(0, 3L),
            draftContact,
            textPacket("filtered"),
            receivedTime = 3L,
            filtered = true,
        )
        loadDraftAndAwait()

        val presenter = PagingDataTestPresenter<Message>()
        var pagingDataCount = 0
        val collector = awaitPagedMessages(draftContact, presenter) { pagingDataCount++ }
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("newer", "older"), presenter.snapshots.value.map { it.text })
        val beforeSettingsChanges = pagingDataCount

        val source = packetRepository.currentMessageSource.first()
        viewModel.setDraftMessage("typed")
        testDispatcher.scheduler.advanceTimeBy(300L)
        testDispatcher.scheduler.runCurrent()
        eventually {
            assertTrue(
                FakePacketRepository.DraftWrite(draftContact, "typed", source, true) in packetRepository.draftWrites,
            )
        }
        packetRepository.updateLastReadMessage(draftContact, messageUuid = 1L, lastReadTimestamp = 2L)
        packetRepository.setMuteUntil(listOf(draftContact), Long.MAX_VALUE)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            beforeSettingsChanges,
            pagingDataCount,
            "draft, read-marker and mute updates must not replace the pager",
        )
        assertEquals(listOf("newer", "older"), presenter.snapshots.value.map { it.text })

        // A change to what the query includes still replaces the pager and its content.
        packetRepository.setContactFilteringDisabled(draftContact, true)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(
            pagingDataCount > beforeSettingsChanges,
            "an effective filter change must replace the pager",
        )
        assertEquals(listOf("filtered", "newer", "older"), presenter.snapshots.value.map { it.text })
        collector.cancel()
    }

    @Test
    fun contactKeyChangeReplacesThePagerContent() = runViewModelTest {
        val otherContact = "0!87654321"
        packetRepository.seedPacket(PersistedPacketId(0, 1L), draftContact, textPacket("a older"), receivedTime = 1L)
        packetRepository.seedPacket(PersistedPacketId(0, 2L), draftContact, textPacket("a newer"), receivedTime = 2L)
        packetRepository.seedPacket(PersistedPacketId(0, 3L), otherContact, textPacket("b only"), receivedTime = 1L)

        val presenter = PagingDataTestPresenter<Message>()
        val collector = awaitPagedMessages(draftContact, presenter)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("a newer", "a older"), presenter.snapshots.value.map { it.text })

        viewModel.getMessagesFromPaged(otherContact)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("b only"), presenter.snapshots.value.map { it.text })

        viewModel.getMessagesFromPaged(draftContact)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("a newer", "a older"), presenter.snapshots.value.map { it.text })

        // Each contact switch must issue exactly one repository request carrying the screen toggle;
        // request-counting proves the pager is replaced per switch instead of only asserting the
        // rows that come back.
        assertEquals(
            listOf(
                draftContact to false,
                otherContact to false,
                draftContact to false,
            ),
            packetRepository.pagedMessageRequests,
            "each contact switch must issue exactly one repository request with the screen toggle",
        )

        // Rows keep streaming live after a round trip between contacts.
        packetRepository.seedPacket(PersistedPacketId(0, 4L), draftContact, textPacket("a live"), receivedTime = 3L)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("a live", "a newer", "a older"), presenter.snapshots.value.map { it.text })
        collector.cancel()
    }

    @Test
    fun toggleShowFilteredForwardedToTheRepositoryOnAndOff() = runViewModelTest {
        // Filtering stays enabled for this contact, so the screen toggle alone decides inclusion.
        packetRepository.seedPacket(PersistedPacketId(0, 1L), draftContact, textPacket("normal"), receivedTime = 1L)
        packetRepository.seedPacket(
            PersistedPacketId(0, 2L),
            draftContact,
            textPacket("filtered"),
            receivedTime = 2L,
            filtered = true,
        )

        val presenter = PagingDataTestPresenter<Message>()
        var pagingDataCount = 0
        val collector = awaitPagedMessages(draftContact, presenter) { pagingDataCount++ }
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("normal"), presenter.snapshots.value.map { it.text })
        val beforeToggle = pagingDataCount

        viewModel.toggleShowFiltered()
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(pagingDataCount > beforeToggle, "toggling must request a new pager generation")
        assertEquals(listOf("filtered", "normal"), presenter.snapshots.value.map { it.text })

        viewModel.toggleShowFiltered()
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(pagingDataCount > beforeToggle + 1, "toggling back must request a new pager generation")
        assertEquals(listOf("normal"), presenter.snapshots.value.map { it.text })
        collector.cancel()
    }

    @Test
    fun toggleShowFilteredForwardsTheRawToggleWhenContactFilteringIsDisabled() = runViewModelTest {
        // The contact keeps filtering disabled, so the effective filter includes filtered rows under
        // both toggle positions and the presented rows alone cannot distinguish the forwarded values.
        packetRepository.seedPacket(PersistedPacketId(0, 1L), draftContact, textPacket("normal"), receivedTime = 1L)
        packetRepository.seedPacket(
            PersistedPacketId(0, 2L),
            draftContact,
            textPacket("filtered"),
            receivedTime = 2L,
            filtered = true,
        )
        packetRepository.setContactFilteringDisabled(draftContact, true)

        val presenter = PagingDataTestPresenter<Message>()
        val collector = awaitPagedMessages(draftContact, presenter)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf(draftContact to false), packetRepository.pagedMessageRequests)

        viewModel.toggleShowFiltered()
        testDispatcher.scheduler.advanceUntilIdle()
        viewModel.toggleShowFiltered()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            listOf(
                draftContact to false,
                draftContact to true,
                draftContact to false,
            ),
            packetRepository.pagedMessageRequests,
            "the repository must receive the screen's raw toggle, not a value composed with contact settings",
        )
        assertEquals(
            listOf("filtered", "normal"),
            presenter.snapshots.value.map { it.text },
            "a filtering-disabled contact presents its filtered rows under both toggle positions",
        )
        collector.cancel()
    }

    @Test
    fun testClearDraftCancelsPendingPersistenceAndClearsImmediately() = runViewModelTest {
        loadDraftAndAwait()
        viewModel.setDraftMessage("pending")
        testDispatcher.scheduler.runCurrent()

        viewModel.clearDraftMessage()
        assertEquals("", viewModel.draftMessage.value)
        assertEquals("", savedStateHandle.get<String>("draftMessage:$draftContact"))

        testDispatcher.scheduler.advanceTimeBy(300L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("", savedStateHandle.get<String>("draftMessage:$draftContact"))
    }

    @Test
    fun testSetTitle() = runViewModelTest {
        viewModel.title.test {
            assertEquals("", awaitItem())
            viewModel.setTitle("New Title")
            assertEquals("New Title", awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun testSearchResultIndexResetsWhenADifferentSourcePublishes() = runViewModelTest {
        packetRepository.seedPacket(PersistedPacketId(1, 1L), "0!12345678", textPacket(text = "needle one"))
        packetRepository.seedPacket(PersistedPacketId(1, 2L), "0!12345678", textPacket(text = "needle two"))

        viewModel.setSearchQuery("needle")
        viewModel.searchResults.test {
            // The search debounce runs on the view model's virtual clock (the test main dispatcher), which neither
            // runTest's advanceUntilIdle nor a bare value read drives: subscribe, then drain that scheduler's 300 ms.
            assertEquals(0, awaitItem().size, "search starts empty")
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(2, awaitItem().size, "the debounced query returns both rows")
            cancelAndIgnoreRemainingEvents()
        }

        viewModel.navigateToNextResult()
        assertEquals(1, viewModel.searchResultIndex.value)

        // The anchor index points into a replaced list: a different database publishing invalidates it. The reset
        // collector runs on the view model's virtual clock, so drain that scheduler before asserting.
        packetRepository.publishMessageSource(DatabaseSource())
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(0, viewModel.searchResultIndex.value)
    }

    @Test
    fun theUnreadAnchorFromASupersededDatabaseNeverNamesACollidingRow() = runViewModelTest {
        packetRepository.seedPacket(PersistedPacketId(1, 5L), draftContact, textPacket(text = "unread"), read = false)

        // The qualified-anchor flow subscribes through the view model's virtual clock (the test main dispatcher),
        // whose scheduler runTest's advanceUntilIdle does not drive: subscribe with turbine and drain that scheduler
        // between emissions.
        viewModel.firstUnreadMessageUuid.test {
            assertNull(awaitItem(), "no anchor until the repository emits one")
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(5L, awaitItem(), "the published database's own anchor names the row")

            // The published token moves while the anchor emission still carries the superseded database's tag: a
            // colliding uuid in the replacement database must not take the divider while the lagging anchor is
            // current, so the uuid is withheld until the replacement's own anchor lands.
            packetRepository.pinUnreadAnchorSource(DatabaseSource())
            packetRepository.publishMessageSource(DatabaseSource())
            testDispatcher.scheduler.advanceUntilIdle()
            assertNull(awaitItem(), "a lagging anchor from the superseded database is withheld")

            packetRepository.pinUnreadAnchorSource(null)
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(5L, awaitItem(), "the replacement database's own anchor names the row")
        }
    }

    @Test
    fun testConnectionState() = runViewModelTest {
        viewModel.connectionState.test {
            assertEquals(ConnectionState.Disconnected, awaitItem())
            connectionStateProvider.setConnectionState(ConnectionState.Connected)
            assertEquals(ConnectionState.Connected, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun testToggleShowQuickChatDelegatesToThePrefsToggle() = runViewModelTest {
        viewModel.toggleShowQuickChat()

        assertEquals(true, uiPrefs.showQuickChat.value)
    }

    @Test
    fun testShowFullMessageTimestampsReflectsUiPreference() = runViewModelTest {
        viewModel.showFullMessageTimestamps.test {
            assertEquals(false, awaitItem())

            uiPrefs.showFullMessageTimestamps.value = true
            assertEquals(true, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun testFrequentEmojis() = runViewModelTest {
        customEmojiPrefs.customEmojiFrequency.value = "👍=10,👎=5,😂=20"

        // frequentEmojis is a property, not a flow.
        val emojis = viewModel.frequentEmojis
        assertEquals(listOf("😂", "👍", "👎"), emojis)
    }

    @Test
    fun testSendMessage() = runViewModelTest {
        viewModel.sendMessage("Hello", "0!12345678", null)

        // Wait for coroutine to finish
        advanceUntilIdle()

        eventually {
            assertTrue(FakeSendMessageUseCase.Sent("Hello", "0!12345678", null) in sendMessageUseCase.sent)
        }
    }

    @Test
    fun `send persistence failure is shown through the snackbar manager`() = runViewModelTest {
        sendMessageUseCase.failure = IllegalStateException("Message could not be saved")

        snackbarManager.events.test {
            viewModel.sendMessage("Hello", "0!12345678", null)
            advanceUntilIdle()

            assertEquals("Message could not be saved", awaitItem().message)
            cancelAndIgnoreRemainingEvents()
        }

        eventually {
            assertTrue(FakeSendMessageUseCase.Sent("Hello", "0!12345678", null) in sendMessageUseCase.sent)
        }
    }

    private fun connectToTransparentNode() {
        val lora = Config.LoRaConfig.Builder().also { wb -> wb.transparent_mode = true }.build()
        transparentConfig.setLocalConfigDirect(LocalConfig.Builder().also { wb -> wb.lora = lora }.build())
        transparentIdentity.value = ConnectionIdentity(1L, "x12:34", 0x1234, deviceId = null)
        transparentService.setConnectionState(ConnectionState.Connected)
    }

    private suspend fun withTransparentModeReason(block: suspend () -> Unit) {
        val previous = MessagingUiTextResolver.resolve
        MessagingUiTextResolver.resolve = { text ->
            if (text == UiText.Resource(Res.string.transparent_mode_send_blocked)) TRANSPARENT_REASON else "other"
        }
        try {
            block()
        } finally {
            MessagingUiTextResolver.resolve = previous
        }
    }

    @Test
    fun `a send or resend refused for transparent mode names transparent mode`() = runViewModelTest {
        sendMessageUseCase.outcome = SendMessageOutcome.TransparentMode

        withTransparentModeReason {
            snackbarManager.events.test {
                viewModel.sendMessage("Hello", "0!12345678", null)
                advanceUntilIdle()
                assertEquals(TRANSPARENT_REASON, awaitItem().message)

                viewModel.resendMessage(7L, "0!12345678", packetRepository.currentMessageSource.first())
                advanceUntilIdle()
                assertEquals(TRANSPARENT_REASON, awaitItem().message)
                cancelAndIgnoreRemainingEvents()
            }
        }
    }

    @Test
    fun `a reaction to a node in transparent mode is refused and names transparent mode`() = runViewModelTest {
        connectToTransparentNode()

        withTransparentModeReason {
            snackbarManager.events.test {
                val rowSource = packetRepository.currentMessageSource.first()
                viewModel.sendReaction("❤️", 123, "0!12345678", rowSource)
                advanceUntilIdle()
                assertEquals(TRANSPARENT_REASON, awaitItem().message)
                cancelAndIgnoreRemainingEvents()
            }
        }

        assertTrue(messagingController.reactions.isEmpty())
    }

    @Test
    fun testSendReaction() = runViewModelTest {
        // The captured row token is forwarded verbatim: a publication that moved on must not relabel the call.
        val rowSource = packetRepository.currentMessageSource.first()
        packetRepository.publishMessageSource(DatabaseSource())

        viewModel.sendReaction("❤️", 123, "0!12345678", rowSource)

        advanceUntilIdle()

        eventually {
            assertEquals(
                listOf(FakeMessagingController.Reaction("❤️", 123, "0!12345678", rowSource)),
                messagingController.reactions,
            )
        }
    }

    @Test
    fun testDeleteMessages() = runViewModelTest {
        val rowSource = packetRepository.currentMessageSource.first()

        viewModel.deleteMessages(listOf(1L, 2L), rowSource)

        advanceUntilIdle()

        eventually {
            assertEquals(
                listOf(listOf(1L, 2L) to rowSource),
                packetRepository.deleteMessagesCalls.map { it.uuidList to it.source },
            )
        }
    }

    @Test
    fun testDeleteMessagesCarriesRowSource() = runViewModelTest {
        packetRepository.seedPacket(PersistedPacketId(1, 1L), "0!12345678", textPacket())
        val rowSource = packetRepository.currentMessageSource.first()

        viewModel.deleteMessages(listOf(1L), rowSource)

        advanceUntilIdle()

        eventually {
            assertEquals(
                listOf(listOf(1L) to rowSource),
                packetRepository.deleteMessagesCalls.map { it.uuidList to it.source },
            )
            assertTrue(packetRepository.storedPackets.isEmpty(), "the admitted source deletes the row")
        }
    }

    @Test
    fun testDeleteMessagesUnderSupersededSourceForwardsTheExactRowIdentity() = runViewModelTest {
        packetRepository.seedPacket(PersistedPacketId(1, 1L), "0!12345678", textPacket())
        val superseded = packetRepository.currentMessageSource.first()
        packetRepository.publishMessageSource(DatabaseSource())

        viewModel.deleteMessages(listOf(1L), superseded)

        advanceUntilIdle()

        eventually {
            assertEquals(
                listOf(listOf(1L) to superseded),
                packetRepository.deleteMessagesCalls.map { it.uuidList to it.source },
                "the view model forwards the exact row id and row source; PacketRepositoryTest owns the token gate",
            )
        }
    }

    @Test
    fun testUnreadCount() = runViewModelTest {
        repeat(5) {
            packetRepository.seedPacket(PersistedPacketId(1, it + 1L), "new_contact", textPacket(), read = false)
        }

        viewModel.setContactKey("new_contact")

        viewModel.unreadCount.test {
            // Initial 0 from stateIn
            assertEquals(0, awaitItem())
            // Value from countFlow
            assertEquals(5, awaitItem())
            repeat(5) {
                packetRepository.seedPacket(PersistedPacketId(1, it + 6L), "new_contact", textPacket(), read = false)
            }
            assertEquals(10, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun testClearUnreadCount() = runViewModelTest {
        val contact = "0!12345678"
        activeConversationTracker.setActive(contact)
        val rowSource = packetRepository.currentMessageSource.first()

        viewModel.clearUnreadCount(contact, 1L, 1000L, rowSource)

        advanceUntilIdle()

        eventually {
            assertEquals(listOf(contact to 1000L), packetRepository.clearUnreadCountCalls)
            assertEquals(listOf(Triple(contact, 1L, 1000L)), packetRepository.lastReadUpdates)
            assertEquals(listOf(Triple(contact, 1L, 1000L) to rowSource), forwardedReadAcks())
            assertEquals(listOf(contact), meshNotificationManager.cancelledMessages)
        }
    }

    @Test
    fun testClearUnreadCountCarriesTheRowSource() = runViewModelTest {
        val contact = "0!12345678"
        activeConversationTracker.setActive(contact)
        val rowSource = packetRepository.currentMessageSource.first()

        viewModel.clearUnreadCount(contact, 1L, 1000L, rowSource)

        advanceUntilIdle()

        eventually {
            assertEquals(listOf(contact to 1000L), packetRepository.clearUnreadCountCalls)
            assertEquals(listOf(Triple(contact, 1L, 1000L)), packetRepository.lastReadUpdates)
            assertEquals(listOf(Triple(contact, 1L, 1000L) to rowSource), forwardedReadAcks())
            assertEquals(listOf(contact), meshNotificationManager.cancelledMessages)
        }
    }

    @Test
    fun testClearUnreadCountUnderSupersededSourceForwardsTheExactAcknowledgment() = runViewModelTest {
        val contact = "0!12345678"
        activeConversationTracker.setActive(contact)
        val superseded = packetRepository.currentMessageSource.first()
        packetRepository.publishMessageSource(DatabaseSource())

        // Joining the operation waits out every step it runs on real IO, so the assertions below hold without a
        // retry: the acknowledgment record alone is not a completion barrier for the decisions taken after it.
        viewModel.clearUnreadCount(contact, 1L, 1000L, superseded).join()

        assertEquals(
            listOf(Triple(contact, 1L, 1000L) to superseded),
            forwardedReadAcks(),
            "the view model forwards the exact contact, message id, timestamp and superseded source",
        )
        assertEquals(
            emptyList(),
            meshNotificationManager.cancelledMessages,
            "a refused acknowledgment never cancels the notification",
        )
    }

    @Test
    fun anAcknowledgedReadCancelsOnlyTheAcknowledgedDatabaseSNotification() = runViewModelTest {
        val contact = "0!12345678"
        activeConversationTracker.setActive(contact)
        val sourceA = packetRepository.currentMessageSource.first()
        val sourceB = DatabaseSource()

        // A scripted barrier moves the active database into the window between the admitted acknowledgment and the
        // unread-count decision: the replacement database has zero unread and the contact is on screen, so a count
        // read from it after the ack would cancel B's notification on A's behalf.
        packetRepository.onReadAcknowledgmentAdmitted = { packetRepository.publishMessageSource(sourceB) }

        viewModel.clearUnreadCount(contact, 1L, 1000L, sourceA).join()

        assertEquals(
            listOf(Triple(contact, 1L, 1000L) to sourceA),
            forwardedReadAcks(),
            "the acknowledgment forwards the exact row identity and source",
        )
        assertEquals(listOf(Triple(contact, 1L, 1000L)), packetRepository.lastReadUpdates)
        assertEquals(
            emptyList(),
            meshNotificationManager.cancelledMessages,
            "a count read from the acknowledged database cannot cancel the replacement's notification",
        )
    }

    @Test
    fun testClearUnreadCountUnderCoveredTimestampCancelsNoNotificationButANewerOneStillCan() = runViewModelTest {
        // The on-screen contact carries zero unread and a watermark at 2000: equal and older acknowledgments apply
        // nothing and must not cancel on their behalf, while a newer one still advances and still cancels.
        val contact = "0!12345678"
        activeConversationTracker.setActive(contact)
        packetRepository.seedPacket(PersistedPacketId(1, 1L), contact, textPacket(), read = true)
        packetRepository.updateLastReadMessage(contact, 1L, 2000L)

        val source = packetRepository.currentMessageSource.first()
        viewModel.clearUnreadCount(contact, 1L, 1000L, source).join()
        viewModel.clearUnreadCount(contact, 1L, 2000L, source).join()

        assertEquals(
            listOf(
                Triple(contact, 1L, 1000L) to source,
                Triple(contact, 1L, 2000L) to source,
            ),
            forwardedReadAcks(),
            "each acknowledgment forwards the exact contact, message id, timestamp and source",
        )
        assertEquals(emptyList(), meshNotificationManager.cancelledMessages)

        viewModel.clearUnreadCount(contact, 1L, 3000L, source).join()
        assertEquals(
            listOf(
                Triple(contact, 1L, 1000L) to source,
                Triple(contact, 1L, 2000L) to source,
                Triple(contact, 1L, 3000L) to source,
            ),
            forwardedReadAcks(),
        )
        assertEquals(listOf(contact), meshNotificationManager.cancelledMessages)
    }

    @Test
    fun testClearUnreadCountLeavesNotificationAloneOnceTheUserHasLeft() = runViewModelTest {
        // The count was read before this coroutine suspended. If the user left in the meantime, a message that
        // arrived since posted a notification that is legitimately theirs to see — cancelling would erase it.
        val contact = "0!12345678"
        activeConversationTracker.clearActive(contact)

        val source = packetRepository.currentMessageSource.first()
        viewModel.clearUnreadCount(contact, 1L, 1000L, source).join()
        // A negative assertion cannot be retried into correctness — the joined operation is the completion barrier,
        // so the cancel decision has already been taken when the assertion runs.
        assertEquals(listOf(Triple(contact, 1L, 1000L) to source), forwardedReadAcks())
        assertEquals(listOf(Triple(contact, 1L, 1000L)), packetRepository.lastReadUpdates)
        assertEquals(emptyList(), meshNotificationManager.cancelledMessages)
    }

    @Test
    fun testNodeRepositoryIntegration() = runViewModelTest {
        val testNodes = TestDataFactory.createTestNodes(3)
        nodeRepository.setNodes(testNodes)

        viewModel.nodeList.test {
            // Initial value from stateIn
            assertEquals(emptyList(), awaitItem())
            // First actual list from repo
            val list = awaitItem()
            assertEquals(3, list.size)
            cancelAndIgnoreRemainingEvents()
        }
    }

    /**
     * Scripted send that can mirror the production admission: [persistAdmittedDraft] makes the call perform the
     * repository's admitted queued save — including its bound draft clear — before awaiting, or after the first gate
     * when [admitAfterGate] delays admission, so a test can move the composer to another database or edit the draft
     * while the send is still in flight the way the real use case allows.
     */
    private class ScriptedSendMessageUseCase(
        val packetRepository: FakePacketRepository? = null,
        var persistAdmittedDraft: Boolean = false,
        var cancelAfterAdmission: Boolean = false,
        var admitAfterGate: Boolean = false,
    ) : SendMessageUseCase {
        data class Sent(
            val text: String,
            val contactKey: String,
            val replyId: Int?,
            val expectedSource: DatabaseSource?,
        )

        val sent = mutableListOf<Sent>()
        val draftClears = mutableListOf<DraftClear>()
        val draftClearTexts = mutableListOf<String?>()
        val draftClearPriors = mutableListOf<String?>()
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        var outcome: SendMessageOutcome = SendMessageOutcome.Queued(1)

        override suspend fun invoke(
            text: String,
            contactKey: String,
            replyId: Int?,
            expectedSource: DatabaseSource?,
            clearDraftMatching: DraftClear?,
        ): SendMessageOutcome {
            sent += Sent(text, contactKey, replyId, expectedSource)
            val clear = assertNotNull(clearDraftMatching, "a composer send carries its draft clear")
            draftClears += clear
            draftClearTexts += clear.text
            draftClearPriors += clear.priorStoredDraft
            if (admitAfterGate) gates.removeFirstOrNull()?.await()
            if (persistAdmittedDraft) {
                val source = checkNotNull(expectedSource)
                val queued =
                    textPacket(text, to = contactKey).copy(replyId = replyId, id = 1, status = MessageStatus.QUEUED)
                val saved =
                    packetRepository?.saveQueuedPacketAdmitted(
                        myNodeNum = 0,
                        contactKey = contactKey,
                        packet = queued,
                        receivedTime = 0L,
                        source = source,
                        clearDraftMatching = clearDraftMatching,
                    )
                if (saved == null) return SendMessageOutcome.Refused
            }
            if (cancelAfterAdmission) throw CancellationException("send observation cancelled")
            if (!admitAfterGate) gates.removeFirstOrNull()?.await()
            return outcome
        }

        override suspend fun resend(uuid: Long, contactKey: String, source: DatabaseSource?): SendMessageOutcome =
            SendMessageOutcome.Refused
    }

    private companion object {
        const val TRANSPARENT_REASON = "transparent mode"
        val POLL_INTERVAL = 10.milliseconds
    }
}

private fun textPacket() = DataPacket(to = "0!12345678", bytes = null, dataType = 1)

private fun textPacket(text: String, to: String = "0!12345678") = DataPacket(
    to = to,
    bytes = text.encodeToByteArray().toByteString(),
    dataType = 1,
)
