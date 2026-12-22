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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.meshtastic.core.common.state.RadioOperationLock
import org.meshtastic.core.network.repository.SerialDevicePresence
import org.meshtastic.core.testing.ble.FakeBluetoothRepository
import org.meshtastic.core.testing.lifecycle.TestLifecycleOwner
import org.meshtastic.core.testing.network.FakeNetworkRepository
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** What the link supervisor is told about the Bluetooth adapter: a first read, or a return from off. */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkEnvironmentObserverTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var lifecycleOwner: TestLifecycleOwner
    private val bluetooth = FakeBluetoothRepository()
    private val returnsFromOff = mutableListOf<Boolean>()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        lifecycleOwner = TestLifecycleOwner()
    }

    @AfterTest
    fun tearDown() {
        lifecycleOwner.destroy()
        Dispatchers.resetMain()
    }

    @Test
    fun `the first read of an enabled adapter is not a return from off`() = runTest(testDispatcher) {
        bluetooth.setBluetoothEnabled(true)
        val observer =
            LinkEnvironmentObserver(
                bluetoothRepository = bluetooth,
                networkRepository = FakeNetworkRepository(),
                serialDevicePresence =
                object : SerialDevicePresence {
                    override val deviceKeys: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                },
                radioOperationLock = RadioOperationLock(),
                processLifecycle = lifecycleOwner.lifecycle,
            )

        observer.start(
            flowOf("xAA:BB:CC:DD:EE:FF"),
            onRecovered = {},
            onBluetoothRestored = { returnsFromOff += it },
        ) {}
        assertEquals(listOf(false), returnsFromOff)

        bluetooth.setBluetoothEnabled(false)
        bluetooth.setBluetoothEnabled(true)
        assertEquals(listOf(false, true), returnsFromOff)
    }
}
