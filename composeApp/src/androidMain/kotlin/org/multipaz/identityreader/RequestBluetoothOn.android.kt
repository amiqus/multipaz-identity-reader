package org.multipaz.identityreader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import org.multipaz.compose.permissions.rememberBluetoothEnabledState

@Composable
actual fun rememberBluetoothOnState(): BluetoothOnState {
    // Tracks the adapter's state changes, and enable() shows the system "turn on Bluetooth?" prompt.
    val state = rememberBluetoothEnabledState()
    return remember(state) {
        object : BluetoothOnState {
            override val isOn: Boolean
                get() = state.isEnabled

            override suspend fun requestTurnOn() = state.enable()
        }
    }
}
