package org.multipaz.identityreader

import androidx.compose.runtime.Composable

private object AlwaysOn : BluetoothOnState {
    override val isOn = true
    override suspend fun requestTurnOn() {}
}

// Not checked on iOS yet; iOS shows its own prompt when an app uses Bluetooth while it's off.
@Composable
actual fun rememberBluetoothOnState(): BluetoothOnState = AlwaysOn
