package org.multipaz.identityreader

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import io.github.alexzhirkevich.compottie.LottieCompositionSpec
import io.github.alexzhirkevich.compottie.animateLottieCompositionAsState
import io.github.alexzhirkevich.compottie.rememberLottieComposition
import io.github.alexzhirkevich.compottie.rememberLottiePainter
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import multipazidentityreader.composeapp.generated.resources.Res
import org.multipaz.cbor.Cbor
import org.multipaz.claim.MdocClaim
import org.multipaz.compose.decodeImage
import org.multipaz.crypto.AsymmetricKey
import org.multipaz.documenttype.DocumentTypeRepository
import org.multipaz.documenttype.knowntypes.DrivingLicense
import org.multipaz.documenttype.knowntypes.PhotoID
import org.multipaz.mdoc.devicesigned.DeviceAuth
import org.multipaz.mdoc.response.DeviceResponse
import org.multipaz.revocation.RevocationStatus
import org.multipaz.trustmanagement.TrustManager
import org.multipaz.trustmanagement.TrustPoint
import org.multipaz.util.Logger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Instant

private const val TAG = "ShowResultsScreen"

private val statusListFetcher by lazy { httpStatusListFetcher(getPlatformUtils().httpClientEngineFactory) }

@Composable
fun ShowResultsScreen(
    readerQuery: ReaderQuery,
    readerModel: ReaderModel,
    documentTypeRepository: DocumentTypeRepository,
    issuerTrustManager: TrustManager,
    onBackPressed: () -> Unit,
    onShowDetailedResults: (() -> Unit)?
) {
    val coroutineScope = rememberCoroutineScope()
    val documents = remember { mutableStateOf<List<ParsedMdocDocument>?>(null) }
    val verificationError = remember { mutableStateOf<Throwable?>(null) }
    print("onShowDetailedResults: $onShowDetailedResults foo")

    LaunchedEffect(Unit) {
        if (readerModel.error == null) {
            coroutineScope.launch {
                val now = Clock.System.now()
                try {
                    documents.value =
                        parseResponse(now, readerModel, documentTypeRepository, issuerTrustManager)
                } catch (e: Throwable) {
                    verificationError.value = e
                }
            }
        }
    }

    Scaffold(
        topBar = {
            AppBar(
                onBackPressed = onBackPressed,
            )
        },
    ) { innerPadding ->
        Surface(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            color = MaterialTheme.colorScheme.background
        ) {
            if (readerModel.error != null) {
                ShowResultsScreenFailed(
                    message = "Something went wrong",
                    secondaryMessage = null,
                    onShowDetailedResults = onShowDetailedResults
                )
            } else {
                if (documents.value == null && verificationError.value == null) {
                    ShowResultsScreenValidating()
                } else if (verificationError.value != null) {
                    ShowResultsScreenFailed(
                        message = if (verificationError.value is CredentialRevokedException) {
                            "Document revoked"
                        } else {
                            "Document verification failed"
                        },
                        secondaryMessage = verificationError.value?.message,
                        onShowDetailedResults = onShowDetailedResults
                    )
                } else {
                    if (documents.value!!.size == 0) {
                        ShowResultsScreenFailed(
                            message = "No documents returned",
                            secondaryMessage = null,
                            onShowDetailedResults = onShowDetailedResults
                        )
                    } else {
                        ShowResultsScreenSuccess(
                            readerQuery = readerQuery,
                            documents = documents.value!!,
                            onShowDetailedResults = onShowDetailedResults
                        )
                    }
                }
            }
        }
    }
}

private data class ParsedMdocDocument(
    val docType: String,
    val msoValidFrom: Instant,
    val msoValidUntil: Instant,
    val msoSigned: Instant,
    val msoExpectedUpdate: Instant?,
    val namespaces: List<ParsedMdocNamespace>,
    val trustPoint: TrustPoint
)

private data class ParsedMdocNamespace(
    val name: String,
    val dataElements: Map<String, MdocClaim>
)

// Throws IllegalArgumentException if validity checks fail
//
//
private suspend fun parseResponse(
    now: Instant,
    readerModel: ReaderModel,
    documentTypeRepository: DocumentTypeRepository,
    issuerTrustManager: TrustManager
): List<ParsedMdocDocument> {
    // The response is parsed again each time this screen is shown, so only log the first time.
    val logEvents = DemoLog.once("parseResponse")
    // Set once a failure has been logged, so an exception isn't logged twice.
    var failureLogged = false
    // Events are built lazily and guarded, so logging code can never break verification.
    fun event(build: () -> VerificationEvent) {
        if (logEvents) {
            DemoLog.guarded("verification event") {
                val e = build()
                DemoLog.event(e.step, DemoDirection.LOCAL, e.message, e.outcome, e.details, e.payloads)
                if (e.outcome == DemoOutcome.FAIL) failureLogged = true
            }
        }
    }
    event { VerificationEvent(DemoStep.VERIFY, "Verifying DeviceResponse") }
    try {
        val documents = parseAndVerifyResponse(now, readerModel, documentTypeRepository, issuerTrustManager, ::event)
        if (logEvents) {
            DemoLog.guarded("session outcome") {
                DemoLog.setSessionOutcome(
                    if (documents.isEmpty()) DemoOutcome.FAIL else DemoOutcome.PASS,
                    if (documents.isEmpty()) {
                        "No documents returned"
                    } else {
                        "Verified ${documents.joinToString(", ") { it.docType }}, " +
                                "issuer trusted via ${documents.joinToString(", ") { it.trustPoint.describe() }}"
                    }
                )
            }
        }
        return documents
    } catch (e: CancellationException) {
        // E.g. the results screen was left before verification finished.
        event {
            VerificationEvent(
                DemoStep.VERIFY,
                "Verification cancelled before completing",
                DemoOutcome.WARN,
                listOf(e.toString())
            )
        }
        if (logEvents) {
            DemoLog.setSessionOutcome(DemoOutcome.WARN, "Verification cancelled before completing")
        }
        throw e
    } catch (e: Throwable) {
        Logger.w(TAG, "Verification failed", e)
        // Failures not already logged by a step, e.g. the DeviceResponse couldn't be decoded.
        if (!failureLogged) {
            event {
                VerificationEvent(
                    DemoStep.VERIFY,
                    "Verification failed: ${e.message ?: e::class.simpleName}",
                    DemoOutcome.FAIL,
                    listOf(e.toString()),
                    listOf(DemoLogPayload.text("Stack trace", e.stackTraceToString()))
                )
            }
        }
        if (logEvents) {
            DemoLog.setSessionOutcome(DemoOutcome.FAIL, "Verification failed: ${e.message ?: e::class.simpleName}")
        }
        throw e
    }
}

private class VerificationEvent(
    val step: DemoStep,
    val message: String,
    val outcome: DemoOutcome? = null,
    val details: List<String> = emptyList(),
    val payloads: List<DemoLogPayload> = emptyList(),
)

private fun TrustPoint.describe(): String =
    metadata.displayName ?: certificate.subject.name

private suspend fun parseAndVerifyResponse(
    now: Instant,
    readerModel: ReaderModel,
    documentTypeRepository: DocumentTypeRepository,
    issuerTrustManager: TrustManager,
    event: (build: () -> VerificationEvent) -> Unit,
): List<ParsedMdocDocument> {
    val encodedDeviceResponse = readerModel.result!!.encodedDeviceResponse
    if (encodedDeviceResponse == null) {
        event { VerificationEvent(DemoStep.RESPONSE, "No DeviceResponse to verify", DemoOutcome.FAIL) }
        throw IllegalStateException("The wallet didn't return a response")
    }
    val deviceResponse = DeviceResponse.fromDataItem(Cbor.decode(encodedDeviceResponse.toByteArray()))
    // DeviceResponse.documents throws until verify() has been called, so documents are described after.
    event {
        VerificationEvent(
            DemoStep.RESPONSE,
            "Parsed DeviceResponse",
            if (deviceResponse.status != DeviceResponse.STATUS_OK) DemoOutcome.WARN else null,
            buildList {
                add("Version: ${deviceResponse.version}")
                add("Status: ${describeDeviceResponseStatus(deviceResponse.status)}")
                deviceResponse.documentErrors.forEach { errors ->
                    errors.forEach { (docType, code) -> add("Document not returned: $docType (error $code)") }
                }
            },
        )
    }

    val verificationChecks = listOf(
        "Issuer signature over the MSO, using the document signer certificate in x5chain",
        "docType in the document matches the MSO",
        "MSO validity period covers $now",
        "Device authentication (signature or MAC) over the SessionTranscript using the MSO's DeviceKey",
        "Digest of every returned data element matches the MSO",
    )
    try {
        deviceResponse.verify(
            sessionTranscript = Cbor.decode(readerModel.result!!.encodedSessionTranscript.toByteArray()),
            eReaderKey = AsymmetricKey.AnonymousExplicit(
                privateKey = readerModel.result!!.eReaderKey,
            ),
            atTime = now
        )
    } catch (e: Throwable) {
        event {
            VerificationEvent(
                DemoStep.VERIFY,
                "Response verification failed: ${e.message ?: e::class.simpleName}",
                DemoOutcome.FAIL,
                listOf(e.toString(), "Checks performed, in order:") + verificationChecks.map { "  $it" },
            )
        }
        throw e
    }
    event { VerificationEvent(DemoStep.VERIFY, "Response verified", DemoOutcome.PASS, verificationChecks) }
    event {
        VerificationEvent(
            DemoStep.RESPONSE,
            "DeviceResponse contains ${deviceResponse.documents.size} document(s)",
            if (deviceResponse.documents.isEmpty()) DemoOutcome.WARN else null,
            buildList {
                deviceResponse.documents.forEach { document ->
                    add("Document: ${document.docType}")
                    document.issuerNamespaces.data.forEach { (namespace, items) ->
                        add("  $namespace returned: ${items.keys.joinToString(", ")}")
                    }
                    document.errors.forEach { (namespace, errors) ->
                        add("  $namespace not returned: ${errors.entries.joinToString(", ") { "${it.key} (error ${it.value})" }}")
                    }
                }
            },
        )
    }

    val readerDocuments = mutableListOf<ParsedMdocDocument>()
    for (document in deviceResponse.documents) {
        event {
            VerificationEvent(
                DemoStep.VERIFY,
                "MSO for ${document.docType}",
                null,
                listOfNotNull(
                    "Signed ${document.mso.signedAt}",
                    "Valid from ${document.mso.validFrom} until ${document.mso.validUntil}",
                    document.mso.expectedUpdate?.let { "Expected update $it" },
                    "Digest algorithm: ${document.mso.digestAlgorithm.name}",
                    "DeviceKey: ${document.mso.deviceKey.curve.name}",
                    "Device authentication: " + when (document.deviceAuth) {
                        is DeviceAuth.Ecdsa -> "ECDSA signature (DeviceSignature)"
                        is DeviceAuth.Mac -> "MAC (DeviceMac)"
                    },
                ),
                // The MSO can hold a revocation index or identifier that identifies the credential.
                listOf(
                    DemoLogPayload.cbor(
                        "IssuerAuth (COSE_Sign1 over the MSO)",
                        Cbor.encode(document.issuerAuth.toDataItem()),
                        containsPersonalData = true
                    )
                )
            )
        }

        // Public certificates: logged so a missing issuer root (IACA) can be identified and added.
        Logger.i(TAG, "Issuer certificate chain for ${document.docType}:\n" +
                document.issuerCertChain.certificates.joinToString("\n") { it.toPem() })
        val trustResult = issuerTrustManager.verify(document.issuerCertChain.certificates, now)
        event {
            val chainPayload = DemoLogPayload.text(
                "Issuer certificate chain (PEM)",
                document.issuerCertChain.certificates.joinToString("\n") { it.toPem() }
            )
            if (trustResult.isTrusted) {
                VerificationEvent(
                    DemoStep.TRUST,
                    "Issuer trusted via ${trustResult.trustPoints[0].describe()}",
                    DemoOutcome.PASS,
                    document.issuerCertChain.describe() +
                            trustResult.trustPoints.map { "Trust point: ${it.certificate.describe()}" } +
                            (trustResult.trustChain?.describe()?.map { "Trust chain: $it" } ?: emptyList()),
                    listOf(chainPayload)
                )
            } else {
                VerificationEvent(
                    DemoStep.TRUST,
                    "Issuer not trusted: ${trustResult.error?.message ?: "no matching trusted issuer"}",
                    DemoOutcome.FAIL,
                    document.issuerCertChain.describe() + listOfNotNull(trustResult.error?.toString()),
                    listOf(chainPayload)
                )
            }
        }
        val revocationStatus = document.mso.revocationStatus
        event {
            val status = revocationStatus
            val description = describeRevocationStatus(status)
            VerificationEvent(
                DemoStep.REVOCATION,
                description.summary,
                // A status list is checked below; anything else means revocation isn't checked.
                if (status is RevocationStatus.StatusList) null else DemoOutcome.WARN,
                description.details + "MSO valid until ${document.mso.validUntil}",
                listOfNotNull(
                    status?.takeIf { it !is RevocationStatus.UnknownJson }?.let {
                        // The index or identifier identifies this credential.
                        DemoLogPayload.cbor("Revocation status reference", Cbor.encode(it.toDataItem()), containsPersonalData = true)
                    }
                )
            )
        }
        require(trustResult.isTrusted) { "Document issuer isn't trusted" }

        // Only checked once the issuer is trusted, since the list URI comes from the signed MSO.
        // Fails closed: GOV.UK says not to trust a credential whose status can't be checked.
        if (revocationStatus is RevocationStatus.StatusList) {
            val result = checkStatusList(revocationStatus, statusListFetcher)
            event {
                VerificationEvent(
                    DemoStep.REVOCATION,
                    result.summary,
                    if (result is StatusListCheckResult.Valid) DemoOutcome.PASS else DemoOutcome.FAIL,
                    result.details,
                    listOfNotNull(result.statusListJwt?.let { DemoLogPayload.text("Status list JWT", it) })
                )
            }
            when (result) {
                is StatusListCheckResult.Valid -> {}
                is StatusListCheckResult.NotValid -> throw CredentialRevokedException(
                    "The issuer's status list marks this document ${result.label}"
                )
                is StatusListCheckResult.Failed -> throw IllegalStateException(
                    "Couldn't check the document's status: ${result.reason}"
                )
            }
        }

        val mdocType = documentTypeRepository.getDocumentTypeForMdoc(document.docType)?.mdocDocumentType
        val resultNs = mutableListOf<ParsedMdocNamespace>()
        for ((namespace, items) in document.issuerNamespaces.data) {
            val resultDataElements = mutableMapOf<String, MdocClaim>()

            val mdocNamespace = if (mdocType !=null) {
                mdocType.namespaces.get(namespace)
            } else {
                // Some DocTypes not known by [documentTypeRepository] - could be they are
                // private or was just never added - may use namespaces from existing
                // DocTypes... support that as well.
                //
                documentTypeRepository.getDocumentTypeForMdocNamespace(namespace)
                    ?.mdocDocumentType?.namespaces?.get(namespace)
            }

            for ((dataElement, item) in items) {
                val mdocDataElement = mdocNamespace?.dataElements?.get(dataElement)
                resultDataElements[dataElement] = MdocClaim(
                    displayName = mdocDataElement?.attribute?.displayName ?: dataElement,
                    attribute = mdocDataElement?.attribute,
                    namespaceName = namespace,
                    dataElementName = dataElement,
                    value = item.dataElementValue
                )
            }
            resultNs.add(ParsedMdocNamespace(namespace, resultDataElements))
        }
        readerDocuments.add(
            ParsedMdocDocument(
                docType = document.docType,
                msoValidFrom = document.mso.validFrom,
                msoValidUntil = document.mso.validUntil,
                msoSigned = document.mso.signedAt,
                msoExpectedUpdate = document.mso.expectedUpdate,
                namespaces = resultNs,
                trustPoint = trustResult.trustPoints[0]
            )
        )
    }
    return readerDocuments
}

private fun describeDeviceResponseStatus(status: Int): String = when (status) {
    DeviceResponse.STATUS_OK -> "$status (OK)"
    DeviceResponse.STATUS_GENERAL_ERROR -> "$status (general error)"
    DeviceResponse.STATUS_CBOR_DECODING_ERROR -> "$status (CBOR decoding error)"
    DeviceResponse.STATUS_CBOR_VALIDATION_ERROR -> "$status (CBOR validation error)"
    else -> "$status (unknown)"
}

@Composable
private fun ShowResultsScreenValidating() {
    val coroutineScope = rememberCoroutineScope()

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = "Validating documents",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )

        }
    }
}

@Composable
private fun ShowResultsScreenFailed(
    message: String,
    secondaryMessage: String?,
    onShowDetailedResults: (() -> Unit)?
) {
    val errorComposition by rememberLottieComposition {
        LottieCompositionSpec.JsonString(
            Res.readBytes("files/error_animation.json").decodeToString()
        )
    }
    val errorProgressState = animateLottieCompositionAsState(
        composition = errorComposition,
    )

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Image(
                painter = rememberLottiePainter(
                    composition = errorComposition,
                    progress = { errorProgressState.value },
                ),
                contentDescription = null,
                modifier = Modifier.size(200.dp)
                    .let {
                        if (onShowDetailedResults != null) {
                            it.combinedClickable(
                                onClick = {},
                                onDoubleClick = { onShowDetailedResults() }
                            )
                        } else it
                    },
            )

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = message,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )

            if (secondaryMessage != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = secondaryMessage,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

        }
    }
}

@Composable
private fun ShowResultsScreenSuccess(
    readerQuery: ReaderQuery,
    documents: List<ParsedMdocDocument>,
    onShowDetailedResults: (() -> Unit)?
) {
    // For now we only consider the first document...
    val document = documents[0]

    val scrollState = rememberScrollState()
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            if (document.trustPoint.metadata.testOnly) {
                Text(
                    text = "TEST DATA\nDO NOT USE",
                    textAlign = TextAlign.Center,
                    lineHeight = 1.25.em,
                    color = Color(red = 255, green = 128, blue = 128, alpha = 192),
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(
                        fontSize = 30.sp,
                        shadow = Shadow(
                            color = Color.Black,
                            offset = Offset(0f, 0f),
                            blurRadius = 2f
                        ),
                    ),
                )
            }

            when (readerQuery) {
                ReaderQuery.AGE_OVER_18 -> {
                    ShowAgeOver(
                        age = 18,
                        document = document,
                        onShowDetailedResults = onShowDetailedResults
                    )
                }

                ReaderQuery.IDENTIFICATION -> {
                    ShowIdentification(
                        document = document,
                        onShowDetailedResults = onShowDetailedResults
                    )
                }

                ReaderQuery.HGV_LICENCE -> {
                    ShowHgvLicence(
                        document = document,
                        onShowDetailedResults = onShowDetailedResults
                    )
                }

                ReaderQuery.MEDICAL_MARKER -> {
                    ShowMedicalMarker(
                        document = document,
                        onShowDetailedResults = onShowDetailedResults
                    )
                }

                ReaderQuery.CUSTOM -> {
                    ShowIdentification(
                        document = document,
                        onShowDetailedResults = onShowDetailedResults,
                        title = "Requested data verified",
                    )
                }
            }
        }
    }
}

@Composable
private fun ShowAgeOver(
    age: Int,
    document: ParsedMdocDocument,
    onShowDetailedResults: (() -> Unit)?
) {
    val portraitBitmap = remember { getPortraitBitmap(document) }
    val ageOver = when (document.docType) {
        DrivingLicense.MDL_DOCTYPE -> {
            val mdlNamespace = document.namespaces.find { it.name == DrivingLicense.MDL_NAMESPACE }
            mdlNamespace?.dataElements?.get("age_over_${age}")?.value?.asBoolean
        }
        PhotoID.PHOTO_ID_DOCTYPE -> {
            val iso23220Namespace = document.namespaces.find { it.name == PhotoID.ISO_23220_2_NAMESPACE }
            iso23220Namespace?.dataElements?.get("age_over_${age}")?.value?.asBoolean
        }
        else -> null
    }

    val (message, animationFile) = if (ageOver != null && ageOver == true) {
        Pair("This person is $age or older", "files/success_animation.json")
    } else if (ageOver != null) {
        Pair("This person is NOT $age or older", "files/error_animation.json")
    } else {
        Pair("Unable to determine if this person is $age or older", "files/error_animation.json")
    }

    val composition by rememberLottieComposition {
        LottieCompositionSpec.JsonString(
            Res.readBytes(animationFile).decodeToString()
        )
    }
    val progressState = animateLottieCompositionAsState(
        composition = composition,
    )

    Image(
        modifier = Modifier
            .fillMaxWidth()
            .height(300.dp).padding(16.dp)
            .let {
                println("onShowDetailedResults: $onShowDetailedResults")
                if (onShowDetailedResults != null) {
                    it.combinedClickable(
                        onClick = {},
                        onDoubleClick = { onShowDetailedResults() }
                    )
                } else it
            },
        bitmap = portraitBitmap!!,
        contentDescription = null
    )
    Row(
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(
            painter = rememberLottiePainter(
                composition = composition,
                progress = { progressState.value },
            ),
            contentDescription = null,
            modifier = Modifier.size(50.dp)
        )
        Text(
            text = message,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun ShowHgvLicence(
    document: ParsedMdocDocument,
    onShowDetailedResults: (() -> Unit)?
) {
    val portraitBitmap = remember { getPortraitBitmap(document) }
    val today = remember { Clock.System.todayIn(TimeZone.currentSystemDefault()) }
    val drivingPrivileges = document.namespaces
        .find { it.name == DrivingLicense.MDL_NAMESPACE }
        ?.dataElements?.get("driving_privileges")?.value
    val allPrivileges = remember {
        drivingPrivileges?.let {
            try {
                parseDrivingPrivileges(it)
            } catch (e: Throwable) {
                Logger.w(TAG, "Couldn't parse driving_privileges", e)
                null
            }
        }
    }
    val entitlement = remember {
        drivingPrivileges?.takeIf { allPrivileges != null }?.let { checkHgvEntitlement(it, today) }
    }

    val (message, animationFile) = when {
        entitlement == null ->
            Pair("Unable to determine HGV entitlement", "files/error_animation.json")
        entitlement.isEntitled ->
            Pair("Entitled to drive HGVs (${entitlement.validHgvCategories.joinToString(", ")})", "files/success_animation.json")
        entitlement.hgvPrivileges.isNotEmpty() ->
            Pair("HGV entitlement is NOT valid today", "files/error_animation.json")
        else ->
            Pair("NOT entitled to drive HGVs", "files/error_animation.json")
    }

    val composition by rememberLottieComposition {
        LottieCompositionSpec.JsonString(
            Res.readBytes(animationFile).decodeToString()
        )
    }
    val progressState = animateLottieCompositionAsState(
        composition = composition,
    )

    if (portraitBitmap != null) {
        Image(
            modifier = Modifier
                .fillMaxWidth()
                .height(300.dp)
                .padding(16.dp)
                .let {
                    if (onShowDetailedResults != null) {
                        it.combinedClickable(
                            onClick = {},
                            onDoubleClick = { onShowDetailedResults() }
                        )
                    } else it
                },
            bitmap = portraitBitmap,
            contentDescription = null
        )
    }
    Row(
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(
            painter = rememberLottiePainter(
                composition = composition,
                progress = { progressState.value },
            ),
            contentDescription = null,
            modifier = Modifier.size(50.dp)
        )
        Text(
            text = message,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
    }

    if (allPrivileges != null && entitlement != null) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape = RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.primaryContainer),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            for (privilege in entitlement.hgvPrivileges) {
                KeyValuePairText(
                    keyText = "Category ${privilege.category}",
                    valueText = listOfNotNull(
                        privilege.issueDate?.let { "Issued $it" },
                        privilege.expiryDate?.let { "Expires $it" },
                        if (privilege.isValidOn(today)) null else "Not valid today",
                        privilege.codes.takeIf { it.isNotEmpty() }?.let { codes -> "Codes: ${codes.joinToString(", ") { it.display }}" },
                    ).joinToString("\n").ifEmpty { "No dates given" }
                )
            }
            KeyValuePairText(
                keyText = "All categories held",
                valueText = allPrivileges.joinToString(", ") { it.category }.ifEmpty { "None" }
            )
        }
    }
}

@Composable
private fun ShowMedicalMarker(
    document: ParsedMdocDocument,
    onShowDetailedResults: (() -> Unit)?
) {
    val portraitBitmap = remember { getPortraitBitmap(document) }
    val drivingPrivileges = document.namespaces
        .find { it.name == DrivingLicense.MDL_NAMESPACE }
        ?.dataElements?.get("driving_privileges")?.value
    val findings = remember {
        drivingPrivileges?.let {
            try {
                findMedicalMarkers(it)
            } catch (e: Throwable) {
                Logger.w(TAG, "Couldn't parse driving_privileges", e)
                null
            }
        }
    }

    // Finding a marker isn't a failure, so the check succeeds whenever it could be made.
    val (message, animationFile) = when {
        findings == null ->
            Pair("Unable to check for medical markers", "files/error_animation.json")
        findings.isEmpty() ->
            Pair("No medical markers (codes 01, 02)", "files/success_animation.json")
        else ->
            Pair(findings.joinToString("\n") { it.marker.description }, "files/success_animation.json")
    }

    val composition by rememberLottieComposition {
        LottieCompositionSpec.JsonString(
            Res.readBytes(animationFile).decodeToString()
        )
    }
    val progressState = animateLottieCompositionAsState(
        composition = composition,
    )

    if (portraitBitmap != null) {
        Image(
            modifier = Modifier
                .fillMaxWidth()
                .height(300.dp)
                .padding(16.dp)
                .let {
                    if (onShowDetailedResults != null) {
                        it.combinedClickable(
                            onClick = {},
                            onDoubleClick = { onShowDetailedResults() }
                        )
                    } else it
                },
            bitmap = portraitBitmap,
            contentDescription = null
        )
    }
    Row(
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(
            painter = rememberLottiePainter(
                composition = composition,
                progress = { progressState.value },
            ),
            contentDescription = null,
            modifier = Modifier.size(50.dp)
        )
        Text(
            text = message,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
    }

    if (findings != null) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape = RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.primaryContainer),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            for (marker in MedicalMarker.entries) {
                val finding = findings.find { it.marker == marker }
                KeyValuePairText(
                    keyText = "Code ${marker.code}: ${marker.description}",
                    valueText = if (finding == null) {
                        "Not present"
                    } else {
                        "Present on ${finding.categories.joinToString(", ")}\nAs given: ${finding.codes.joinToString(", ")}"
                    }
                )
            }
        }
    }
}

@Composable
private fun ShowIdentification(
    document: ParsedMdocDocument,
    onShowDetailedResults: (() -> Unit)?,
    title: String = "Identity data verified",
) {
    val portraitBitmap = remember { getPortraitBitmap(document) }
    val composition by rememberLottieComposition {
        LottieCompositionSpec.JsonString(
            Res.readBytes("files/success_animation.json").decodeToString()
        )
    }
    val progressState = animateLottieCompositionAsState(
        composition = composition,
    )

    // A custom request may not include the portrait.
    if (portraitBitmap != null) {
        Image(
            modifier = Modifier
                .fillMaxWidth()
                .height(300.dp)
                .padding(16.dp)
                .let {
                    if (onShowDetailedResults != null) {
                        it.combinedClickable(
                            onClick = {},
                            onDoubleClick = { onShowDetailedResults() }
                        )
                    } else it
                },
            bitmap = portraitBitmap,
            contentDescription = null
        )
    }
    Row(
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(
            painter = rememberLottiePainter(
                composition = composition,
                progress = { progressState.value },
            ),
            contentDescription = null,
            modifier = Modifier.size(50.dp)
        )
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape = RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.primaryContainer),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        for (namespace in document.namespaces) {
            for ((dataElementName, dataElement) in namespace.dataElements) {
                val key = if (dataElement.attribute != null) {
                    dataElement.attribute!!.displayName
                } else {
                    dataElementName
                }
                val value = dataElement.render(TimeZone.currentSystemDefault())

                if (namespace.name == DrivingLicense.MDL_NAMESPACE && dataElementName == "portrait") {
                    continue
                }
                if (namespace.name == PhotoID.ISO_23220_2_NAMESPACE && dataElementName == "portrait") {
                    continue
                }

                KeyValuePairText(key, value)
            }
        }
    }
}

@Composable
private fun KeyValuePairText(
    keyText: String,
    valueText: String
) {
    Column(
        Modifier
            .padding(8.dp)
            .fillMaxWidth()) {
        Text(
            text = keyText,
            fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.titleMedium
        )
        Text(
            text = valueText,
            style = MaterialTheme.typography.bodyMedium
        )
    }
}

private fun getPortraitBitmap(document: ParsedMdocDocument): ImageBitmap? {
    when (document.docType) {
        DrivingLicense.MDL_DOCTYPE -> {
            val mdlNamespace = document.namespaces.find { it.name == DrivingLicense.MDL_NAMESPACE }
            if (mdlNamespace == null) {
                return null
            }
            val portraitClaim = mdlNamespace.dataElements["portrait"]
            if (portraitClaim == null) {
                return null
            }
            return decodeImage(portraitClaim.value.asBstr)
        }
        PhotoID.PHOTO_ID_DOCTYPE -> {
            val iso23220Namespace = document.namespaces.find { it.name == PhotoID.ISO_23220_2_NAMESPACE }
            if (iso23220Namespace == null) {
                return null
            }
            val portraitClaim = iso23220Namespace.dataElements["portrait"]
            if (portraitClaim == null) {
                return null
            }
            return decodeImage(portraitClaim.value.asBstr)
        }
        else -> {
            return null
        }
    }
}

@Composable
private fun ShowResultDocument(
    document: ParsedMdocDocument,
) {
    val portraitBitmap = remember { getPortraitBitmap(document) }

    val scrollState = rememberScrollState()
    Column(
        modifier = Modifier
            .verticalScroll(scrollState)
            .padding(8.dp),
    ) {
        if (portraitBitmap != null) {
            Image(
                modifier = Modifier.fillMaxWidth().height(300.dp).padding(16.dp),
                bitmap = portraitBitmap,
                contentDescription = null
            )
        }

        for (namespace in document.namespaces) {
            for ((dataElementName, dataElement) in namespace.dataElements) {
                val key = if (dataElement.attribute != null) {
                    dataElement.attribute!!.displayName
                } else {
                    dataElementName
                }
                val value = dataElement.render(TimeZone.currentSystemDefault())

                if (portraitBitmap != null && namespace.name == DrivingLicense.MDL_NAMESPACE && dataElementName == "portrait") {
                    continue
                }

                KeyValuePairText(key, value)
            }
        }
    }
}
