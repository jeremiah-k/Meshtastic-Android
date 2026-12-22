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
package org.meshtastic.core.ble

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The repository's availability is the browser's answer at construction, before any
 * [WebBluetoothRepository .refreshState] call. The test browser does not expose `navigator.bluetooth`, and this check
 * does not force the API on: it mirrors the repository's own probe and asserts the state reports that answer, whatever
 * it is here.
 */
private fun webBluetoothExposed(): Boolean = js("typeof navigator !== 'undefined' && !!navigator.bluetooth")

class WebBluetoothRepositoryTest {
    private fun expectedState(): BluetoothState =
        BluetoothState(hasPermissions = webBluetoothExposed(), enabled = webBluetoothExposed())

    @Test
    fun `a repository reports the browser's availability from construction without a refresh`() {
        val repository = WebBluetoothRepository()

        assertEquals(expectedState(), repository.state.value)
    }

    @Test
    fun `a refresh re-reads the same browser answer`() {
        val repository = WebBluetoothRepository()

        repository.refreshState()

        assertEquals(expectedState(), repository.state.value)
    }
}
