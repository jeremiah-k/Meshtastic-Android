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

import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.meshtastic.core.common.util.nowInstant
import org.meshtastic.core.common.util.systemTimeZone
import org.meshtastic.core.model.Message
import org.meshtastic.core.model.MessageStatus
import org.meshtastic.core.ui.component.preview.NodePreviewParameterProvider
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A send (or a status write) swaps the paged list's generation: the previous items stay presented while the presented
 * load states restart, so a date separator that rides on the load state must keep riding on what was proven for the row
 * that still ends the list — not blink off and back.
 *
 * Fixture mirrors MessageSheetSurvivesNewMessageTest (untouched); rows carry `meshTime` so separators render
 * "Today"/"Yesterday" against the real clock.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class TodaySeparatorGenerationSwapTest {

    private val node = NodePreviewParameterProvider().minnieMouse
    private var pagingItems: LazyPagingItems<Message>? = null

    private fun items() = requireNotNull(pagingItems) { "collectAsLazyPagingItems never ran" }

    // Paging presents its pages on the main dispatcher.
    @BeforeTest fun setMain() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest fun resetMain() = Dispatchers.resetMain()

    /**
     * Epoch millis of local noon on the calendar day [daysAgo] back from the day the test runs, derived from the local
     * date rather than raw hours: `now - 26h` lands on the day before yesterday across a DST shift, while noon sits
     * inside its day through every real transition window.
     */
    private fun localNoonMillis(daysAgo: Int): Long {
        val today = nowInstant.toLocalDateTime(systemTimeZone).date
        return LocalDateTime(today.minus(DatePeriod(days = daysAgo)), LocalTime(12, 0))
            .toInstant(systemTimeZone)
            .toEpochMilliseconds()
    }

    @Test
    fun todaySeparatorStaysThroughAPausedGenerationSwap() = runComposeUiTest {
        val today = localNoonMillis(daysAgo = 0)
        val chat = Chat(count = 2) { today } // message 1 is the last presented item: no older neighbor

        show(chat, height = 600.dp)
        waitUntil { onAllNodesWithText("Today").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        onNodeWithText("Today").assertIsDisplayed()

        chat.receive(1) // like a send: invalidates the paging source; the reload is held open
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { items().loadState.refresh is LoadState.Loading }
        // The previous items are still presented; the separator must not blink off for the reload.
        assertEquals(2, items().itemCount)
        onNodeWithText("Today").assertIsDisplayed()

        chat.finishReload()
        waitUntil { onAllNodesWithText("message 3").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        onNodeWithText("Today").assertIsDisplayed()
    }

    @Test
    fun dateSeparatorsStayWhenAnOlderDaySitsBelowTheWindow() = runComposeUiTest {
        val today = localNoonMillis(daysAgo = 0)
        val yesterday = localNoonMillis(daysAgo = 1)
        val chat = Chat(count = 3) { number -> if (number == 1) yesterday else today }

        show(chat, height = 600.dp)
        waitUntil { onAllNodesWithText("Today").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        onNodeWithText("Today").assertIsDisplayed()
        onNodeWithText("Yesterday").assertIsDisplayed()

        chat.receive(1)
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { items().loadState.refresh is LoadState.Loading }
        assertEquals(3, items().itemCount)
        onNodeWithText("Today").assertIsDisplayed()
        onNodeWithText("Yesterday").assertIsDisplayed()

        chat.finishReload()
        waitUntil { onAllNodesWithText("message 4").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        onNodeWithText("Today").assertIsDisplayed()
        onNodeWithText("Yesterday").assertIsDisplayed()
    }

    @Test
    fun unprovenWindowGainsNoDateBoundaryWhileItsEndIsUnresolved() = runComposeUiTest {
        val today = localNoonMillis(daysAgo = 0)
        val yesterday = localNoonMillis(daysAgo = 1)
        // Four rows: 4 and 3 are today and load first; 2 is today and 1 is yesterday on the older page.
        val chat = WindowedChat { number -> if (number == 1) yesterday else today }

        show(chat, height = 600.dp)
        waitUntil { onAllNodesWithText("message 4").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        fun state() = "refresh=${items().loadState.refresh} append=${items().loadState.append} " +
            "prepend=${items().loadState.prepend} itemCount=${items().itemCount}"

        // Settled window with more history beyond it: the window edge gains no separator, or the label
        // would move as pages arrive.
        assertEquals(0, onAllNodesWithText("Today").fetchSemanticsNodes().size, "settled: ${state()}")

        chat.refresh() // swap while the end was never proven: still no boundary mid-reload
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { items().loadState.refresh is LoadState.Loading }
        assertEquals(0, onAllNodesWithText("Today").fetchSemanticsNodes().size, "paused: ${state()}")
        chat.finishReload()

        waitUntil(timeoutMillis = 5_000) { items().loadState.append is LoadState.Loading }
        // Scrolling back through history (append) must not gain a boundary either.
        assertEquals(0, onAllNodesWithText("Today").fetchSemanticsNodes().size, "appending: ${state()}")

        chat.finishAppend()
        waitUntil { onAllNodesWithText("message 1").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        // Once the older page lands, the true day boundary shows above message 2 via its loaded neighbor.
        assertEquals(1, onAllNodesWithText("Today").fetchSemanticsNodes().size, "drained: ${state()}")
        onNodeWithText("Today").assertIsDisplayed()
    }

    private fun ComposeUiTest.show(chat: Chat, height: Dp) = setContent {
        MaterialTheme {
            val lazyItems = chat.pager.flow.collectAsLazyPagingItems()
            pagingItems = lazyItems
            MessageListPaged(
                state =
                MessageListPagedState(
                    nodes = listOf(node),
                    ourNode = node,
                    messages = lazyItems,
                    selectedIds = mutableStateOf(emptySet()),
                    contactKey = "0^all",
                ),
                handlers = MessageListHandlers({ _, _ -> }, { _, _ -> }, {}, {}, {}, {}),
                modifier = Modifier.height(height),
                quickEmojis = listOf("👍"),
            )
        }
    }

    private fun ComposeUiTest.show(chat: WindowedChat, height: Dp) = setContent {
        MaterialTheme {
            val lazyItems = chat.pager.flow.collectAsLazyPagingItems()
            pagingItems = lazyItems
            MessageListPaged(
                state =
                MessageListPagedState(
                    nodes = listOf(node),
                    ourNode = node,
                    messages = lazyItems,
                    selectedIds = mutableStateOf(emptySet()),
                    contactKey = "0^all",
                ),
                handlers = MessageListHandlers({ _, _ -> }, { _, _ -> }, {}, {}, {}, {}),
                modifier = Modifier.height(height),
                quickEmojis = listOf("👍"),
            )
        }
    }

    /** Reloads from the start on every new message, and takes a while, as the message database does. */
    private inner class Chat(private var count: Int, private val meshTimeFor: (Int) -> Long) {
        private var source: PagingSource<Int, Message>? = null
        private var reload = CompletableDeferred(Unit)

        val pager = Pager(PagingConfig(pageSize = 50)) { Source().also { source = it } }

        fun receive(messages: Int) {
            count += messages
            reload = CompletableDeferred()
            source?.invalidate()
        }

        fun finishReload() = reload.complete(Unit)

        private inner class Source : PagingSource<Int, Message>() {
            override fun getRefreshKey(state: PagingState<Int, Message>): Int? = null

            override suspend fun load(params: LoadParams<Int>): LoadResult<Int, Message> {
                reload.await()
                return LoadResult.Page(
                    (count downTo 1).map { number -> message(number, meshTimeFor(number)) },
                    prevKey = null,
                    nextKey = null,
                )
            }
        }
    }

    /** Presents only the newest two rows first; the older page waits for [finishAppend], as paging back does. */
    private inner class WindowedChat(private val meshTimeFor: (Int) -> Long) {
        private var source: PagingSource<Int, Message>? = null
        private var reload = CompletableDeferred(Unit)
        private var appendGate = CompletableDeferred<Unit>()

        val pager = Pager(PagingConfig(pageSize = 2, initialLoadSize = 2)) { Source().also { source = it } }

        fun refresh() {
            reload = CompletableDeferred()
            source?.invalidate()
        }

        fun finishReload() = reload.complete(Unit)

        fun finishAppend() = appendGate.complete(Unit)

        private inner class Source : PagingSource<Int, Message>() {
            override fun getRefreshKey(state: PagingState<Int, Message>): Int? = null

            override suspend fun load(params: LoadParams<Int>): LoadResult<Int, Message> =
                if (params is LoadParams.Refresh && params.key == null) {
                    reload.await()
                    LoadResult.Page(rows(4 downTo 3), prevKey = null, nextKey = 2)
                } else {
                    appendGate.await()
                    LoadResult.Page(rows(2 downTo 1), prevKey = null, nextKey = null)
                }
        }

        private fun rows(range: IntProgression) = range.map { number -> message(number, meshTimeFor(number)) }
    }

    private fun message(number: Int, meshTime: Long) = Message(
        text = "message $number",
        time = "10:00",
        fromLocal = false,
        status = MessageStatus.RECEIVED,
        snr = 2.5f,
        rssi = -90,
        hopsAway = 0,
        uuid = number.toLong(),
        receivedTime = 0L,
        meshTime = meshTime,
        node = node,
        read = true,
        routingError = 0,
        packetId = number,
        emojis = emptyList(),
        replyId = null,
        viaMqtt = false,
    )
}
