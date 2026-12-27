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
import kotlinx.datetime.TransitionHandler
import kotlinx.datetime.minus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.meshtastic.core.common.util.nowInstant
import org.meshtastic.core.common.util.systemTimeZone
import org.meshtastic.core.model.DatabaseSource
import org.meshtastic.core.model.Message
import org.meshtastic.core.model.MessageStatus
import org.meshtastic.core.ui.component.preview.NodePreviewParameterProvider
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A send (or a status write) swaps the paged list's generation: the previous items stay presented while the presented
 * load states restart. A date separator that rides on the load state keeps its place only for the row it was proven for
 * on the same contact and database while the refresh holds the old rows on screen.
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
            .toInstant(systemTimeZone, TransitionHandler.USE_OFFSET_BEFORE)
            .toEpochMilliseconds()
    }

    @Test
    fun todaySeparatorStaysThroughAPausedGenerationSwap() = runComposeUiTest {
        val today = localNoonMillis(daysAgo = 0)
        var count = 2
        val chat = Chat { _, _, source ->
            PagingSource.LoadResult.Page(
                (count downTo 1).map { number -> message(number, today, source) },
                prevKey = null,
                nextKey = null,
            )
        }

        show(chat)
        waitUntil { onAllNodesWithText("message 2").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        onNodeWithText("Today").assertIsDisplayed()

        count += 1
        chat.receive() // like a send: invalidates the paging source; the reload is held open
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
        var count = 3
        val chat = Chat { _, _, source ->
            PagingSource.LoadResult.Page(
                (count downTo 1).map { number ->
                    message(number, if (number == 1) yesterday else today, source)
                },
                prevKey = null,
                nextKey = null,
            )
        }

        show(chat)
        waitUntil { onAllNodesWithText("message 1").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        onNodeWithText("Today").assertIsDisplayed()
        onNodeWithText("Yesterday").assertIsDisplayed()

        count += 1
        chat.receive()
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
    fun firstLoadGainsNoBoundaryUntilItsWindowLoads() = runComposeUiTest {
        val today = localNoonMillis(daysAgo = 0)
        val chat = Chat { _, _, source ->
            PagingSource.LoadResult.Page(
                (2 downTo 1).map { number -> message(number, today, source) },
                prevKey = null,
                nextKey = null,
            )
        }
        chat.holdReload()

        show(chat)
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { items().loadState.refresh is LoadState.Loading }
        assertEquals(0, items().itemCount)
        assertEquals(0, onAllNodesWithText("Today").fetchSemanticsNodes().size)

        chat.finishReload()
        waitUntil { onAllNodesWithText("message 2").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        onNodeWithText("Today").assertIsDisplayed()
    }

    @Test
    fun unprovenWindowGainsNoDateBoundaryWhileItsEndIsUnresolved() = runComposeUiTest {
        val today = localNoonMillis(daysAgo = 0)
        val yesterday = localNoonMillis(daysAgo = 1)
        // Four rows: 4 and 3 are today and load first; 2 is today and 1 is yesterday on the older page.
        val chat =
            Chat(pageSize = 2) { _, params, source ->
                if (params is PagingSource.LoadParams.Refresh && params.key == null) {
                    PagingSource.LoadResult.Page(
                        listOf(4, 3).map { number -> message(number, today, source) },
                        prevKey = null,
                        nextKey = 2,
                    )
                } else {
                    PagingSource.LoadResult.Page(
                        listOf(message(2, today, source), message(1, yesterday, source)),
                        prevKey = null,
                        nextKey = null,
                    )
                }
            }

        show(chat)
        waitUntil { onAllNodesWithText("message 4").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        fun state() = "refresh=${items().loadState.refresh} append=${items().loadState.append} " +
            "prepend=${items().loadState.prepend} itemCount=${items().itemCount}"

        // Settled window with more history beyond it: the window edge gains no separator, or the label
        // would move as pages arrive.
        assertEquals(0, onAllNodesWithText("Today").fetchSemanticsNodes().size, "settled: ${state()}")

        chat.receive() // swap while the end was never proven: still no boundary mid-reload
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

    @Test
    fun partialWindowWithOlderPagesGainsNoBoundaryAcrossALaterSwap() = runComposeUiTest {
        val today = localNoonMillis(daysAgo = 0)
        val yesterday = localNoonMillis(daysAgo = 1)
        val chat =
            Chat(pageSize = 4) { generation, params, source ->
                if (params is PagingSource.LoadParams.Refresh && params.key == null) {
                    if (generation == 0) {
                        PagingSource.LoadResult.Page(
                            (3 downTo 1).map { number -> message(number, today, source) },
                            prevKey = null,
                            nextKey = null,
                        )
                    } else {
                        PagingSource.LoadResult.Page(
                            (4 downTo 1).map { number -> message(number, today, source) },
                            prevKey = null,
                            nextKey = 0,
                        )
                    }
                } else {
                    PagingSource.LoadResult.Page(
                        listOf(message(0, yesterday, source)),
                        prevKey = null,
                        nextKey = null,
                    )
                }
            }

        show(chat)
        waitUntil { onAllNodesWithText("message 1").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        // Fully loaded window: the end was proven, so the oldest row carries Today.
        onNodeWithText("Today").assertIsDisplayed()

        chat.receive() // replacement window keeps the same oldest row but has older pages pending
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { items().loadState.refresh is LoadState.Loading }
        // The previous proven rows are still presented while the reload is held open.
        onNodeWithText("Today").assertIsDisplayed()
        chat.finishReload()
        waitUntil { onAllNodesWithText("message 4").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        // The refreshed window ends on the same row uuid and source, but its end is not proven anymore:
        // the boundary does not carry into the partial window.
        assertEquals(0, onAllNodesWithText("Today").fetchSemanticsNodes().size)

        chat.receive() // a later swap while the partial window is on screen carries nothing either
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { items().loadState.refresh is LoadState.Loading }
        assertEquals(4, items().itemCount)
        assertEquals(0, onAllNodesWithText("Today").fetchSemanticsNodes().size)
        chat.finishReload()
        waitForIdle()
        assertEquals(0, onAllNodesWithText("Today").fetchSemanticsNodes().size)

        chat.finishAppend() // older page lands: true day boundaries return through loaded neighbors
        waitUntil { onAllNodesWithText("message 0").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        onNodeWithText("Today").assertIsDisplayed()
        onNodeWithText("Yesterday").assertIsDisplayed()
    }

    @Test
    fun provenBoundaryDoesNotCarryToAReusedUuidFromAnotherDatabase() = runComposeUiTest {
        val today = localNoonMillis(daysAgo = 0)
        val chat =
            Chat(pageSize = 2) { generation, params, source ->
                if (params is PagingSource.LoadParams.Refresh && params.key == null) {
                    PagingSource.LoadResult.Page(
                        (2 downTo 1).map { number -> message(number, today, source) },
                        prevKey = null,
                        nextKey = if (generation == 0) null else 0,
                    )
                } else {
                    PagingSource.LoadResult.Page(emptyList(), prevKey = 2, nextKey = null)
                }
            }

        show(chat)
        waitUntil { onAllNodesWithText("message 1").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        // Database A's window is fully loaded: its end is proven and the settled label stands.
        onNodeWithText("Today").assertIsDisplayed()

        // A genuinely different database republishes the same row uuids; its windowed end is never proven,
        // so once its reload lands, no label may stand on the reused rows.
        chat.switchSource()
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { items().loadState.refresh is LoadState.Loading }
        chat.finishReload()
        waitUntil(timeoutMillis = 5_000) { items().loadState.append is LoadState.Loading }
        waitForIdle()
        assertEquals(2, items().itemCount)
        assertEquals(0, onAllNodesWithText("Today").fetchSemanticsNodes().size)

        // A send within the replacement database holds its reload open: the old database's boundary must not
        // hold the label on the reused uuid while the new database's end is still unproven.
        chat.receive()
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { items().loadState.refresh is LoadState.Loading }
        assertEquals(2, items().itemCount)
        assertEquals(0, onAllNodesWithText("Today").fetchSemanticsNodes().size)
        chat.finishReload()
        waitForIdle()
        assertEquals(0, onAllNodesWithText("Today").fetchSemanticsNodes().size)
    }

    @Test
    fun provenBoundaryDoesNotCarryToAnotherContact() = runComposeUiTest {
        val today = localNoonMillis(daysAgo = 0)
        val chat = Chat { _, _, source ->
            PagingSource.LoadResult.Page(
                (2 downTo 1).map { number -> message(number, today, source) },
                prevKey = null,
                nextKey = null,
            )
        }
        val contactKey = mutableStateOf("0^all")

        show(chat, contactKey = { contactKey.value })
        waitUntil { onAllNodesWithText("message 1").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        onNodeWithText("Today").assertIsDisplayed()

        contactKey.value = "0^other"
        chat.receive()
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { items().loadState.refresh is LoadState.Loading }
        assertEquals(2, items().itemCount)
        assertEquals(0, onAllNodesWithText("Today").fetchSemanticsNodes().size)

        chat.finishReload()
        waitUntil { onAllNodesWithText("message 1").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        onNodeWithText("Today").assertIsDisplayed()
    }

    private fun ComposeUiTest.show(chat: Chat, height: Dp = 600.dp, contactKey: () -> String = { "0^all" }) =
        setContent {
            MaterialTheme {
                val lazyItems = chat.pager.flow.collectAsLazyPagingItems()
                pagingItems = lazyItems
                MessageListPaged(
                    state =
                    MessageListPagedState(
                        nodes = listOf(node),
                        ourNode = node,
                        messages = lazyItems,
                        selection = MessageSelection(),
                        contactKey = contactKey(),
                        messageSource = chat.currentSource,
                    ),
                    handlers = MessageListHandlers({ _, _ -> }, { _, _, _ -> }, {}, {}, {}, {}),
                    modifier = Modifier.height(height),
                    quickEmojis = listOf("👍"),
                )
            }
        }

    /**
     * A paged conversation whose refresh reload is held open until [finishReload] and whose append page is held until
     * [finishAppend], as the message database does while a send or status write invalidates the paging source. Every
     * row carries the database source of the generation that produced it.
     */
    private inner class Chat(
        pageSize: Int = 50,
        private val page:
        (generation: Int, params: PagingSource.LoadParams<Int>, source: DatabaseSource) -> PagingSource.LoadResult<
            Int,
            Message,
            >,
    ) {
        var currentSource: DatabaseSource = DatabaseSource()
            private set

        private var generation = 0
        private var source: PagingSource<Int, Message>? = null
        private var reload = CompletableDeferred(Unit)
        private var append = CompletableDeferred<Unit>()

        val pager =
            Pager(PagingConfig(pageSize = pageSize, initialLoadSize = pageSize)) {
                Source().also { source = it }
            }

        /** Holds the next refresh page open, as the database does while a write invalidates the pager. */
        fun holdReload() {
            reload = CompletableDeferred()
        }

        /** Invalidates the source and holds the replacement generation's refresh page open. */
        fun receive() {
            generation++
            holdReload()
            source?.invalidate()
        }

        /** Publishes a genuinely different database over the same pager and row uuids. */
        fun switchSource() {
            currentSource = DatabaseSource()
            receive()
        }

        fun finishReload() = reload.complete(Unit)

        fun finishAppend() = append.complete(Unit)

        private inner class Source : PagingSource<Int, Message>() {
            override fun getRefreshKey(state: PagingState<Int, Message>): Int? = null

            override suspend fun load(params: LoadParams<Int>): LoadResult<Int, Message> {
                if (params is LoadParams.Refresh && params.key == null) {
                    reload.await()
                } else {
                    append.await()
                }
                return page(generation, params, currentSource)
            }
        }
    }

    private fun message(number: Int, meshTime: Long, source: DatabaseSource) = Message(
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
        source = source,
    )
}
