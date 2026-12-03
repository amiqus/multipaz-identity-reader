package org.multipaz.identityreader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.multipaz.util.Logger

private const val TAG = "RequestBluetoothOn"

/** Whether Bluetooth is switched on, kept up to date as the user turns it on or off. */
interface BluetoothOnState {
    val isOn: Boolean

    /** Asks the user to turn Bluetooth on, e.g. with the system prompt. */
    suspend fun requestTurnOn()
}

@Composable
expect fun rememberBluetoothOnState(): BluetoothOnState

@Composable
fun RequestBluetoothOn(bluetoothOnState: BluetoothOnState) {
    val coroutineScope = rememberCoroutineScope()
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "Bluetooth is off. Amiqus Demo Verifier uses Bluetooth to read documents " +
                    "from wallets on other devices, so it doesn't work until Bluetooth is on.",
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(16.dp))

        Button(
            onClick = {
                coroutineScope.launch {
                    try {
                        bluetoothOnState.requestTurnOn()
                    } catch (e: Throwable) {
                        Logger.w(TAG, "Couldn't ask to turn Bluetooth on", e)
                    }
                }
            }
        ) {
            Text("Turn on Bluetooth")
        }
    }
}
