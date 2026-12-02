package org.multipaz.identityreader

import kotlinx.io.bytestring.ByteString
import org.multipaz.cbor.Cbor
import org.multipaz.crypto.AsymmetricKey
import org.multipaz.crypto.X509CertChain
import org.multipaz.documenttype.knowntypes.DrivingLicense
import org.multipaz.documenttype.knowntypes.PhotoID
import org.multipaz.mdoc.engagement.Capability
import org.multipaz.mdoc.engagement.DeviceEngagement
import org.multipaz.mdoc.request.DeviceRequestInfo
import org.multipaz.mdoc.request.DocumentSet
import org.multipaz.mdoc.request.UseCase
import org.multipaz.mdoc.request.buildDeviceRequestSuspend
import org.multipaz.util.Logger

private const val TAG = "ReaderQuery"

// Wallets implementing ISO/IEC 18013-5:2021, including GOV.UK Wallet, only accept classic COSE
// algorithm identifiers such as ES256 (-7) for reader auth, and reject the RFC 9864 fully
// specified ones (e.g. ESP256, -9) that Multipaz uses by default. The signature bytes are the same.
private fun AsymmetricKey.X509CertifiedSecureAreaBased.withClassicAlgorithm() =
    copy(algorithm = publicKey.curve.defaultSigningAlgorithm)

// The wallet already holds the trust anchor, and GOV.UK Wallet rejects a reader x5chain that
// includes it (untrustedReaderCertificate). Send the chain up to, but not including, any
// self-signed root at the end. The imported chain itself is kept whole for local validation.
private fun X509CertChain.withoutTrustAnchor(): X509CertChain {
    val trimmed = certificates.dropLastWhile { it.subject == it.issuer }
    return if (trimmed.isEmpty()) this else X509CertChain(trimmed)
}

/** The mDL data elements [ReaderQuery.IDENTIFICATION] requests. Also the starting [ReaderQuery.CUSTOM] selection. */
val IDENTIFICATION_MDL_DATA_ELEMENTS = listOf(
    "given_name",
    "family_name",
    "birth_date",
    "birth_place",
    "sex",
    "portrait",
    "resident_address",
    "resident_city",
    "resident_state",
    "resident_postal_code",
    "resident_country",
    "issuing_authority",
    "document_number",
    "issue_date",
    "expiry_date",
)

enum class ReaderQuery(
    val displayName: String,
) {
    AGE_OVER_18(
        displayName = "Age Over 18",
    ),
    IDENTIFICATION(
        displayName = "Identification",
    ),
    HGV_LICENCE(
        displayName = "HGV licence",
    ),
    MEDICAL_MARKER(
        displayName = "Medical marker",
    ),
    CUSTOM(
        displayName = "Custom",
    ),

    ;

    /**
     * The mDL data elements this query requests.
     *
     * @param customDataElements the elements chosen for [CUSTOM], e.g. [SettingsModel.customQueryDataElements].
     */
    fun mdlDataElements(customDataElements: List<String>): List<String> = when (this) {
        AGE_OVER_18 -> listOf("age_over_18", "portrait")
        IDENTIFICATION -> IDENTIFICATION_MDL_DATA_ELEMENTS
        HGV_LICENCE,
        MEDICAL_MARKER -> listOf("driving_privileges", "portrait")
        CUSTOM -> customDataElements.distinct()
    }

    suspend fun generateDeviceRequest(
        settingsModel: SettingsModel,
        encodedSessionTranscript: ByteString,
        readerBackendClient: ReaderBackendClient
    ): ByteString {
        val readerIdentityId = when (settingsModel.readerAuthMethod.value) {
            ReaderAuthMethod.NO_READER_AUTH,
            ReaderAuthMethod.CUSTOM_KEY,
            ReaderAuthMethod.DEVICE_KEY,
            ReaderAuthMethod.STANDARD_READER_AUTH -> null
            ReaderAuthMethod.STANDARD_READER_AUTH_WITH_GOOGLE_ACCOUNT_DETAILS -> ""
            ReaderAuthMethod.IDENTITY_FROM_GOOGLE_ACCOUNT ->  {
                settingsModel.readerAuthMethodGoogleIdentity.value!!.id
            }
        }
        val sessionTranscript = Cbor.decode(encodedSessionTranscript.toByteArray())
        val deviceEngagement = DeviceEngagement.fromDataItem(sessionTranscript.asArray[0].asTaggedEncodedCbor)
        val deviceRequest = when (settingsModel.readerAuthMethod.value) {
            ReaderAuthMethod.NO_READER_AUTH -> {
                generateEncodedDeviceRequest(
                    query = this,
                    customDataElements = settingsModel.customQueryDataElements.value,
                    deviceEngagement = deviceEngagement,
                    intentToRetain = settingsModel.logTransactions.value,
                    encodedSessionTranscript = encodedSessionTranscript.toByteArray(),
                    readerKey = null,
                )
            }
            ReaderAuthMethod.IDENTITY_FROM_GOOGLE_ACCOUNT,
            ReaderAuthMethod.STANDARD_READER_AUTH,
            ReaderAuthMethod.STANDARD_READER_AUTH_WITH_GOOGLE_ACCOUNT_DETAILS -> {
                val (readerKey, keyInfo) = try {
                    val (keyInfo, keyCertification) = readerBackendClient.getKey(readerIdentityId)
                    Pair(
                        AsymmetricKey.X509CertifiedSecureAreaBased(
                            certChain = keyCertification,
                            alias = keyInfo.alias,
                            secureArea = keyInfo.let { readerBackendClient.secureArea },
                            keyInfo = readerBackendClient.secureArea.getKeyInfo(keyInfo.alias)
                        ).withClassicAlgorithm(),
                        keyInfo
                    )
                } catch (e: ReaderIdentityNotAvailableException) {
                    try {
                        Logger.w(TAG, "The reader identity we're configured for is no longer working", e)
                        Logger.i(TAG, "Resetting configuration to standard reader auth")
                        settingsModel.readerAuthMethod.value = ReaderAuthMethod.STANDARD_READER_AUTH
                        settingsModel.readerAuthMethodGoogleIdentity.value = null
                        val (keyInfo, keyCertification) = readerBackendClient.getKey(null)
                        Pair(
                            AsymmetricKey.X509CertifiedSecureAreaBased(
                                certChain = keyCertification,
                                alias = keyInfo.alias,
                                secureArea = keyInfo.let { readerBackendClient.secureArea },
                                keyInfo = readerBackendClient.secureArea.getKeyInfo(keyInfo.alias)
                            ).withClassicAlgorithm(),
                            keyInfo
                        )
                    } catch (e: Throwable) {
                        Logger.e(TAG, "Error getting certified reader key, proceeding without reader authentication", e)
                        Pair(null, null)
                    }
                } catch (e: Throwable) {
                    Logger.e(TAG, "Error getting certified reader key, proceeding without reader authentication", e)
                    Pair(null, null)
                }
                generateEncodedDeviceRequest(
                    query = this,
                    customDataElements = settingsModel.customQueryDataElements.value,
                    deviceEngagement = deviceEngagement,
                    intentToRetain = settingsModel.logTransactions.value,
                    encodedSessionTranscript = encodedSessionTranscript.toByteArray(),
                    readerKey = readerKey,
                ).also {
                    keyInfo?.let { readerBackendClient.markKeyAsUsed(it) }
                }
            }
            ReaderAuthMethod.CUSTOM_KEY -> {
                val privateKey = settingsModel.customReaderAuthKey.value
                val certChain = settingsModel.customReaderAuthCertChain.value
                if (privateKey == null || certChain == null) {
                    Logger.w(TAG, "No reader certificate imported, proceeding without reader authentication")
                }
                generateEncodedDeviceRequest(
                    query = this,
                    customDataElements = settingsModel.customQueryDataElements.value,
                    deviceEngagement = deviceEngagement,
                    intentToRetain = settingsModel.logTransactions.value,
                    encodedSessionTranscript = encodedSessionTranscript.toByteArray(),
                    readerKey = if (privateKey != null && certChain != null) {
                        AsymmetricKey.X509CertifiedExplicit(
                            certChain = certChain.withoutTrustAnchor(),
                            privateKey = privateKey,
                            algorithm = privateKey.curve.defaultSigningAlgorithm,
                        )
                    } else {
                        null
                    }
                )
            }
            ReaderAuthMethod.DEVICE_KEY -> {
                val readerKey = try {
                    getDeviceReaderKey(settingsModel, readerBackendClient.secureArea)?.let {
                        it.copy(certChain = it.certChain.withoutTrustAnchor()).withClassicAlgorithm()
                    }
                } catch (e: Throwable) {
                    Logger.e(TAG, "Error getting device reader key", e)
                    null
                }
                if (readerKey == null) {
                    Logger.w(TAG, "No certified device reader key, proceeding without reader authentication")
                }
                generateEncodedDeviceRequest(
                    query = this,
                    customDataElements = settingsModel.customQueryDataElements.value,
                    deviceEngagement = deviceEngagement,
                    intentToRetain = settingsModel.logTransactions.value,
                    encodedSessionTranscript = encodedSessionTranscript.toByteArray(),
                    readerKey = readerKey,
                )
            }
        }
        val description = describeDeviceRequest(deviceRequest)
        val authMethod = settingsModel.readerAuthMethod.value
        val missingReaderAuth = !description.readerAuthenticated && authMethod != ReaderAuthMethod.NO_READER_AUTH
        DemoLog.guarded("request event") {
            DemoLog.event(
                step = DemoStep.REQUEST,
                direction = DemoDirection.LOCAL,
                message = "Built DeviceRequest for \"$displayName\" (${deviceRequest.size} bytes)",
                outcome = if (missingReaderAuth) DemoOutcome.WARN else null,
                details = listOfNotNull(
                    "Environment: ${settingsModel.readerEnvironment.value.displayName}",
                    "Reader authentication method: $authMethod",
                    if (missingReaderAuth) "No reader key available, so the request is not signed" else null,
                ) + description.details,
                payloads = listOf(DemoLogPayload.cbor("DeviceRequest", deviceRequest))
            )
        }
        return ByteString(deviceRequest)
    }
}

suspend fun generateEncodedDeviceRequest(
    query: ReaderQuery,
    customDataElements: List<String> = emptyList(),
    deviceEngagement: DeviceEngagement,
    intentToRetain: Boolean,
    encodedSessionTranscript: ByteArray,
    readerKey: AsymmetricKey.X509Compatible?,
): ByteArray {
    val mdlItemsToRequest = mutableMapOf<String, MutableMap<String, Boolean>>()
    val mdlNs = mdlItemsToRequest.getOrPut(DrivingLicense.MDL_NAMESPACE) { mutableMapOf() }
    query.mdlDataElements(customDataElements).forEach { mdlNs.put(it, intentToRetain) }
    require(mdlNs.isNotEmpty()) { "No data elements to request" }
    val mdlDocType = DrivingLicense.MDL_DOCTYPE

    val photoIdItemsToRequest = mutableMapOf<String, MutableMap<String, Boolean>>()
    val iso23220Ns = photoIdItemsToRequest.getOrPut(PhotoID.ISO_23220_2_NAMESPACE) { mutableMapOf() }
    when (query) {
        ReaderQuery.AGE_OVER_18 -> {
            iso23220Ns.put("age_over_18", intentToRetain)
            iso23220Ns.put("portrait", intentToRetain)
        }
        // Driving privileges are only in the mDL, and custom field names are mDL ones, so only
        // the mDL is requested.
        ReaderQuery.HGV_LICENCE,
        ReaderQuery.MEDICAL_MARKER,
        ReaderQuery.CUSTOM -> {}
        ReaderQuery.IDENTIFICATION -> {
            iso23220Ns.put("given_name", intentToRetain)
            iso23220Ns.put("family_name", intentToRetain)
            iso23220Ns.put("birth_date", intentToRetain)
            iso23220Ns.put("birthplace", intentToRetain)
            iso23220Ns.put("sex", intentToRetain)
            iso23220Ns.put("portrait", intentToRetain)
            iso23220Ns.put("resident_address", intentToRetain)
            iso23220Ns.put("resident_city", intentToRetain)
            iso23220Ns.put("resident_state", intentToRetain)
            iso23220Ns.put("resident_postal_code", intentToRetain)
            iso23220Ns.put("resident_country", intentToRetain)
            iso23220Ns.put("issuing_authority_unicode", intentToRetain)
            iso23220Ns.put("document_number", intentToRetain)
            iso23220Ns.put("issue_date", intentToRetain)
            iso23220Ns.put("expiry_date", intentToRetain)
        }
    }
    val photoIdDocType = PhotoID.PHOTO_ID_DOCTYPE
    val requestPhotoId = iso23220Ns.isNotEmpty() &&
            deviceEngagement.capabilities.get(Capability.EXTENDED_REQUEST_SUPPORT)?.asBoolean == true

    val deviceRequestInfo = if (deviceEngagement.capabilities.get(Capability.EXTENDED_REQUEST_SUPPORT)?.asBoolean == true) {
        DeviceRequestInfo(
            useCases = listOf(
                UseCase(
                    mandatory = true,
                    documentSets = listOfNotNull(
                        DocumentSet(listOf(0)),
                        if (requestPhotoId) DocumentSet(listOf(1)) else null,
                    ),
                    purposeHints = mapOf()
                )
            )
        )
    } else { null }

    val deviceRequest = buildDeviceRequestSuspend(
        sessionTranscript = Cbor.decode(encodedSessionTranscript),
        deviceRequestInfo = deviceRequestInfo
    ) {
        if (readerKey != null) {
            addDocRequest(
                docType = mdlDocType,
                nameSpaces = mdlItemsToRequest,
                docRequestInfo = null,
                readerKey = readerKey
            )
            if (requestPhotoId) {
                addDocRequest(
                    docType = photoIdDocType,
                    nameSpaces = photoIdItemsToRequest,
                    docRequestInfo = null,
                    readerKey = readerKey
                )
            }
        } else {
            addDocRequest(
                docType = mdlDocType,
                nameSpaces = mdlItemsToRequest,
                docRequestInfo = null
            )
            if (requestPhotoId) {
                addDocRequest(
                    docType = photoIdDocType,
                    nameSpaces = photoIdItemsToRequest,
                    docRequestInfo = null,
                )
            }
        }
    }
    Logger.iCbor(TAG, "deviceRequest", deviceRequest.toDataItem())
    return Cbor.encode(deviceRequest.toDataItem())
}


fun List<ReaderQuery>.findIndexForId(id: String): Int? {
    this.forEachIndexed { idx, readerQuery ->
        if (readerQuery.name == id) {
            return idx
        }
    }
    return null
}