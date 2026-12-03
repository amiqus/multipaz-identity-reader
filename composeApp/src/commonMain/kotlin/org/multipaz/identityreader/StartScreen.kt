package org.multipaz.identityreader

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.io.bytestring.ByteString
import multipazidentityreader.composeapp.generated.resources.Res
import multipazidentityreader.composeapp.generated.resources.nfc_icon
import multipazidentityreader.composeapp.generated.resources.qr_icon
import multipazidentityreader.composeapp.generated.resources.start_screen_title
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import org.multipaz.compose.permissions.rememberBluetoothPermissionState
import org.multipaz.mdoc.connectionmethod.MdocConnectionMethodBle
import org.multipaz.mdoc.nfc.ScanMdocReaderResult
import org.multipaz.mdoc.nfc.scanMdocReader
import org.multipaz.mdoc.transport.MdocTransportFactory
import org.multipaz.mdoc.transport.MdocTransportOptions
import org.multipaz.nfc.NfcScanOptions
import org.multipaz.nfc.NfcTagReader
import org.multipaz.prompt.PromptModel
import org.multipaz.util.Logger
import org.multipaz.util.UUID
import org.multipaz.util.fromHex
import org.multipaz.util.toBase64Url
import kotlin.time.Duration.Companion.seconds
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.isActive

private const val TAG = "StartScreen"

// Background NFC scan attempts before giving up; retries wait 1s, 2s, 4s, 8s.
private const val NFC_SCAN_MAX_FAILURES = 5

private suspend fun signIn(
    explicitSignIn: Boolean,
    settingsModel: SettingsModel,
    readerBackendClient: ReaderBackendClient
) {
    Logger.i(TAG, "signIn, explicitSignIn = $explicitSignIn")
    val nonce = readerBackendClient.signInGetNonce()
    val (googleIdTokenString, signInData) = signInWithGoogle(
        explicitSignIn = explicitSignIn,
        serverClientId = BuildConfig.IDENTITY_READER_BACKEND_CLIENT_ID,
        nonce = nonce.toByteArray().toBase64Url(),
        httpClientEngineFactory = getPlatformUtils().httpClientEngineFactory,
    )
    readerBackendClient.signIn(nonce, googleIdTokenString)
    settingsModel.signedIn.value = signInData
}

private suspend fun signOut(
    settingsModel: SettingsModel,
    readerBackendClient: ReaderBackendClient
) {
    Logger.i(TAG, "signOut()")
    settingsModel.explicitlySignedOut.value = true
    settingsModel.signedIn.value = null
    signInWithGoogleSignedOut()
    readerBackendClient.signOut()
    if (settingsModel.readerAuthMethod.value == ReaderAuthMethod.IDENTITY_FROM_GOOGLE_ACCOUNT ||
        settingsModel.readerAuthMethod.value == ReaderAuthMethod.STANDARD_READER_AUTH_WITH_GOOGLE_ACCOUNT_DETAILS
    ) {
        settingsModel.readerAuthMethod.value = ReaderAuthMethod.STANDARD_READER_AUTH
        settingsModel.readerAuthMethodGoogleIdentity.value = null
        try {
            readerBackendClient.getKey()
        } catch (e: Throwable) {
            Logger.w(TAG, "Error priming cache for standard reader auth", e)
        }
    }
}

private lateinit var snackbarHostState: SnackbarHostState

private fun showToast(message: String) {
    CoroutineScope(Dispatchers.Main).launch {
        snackbarHostState.currentSnackbarData?.dismiss()
        when (snackbarHostState.showSnackbar(
            message = message,
            actionLabel = null,
            duration = SnackbarDuration.Short,
        )) {
            SnackbarResult.Dismissed -> {
            }

            SnackbarResult.ActionPerformed -> {
            }
        }
    }
}

@Composable
fun StartScreen(
    settingsModel: SettingsModel,
    readerBackendClient: ReaderBackendClient,
    promptModel: PromptModel,
    mdocTransportOptionsForNfcEngagement: MdocTransportOptions,
    onScanQrClicked: () -> Unit,
    onNfcHandover: suspend (scanResult: ScanMdocReaderResult) -> Unit,
    onReaderIdentityClicked: () -> Unit,
    onCustomQueryClicked: () -> Unit,
    onTrustedIssuersClicked: () -> Unit,
    onLogClicked: () -> Unit,
    onDeveloperSettingsClicked: () -> Unit,
) {
    val coroutineScope = rememberCoroutineScope()
    val blePermissionState = rememberBluetoothPermissionState()
    val bluetoothOnState = rememberBluetoothOnState()
    val showAccountDialog = remember { mutableStateOf(false) }
    val showSignInErrorDialog = remember { mutableStateOf<Throwable?>(null) }
    snackbarHostState = remember { SnackbarHostState() }

    showSignInErrorDialog.value?.let {
        AlertDialog(
            onDismissRequest = { showSignInErrorDialog.value = null },
            confirmButton = {
                TextButton(
                    onClick = { showSignInErrorDialog.value = null }
                ) {
                    Text(text = "Close")
                }
            },
            title = {
                Text(text = "Error signing in")
            },
            text = {
                Text(text = it.toString())
            }
        )
    }

    if (showAccountDialog.value) {
        SettingsDialog(
            settingsModel = settingsModel,
            onDismissed = { showAccountDialog.value = false },
            onUseWithoutGoogleAccountClicked = {
                coroutineScope.launch {
                    try {
                        showAccountDialog.value = false
                        signOut(
                            settingsModel = settingsModel,
                            readerBackendClient = readerBackendClient
                        )
                    } catch (e: Throwable) {
                        Logger.w(TAG, "Error signing out", e)
                    }
                }
            },
            onSignInToGoogleClicked = {
                coroutineScope.launch {
                    try {
                        showAccountDialog.value = false
                        signIn(
                            explicitSignIn = true,
                            settingsModel = settingsModel,
                            readerBackendClient = readerBackendClient
                        )
                    } catch (_: SignInWithGoogleDismissedException) {
                        // Do nothing
                    } catch (e: Throwable) {
                        showSignInErrorDialog.value = e
                    }
                }
            },
            onReaderIdentityClicked = {
                showAccountDialog.value = false
                onReaderIdentityClicked()
            },
            onTrustedIssuersClicked = {
                showAccountDialog.value = false
                onTrustedIssuersClicked()
            },
            onLogClicked = {
                showAccountDialog.value = false
                onLogClicked()
            },
            onDeveloperSettingsClicked = {
                showAccountDialog.value = false
                onDeveloperSettingsClicked()
            },
        )
    }

    // We can't do anything at all without Bluetooth permissions so make request those
    // upfront if they're not there...
    if (!blePermissionState.isGranted) {
        RequestBluetoothPermission(blePermissionState)
        return
    }

    // ...and likewise Bluetooth itself. Leaving this screen also stops the background NFC scan,
    // which can't work with Bluetooth off.
    if (!bluetoothOnState.isOn) {
        RequestBluetoothOn(bluetoothOnState)
        return
    }

    var devModeNumTimesPressed by remember { mutableStateOf(0) }
    Scaffold(
        topBar = {
            AppBar(
                title = buildAnnotatedString {
                    withStyle(style = SpanStyle(fontWeight = FontWeight.Bold)) {
                        append(stringResource(Res.string.start_screen_title))
                    }
                },
                onAccountPressed = {
                    showAccountDialog.value = true
                },
                settingsModel = settingsModel,
                titleClickable = true,
                onTitleClicked = {
                    if (settingsModel.devMode.value) {
                        showToast("Developer mode is already enabled")
                    } else {
                        if (devModeNumTimesPressed == 4) {
                            showToast("Developer mode is now enabled. See the Settings screen for details")
                            settingsModel.devMode.value = true
                        } else {
                            val tapsRemaining = 4 - devModeNumTimesPressed
                            if (tapsRemaining > 1) {
                                showToast("Tap $tapsRemaining more times to enable developer mode")
                            } else {
                                showToast("Tap 1 more time to enable developer mode")
                            }
                            devModeNumTimesPressed += 1
                        }
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { innerPadding ->
        Surface(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            color = MaterialTheme.colorScheme.background
        ) {
            StartScreenWithPermissions(
                settingsModel = settingsModel,
                promptModel = promptModel,
                mdocTransportOptionsForNfcEngagement = mdocTransportOptionsForNfcEngagement,
                onScanQrClicked = onScanQrClicked,
                onNfcHandover = onNfcHandover,
                onCustomQueryClicked = onCustomQueryClicked,
                onOpportunisticSignInToGoogle = {
                    // Only opportunistically try to sign in the user except
                    //  - they explicitly signed out
                    //  - they dismissed the dialog for an opportunistic sign-in attempt
                    if (isReaderBackendEnabled &&
                        settingsModel.signedIn.value == null && !settingsModel.explicitlySignedOut.value) {
                        coroutineScope.launch {
                            try {
                                signIn(
                                    explicitSignIn = false,
                                    settingsModel = settingsModel,
                                    readerBackendClient = readerBackendClient
                                )
                            } catch (e: SignInWithGoogleDismissedException) {
                                // If the user explicitly dismissed this, don't try to sign them in again
                                settingsModel.explicitlySignedOut.value = true
                            } catch (e: Throwable) {
                                Logger.e(TAG, "Error signing into Google", e)
                            }
                        }
                    }
                },
                onReaderIdentityClicked = onReaderIdentityClicked
            )
        }
    }
}

@Composable
private fun StartScreenWithPermissions(
    settingsModel: SettingsModel,
    promptModel: PromptModel,
    mdocTransportOptionsForNfcEngagement: MdocTransportOptions,
    onScanQrClicked: () -> Unit,
    onNfcHandover: suspend (scanResult: ScanMdocReaderResult) -> Unit,
    onOpportunisticSignInToGoogle: () -> Unit,
    onReaderIdentityClicked: () -> Unit,
    onCustomQueryClicked: () -> Unit,
) {
    val coroutineScope = rememberCoroutineScope { promptModel }
    val reader = NfcTagReader.getReaders().firstOrNull()
    val nfcScanOptions = if (getPlatformUtils().nfcPollingFramesInsertionSupported && settingsModel.insertNfcPollingFrames.collectAsState().value) {
        NfcScanOptions(
            pollingFrameData = ByteString("6a0281030000".fromHex())
        )
    } else {
        NfcScanOptions()
    }
    // On Platforms that support NFC scanning without a dialog, start scanning as soon
    // as we enter this screen. We'll get canceled when switched away because `coroutineScope`
    // will get canceled.
    //
    LaunchedEffect(Unit) {
        if (reader != null && !reader.dialogAlwaysShown) {
            if (!getPlatformUtils().nfcEnabled || !getPlatformUtils().bluetoothEnabled) {
                Logger.i(TAG, "NFC or Bluetooth is unavailable or switched off, not scanning in the background")
                return@LaunchedEffect
            }
            coroutineScope.launch {
                // A scan that keeps failing (e.g. Bluetooth off, so BLE advertising fails) used to
                // retry in a tight loop on the main thread and freeze the app, so back off and give up.
                var failures = 0
                while (true) {
                    try {
                        Logger.i(TAG, "Calling reader.scanMdocReader()")
                        val scanResult = reader.scanMdocReader(
                            message = null,
                            options = mdocTransportOptionsForNfcEngagement,
                            transportFactory = MdocTransportFactory.Default,
                            // TODO: maybe do UI
                            selectConnectionMethod = { connectionMethods -> connectionMethods.first() },
                            negotiatedHandoverConnectionMethods = listOf(
                                MdocConnectionMethodBle(
                                    supportsPeripheralServerMode = false,
                                    supportsCentralClientMode = true,
                                    peripheralServerModeUuid = null,
                                    centralClientModeUuid = UUID.randomUUID(),
                                )
                            ),
                            nfcScanOptions = nfcScanOptions
                        )
                        if (scanResult != null) {
                            onNfcHandover(scanResult)
                        }
                        break
                    } catch (e: Throwable) {
                        if (!coroutineScope.isActive) {
                            Logger.e(TAG, "Caught exception while scanning and scope isn't active", e)
                            break
                        }
                        failures++
                        if (failures == 1) {
                            Logger.e(TAG, "Caught exception while scanning. Retrying", e)
                        }
                        if (failures >= NFC_SCAN_MAX_FAILURES ||
                            !getPlatformUtils().nfcEnabled ||
                            !getPlatformUtils().bluetoothEnabled
                        ) {
                            Logger.w(TAG, "Stopped background NFC scanning after $failures failure(s)")
                            break
                        }
                        delay(1.seconds * (1 shl (failures - 1)))
                    }
                }
            }
            Logger.i(TAG, "Done1")
        }
    }

    LaunchedEffect(Unit) {
        onOpportunisticSignInToGoogle()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        AppUpdateCard()

        Spacer(modifier = Modifier.weight(0.1f))
        QueryChips(
            settingsModel = settingsModel,
            onCustomQueryClicked = onCustomQueryClicked,
        )

        Spacer(modifier = Modifier.weight(0.2f))

        if (reader != null && reader.dialogAlwaysShown) {
            // This is for phones that requires a dialog for NFC scanning (iOS)
            Text(
                text = "Scan NFC or QR from Wallet",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        }
        // Otherwise no prompt: GOV.UK Wallet engages by QR code, via the button below. On Android,
        // NFC engagement still works in the background (see LaunchedEffect above).

        Spacer(modifier = Modifier.weight(0.2f))
        RequestingData(
            settingsModel = settingsModel,
            onClicked = onReaderIdentityClicked
        )
        Spacer(modifier = Modifier.weight(0.3f))

        // Only show the "Scan NFC" button on platforms which require the system NFC Scan dialog (iOS)
        // and if the device actually supports NFC scanning functionality.
        if (reader != null && reader.dialogAlwaysShown) {
            OutlinedButton(
                onClick = {
                    coroutineScope.launch {
                        val scanResult = reader.scanMdocReader(
                            message = "Hold to Wallet",
                            options = MdocTransportOptions(bleUseL2CAP = true),
                            transportFactory = MdocTransportFactory.Default,
                            // TODO: maybe do UI
                            selectConnectionMethod = { connectionMethods -> connectionMethods.first() },
                            negotiatedHandoverConnectionMethods = listOf(
                                MdocConnectionMethodBle(
                                    supportsPeripheralServerMode = false,
                                    supportsCentralClientMode = true,
                                    peripheralServerModeUuid = null,
                                    centralClientModeUuid = UUID.randomUUID(),
                                )
                            ),
                            nfcScanOptions = nfcScanOptions
                        )
                        if (scanResult != null) {
                            onNfcHandover(scanResult)
                        }
                    }
                }
            ) {
                Icon(
                    painter = painterResource(Res.drawable.nfc_icon),
                    contentDescription = null,
                    modifier = Modifier.size(ButtonDefaults.IconSize)
                )
                Spacer(modifier = Modifier.size(ButtonDefaults.IconSpacing))
                Text(
                    text = "Scan NFC"
                )
            }
        }

        OutlinedButton(
            onClick = { onScanQrClicked() },
            shape = RoundedCornerShape(16.dp),
            // Fixed brand colours, the same in light and dark theme.
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = Color(0xFF017609),
                contentColor = Color.White
            ),
            border = null,
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp)
        ) {
            Icon(
                painter = painterResource(Res.drawable.qr_icon),
                contentDescription = null,
                modifier = Modifier.size(28.dp)
            )
            Spacer(modifier = Modifier.size(12.dp))
            Text(
                text = "Scan QR Code",
                style = MaterialTheme.typography.titleLarge
            )
        }
    }
}
